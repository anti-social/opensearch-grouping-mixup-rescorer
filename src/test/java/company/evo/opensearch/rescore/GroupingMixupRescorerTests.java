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
import org.apache.lucene.index.IndexableField;
import org.apache.lucene.index.LeafReaderContext;
import org.apache.lucene.index.NoMergePolicy;
import org.apache.lucene.sandbox.document.HalfFloatPoint;
import org.apache.lucene.search.IndexSearcher;
import org.apache.lucene.search.ScoreDoc;
import org.apache.lucene.search.TopDocs;
import org.apache.lucene.search.TotalHits;
import org.apache.lucene.store.ByteBuffersDirectory;
import org.apache.lucene.util.BytesRef;
import org.apache.lucene.util.NumericUtils;
import org.opensearch.core.indices.breaker.NoneCircuitBreakerService;
import org.opensearch.index.fielddata.IndexFieldData;
import org.opensearch.index.fielddata.IndexFieldDataCache;
import org.opensearch.index.fielddata.IndexNumericFieldData;
import org.opensearch.index.fielddata.LeafFieldData;
import org.opensearch.index.fielddata.plain.AbstractLeafOrdinalsFieldData;
import org.opensearch.index.fielddata.plain.SortedNumericIndexFieldData;
import org.opensearch.index.fielddata.plain.SortedSetOrdinalsIndexFieldData;
import org.opensearch.script.ScoreScript;
import org.opensearch.search.aggregations.support.CoreValuesSourceType;
import org.opensearch.test.OpenSearchTestCase;

import java.io.IOException;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.concurrent.CountDownLatch;
import java.util.function.DoubleUnaryOperator;
import java.util.function.Supplier;
import java.util.stream.IntStream;

/**
 * Example based tests of {@link GroupingMixupRescorer}: every expectation is a list of
 * (doc, score) written by hand, or a closed-form formula for the big generated cases.
 *
 * <p>Most fixtures use the script {@code 0.5^_pos}, so the expected scores are exact floats.
 */
public class GroupingMixupRescorerTests extends OpenSearchTestCase {

    private static final String FIELD = "group";

    // ---------------------------------------------------------------- core behaviour

    /** A missing or empty result is returned as is, there is nothing to rescore. */
    public void testEmptyTopDocsReturnedAsIs() throws IOException {
        try (var index = index(seg(doc(kw("a")), doc(kw("a"))))) {
            assertNull(index.rescore(null, keywordData(), 10, halves()));

            final TopDocs noHits = new TopDocs(new TotalHits(0, TotalHits.Relation.EQUAL_TO), new ScoreDoc[0]);
            assertSame(noHits, index.rescore(noHits, keywordData(), 10, halves()));

            final TopDocs hitsButNoTotal = new TopDocs(
                new TotalHits(5, TotalHits.Relation.EQUAL_TO), new ScoreDoc[0]);
            assertSame(hitsButNoTotal, index.rescore(hitsButNoTotal, keywordData(), 10, halves()));

            final TopDocs zeroTotal = new TopDocs(
                new TotalHits(0, TotalHits.Relation.EQUAL_TO), new ScoreDoc[] {hit(0, 2F)});
            assertSame(zeroTotal, index.rescore(zeroTotal, keywordData(), 10, halves()));
            assertHits(zeroTotal, hit(0, 2F));
        }
    }

    /** Window 0 means no rescoring: the same object comes back and no hit is touched. */
    public void testZeroWindowReturnsInputUntouched() throws IOException {
        try (var index = index(seg(doc(kw("a")), doc(kw("a")), doc(kw("a"))))) {
            final TopDocs input = topDocs(hit(2, 3F), hit(0, 2F), hit(1, 1F));
            assertSame(input, index.rescore(input, keywordData(), 0, halves()));
            assertHits(input, hit(2, 3F), hit(0, 2F), hit(1, 1F));
        }
    }

    /** In one group the first hit keeps its score and the next ones are multiplied by 0.5, 0.25, ... */
    public void testSingleGroup() throws IOException {
        try (var index = index(seg(doc(kw("a")), doc(kw("a")), doc(kw("a")), doc(kw("a"))))) {
            final TopDocs result = index.rescore(
                topDocs(hit(0, 8F), hit(1, 6F), hit(2, 4F), hit(3, 2F)), keywordData(), 100, halves());
            assertHits(result, hit(0, 8F), hit(1, 3F), hit(2, 1F), hit(3, 0.25F));
        }
    }

    /** Hits of different groups are interleaved: every group starts from position 0. */
    public void testGroupsAreMixed() throws IOException {
        try (var index = index(seg(doc(kw("a")), doc(kw("a")), doc(kw("a")), doc(kw("b")), doc(kw("b"))))) {
            final TopDocs result = index.rescore(
                topDocs(hit(0, 10F), hit(1, 9F), hit(2, 8F), hit(3, 7F), hit(4, 6F)), keywordData(), 100, halves());
            assertHits(result, hit(0, 10F), hit(3, 7F), hit(1, 4.5F), hit(4, 3F), hit(2, 2F));
        }
    }

    /**
     * Hits with equal scores in a group get positions by doc id.
     * The query phase returns ties in ascending doc id order, and the rescorer keeps that order.
     */
    public void testEqualScoresInGroupGetPositionByDocId() throws IOException {
        try (var index = index(seg(doc(kw("a")), doc(kw("a")), doc(kw("a"))))) {
            final TopDocs result = index.rescore(
                topDocs(hit(0, 4F), hit(1, 4F), hit(2, 4F)), keywordData(), 100, halves());
            assertHits(result, hit(0, 4F), hit(1, 2F), hit(2, 1F));
        }
    }

