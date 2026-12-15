/*
 * Licensed to the Apache Software Foundation (ASF) under one
 * or more contributor license agreements.  See the NOTICE file
 * distributed with this work for additional information
 * regarding copyright ownership.  The ASF licenses this file
 * to you under the Apache License, Version 2.0 (the
 * "License"); you may not use this file except in compliance
 * with the License.  You may obtain a copy of the License at
 *
 *    http://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing,
 * software distributed under the License is distributed on an
 * "AS IS" BASIS, WITHOUT WARRANTIES OR CONDITIONS OF ANY
 * KIND, either express or implied.  See the License for the
 * specific language governing permissions and limitations
 * under the License.
 */

package company.evo.opensearch.rescore;

import org.apache.lucene.document.Document;
import org.apache.lucene.document.SortedNumericDocValuesField;
import org.apache.lucene.document.SortedSetDocValuesField;
import org.apache.lucene.index.DirectoryReader;
import org.apache.lucene.index.IndexWriter;
import org.apache.lucene.index.IndexWriterConfig;
import org.apache.lucene.index.LeafReaderContext;
import org.apache.lucene.index.NoMergePolicy;
import org.apache.lucene.search.IndexSearcher;
import org.apache.lucene.search.ScoreDoc;
import org.apache.lucene.search.TopDocs;
import org.apache.lucene.search.TotalHits;
import org.apache.lucene.store.ByteBuffersDirectory;
import org.apache.lucene.util.BytesRef;
import org.apache.lucene.util.NumericUtils;
import org.opensearch.index.fielddata.IndexFieldData;
import org.opensearch.index.fielddata.IndexFieldDataCache;
import org.opensearch.index.fielddata.IndexNumericFieldData;
import org.opensearch.index.fielddata.plain.AbstractLeafOrdinalsFieldData;
import org.opensearch.index.fielddata.plain.SortedNumericIndexFieldData;
import org.opensearch.index.fielddata.plain.SortedSetOrdinalsIndexFieldData;
import org.opensearch.core.indices.breaker.NoneCircuitBreakerService;
import org.opensearch.script.ScoreScript;
import org.opensearch.search.aggregations.support.CoreValuesSourceType;
import org.opensearch.test.OpenSearchTestCase;

import java.io.IOException;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Random;
import java.util.Set;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.concurrent.CountDownLatch;
import java.util.function.DoubleUnaryOperator;

/**
 * {@link GroupingMixupRescorer} must return exactly what {@link GroupingMixupModel} returns:
 * the same documents in the same order with bit-identical scores.
 */
public class GroupingMixupRescorerTests extends OpenSearchTestCase {

    enum FieldKind { INT, LONG, FLOAT, DOUBLE, BOOLEAN, KEYWORD }

    private static final String FIELD = "group";

    private static final double[] DOUBLE_POOL = {-0.0, 0.0, 1.5, 1.7, -2.25, Double.NaN, 1e300, 3.0, 0.1 + 0.2, 0.3};
    private static final float[] FLOAT_POOL = {-0.0F, 0.0F, 1.5F, -2.25F, Float.NaN, 3.4e38F, 0.1F};
    private static final String[] KEYWORD_POOL = {"", "a", "b", "ab", "10", "9", "z", "ü", "a b"};
    private static final float[] SCORE_POOL = {0F, -0F, 1F, 1F, 2.5F, 2.5F, 7F, 0.001F};

    public void testMatchesModelInt() throws IOException {
        checkRandom(FieldKind.INT);
    }

    public void testMatchesModelLong() throws IOException {
        checkRandom(FieldKind.LONG);
    }

    public void testMatchesModelFloat() throws IOException {
        checkRandom(FieldKind.FLOAT);
    }

    public void testMatchesModelDouble() throws IOException {
        checkRandom(FieldKind.DOUBLE);
    }

    public void testMatchesModelBoolean() throws IOException {
        checkRandom(FieldKind.BOOLEAN);
    }

    public void testMatchesModelKeyword() throws IOException {
        checkRandom(FieldKind.KEYWORD);
    }

