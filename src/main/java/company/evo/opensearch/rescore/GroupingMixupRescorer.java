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

import org.apache.logging.log4j.LogManager;
import org.apache.logging.log4j.Logger;
import org.apache.lucene.index.DirectoryReader;
import org.apache.lucene.index.LeafReaderContext;
import org.apache.lucene.index.SortedSetDocValues;
import org.apache.lucene.index.Term;
import org.apache.lucene.search.Explanation;
import org.apache.lucene.search.IndexSearcher;
import org.apache.lucene.search.ScoreDoc;
import org.apache.lucene.search.TopDocs;
import org.apache.lucene.util.BytesRef;
import org.apache.lucene.util.BytesRefHash;
import org.opensearch.common.util.BigArrays;
import org.opensearch.common.util.LongHash;
import org.opensearch.index.fielddata.IndexFieldData;
import org.opensearch.index.fielddata.IndexOrdinalsFieldData;
import org.opensearch.index.fielddata.SortedBinaryDocValues;
import org.opensearch.script.ScoreScript;
import org.opensearch.search.rescore.RescoreContext;
import org.opensearch.search.rescore.Rescorer;

import java.io.IOException;
import java.util.Arrays;
import java.util.Comparator;
import java.util.List;
import java.util.Map;

public class GroupingMixupRescorer implements Rescorer {
    public static final String POSITION_PARAMETER_NAME = "_pos";

    static final GroupingMixupRescorer INSTANCE = new GroupingMixupRescorer();

    /**
     * Descending score, then ascending doc id. Scores are compared with {@link Float#compare} as OpenSearch
     * does when it asserts that rescored hits are sorted: {@code -0.0} is below {@code 0.0} and NaN is above
     * every other score, so the order is total and the assertion holds for any script result.
     */
    private static final Comparator<ScoreDoc> SCORE_DOC_COMPARATOR = (a, b) -> {
        final int cmp = Float.compare(b.score, a.score);
        if (cmp != 0) {
            return cmp;
        }
        return Integer.compare(a.doc, b.doc);
    };

    private static final BytesRef MISSING_GROUP_VALUE = new BytesRef();

    private final Logger logger = LogManager.getLogger(getClass());

    private static class LeafReaderScanner {
        private int curReaderIx = -1;
        private int curReaderEndDoc = 0;
        private LeafReaderContext curReaderContext = null;
        private final List<LeafReaderContext> readerContexts;

        LeafReaderScanner(List<LeafReaderContext> readerContexts) {
            this.readerContexts = readerContexts;
        }

        LeafReaderContext advance(int doc) {
            // Find a segment that contains current document
            while (doc >= curReaderEndDoc) {
                curReaderIx++;
                curReaderContext = readerContexts.get(curReaderIx);
                curReaderEndDoc = curReaderContext.docBase + curReaderContext.reader().maxDoc();
            }
            return curReaderContext;
        }
    }

    /** Boxed positions are immutable, so one cache is shared by all searches. */
    private static final Double[] BOXED_POSITIONS = new Double[1024];
    static {
        for (int i = 0; i < BOXED_POSITIONS.length; i++) {
            BOXED_POSITIONS[i] = (double) i;
        }
    }

    static Double boxedPosition(int position) {
        if (position >= 0 && position < BOXED_POSITIONS.length) {
            return BOXED_POSITIONS[position];
        }
        return Double.valueOf(position);
    }

    /**
     * Global ordinals of the grouping field, or {@code null} when it has no ordinals (numeric fields)
     * or the execution hint asks to group by values.
     * They are cached by the node's field data cache until the next refresh, so only the first search
     * after a refresh builds them (unless the field has {@code eager_global_ordinals}).
     */
    private static IndexOrdinalsFieldData globalOrdinals(Context rescoreCtx, IndexSearcher searcher) {
        if (rescoreCtx.executionHint == ExecutionHint.GLOBAL_ORDINALS
            && rescoreCtx.groupingField instanceof IndexOrdinalsFieldData ordinalsField
            && searcher.getIndexReader() instanceof DirectoryReader reader) {
            return ordinalsField.loadGlobal(reader);
        }
        return null;
    }

