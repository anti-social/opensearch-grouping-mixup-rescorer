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
import org.apache.lucene.index.LeafReaderContext;
import org.apache.lucene.index.Term;
import org.apache.lucene.search.Explanation;
import org.apache.lucene.search.IndexSearcher;
import org.apache.lucene.search.ScoreDoc;
import org.apache.lucene.search.TopDocs;
import org.apache.lucene.util.BytesRef;
import org.apache.lucene.util.BytesRefHash;
import org.opensearch.index.fielddata.IndexFieldData;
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
        LeafReaderScanner currentReader = new LeafReaderScanner(readerContexts);
        LeafReaderContext currentReaderContext = null;
        SortedBinaryDocValues groupValues = null;

        final var groupIds = new BytesRefHash();
        final var hitGroupIds = new int[windowSize];

        for (int i = 0; i < windowSize; i++) {
            final var hitWithIx = hitsWithIndices[i];
            final var hitIx = (int) hitWithIx;
            final var hitDoc = (int) (hitWithIx >> 32);

            LeafReaderContext prevReaderContext = currentReaderContext;
            currentReaderContext = currentReader.advance(hitDoc);

            int docId = hitDoc - currentReaderContext.docBase;
            if (currentReaderContext != prevReaderContext) {
                groupValues = rescoreCtx.groupingField
                    .load(currentReaderContext)
                    .getBytesValues();
            }
            BytesRef groupValue;
            if (groupValues.advanceExact(docId)) {
                groupValue = groupValues.nextValue();
            } else {
                groupValue = MISSING_GROUP_VALUE;
            }
            var groupId = groupIds.add(groupValue);
            if (groupId < 0) {
                groupId = -groupId - 1;
            }
            hitGroupIds[hitIx] = groupId;
        }

        // Calculate a document position inside its group.
        final var groupPositions = new int[groupIds.size()];
        final var positions = new int[windowSize];
        for (int hitIx = 0; hitIx < windowSize; hitIx++) {
            positions[hitIx] = groupPositions[hitGroupIds[hitIx]]++;
        }

        currentReader = new LeafReaderScanner(readerContexts);
        currentReaderContext = null;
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

        Context(int windowSize, IndexFieldData<?> groupingField, ScoreScript.LeafFactory declineScript) {
            super(windowSize, GroupingMixupRescorer.INSTANCE);
            this.groupingField = groupingField;
            this.declineScript = declineScript;
        }
    }
}