    /** Documents without a value and documents with the empty term are one group. */
    public void testMissingKeywordIsEmptyTermGroup() throws IOException {
        try (var dir = new ByteBuffersDirectory()) {
            try (var writer = new IndexWriter(dir, new IndexWriterConfig())) {
                for (int i = 0; i < 4; i++) {
                    final var doc = new Document();
                    if (i % 2 == 0) {
                        doc.add(new SortedSetDocValuesField(FIELD, new BytesRef("")));
                    }
                    writer.addDocument(doc);
                }
            }
            try (var reader = DirectoryReader.open(dir)) {
                final ScoreDoc[] hits = {new ScoreDoc(0, 4F), new ScoreDoc(1, 3F), new ScoreDoc(2, 2F), new ScoreDoc(3, 1F)};
                final TopDocs result = rescore(reader, hits, 10, FieldKind.KEYWORD, positionScript(false));
                // positions 0, 1, 2, 3 in one group: 4/1, 3/2, 2/3, 1/4
                assertEquals(4F, result.scoreDocs[0].score, 0F);
                assertEquals(1.5F, result.scoreDocs[1].score, 0F);
                assertEquals(2F / 3F, result.scoreDocs[2].score, 1e-6F);
                assertEquals(0.25F, result.scoreDocs[3].score, 0F);
            }
        }
    }

    /**
     * The bytes view of a number is its decimal string, and a multi-valued document takes the smallest string:
     * {@code [9, 10]} is in group {@code "10"} together with {@code [10]}, not with {@code [9]}.
     */
    public void testMultiValuedNumberGroupsBySmallestString() throws IOException {
        try (var dir = new ByteBuffersDirectory()) {
            try (var writer = new IndexWriter(dir, new IndexWriterConfig())) {
                final long[][] values = {{9, 10}, {10}, {9}};
                for (long[] docValues : values) {
                    final var doc = new Document();
                    for (long value : docValues) {
                        doc.add(new SortedNumericDocValuesField(FIELD, value));
                    }
                    writer.addDocument(doc);
                }
            }
            try (var reader = DirectoryReader.open(dir)) {
                final ScoreDoc[] hits = {new ScoreDoc(0, 3F), new ScoreDoc(1, 2F), new ScoreDoc(2, 1F)};
                final TopDocs result = rescore(reader, hits, 10, FieldKind.LONG, positionScript(false));
                final Map<Integer, Float> byDoc = new HashMap<>();
                for (ScoreDoc hit : result.scoreDocs) {
                    byDoc.put(hit.doc, hit.score);
                }
                assertEquals("[9, 10] is first in group \"10\"", 3F, byDoc.get(0), 0F);
                assertEquals("[10] is second in group \"10\"", 1F, byDoc.get(1), 0F);
                assertEquals("[9] is alone in group \"9\"", 1F, byDoc.get(2), 0F);
            }
        }
    }

    /** One group of 3000 hits: positions far above any small-number cache must still be right. */
    public void testLargeGroups() throws IOException {
        for (FieldKind kind : new FieldKind[] {FieldKind.INT, FieldKind.KEYWORD}) {
            try (var dir = indexWithGroups(kind, 3000, 2, 7)) {
                try (var reader = DirectoryReader.open(dir)) {
                    final ScoreDoc[] hits = randomHits(reader.maxDoc(), reader.maxDoc(), new Random(random().nextLong()));
                    assertMatchesModel(kind + " big groups", reader, hits, hits.length, kind, positionScript(true));
                }
            }
        }
    }

    /** Window of one hit, exactly all hits, and much larger than the hits (the usual case on a small shard). */
    public void testWindowEdges() throws IOException {
        for (FieldKind kind : FieldKind.values()) {
            try (var dir = indexWithGroups(kind, 500, 13, 5)) {
                try (var reader = DirectoryReader.open(dir)) {
                    final ScoreDoc[] hits = randomHits(reader.maxDoc(), 400, new Random(random().nextLong()));
                    for (int window : new int[] {1, 2, 399, 400, 5000}) {
                        assertMatchesModel(kind + " window=" + window, reader, hits, window, kind, positionScript(true));
                    }
                }
            }
        }
    }

