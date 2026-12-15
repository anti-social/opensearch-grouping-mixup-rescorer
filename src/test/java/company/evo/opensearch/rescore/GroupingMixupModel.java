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

import org.apache.lucene.index.LeafReaderContext;
import org.apache.lucene.index.ReaderUtil;
import org.apache.lucene.search.IndexSearcher;
import org.apache.lucene.search.ScoreDoc;
import org.apache.lucene.search.TopDocs;
import org.apache.lucene.util.BytesRef;
import org.opensearch.index.fielddata.IndexFieldData;
import org.opensearch.index.fielddata.SortedBinaryDocValues;
import org.opensearch.script.ScoreScript;

import java.io.IOException;
import java.util.Arrays;
import java.util.Comparator;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

/**
 * A plain, slow model of what {@code grouping_mixup} must do, used as the expected result in tests:
 * <ol>
 *   <li>Take the first {@code window} hits.</li>
 *   <li>The group of a hit is the first value of the bytes view of the field ({@code getBytesValues()}),
 *   or the empty term when the document has no value.</li>
 *   <li>Inside every group, number the hits from 0 by score descending, then doc id ascending: that is {@code _pos}.</li>
 *   <li>Multiply every score by the decline script, called with {@code setDocument} in increasing doc order.</li>
 *   <li>Sort the window by the new score descending, then doc id ascending.</li>
 *   <li>Shift the scores of the hits below the window so the first of them equals the last rescored score.</li>
 * </ol>
 * Scores must not be NaN: the order of NaN scores is not defined.
 */
final class GroupingMixupModel {
    /** Score descending, then doc id ascending; {@code -0.0} equals {@code 0.0}. */
    static final Comparator<ScoreDoc> BY_SCORE = (a, b) -> {
        if (a.score > b.score) {
            return -1;
        }
        if (a.score < b.score) {
            return 1;
        }
        return Integer.compare(a.doc, b.doc);
    };

    private GroupingMixupModel() {
    }

    static TopDocs rescore(
        TopDocs topDocs, IndexSearcher searcher, int windowSize, IndexFieldData<?> fieldData, ScoreScript.LeafFactory script
    ) throws IOException {
        if (topDocs == null || topDocs.totalHits.value() == 0 || topDocs.scoreDocs.length == 0) {
            return topDocs;
        }
        final ScoreDoc[] hits = topDocs.scoreDocs;
        final int window = Math.min(windowSize, hits.length);
        if (window <= 0) {
            return topDocs;
        }
        final List<LeafReaderContext> leaves = searcher.getIndexReader().leaves();

        // groups
        final Map<ScoreDoc, BytesRef> group = new HashMap<>();
        for (int i = 0; i < window; i++) {
            final ScoreDoc hit = hits[i];
            final LeafReaderContext leaf = leaves.get(ReaderUtil.subIndex(hit.doc, leaves));
            final SortedBinaryDocValues values = fieldData.load(leaf).getBytesValues();
            group.put(hit, values.advanceExact(hit.doc - leaf.docBase)
                ? BytesRef.deepCopyOf(values.nextValue())
                : new BytesRef());
        }

        // positions
        final ScoreDoc[] byScore = Arrays.copyOf(hits, window);
        Arrays.sort(byScore, BY_SCORE);
        final Map<BytesRef, Integer> groupSize = new HashMap<>();
        final Map<ScoreDoc, Integer> position = new HashMap<>();
        for (ScoreDoc hit : byScore) {
            position.put(hit, groupSize.merge(group.get(hit), 1, Integer::sum) - 1);
        }

        // decline script, in doc order
        final ScoreDoc[] byDoc = Arrays.copyOf(hits, window);
        Arrays.sort(byDoc, Comparator.comparingInt(d -> d.doc));
        LeafReaderContext leaf = null;
        ScoreScript leafScript = null;
        for (ScoreDoc hit : byDoc) {
            final LeafReaderContext hitLeaf = leaves.get(ReaderUtil.subIndex(hit.doc, leaves));
            if (hitLeaf != leaf) {
                leaf = hitLeaf;
                leafScript = script.newInstance(leaf);
            }
            leafScript.setDocument(hit.doc - leaf.docBase);
            leafScript.getParams().put(GroupingMixupRescorer.POSITION_PARAMETER_NAME, (double) position.get(hit));
            hit.score = hit.score * (float) leafScript.execute(null);
        }

        // order of the window, then the hits below it
        Arrays.sort(hits, 0, window, BY_SCORE);
        if (hits.length > window) {
            final float delta = hits[window].score - hits[window - 1].score;
            for (int i = window; i < hits.length; i++) {
                hits[i].score -= delta;
            }
        }
        return new TopDocs(topDocs.totalHits, hits);
    }
}