    /** Hits with equal new scores are ordered by doc id. */
    public void testEqualNewScoresOrderedByDocId() throws IOException {
        try (var index = index(seg(doc(kw("a")), doc(kw("b")), doc(kw("c")), doc(kw("d"))))) {
            // every hit is first in its group, so the scores do not change
            final TopDocs result = index.rescore(
                topDocs(hit(3, 3F), hit(2, 2F), hit(1, 3F), hit(0, 2F)), keywordData(), 100, halves());
            assertHits(result, hit(1, 3F), hit(3, 3F), hit(0, 2F), hit(2, 2F));
        }
    }

    /** Hits below the window are not rescored and not grouped, they only move down by the window gap. */
    public void testHitsBelowWindowAreShifted() throws IOException {
        try (var index = index(seg(doc(kw("a")), doc(kw("a")), doc(kw("a")), doc(kw("a")), doc(kw("a")), doc(kw("a"))))) {
            // window: 10, 4, 1.5; the gap to the first hit below is 5 - 1.5 = 3.5
            final TopDocs result = index.rescore(
                topDocs(hit(0, 10F), hit(1, 8F), hit(2, 6F), hit(3, 5F), hit(4, 4F), hit(5, 3F)),
                keywordData(), 3, halves());
            assertHits(result, hit(0, 10F), hit(1, 4F), hit(2, 1.5F), hit(3, 1.5F), hit(4, 0.5F), hit(5, -0.5F));
        }
    }

    /**
     * The shift must not round the first hit below the window above the last rescored hit:
     * OpenSearch asserts {@code Float.compare(scoreDocs[i].score, scoreDocs[i - 1].score) <= 0}.
     */
    public void testShiftKeepsHitsSortedDespiteRounding() throws IOException {
        try (var index = index(seg(doc(kw("a")), doc(kw("b"))))) {
            // window: 10 * 0.01 = 0.099999994; 1 - (1 - 0.099999994) rounds to 0.100000024
            final TopDocs result = index.rescore(
                topDocs(hit(0, 10F), hit(1, 1F)), keywordData(), 1, constant(0.01));
            assertSortedLikeOpenSearch(result);
        }
    }

    /** {@code 0.0} is above {@code -0.0}, as {@link Float#compare} orders them. */
    public void testPositiveZeroIsAboveNegativeZero() throws IOException {
        try (var index = index(seg(doc(kw("a")), doc(kw("a"))))) {
            // doc 0 is first in the group: 0 * -1 = -0.0; doc 1 is second: 0 * 1 = 0.0
            final TopDocs result = index.rescore(
                topDocs(hit(0, 0F), hit(1, 0F)), keywordData(), 2, script(pos -> pos == 0 ? -1 : 1));
            assertSortedLikeOpenSearch(result);
            assertEquals(1, result.scoreDocs[0].doc);
            assertEquals(0, result.scoreDocs[1].doc);
        }
    }

    /** NaN is above every other score, as {@link Float#compare} orders it. */
    public void testNaNScoreIsFirst() throws IOException {
        try (var index = index(seg(doc(kw("a")), doc(kw("b"))))) {
            // doc 1: Infinity * 0 = NaN; doc 0: 2 * 0 = 0
            final TopDocs result = index.rescore(
                topDocs(hit(1, Float.POSITIVE_INFINITY), hit(0, 2F)), keywordData(), 2, constant(0.0));
            assertSortedLikeOpenSearch(result);
            assertEquals(1, result.scoreDocs[0].doc);
            assertTrue(Float.isNaN(result.scoreDocs[0].score));
        }
    }

    /** When the window gap is negative the hits below the window are moved up. */
    public void testShiftCanMoveHitsUp() throws IOException {
        try (var index = index(seg(doc(kw("a")), doc(kw("b")), doc(kw("c"))))) {
            // the script returns 1, window stays 10, 9; gap is 8 - 9 = -1
            final TopDocs result = index.rescore(
                topDocs(hit(0, 10F), hit(1, 9F), hit(2, 8F)), keywordData(), 2, constant(1.0));
            assertHits(result, hit(0, 10F), hit(1, 9F), hit(2, 9F));
        }
    }

    /**
     * The script is created once for every segment that contains hits, in segment order (all of them
     * before the first {@code setDocument}, because groups are computed first), and
     * {@code setDocument} gets the segment relative doc id with {@code _pos} as {@link Double} in the params.
     */
    public void testScriptCallsAcrossSegments() throws IOException {
        final var seg0 = seg(doc(kw("a")), doc(kw("a")), doc(kw("b")));
        final var seg1 = seg(doc(kw("a")), doc(kw("a")), doc(kw("a")));
        final var seg2 = seg(doc(kw("b")), doc(kw("a")), doc(kw("b")));
        try (var index = index(seg0, seg1, seg2)) {
            final var script = new ScoreScript.LeafFactory() {
                @Override
                public ScoreScript newInstance(LeafReaderContext context) {
                    return new ScoreScript(null, null, null, null) {
                        private final Map<String, Object> params = new HashMap<>(Map.of("other", "kept"));
                        private int doc = -1;

                        @Override
                        public Map<String, Object> getParams() {
                            return params;
                        }

                        @Override
                        public void setDocument(int docid) {
                            doc = docid;
                        }

                        @Override
                        public double execute(ExplanationHolder explanation) {
                            assertEquals("kept", params.get("other"));
                            final Object pos = params.get(GroupingMixupRescorer.POSITION_PARAMETER_NAME);
                            return Math.pow(0.5, (Double) pos);
                        }
                    };
                }

                @Override
                public boolean needs_score() {
                    return false;
                }
            };
            // group a: doc 7 (9), doc 1 (8); group b: doc 8 (7), doc 2 (6). Segment 1 has no hits.
            final TopDocs result = index.rescore(
                topDocs(hit(7, 9F), hit(1, 8F), hit(8, 7F), hit(2, 6F)), keywordData(), 10, script
            );
            assertHits(result, hit(7, 9F), hit(8, 7F), hit(1, 4F), hit(2, 3F));
        }
    }