    /** A decline script like {@code stretch / _pos + c} gives +Infinity at position 0. */
    public void testInfiniteDecline() throws IOException {
        final ScoreScript.LeafFactory script = constScript(pos -> 2.312944 / pos + 0.01);
        for (FieldKind kind : new FieldKind[] {FieldKind.INT, FieldKind.KEYWORD}) {
            try (var dir = indexWithGroups(kind, 300, 20, 3)) {
                try (var reader = DirectoryReader.open(dir)) {
                    final ScoreDoc[] hits = randomHits(reader.maxDoc(), 250, new Random(random().nextLong()));
                    for (ScoreDoc hit : hits) {
                        hit.score += 0.5F;  // positive scores: 0 * Infinity would be NaN
                    }
                    assertMatchesModel(kind + " infinity", reader, hits, 200, kind, script);
                }
            }
        }
    }

    /**
     * NaN scores have no defined order, so only check that a small window with NaN (for example after
     * {@code 0 * Infinity} in a previous rescorer) is rescored without an error and keeps every hit.
     * Above 32 hits the sort may reject the inconsistent order.
     */
    public void testNaNScoresKeepAllHits() throws IOException {
        try (var dir = indexWithGroups(FieldKind.KEYWORD, 100, 4, 3)) {
            try (var reader = DirectoryReader.open(dir)) {
                final ScoreDoc[] hits = randomHits(reader.maxDoc(), 30, new Random(random().nextLong()));
                for (int i = 0; i < hits.length; i += 3) {
                    hits[i].score = Float.NaN;
                }
                final Set<Integer> before = new HashSet<>();
                for (ScoreDoc hit : hits) {
                    before.add(hit.doc);
                }
                final TopDocs result = rescore(reader, copy(hits), 20, FieldKind.KEYWORD, positionScript(false));
                final Set<Integer> after = new HashSet<>();
                for (ScoreDoc hit : result.scoreDocs) {
                    after.add(hit.doc);
                }
                assertEquals(before, after);
            }
        }
    }

    /** The rescorer is a singleton shared by all search threads: parallel calls must not see each other. */
    public void testConcurrentRescore() throws Exception {
        try (var dir = indexWithGroups(FieldKind.KEYWORD, 4000, 300, 6)) {
            try (var reader = DirectoryReader.open(dir)) {
                final var searcher = new IndexSearcher(reader);
                final int threads = 8;
                final ScoreDoc[][] inputs = new ScoreDoc[threads][];
                final TopDocs[] expected = new TopDocs[threads];
                final GroupingMixupRescorer.Context[] contexts = new GroupingMixupRescorer.Context[threads];
                for (int t = 0; t < threads; t++) {
                    inputs[t] = randomHits(reader.maxDoc(), 1000 + t * 300, new Random(random().nextLong()));
                    final int window = inputs[t].length - t;
                    contexts[t] = new GroupingMixupRescorer.Context(window, fieldData(FieldKind.KEYWORD), positionScript(true));
                    expected[t] = GroupingMixupModel.rescore(
                        topDocs(copy(inputs[t])), searcher, window, fieldData(FieldKind.KEYWORD), positionScript(true));
                }
                final var failures = new ConcurrentLinkedQueue<Throwable>();
                final var start = new CountDownLatch(1);
                final List<Thread> workers = new ArrayList<>();
                for (int t = 0; t < threads; t++) {
                    final int id = t;
                    final Thread worker = new Thread(() -> {
                        try {
                            start.await();
                            for (int round = 0; round < 30; round++) {
                                final TopDocs actual = GroupingMixupRescorer.INSTANCE.rescore(
                                    topDocs(copy(inputs[id])), searcher, contexts[id]);
                                assertSameDocs("thread " + id + " round " + round, expected[id], actual);
                            }
                        } catch (Throwable e) {
                            failures.add(e);
                        }
                    });
                    workers.add(worker);
                    worker.start();
                }
                start.countDown();
                for (Thread worker : workers) {
                    worker.join();
                }
                if (!failures.isEmpty()) {
                    throw new AssertionError(failures.peek());
                }
            }
        }
    }

