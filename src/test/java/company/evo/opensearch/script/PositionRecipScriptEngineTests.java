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

import org.opensearch.script.AggregationScript;
import org.opensearch.script.ScoreScript;
import org.opensearch.script.ScriptContext;
import org.opensearch.search.lookup.LeafSearchLookup;
import org.opensearch.search.lookup.SearchLookup;
import org.opensearch.test.OpenSearchTestCase;

import java.util.Collections;
import java.util.HashMap;
import java.util.Map;

import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

public class PositionRecipScriptEngineTests extends OpenSearchTestCase {

    private final PositionRecipScriptEngine engine = new PositionRecipScriptEngine();

    public void testType() {
        assertEquals("grouping_mixup_scripts", engine.getType());
    }

    public void testSupportedContexts() {
        assertEquals(Collections.singleton(ScoreScript.CONTEXT), engine.getSupportedContexts());
    }

    public void testCompileKnownScript() {
        ScoreScript.Factory factory = engine.compile(
            "test", "position_recip", ScoreScript.CONTEXT, Collections.emptyMap()
        );
        assertNotNull(factory);
        assertTrue(factory.isResultDeterministic());
        assertFalse(factory.newFactory(new HashMap<>(), mockLookup(), null).needs_score());
    }

    public void testCompiledFactoryUsesParams() throws Exception {
        ScoreScript.Factory factory = engine.compile(
            "test", "position_recip", ScoreScript.CONTEXT, Collections.emptyMap()
        );
        Map<String, Object> params = new HashMap<>();
        params.put("m", 3.0);
        params.put("b", 2.0);
        ScoreScript.LeafFactory leafFactory = factory.newFactory(params, mockLookup(), null);
        try (org.apache.lucene.store.Directory dir = new org.apache.lucene.store.ByteBuffersDirectory()) {
            try (org.apache.lucene.index.IndexWriter w =
                     new org.apache.lucene.index.IndexWriter(dir, new org.apache.lucene.index.IndexWriterConfig())) {
                w.addDocument(new org.apache.lucene.document.Document());
            }
            try (org.apache.lucene.index.DirectoryReader r = org.apache.lucene.index.DirectoryReader.open(dir)) {
                ScoreScript script = leafFactory.newInstance(r.leaves().get(0));
                script.getParams().put("_pos", 4.0);
                // 3 / (1 * 4 + 2) = 0.5
                assertEquals(0.5, script.execute(null), 1e-12);
            }
        }
    }

    public void testCompileUnknownScript() {
        IllegalArgumentException e = expectThrows(
            IllegalArgumentException.class,
            () -> engine.compile("test", "nope", ScoreScript.CONTEXT, Collections.emptyMap())
        );
        assertEquals("Unknown script name [nope]", e.getMessage());
    }

    public void testCompileUnsupportedContext() {
        ScriptContext<AggregationScript.Factory> other = AggregationScript.CONTEXT;
        IllegalArgumentException e = expectThrows(
            IllegalArgumentException.class,
            () -> engine.compile("test", "position_recip", other, Collections.emptyMap())
        );
        assertEquals(
            "grouping_mixup_scripts scripts cannot be used for context [" + other.name + "]",
            e.getMessage()
        );
    }

    private static SearchLookup mockLookup() {
        SearchLookup lookup = mock(SearchLookup.class);
        LeafSearchLookup leafLookup = mock(LeafSearchLookup.class);
        when(leafLookup.asMap()).thenReturn(new HashMap<>());
        when(lookup.getLeafSearchLookup(any())).thenReturn(leafLookup);
        return lookup;
    }
}