    /** The product is computed in float: {@code score * (float) scriptValue}. */
    public void testScoreIsMultipliedAsFloat() throws IOException {
        try (var index = index(seg(doc(kw("a"))))) {
            final TopDocs result = index.rescore(topDocs(hit(0, 3F)), keywordData(), 10, constant(0.1));
            assertHits(result, hit(0, 3F * (float) 0.1));
        }
    }

    /** {@code 1 / _pos} gives Infinity for the first hit of every group, equal scores are ordered by doc id. */
    public void testInfiniteScoresAreOrderedByDocId() throws IOException {
        try (var index = index(seg(doc(kw("a")), doc(kw("a")), doc(kw("a")), doc(kw("b")), doc(kw("b"))))) {
            final TopDocs result = index.rescore(
                topDocs(hit(0, 5F), hit(1, 4F), hit(2, 3F), hit(3, 6F), hit(4, 2F)),
                keywordData(), 100, script(pos -> 1.0 / pos));
            assertHits(result,
                hit(0, Float.POSITIVE_INFINITY), hit(3, Float.POSITIVE_INFINITY), hit(1, 4F), hit(4, 2F), hit(2, 1.5F));
        }
    }

    /** NaN scores have no defined order: only check that nothing fails and no hit is lost. */
    public void testNaNScoresKeepAllHits() throws IOException {
        final List<IndexableField[]> docs = new ArrayList<>();
        for (int i = 0; i < 30; i++) {
            docs.add(doc(kw("g" + i % 4)));
        }
        try (var index = index(seg(docs.toArray(new IndexableField[0][])))) {
            final ScoreDoc[] hits = new ScoreDoc[30];
            final Set<Integer> expectedDocs = new HashSet<>();
            for (int i = 0; i < hits.length; i++) {
                hits[i] = hit(i, i % 3 == 0 ? Float.NaN : 30F - i);
                expectedDocs.add(i);
            }
            final TopDocs result = index.rescore(topDocs(hits), keywordData(), 20, halves());
            final Set<Integer> actualDocs = new HashSet<>();
            for (ScoreDoc hit : result.scoreDocs) {
                actualDocs.add(hit.doc);
            }
            assertEquals(30, result.scoreDocs.length);
            assertEquals(expectedDocs, actualDocs);
        }
    }

    /** The result keeps the same {@link ScoreDoc} objects (so the shard index) and the same total hits. */
    public void testShardIndexAndTotalHitsArePreserved() throws IOException {
        try (var index = index(seg(doc(kw("a")), doc(kw("a")), doc(kw("b"))))) {
            final ScoreDoc h0 = new ScoreDoc(0, 5F, 3);
            final ScoreDoc h1 = new ScoreDoc(1, 4F, 3);
            final ScoreDoc h2 = new ScoreDoc(2, 3F, 3);
            final TotalHits totalHits = new TotalHits(1234, TotalHits.Relation.GREATER_THAN_OR_EQUAL_TO);
            final TopDocs result = index.rescore(
                new TopDocs(totalHits, new ScoreDoc[] {h0, h1, h2}), keywordData(), 2, halves());
            assertSame(totalHits, result.totalHits);
            // window is docs 0, 1: 5 and 2; doc 2 is below the window: 3 - (3 - 2) = 2
            assertHits(result, hit(0, 5F), hit(1, 2F), hit(2, 2F));
            assertSame(h0, result.scoreDocs[0]);
            assertSame(h1, result.scoreDocs[1]);
            assertSame(h2, result.scoreDocs[2]);
            for (ScoreDoc hit : result.scoreDocs) {
                assertEquals(3, hit.shardIndex);
            }
        }
    }

    // ---------------------------------------------------------------- grouping values

    /** A document without a value is in the same group as a document with the empty term. */
    public void testMissingKeywordIsEmptyTermGroup() throws IOException {
        for (ExecutionHint hint : ExecutionHint.values()) {
            try (var index = index(seg(doc(kw("")), doc(), doc(kw("x")), doc()))) {
                final TopDocs result = index.rescore(
                    topDocs(hit(0, 8F), hit(1, 6F), hit(2, 4F), hit(3, 2F)), keywordData(), 100, halves(), hint);
                // group "": docs 0, 1, 3 -> 8, 3, 0.5; group "x": doc 2 -> 4
                assertHits(result, hit(0, 8F), hit(2, 4F), hit(1, 3F), hit(3, 0.5F));
            }
        }
    }