    private void checkRandom(FieldKind kind) throws IOException {
        for (int iter = 0; iter < 30; iter++) {
            final Random random = new Random(random().nextLong());
            try (var dir = new ByteBuffersDirectory()) {
                final int numDocs = 1 + random.nextInt(random.nextBoolean() ? 50 : 3000);
                final int cardinality = 1 + random.nextInt(random.nextBoolean() ? 5 : 1000);
                final double missingRatio = random.nextBoolean() ? 0 : random.nextDouble() * 0.3;
                final double multiRatio = random.nextBoolean() ? 0 : 0.2;
                final double flushProbability = random.nextDouble() * 0.01;
                final var config = new IndexWriterConfig().setMergePolicy(NoMergePolicy.INSTANCE);
                try (var writer = new IndexWriter(dir, config)) {
                    for (int i = 0; i < numDocs; i++) {
                        final var doc = new Document();
                        if (random.nextDouble() >= missingRatio) {
                            final int numValues = random.nextDouble() < multiRatio ? 2 + random.nextInt(2) : 1;
                            for (int v = 0; v < numValues; v++) {
                                addValue(doc, kind, random, cardinality);
                            }
                        }
                        writer.addDocument(doc);
                        if (random.nextDouble() < flushProbability) {
                            writer.flush();
                        }
                    }
                }
                try (var reader = DirectoryReader.open(dir)) {
                    final int numHits = 1 + random.nextInt(numDocs);
                    final List<Integer> docs = new ArrayList<>();
                    for (int d = 0; d < reader.maxDoc(); d++) {
                        docs.add(d);
                    }
                    Collections.shuffle(docs, random);
                    final ScoreDoc[] hits = new ScoreDoc[numHits];
                    for (int i = 0; i < numHits; i++) {
                        final float score = random.nextBoolean()
                            ? SCORE_POOL[random.nextInt(SCORE_POOL.length)]
                            : random.nextFloat() * 10F;
                        hits[i] = new ScoreDoc(docs.get(i), score);
                    }
                    // hits beyond the window must be sorted by score for the score shift to make sense
                    Arrays.sort(hits, (a, b) -> Float.compare(b.score, a.score));
                    final int windowSize = random.nextBoolean() ? numHits : 1 + random.nextInt(numHits);
                    if (random.nextBoolean()) {
                        Collections.shuffle(Arrays.asList(hits).subList(0, windowSize), random);
                    }
                    final String message = kind + " iter=" + iter + " docs=" + numDocs + " hits=" + numHits
                        + " window=" + windowSize + " cardinality=" + cardinality + " segments=" + reader.leaves().size();
                    assertMatchesModel(message, reader, hits, windowSize, kind, positionScript(true));
                }
            }
        }
    }

    private static void addValue(Document doc, FieldKind kind, Random random, int cardinality) {
        switch (kind) {
            case INT:
            case BOOLEAN:
                final int value = kind == FieldKind.BOOLEAN ? random.nextInt(2) : random.nextInt(cardinality) - 3;
                doc.add(new SortedNumericDocValuesField(FIELD, value));
                break;
            case LONG:
                doc.add(new SortedNumericDocValuesField(FIELD, (random.nextInt(cardinality) - 3) * 10_000_000_000L));
                break;
            case FLOAT:
                final float f = random.nextBoolean()
                    ? FLOAT_POOL[random.nextInt(FLOAT_POOL.length)]
                    : random.nextInt(cardinality) / 4F;
                doc.add(new SortedNumericDocValuesField(FIELD, NumericUtils.floatToSortableInt(f)));
                break;
            case DOUBLE:
                final double d = random.nextBoolean()
                    ? DOUBLE_POOL[random.nextInt(DOUBLE_POOL.length)]
                    : random.nextInt(cardinality) / 4.0;
                doc.add(new SortedNumericDocValuesField(FIELD, NumericUtils.doubleToSortableLong(d)));
                break;
            case KEYWORD:
                final String term = random.nextBoolean()
                    ? KEYWORD_POOL[random.nextInt(KEYWORD_POOL.length)]
                    : Integer.toString(random.nextInt(cardinality));
                doc.add(new SortedSetDocValuesField(FIELD, new BytesRef(term)));
                break;
            default:
                throw new IllegalArgumentException(kind.toString());
        }
    }