    /**
     * Fills {@code hitGroupIds} with dense group ids, built from the global ordinal of the first value
     * of every hit, and returns the number of groups. Hits must be in doc order.
     */
    private static int groupByGlobalOrdinals(
        IndexOrdinalsFieldData globalOrdinals,
        List<LeafReaderContext> readerContexts,
        long[] hitsWithIndices,
        int[] hitGroupIds
    ) throws IOException {
        try (var groupIds = new LongHash(hitGroupIds.length, BigArrays.NON_RECYCLING_INSTANCE)) {
            final var scanner = new LeafReaderScanner(readerContexts);
            LeafReaderContext readerContext = null;
            SortedSetDocValues ordinals = null;
            long missingOrd = -1;
            for (final long hitWithIx : hitsWithIndices) {
                final var hitIx = (int) hitWithIx;
                final var hitDoc = (int) (hitWithIx >> 32);

                final var prevReaderContext = readerContext;
                readerContext = scanner.advance(hitDoc);
                if (readerContext != prevReaderContext) {
                    ordinals = globalOrdinals.load(readerContext).getOrdinalsValues();
                    if (prevReaderContext == null) {
                        missingOrd = emptyTermOrd(ordinals);
                    }
                }
                final int docId = hitDoc - readerContext.docBase;
                final long ord = ordinals.advanceExact(docId) ? ordinals.nextOrd() : missingOrd;
                long groupId = groupIds.add(ord);
                if (groupId < 0) {
                    groupId = -groupId - 1;
                }
                hitGroupIds[hitIx] = (int) groupId;
            }
            return (int) groupIds.size();
        }
    }

    /**
     * A hit without a value is in the same group as the empty term, as when grouping by values.
     * The empty term sorts first, so it can only have global ordinal 0; {@code -1} if there is no such term.
     */
    private static long emptyTermOrd(SortedSetDocValues ordinals) throws IOException {
        if (ordinals.getValueCount() > 0 && ordinals.lookupOrd(0).length == 0) {
            return 0;
        }
        return -1;
    }

    /**
     * Fills {@code hitGroupIds} with dense group ids, built from the first value of every hit as bytes,
     * and returns the number of groups. Hits must be in doc order.
     */
    private static int groupByValues(
        IndexFieldData<?> groupingField,
        List<LeafReaderContext> readerContexts,
        long[] hitsWithIndices,
        int[] hitGroupIds
    ) throws IOException {
        final var groupIds = new BytesRefHash();
        final var scanner = new LeafReaderScanner(readerContexts);
        LeafReaderContext readerContext = null;
        SortedBinaryDocValues groupValues = null;
        for (final long hitWithIx : hitsWithIndices) {
            final var hitIx = (int) hitWithIx;
            final var hitDoc = (int) (hitWithIx >> 32);

            final var prevReaderContext = readerContext;
            readerContext = scanner.advance(hitDoc);
            if (readerContext != prevReaderContext) {
                groupValues = groupingField.load(readerContext).getBytesValues();
            }
            final int docId = hitDoc - readerContext.docBase;
            final BytesRef groupValue = groupValues.advanceExact(docId) ? groupValues.nextValue() : MISSING_GROUP_VALUE;
            var groupId = groupIds.add(groupValue);
            if (groupId < 0) {
                groupId = -groupId - 1;
            }
            hitGroupIds[hitIx] = groupId;
        }
        return groupIds.size();
    }