    /**
     * Across segments too: a document without a value in one segment is in the same group as the empty term
     * in another one, and without any empty term the documents without a value form their own group.
     */
    public void testMissingKeywordIsEmptyTermGroupAcrossSegments() throws IOException {
        for (ExecutionHint hint : ExecutionHint.values()) {
            try (var index = index(seg(doc(), doc(kw("x"))), seg(doc(kw("")), doc()))) {
                final TopDocs result = index.rescore(
                    topDocs(hit(0, 8F), hit(1, 6F), hit(2, 4F), hit(3, 2F)), keywordData(), 100, halves(), hint);
                // group "": docs 0, 2, 3 -> 8, 2, 0.5; group "x": doc 1 -> 6
                assertHits(result, hit(0, 8F), hit(1, 6F), hit(2, 2F), hit(3, 0.5F));
            }
            try (var index = index(seg(doc(), doc(kw("x"))), seg(doc(kw("y")), doc()))) {
                final TopDocs result = index.rescore(
                    topDocs(hit(0, 8F), hit(1, 6F), hit(2, 4F), hit(3, 2F)), keywordData(), 100, halves(), hint);
                // missing: docs 0, 3 -> 8, 1; "x": doc 1 -> 6; "y": doc 2 -> 4
                assertHits(result, hit(0, 8F), hit(1, 6F), hit(2, 4F), hit(3, 1F));
            }
        }
    }

    /** Documents without a numeric value form one group, different from the group of the value 0. */
    public void testMissingNumericValuesAreOneGroup() throws IOException {
        try (var index = index(seg(doc(num(5)), doc(), doc(num(5)), doc(), doc(num(0))))) {
            final TopDocs result = index.rescore(
                topDocs(hit(0, 8F), hit(1, 6F), hit(2, 4F), hit(3, 2F), hit(4, 1F)),
                numericData(IndexNumericFieldData.NumericType.INT), 100, halves());
            // group 5: docs 0, 2 -> 8, 2; no value: docs 1, 3 -> 6, 1; group 0: doc 4 -> 1
            assertHits(result, hit(0, 8F), hit(1, 6F), hit(2, 2F), hit(3, 1F), hit(4, 1F));
        }
    }

    /** A multi-valued keyword document is grouped by its smallest term. */
    public void testMultiValuedKeywordUsesSmallestTerm() throws IOException {
        try (var index = index(seg(doc(kw("b"), kw("a")), doc(kw("a")), doc(kw("b"))))) {
            final TopDocs result = index.rescore(
                topDocs(hit(0, 8F), hit(1, 6F), hit(2, 4F)), keywordData(), 100, halves());
            // group a: docs 0, 1 -> 8, 3; group b: doc 2 -> 4
            assertHits(result, hit(0, 8F), hit(2, 4F), hit(1, 3F));
        }
    }

    /**
     * The bytes view of a number is its decimal string, and a multi-valued document takes the smallest string:
     * {@code [9, 10]} is in group {@code "10"} together with {@code [10]}, not with {@code [9]}.
     */
    public void testMultiValuedNumberGroupsBySmallestString() throws IOException {
        try (var index = index(seg(doc(num(9), num(10)), doc(num(10)), doc(num(9))))) {
            final TopDocs result = index.rescore(
                topDocs(hit(0, 8F), hit(1, 6F), hit(2, 4F)),
                numericData(IndexNumericFieldData.NumericType.LONG), 100, halves());
            // group "10": docs 0, 1 -> 8, 3; group "9": doc 2 -> 4
            assertHits(result, hit(0, 8F), hit(2, 4F), hit(1, 3F));
        }
    }

    /** The same term is one group in different segments, although its ordinal differs from segment to segment. */
    public void testSameGroupInDifferentSegments() throws IOException {
        // segment ordinals: segment 0 has a=0, c=1; segment 1 has b=0, c=1
        try (var index = index(seg(doc(kw("a")), doc(kw("c"))), seg(doc(kw("b")), doc(kw("c"))))) {
            final TopDocs result = index.rescore(
                topDocs(hit(0, 8F), hit(1, 6F), hit(2, 4F), hit(3, 2F)), keywordData(), 100, halves());
            // c: docs 1, 3 -> 6, 1; a and b are alone
            assertHits(result, hit(0, 8F), hit(1, 6F), hit(2, 4F), hit(3, 1F));
        }
    }

    /** A segment where no document has the field puts all its hits in the empty group. */
    public void testSegmentWithoutField() throws IOException {
        for (Kind kind : Kind.values()) {
            try (var index = index(seg(doc(), doc()), seg(doc(kind.field(1)), doc(kind.field(1)), doc()))) {
                final TopDocs result = index.rescore(
                    topDocs(hit(0, 8F), hit(1, 6F), hit(2, 4F), hit(3, 2F), hit(4, 1F)),
                    kind.fieldData(), 100, halves());
                // no value: docs 0, 1, 4 -> 8, 3, 0.25; value 1: docs 2, 3 -> 4, 1
                assertHits(
                    result, hit(0, 8F), hit(2, 4F), hit(1, 3F), hit(3, 1F), hit(4, 0.25F));
            }
        }
    }

    /** When no document has the field every hit is in one group. */
    public void testIndexWithoutField() throws IOException {
        for (Kind kind : Kind.values()) {
            try (var index = index(seg(doc(), doc()), seg(doc(), doc()))) {
                final TopDocs result = index.rescore(
                    topDocs(hit(0, 8F), hit(1, 6F), hit(2, 4F), hit(3, 2F)), kind.fieldData(), 100, halves());
                assertHits(result, hit(0, 8F), hit(1, 3F), hit(2, 1F), hit(3, 0.25F));
            }
        }
    }