    private static IndexFieldData<?> fieldData(FieldKind kind) {
        switch (kind) {
            case INT:
                return new SortedNumericIndexFieldData(FIELD, IndexNumericFieldData.NumericType.INT);
            case LONG:
                return new SortedNumericIndexFieldData(FIELD, IndexNumericFieldData.NumericType.LONG);
            case FLOAT:
                return new SortedNumericIndexFieldData(FIELD, IndexNumericFieldData.NumericType.FLOAT);
            case DOUBLE:
                return new SortedNumericIndexFieldData(FIELD, IndexNumericFieldData.NumericType.DOUBLE);
            case BOOLEAN:
                return new SortedNumericIndexFieldData(FIELD, IndexNumericFieldData.NumericType.BOOLEAN);
            case KEYWORD:
                return new SortedSetOrdinalsIndexFieldData(
                    new IndexFieldDataCache.None(),
                    FIELD,
                    CoreValuesSourceType.BYTES,
                    new NoneCircuitBreakerService(),
                    AbstractLeafOrdinalsFieldData.DEFAULT_SCRIPT_FUNCTION
                );
            default:
                throw new IllegalArgumentException(kind.toString());
        }
    }

    /** {@code numDocs} documents spread over about {@code numSegments} segments, group = doc % numGroups. */
    private static ByteBuffersDirectory indexWithGroups(FieldKind kind, int numDocs, int numGroups, int numSegments)
        throws IOException
    {
        final var dir = new ByteBuffersDirectory();
        try (var writer = new IndexWriter(dir, new IndexWriterConfig().setMergePolicy(NoMergePolicy.INSTANCE))) {
            for (int i = 0; i < numDocs; i++) {
                final var doc = new Document();
                final int group = i % numGroups;
                switch (kind) {
                    case KEYWORD:
                        doc.add(new SortedSetDocValuesField(FIELD, new BytesRef("g" + group)));
                        break;
                    case DOUBLE:
                        doc.add(new SortedNumericDocValuesField(FIELD, NumericUtils.doubleToSortableLong(group / 2.0)));
                        break;
                    case FLOAT:
                        doc.add(new SortedNumericDocValuesField(FIELD, NumericUtils.floatToSortableInt(group / 2F)));
                        break;
                    case BOOLEAN:
                        doc.add(new SortedNumericDocValuesField(FIELD, group % 2));
                        break;
                    default:
                        doc.add(new SortedNumericDocValuesField(FIELD, group));
                }
                writer.addDocument(doc);
                if ((i + 1) % Math.max(1, numDocs / numSegments) == 0) {
                    writer.flush();
                }
            }
        }
        return dir;
    }

    /** {@code numHits} distinct random docs sorted by score descending, as the query phase returns them. */
    private static ScoreDoc[] randomHits(int maxDoc, int numHits, Random random) {
        final List<Integer> docs = new ArrayList<>();
        for (int d = 0; d < maxDoc; d++) {
            docs.add(d);
        }
        Collections.shuffle(docs, random);
        final ScoreDoc[] hits = new ScoreDoc[numHits];
        for (int i = 0; i < numHits; i++) {
            hits[i] = new ScoreDoc(docs.get(i), random.nextInt(4) == 0 ? random.nextInt(5) : random.nextFloat() * 10F);
        }
        Arrays.sort(hits, (a, b) -> Float.compare(b.score, a.score));
        return hits;
    }