    @Override
    public TopDocs rescore(TopDocs topDocs, IndexSearcher searcher, RescoreContext rescoreContext)
        throws IOException
    {
        assert rescoreContext != null;
        if (topDocs == null || topDocs.totalHits.value() == 0 || topDocs.scoreDocs.length == 0) {
            return topDocs;
        }

        final Context rescoreCtx = (Context) rescoreContext;

        ScoreDoc[] hits = topDocs.scoreDocs;
        int windowSize = Math.min(rescoreCtx.getWindowSize(), hits.length);
        if (windowSize <= 0) {
            return topDocs;
        }

        // Doc ids packed with their index in hits, sorted to scan the segments in doc order.
        final long[] hitsWithIndices = new long[windowSize];
        for (int hitIx = 0; hitIx < windowSize; hitIx++) {
            ScoreDoc hit = hits[hitIx];
            hitsWithIndices[hitIx] = ((long) hit.doc << 32) | hitIx;
        }
        Arrays.sort(hitsWithIndices);

        List<LeafReaderContext> readerContexts = searcher.getIndexReader().leaves();
        final var hitGroupIds = new int[windowSize];
        final IndexOrdinalsFieldData globalOrdinals = globalOrdinals(rescoreCtx, searcher);
        final int numGroups = globalOrdinals != null
            ? groupByGlobalOrdinals(globalOrdinals, readerContexts, hitsWithIndices, hitGroupIds)
            : groupByValues(rescoreCtx.groupingField, readerContexts, hitsWithIndices, hitGroupIds);

        // Calculate a document position inside its group.
        final var groupPositions = new int[numGroups];
        final var positions = new int[windowSize];
        for (int hitIx = 0; hitIx < windowSize; hitIx++) {
            positions[hitIx] = groupPositions[hitGroupIds[hitIx]]++;
        }

        final var currentReader = new LeafReaderScanner(readerContexts);
        LeafReaderContext currentReaderContext = null;
        ScoreScript declineScript = null;
        for (int i = 0; i < windowSize; i++) {
            final var hitWithIx = hitsWithIndices[i];
            final var hitIx = (int) hitWithIx;
            final var hitDoc = (int) (hitWithIx >> 32);
            ScoreDoc hit = hits[hitIx];

            LeafReaderContext prevReaderContext = currentReaderContext;
            currentReaderContext = currentReader.advance(hitDoc);

            int docId = hitDoc - currentReaderContext.docBase;
            if (currentReaderContext != prevReaderContext) {
                declineScript = rescoreCtx.declineScript.newInstance(currentReaderContext);
            }

            // Calculate new score
            declineScript.setDocument(docId);
            Map<String, Object> scriptParams = declineScript.getParams();
            scriptParams.put(POSITION_PARAMETER_NAME, boxedPosition(positions[hitIx]));
            hit.score = hit.score * (float) declineScript.execute(null);
        }

        // Finally sort hits by new scores
        Arrays.sort(hits, 0, windowSize, SCORE_DOC_COMPARATOR);
        float minRescoredScore = hits[windowSize - 1].score;

        // Shift scores of hits that were not rescored so the top one meets the last rescored hit.
        // We must do that to satisfy OpenSearch's assertion that hits are sorted by score.
        // The subtraction can round up when the scores are far apart, so cap the result:
        // the order is kept because subtracting the same value never reorders floats.
        if (hits.length > windowSize) {
            float maxNonRescoredScore = hits[windowSize].score;
            float deltaScore = maxNonRescoredScore - minRescoredScore;
            for (int i = windowSize; i < hits.length; i++) {
                ScoreDoc hit = hits[i];
                hit.score = Math.min(hit.score - deltaScore, minRescoredScore);
            }
        }

        return new TopDocs(topDocs.totalHits, hits);
    }

    @Override
    public Explanation explain(
        int topLevelDocId,
        IndexSearcher searcher,
        RescoreContext rescoreContext,
        Explanation sourceExplanation
    ) {
        // We cannot explain new scores because we only have single document at this point
        return sourceExplanation;
    }

    static class Context extends RescoreContext {
        private IndexFieldData<?> groupingField;
        private final ScoreScript.LeafFactory declineScript;
        final ExecutionHint executionHint;

        Context(int windowSize, IndexFieldData<?> groupingField, ScoreScript.LeafFactory declineScript) {
            this(windowSize, groupingField, declineScript, ExecutionHint.DEFAULT);
        }

        Context(
            int windowSize,
            IndexFieldData<?> groupingField,
            ScoreScript.LeafFactory declineScript,
            ExecutionHint executionHint
        ) {
            super(windowSize, GroupingMixupRescorer.INSTANCE);
            this.groupingField = groupingField;
            this.declineScript = declineScript;
            this.executionHint = executionHint;
        }
    }
}