    private record TypeCase(String name, IndexFieldData<?> fieldData, Supplier<IndexableField> a, Supplier<IndexableField> b) {}

    private static TypeCase numericCase(String name, IndexNumericFieldData.NumericType type, long a, long b) {
        return new TypeCase(name, numericData(type), () -> num(a), () -> num(b));
    }

    /**
     * Every field type groups by its own value: two different values never share a group and the
     * same value shares one across segments. The values are such that a wrong decoding would merge them.
     */
    public void testAllFieldTypes() throws IOException {
        final List<TypeCase> cases = List.of(
            new TypeCase("KEYWORD", keywordData(), () -> kw("A"), () -> kw("B")),
            numericCase("BOOLEAN", IndexNumericFieldData.NumericType.BOOLEAN, 0, 1),
            numericCase("BYTE", IndexNumericFieldData.NumericType.BYTE, -3, 7),
            numericCase("SHORT", IndexNumericFieldData.NumericType.SHORT, -300, 300),
            numericCase("INT", IndexNumericFieldData.NumericType.INT, Integer.MIN_VALUE, Integer.MAX_VALUE),
            numericCase("LONG", IndexNumericFieldData.NumericType.LONG, 1L << 32, 2L << 32),
            numericCase("DATE", IndexNumericFieldData.NumericType.DATE, 1L << 32, 2L << 32),
            numericCase("DATE_NANOSECONDS", IndexNumericFieldData.NumericType.DATE_NANOSECONDS, 1L << 32, 2L << 32),
            numericCase("UNSIGNED_LONG", IndexNumericFieldData.NumericType.UNSIGNED_LONG, -1L, Long.MIN_VALUE),
            numericCase(
                "HALF_FLOAT", IndexNumericFieldData.NumericType.HALF_FLOAT,
                HalfFloatPoint.halfFloatToSortableShort(0.5F), HalfFloatPoint.halfFloatToSortableShort(1.5F)),
            numericCase(
                "FLOAT", IndexNumericFieldData.NumericType.FLOAT,
                NumericUtils.floatToSortableInt(0.1F), NumericUtils.floatToSortableInt(0.2F)),
            numericCase(
                "DOUBLE", IndexNumericFieldData.NumericType.DOUBLE,
                NumericUtils.doubleToSortableLong(0.1 + 0.2), NumericUtils.doubleToSortableLong(0.3))
        );
        for (TypeCase c : cases) {
            // docs: 0=A 1=B 2=A | 3=missing 4=B 5=A; A: docs 0, 2, 5; B: docs 1, 4; missing: doc 3
            try (var index = index(
                seg(doc(c.a().get()), doc(c.b().get()), doc(c.a().get())),
                seg(doc(), doc(c.b().get()), doc(c.a().get())))
            ) {
                final TopDocs result = index.rescore(
                    topDocs(hit(0, 8F), hit(1, 8F), hit(2, 8F), hit(3, 8F), hit(4, 8F), hit(5, 8F)),
                    c.fieldData(), 100, halves());
                assertHits(
                    c.name(), result, hit(0, 8F), hit(1, 8F), hit(3, 8F), hit(2, 4F), hit(4, 4F), hit(5, 2F));
            }
        }
    }

    /** {@code -0.0} and {@code 0.0} print differently, so they are different groups. */
    public void testNegativeZeroIsSeparateGroup() throws IOException {
        final var doubles = index(
            seg(
                doc(num(NumericUtils.doubleToSortableLong(-0.0))),
                doc(num(NumericUtils.doubleToSortableLong(0.0))),
                doc(num(NumericUtils.doubleToSortableLong(-0.0))),
                doc(num(NumericUtils.doubleToSortableLong(0.0)))));
        final var floats = index(
            seg(
                doc(num(NumericUtils.floatToSortableInt(-0.0F))),
                doc(num(NumericUtils.floatToSortableInt(0.0F))),
                doc(num(NumericUtils.floatToSortableInt(-0.0F))),
                doc(num(NumericUtils.floatToSortableInt(0.0F)))));
        try (doubles; floats) {
            final ScoreDoc[] expected = {hit(0, 8F), hit(1, 6F), hit(2, 2F), hit(3, 1F)};
            // -0.0: docs 0, 2 -> 8, 2; 0.0: docs 1, 3 -> 6, 1
            assertHits(
                doubles.rescore(
                    topDocs(hit(0, 8F), hit(1, 6F), hit(2, 4F), hit(3, 2F)),
                    numericData(IndexNumericFieldData.NumericType.DOUBLE), 100, halves()),
                expected);
            assertHits(
                floats.rescore(
                    topDocs(hit(0, 8F), hit(1, 6F), hit(2, 4F), hit(3, 2F)),
                    numericData(IndexNumericFieldData.NumericType.FLOAT), 100, halves()),
                expected);
        }
    }