    private static TopDocs rescore(
        DirectoryReader reader, ScoreDoc[] hits, int window, FieldKind kind, ScoreScript.LeafFactory script
    ) throws IOException {
        final var ctx = new GroupingMixupRescorer.Context(window, fieldData(kind), script);
        return GroupingMixupRescorer.INSTANCE.rescore(topDocs(hits), new IndexSearcher(reader), ctx);
    }

    private static void assertMatchesModel(
        String message, DirectoryReader reader, ScoreDoc[] hits, int window, FieldKind kind, ScoreScript.LeafFactory script
    ) throws IOException {
        final TopDocs expected = GroupingMixupModel.rescore(
            topDocs(copy(hits)), new IndexSearcher(reader), window, fieldData(kind), script);
        final TopDocs actual = rescore(reader, copy(hits), window, kind, script);
        assertSameDocs(message, expected, actual);
    }

    private static void assertSameDocs(String message, TopDocs expected, TopDocs actual) {
        assertEquals(message, expected.scoreDocs.length, actual.scoreDocs.length);
        for (int i = 0; i < expected.scoreDocs.length; i++) {
            assertEquals(message + " doc at " + i, expected.scoreDocs[i].doc, actual.scoreDocs[i].doc);
            assertEquals(
                message + " score at " + i,
                Float.floatToRawIntBits(expected.scoreDocs[i].score),
                Float.floatToRawIntBits(actual.scoreDocs[i].score)
            );
        }
    }

    /**
     * {@code 1 / (_pos + 1)}, with {@code docTerm} plus a doc dependent term (and 0 for every 7th doc).
     * Fails if {@code setDocument} is not called with increasing doc ids within a segment.
     */
    private static ScoreScript.LeafFactory positionScript(boolean docTerm) {
        return new ScoreScript.LeafFactory() {
            @Override
            public ScoreScript newInstance(LeafReaderContext context) {
                return new ScoreScript(null, null, null, null) {
                    private final Map<String, Object> params = new HashMap<>();
                    private int doc = -1;

                    @Override
                    public Map<String, Object> getParams() {
                        return params;
                    }

                    @Override
                    public void setDocument(int docid) {
                        assertTrue("setDocument must be called with increasing doc ids", docid > doc);
                        assertTrue(docid < context.reader().maxDoc());
                        doc = docid;
                    }

                    @Override
                    public double execute(ExplanationHolder explanation) {
                        final double pos = (Double) params.get(GroupingMixupRescorer.POSITION_PARAMETER_NAME);
                        if (!docTerm) {
                            return 1.0 / (pos + 1.0);
                        }
                        if ((context.docBase + doc) % 7 == 0) {
                            return 0.0;
                        }
                        return 1.0 / (pos + 1.0) + ((context.docBase + doc) % 3) * 0.01;
                    }
                };
            }

            @Override
            public boolean needs_score() {
                return false;
            }
        };
    }

    /** A decline script that depends on the position only. */
    private static ScoreScript.LeafFactory constScript(DoubleUnaryOperator byPosition) {
        return new ScoreScript.LeafFactory() {
            @Override
            public ScoreScript newInstance(LeafReaderContext context) {
                return new ScoreScript(null, null, null, null) {
                    private final Map<String, Object> params = new HashMap<>();

                    @Override
                    public Map<String, Object> getParams() {
                        return params;
                    }

                    @Override
                    public void setDocument(int docid) {
                    }

                    @Override
                    public double execute(ExplanationHolder explanation) {
                        return byPosition.applyAsDouble((Double) params.get(GroupingMixupRescorer.POSITION_PARAMETER_NAME));
                    }
                };
            }

            @Override
            public boolean needs_score() {
                return false;
            }
        };
    }

    private static ScoreDoc[] copy(ScoreDoc[] hits) {
        final ScoreDoc[] copy = new ScoreDoc[hits.length];
        for (int i = 0; i < hits.length; i++) {
            copy[i] = new ScoreDoc(hits[i].doc, hits[i].score, hits[i].shardIndex);
        }
        return copy;
    }

    private static TopDocs topDocs(ScoreDoc[] hits) {
        return new TopDocs(new TotalHits(hits.length, TotalHits.Relation.EQUAL_TO), hits);
    }
}
