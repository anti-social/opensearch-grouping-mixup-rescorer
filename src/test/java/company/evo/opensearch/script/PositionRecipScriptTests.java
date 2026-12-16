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

package company.evo.opensearch.script;

import company.evo.opensearch.rescore.GroupingMixupRescorer;

import org.apache.lucene.index.DirectoryReader;
import org.apache.lucene.index.IndexWriter;
import org.apache.lucene.index.IndexWriterConfig;
import org.apache.lucene.index.LeafReaderContext;
import org.apache.lucene.store.ByteBuffersDirectory;
import org.apache.lucene.store.Directory;
import org.opensearch.script.ScoreScript;
import org.opensearch.search.lookup.LeafSearchLookup;
import org.opensearch.search.lookup.SearchLookup;
import org.opensearch.test.OpenSearchTestCase;

import java.io.IOException;
import java.util.HashMap;
import java.util.Map;

import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

public class PositionRecipScriptTests extends OpenSearchTestCase {

    private static final double DELTA = 1e-12;

    private Directory directory;
    private DirectoryReader reader;
    private LeafReaderContext leafContext;

    @Override
    public void setUp() throws Exception {
        super.setUp();
        directory = new ByteBuffersDirectory();
        try (IndexWriter writer = new IndexWriter(directory, new IndexWriterConfig())) {
            writer.addDocument(new org.apache.lucene.document.Document());
        }
        reader = DirectoryReader.open(directory);
        leafContext = reader.leaves().get(0);
    }

    @Override
    public void tearDown() throws Exception {
        reader.close();
        directory.close();
        super.tearDown();
    }

    private ScoreScript newScript(Map<String, Object> params) throws IOException {
        return new PositionRecipScript.PositionRecipFactory()
            .newFactory(params, mockLookup(), null)
            .newInstance(leafContext);
    }

    private double scoreAt(ScoreScript script, double position) {
        script.getParams().put(GroupingMixupRescorer.POSITION_PARAMETER_NAME, position);
        return script.execute(null);
    }

    public void testDefaultsAtPositionZero() throws IOException {
        ScoreScript script = newScript(new HashMap<>());
        assertEquals(1.0, scoreAt(script, 0.0), DELTA);
    }

    public void testDefaultsAtPositionThree() throws IOException {
        ScoreScript script = newScript(new HashMap<>());
        assertEquals(0.25, scoreAt(script, 3.0), DELTA);
    }

    public void testDefaultsAtPositionNine() throws IOException {
        ScoreScript script = newScript(new HashMap<>());
        assertEquals(0.1, scoreAt(script, 9.0), DELTA);
    }

    public void testCustomParams() throws IOException {
        Map<String, Object> params = new HashMap<>();
        params.put("m", 2.0);
        params.put("a", 0.5);
        params.put("b", 2.0);
        params.put("c", 0.25);
        ScoreScript script = newScript(params);
        // 2 / (0.5 * 4 + 2) + 0.25 = 0.5 + 0.25
        assertEquals(0.75, scoreAt(script, 4.0), DELTA);
        // 2 / (0.5 * 0 + 2) + 0.25 = 1.25
        assertEquals(1.25, scoreAt(script, 0.0), DELTA);
    }

    public void testPartialCustomParamsKeepOtherDefaults() throws IOException {
        Map<String, Object> params = new HashMap<>();
        params.put("m", 10.0);
        params.put("c", 1.0);
        ScoreScript script = newScript(params);
        // 10 / (1 * 4 + 1) + 1 = 3
        assertEquals(3.0, scoreAt(script, 4.0), DELTA);
    }

    public void testCustomOffsetOnly() throws IOException {
        Map<String, Object> params = new HashMap<>();
        params.put("b", 4.0);
        ScoreScript script = newScript(params);
        // 1 / (1 * 4 + 4) = 0.125
        assertEquals(0.125, scoreAt(script, 4.0), DELTA);
    }

    public void testPositionIsReadFromGetParams() throws IOException {
        ScoreScript script = newScript(new HashMap<>());
        script.getParams().put(GroupingMixupRescorer.POSITION_PARAMETER_NAME, 1.0);
        assertEquals(0.5, script.execute(null), DELTA);
        script.getParams().put(GroupingMixupRescorer.POSITION_PARAMETER_NAME, 4.0);
        assertEquals(0.2, script.execute(null), DELTA);
    }

    public void testNeedsScoreIsFalse() {
        ScoreScript.LeafFactory leafFactory = new PositionRecipScript.PositionRecipFactory()
            .newFactory(new HashMap<>(), mockLookup(), null);
        assertFalse(leafFactory.needs_score());
    }

    public void testFactoryIsDeterministic() {
        assertTrue(new PositionRecipScript.PositionRecipFactory().isResultDeterministic());
    }

    private static SearchLookup mockLookup() {
        SearchLookup lookup = mock(SearchLookup.class);
        LeafSearchLookup leafLookup = mock(LeafSearchLookup.class);
        when(leafLookup.asMap()).thenReturn(new HashMap<>());
        when(lookup.getLeafSearchLookup(any())).thenReturn(leafLookup);
        return lookup;
    }
}