    /** NaNs with different bit patterns print the same, so they are one group. */
    public void testNaNsWithDifferentBitsAreOneGroup() throws IOException {
        final long doubleNaN1 = NumericUtils.sortableDoubleBits(0x7ff8000000000001L);
        final long doubleNaN2 = NumericUtils.sortableDoubleBits(0x7ff8000000000002L);
        final int floatNaN1 = NumericUtils.sortableFloatBits(0x7fc00001);
        final int floatNaN2 = NumericUtils.sortableFloatBits(0x7fc00002);
        final var doubles = index(
            seg(doc(num(doubleNaN1)), doc(num(doubleNaN2)), doc(num(NumericUtils.doubleToSortableLong(1.0)))));
        final var floats = index(
            seg(doc(num(floatNaN1)), doc(num(floatNaN2)), doc(num(NumericUtils.floatToSortableInt(1.0F)))));
        try (doubles; floats) {
            final ScoreDoc[] expected = {hit(0, 8F), hit(2, 5F), hit(1, 3F)};
            // NaN: docs 0, 1 -> 8, 3; 1.0: doc 2 -> 5
            assertHits(
                doubles.rescore(
                    topDocs(hit(0, 8F), hit(1, 6F), hit(2, 5F)),
                    numericData(IndexNumericFieldData.NumericType.DOUBLE), 100, halves()),
                expected);
            assertHits(
                floats.rescore(
                    topDocs(hit(0, 8F), hit(1, 6F), hit(2, 5F)),
                    numericData(IndexNumericFieldData.NumericType.FLOAT), 100, halves()),
                expected);
        }
    }

    // ---------------------------------------------------------------- execution hint

    /** Both execution hints group a keyword field the same way: across segments, with the empty term and missing values. */
    public void testExecutionHintsGroupTheSame() throws IOException {
        try (var index = index(
            seg(doc(kw("b")), doc(), doc(kw("a")), doc(kw("b"))),
            seg(doc(kw("")), doc(kw("a")), doc()),
            seg(doc(kw("b")), doc(kw("c")))
        )) {
            final ScoreDoc[] hits = new ScoreDoc[9];
            for (int i = 0; i < hits.length; i++) {
                hits[i] = hit(i, 20F - i);
            }
            final TopDocs byOrdinals = index.rescore(
                topDocs(copy(hits)), keywordData(), 100, halves(), ExecutionHint.GLOBAL_ORDINALS);
            final TopDocs byValues = index.rescore(topDocs(copy(hits)), keywordData(), 100, halves(), ExecutionHint.MAP);
            // "b": docs 0, 3, 7; "": docs 1, 4, 6; "a": docs 2, 5; "c": doc 8
            assertHits(byOrdinals,
                hit(0, 20F), hit(1, 19F), hit(2, 18F), hit(8, 12F), hit(3, 8.5F),
                hit(4, 8F), hit(5, 7.5F), hit(6, 3.5F), hit(7, 3.25F)
            );
            assertEquals(dump(byOrdinals.scoreDocs), dump(byValues.scoreDocs));
        }
    }

    /** Only the {@code global_ordinals} hint loads global ordinals. */
    public void testOnlyGlobalOrdinalsHintLoadsGlobalOrdinals() throws IOException {
        try (var index = index(seg(doc(kw("a"))), seg(doc(kw("a"))))) {
            for (ExecutionHint hint : ExecutionHint.values()) {
                final var cache = new CountingGlobalOrdinalsCache();
                final TopDocs result = index.rescore(
                    topDocs(hit(0, 8F), hit(1, 6F)), keywordData(FIELD, cache), 100, halves(), hint);
                assertHits(hint.toString(), result, hit(0, 8F), hit(1, 3F));
                assertEquals(hint.toString(), hint == ExecutionHint.GLOBAL_ORDINALS ? 1 : 0, cache.globalLoads);
            }
        }
    }

    /** Counts global field data loads and caches nothing. */
    private static final class CountingGlobalOrdinalsCache implements IndexFieldDataCache {
        int globalLoads = 0;

        @Override
        public <FD extends LeafFieldData, IFD extends IndexFieldData<FD>> FD load(
            LeafReaderContext context, IFD indexFieldData
        ) throws Exception {
            return indexFieldData.loadDirect(context);
        }

        @Override
        @SuppressWarnings("unchecked")
        public <FD extends LeafFieldData, IFD extends IndexFieldData.Global<FD>> IFD load(
            DirectoryReader reader, IFD indexFieldData
        ) throws Exception {
            globalLoads++;
            return (IFD) indexFieldData.loadGlobalDirect(reader);
        }

        @Override
        public void clear() {}

        @Override
        public void clear(String fieldName) {}
    }

    private static ScoreDoc[] copy(ScoreDoc[] hits) {
        final ScoreDoc[] copy = new ScoreDoc[hits.length];
        for (int i = 0; i < hits.length; i++) {
            copy[i] = new ScoreDoc(hits[i].doc, hits[i].score);
        }
        return copy;
    }

    // ---------------------------------------------------------------- scale

    /** One group of 3000 hits in several segments: positions far above any small-number cache are right. */
    public void testOneBigGroup() throws IOException {
        final int n = 3000;
        for (Kind kind : Kind.values()) {
            try (var index = generatedIndex(kind, n, 1, 700)) {
                assertTrue(index.reader.leaves().size() > 3);
                final ScoreDoc[] input = unitHits(range(0, n));
                final TopDocs result = index.rescore(topDocs(input), kind.fieldData(), 5000, script(pos -> n - pos));
                assertEquals(n, result.scoreDocs.length);
                for (int i = 0; i < n; i++) {
                    assertEquals(kind + " doc at " + i, i, result.scoreDocs[i].doc);
                    assertEquals(kind + " score at " + i, (float) (n - i), result.scoreDocs[i].score, 0F);
                }
            }
        }
    }

    /** Many groups ({@code doc % G}) in several segments: doc i is at position i with score {@code N - i / G}. */
    public void testManyGroups() throws IOException {
        final int n = 4000;
        final int groups = 37;
        for (Kind kind : Kind.values()) {
            try (var index = generatedIndex(kind, n, groups, 900)) {
                assertTrue(index.reader.leaves().size() > 3);
                final ScoreDoc[] input = unitHits(range(0, n));
                final TopDocs result = index.rescore(topDocs(input), kind.fieldData(), n, script(pos -> n - pos));
                assertEquals(n, result.scoreDocs.length);
                for (int i = 0; i < n; i++) {
                    assertEquals(kind + " doc at " + i, i, result.scoreDocs[i].doc);
                    assertEquals(kind + " score at " + i, (float) (n - i / groups), result.scoreDocs[i].score, 0F);
                }
            }
        }
    }

    /**
     * The rescorer is a singleton shared by all search threads: parallel calls must not see each other.
     * Thread t uses its own group count and window. The hits are docs {@code 0..N-1} in order, all with
     * score 1, as the query phase returns ties.
     * So in the window doc i gets {@code N - i / G} and every hit below gets {@code N - (window - 1) / G}.
     */
    public void testConcurrentRescore() throws Exception {
        final int n = 4000;
        final int threads = 8;
        final int[] groups = new int[threads];
        final int[] windows = new int[threads];
        final int[] input = range(0, n);
        for (int t = 0; t < threads; t++) {
            groups[t] = 3 + 11 * t;
            windows[t] = n - 100 * t;
        }
        try (var index = generatedIndexWithGroups(n, groups, 700)) {
            final var searcher = new IndexSearcher(index.reader);
            final var failures = new ConcurrentLinkedQueue<Throwable>();
            final var start = new CountDownLatch(1);
            final List<Thread> workers = new ArrayList<>();
            for (int t = 0; t < threads; t++) {
                final int id = t;
                final var context = new GroupingMixupRescorer.Context(
                    windows[id], keywordData(FIELD + id), script(pos -> n - pos));
                final Thread worker = new Thread(() -> {
                    try {
                        start.await();
                        for (int round = 0; round < 30; round++) {
                            final TopDocs result = GroupingMixupRescorer.INSTANCE.rescore(
                                topDocs(unitHits(input)), searcher, context);
                            assertEquals(n, result.scoreDocs.length);
                            for (int i = 0; i < n; i++) {
                                final float score = i < windows[id]
                                    ? n - i / groups[id]
                                    : n - (windows[id] - 1) / groups[id];
                                final String message = "thread " + id + " round " + round + " at " + i;
                                assertEquals(message, i, result.scoreDocs[i].doc);
                                assertEquals(
                                    message, Float.floatToRawIntBits(score), Float.floatToRawIntBits(result.scoreDocs[i].score));
                            }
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

    // ---------------------------------------------------------------- helpers

    /** Field flavours used by the tests that run for a string and for a numeric field. */
    private enum Kind {
        KEYWORD, INT;

        IndexFieldData<?> fieldData() {
            return this == KEYWORD ? keywordData() : numericData(IndexNumericFieldData.NumericType.INT);
        }

        IndexableField field(int value) {
            return this == KEYWORD ? kw("v" + value) : num(value);
        }
    }

    private static IndexFieldData<?> keywordData() {
        return keywordData(FIELD);
    }

    private static IndexFieldData<?> keywordData(String field) {
        return keywordData(field, new IndexFieldDataCache.None());
    }

    private static IndexFieldData<?> keywordData(String field, IndexFieldDataCache cache) {
        return new SortedSetOrdinalsIndexFieldData(
            cache,
            field,
            CoreValuesSourceType.BYTES,
            new NoneCircuitBreakerService(),
            AbstractLeafOrdinalsFieldData.DEFAULT_SCRIPT_FUNCTION
        );
    }

    private static IndexFieldData<?> numericData(IndexNumericFieldData.NumericType type) {
        return new SortedNumericIndexFieldData(FIELD, type);
    }

    private static IndexableField kw(String term) {
        return new SortedSetDocValuesField(FIELD, new BytesRef(term));
    }

    private static IndexableField num(long value) {
        return new SortedNumericDocValuesField(FIELD, value);
    }

    private static IndexableField[] doc(IndexableField... fields) {
        return fields;
    }

    private static IndexableField[][] seg(IndexableField[]... docs) {
        return docs;
    }

    private static ScoreDoc hit(int doc, float score) {
        return new ScoreDoc(doc, score);
    }

    private static TopDocs topDocs(ScoreDoc... hits) {
        return new TopDocs(new TotalHits(hits.length, TotalHits.Relation.EQUAL_TO), hits);
    }

    /** Hits for the given docs in the given order, all with score 1. */
    private static ScoreDoc[] unitHits(int[] docs) {
        final ScoreDoc[] hits = new ScoreDoc[docs.length];
        for (int i = 0; i < docs.length; i++) {
            hits[i] = new ScoreDoc(docs[i], 1F);
        }
        return hits;
    }

    /** Numbers {@code from..to-1} in ascending order. */
    private static int[] range(int from, int to) {
        return IntStream.range(from, to).toArray();
    }

    /** The check OpenSearch's {@code RescoreProcessor} asserts after every rescorer. */
    private static void assertSortedLikeOpenSearch(TopDocs actual) {
        for (int i = 1; i < actual.scoreDocs.length; i++) {
            assertTrue(
                dump(actual.scoreDocs) + " is not sorted at " + i,
                Float.compare(actual.scoreDocs[i].score, actual.scoreDocs[i - 1].score) <= 0);
        }
    }

    private static void assertHits(TopDocs actual, ScoreDoc... expected) {
        assertHits("", actual, expected);
    }

    private static void assertHits(String message, TopDocs actual, ScoreDoc... expected) {
        final String prefix = message.isEmpty() ? "" : message + ": ";
        final String actualDump = prefix + dump(actual.scoreDocs);
        assertEquals(actualDump + " expected " + dump(expected), expected.length, actual.scoreDocs.length);
        for (int i = 0; i < expected.length; i++) {
            assertEquals(actualDump + " expected " + dump(expected) + ", doc at " + i,
                expected[i].doc, actual.scoreDocs[i].doc);
            assertEquals(actualDump + " expected " + dump(expected) + ", score at " + i,
                Float.floatToRawIntBits(expected[i].score), Float.floatToRawIntBits(actual.scoreDocs[i].score));
        }
    }

    private static String dump(ScoreDoc[] hits) {
        final StringBuilder sb = new StringBuilder("[");
        for (ScoreDoc hit : hits) {
            sb.append('(').append(hit.doc).append(", ").append(hit.score).append(')');
        }
        return sb.append(']').toString();
    }

    /** {@code 0.5 ^ _pos}: exact in float. */
    private static ScoreScript.LeafFactory halves() {
        return script(pos -> Math.pow(0.5, pos));
    }

    private static ScoreScript.LeafFactory constant(double value) {
        return script(pos -> value);
    }

    /**
     * A script that depends on {@code _pos} only. It fails if {@code setDocument} is not called with
     * increasing segment relative doc ids.
     */
    private static ScoreScript.LeafFactory script(DoubleUnaryOperator byPosition) {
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

    /** A test index: every {@code seg(...)} is flushed as a separate segment, nothing is merged. */
    private static final class TestIndex implements AutoCloseable {
        final ByteBuffersDirectory dir;
        final DirectoryReader reader;

        TestIndex(ByteBuffersDirectory dir, DirectoryReader reader) {
            this.dir = dir;
            this.reader = reader;
        }

        TopDocs rescore(
            TopDocs topDocs, IndexFieldData<?> fieldData, int window, ScoreScript.LeafFactory script
        ) throws IOException {
            return rescore(topDocs, fieldData, window, script, ExecutionHint.DEFAULT);
        }

        TopDocs rescore(
            TopDocs topDocs, IndexFieldData<?> fieldData, int window, ScoreScript.LeafFactory script, ExecutionHint hint
        ) throws IOException {
            final var ctx = new GroupingMixupRescorer.Context(window, fieldData, script, hint);
            return GroupingMixupRescorer.INSTANCE.rescore(topDocs, new IndexSearcher(reader), ctx);
        }

        @Override
        public void close() throws IOException {
            reader.close();
            dir.close();
        }
    }

    private static TestIndex index(IndexableField[][]... segments) throws IOException {
        final var dir = new ByteBuffersDirectory();
        try (var writer = new IndexWriter(dir, new IndexWriterConfig().setMergePolicy(NoMergePolicy.INSTANCE))) {
            for (IndexableField[][] segment : segments) {
                for (IndexableField[] fields : segment) {
                    final var document = new Document();
                    for (IndexableField field : fields) {
                        document.add(field);
                    }
                    writer.addDocument(document);
                }
                writer.flush();
            }
        }
        return new TestIndex(dir, DirectoryReader.open(dir));
    }

    /** {@code numDocs} documents, group of doc i is {@code i % numGroups}, a new segment every {@code docsPerSegment}. */
    private static TestIndex generatedIndex(Kind kind, int numDocs, int numGroups, int docsPerSegment) throws IOException {
        final var dir = new ByteBuffersDirectory();
        try (var writer = new IndexWriter(dir, new IndexWriterConfig().setMergePolicy(NoMergePolicy.INSTANCE))) {
            for (int i = 0; i < numDocs; i++) {
                final var document = new Document();
                document.add(kind.field(i % numGroups));
                writer.addDocument(document);
                if ((i + 1) % docsPerSegment == 0) {
                    writer.flush();
                }
            }
        }
        return new TestIndex(dir, DirectoryReader.open(dir));
    }

    /** Keyword fields {@code group0, group1, ...}: in field {@code groupT} the group of doc i is {@code i % groups[T]}. */
    private static TestIndex generatedIndexWithGroups(int numDocs, int[] groups, int docsPerSegment) throws IOException {
        final var dir = new ByteBuffersDirectory();
        try (var writer = new IndexWriter(dir, new IndexWriterConfig().setMergePolicy(NoMergePolicy.INSTANCE))) {
            for (int i = 0; i < numDocs; i++) {
                final var document = new Document();
                for (int t = 0; t < groups.length; t++) {
                    document.add(new SortedSetDocValuesField(FIELD + t, new BytesRef("v" + i % groups[t])));
                }
                writer.addDocument(document);
                if ((i + 1) % docsPerSegment == 0) {
                    writer.flush();
                }
            }
        }
        return new TestIndex(dir, DirectoryReader.open(dir));
    }
}
