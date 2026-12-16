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

package company.evo.opensearch.plugin;

import company.evo.opensearch.rescore.GroupingMixupRescorerBuilder;
import company.evo.opensearch.script.PositionRecipScriptEngine;

import org.opensearch.common.settings.Settings;
import org.opensearch.plugins.SearchPlugin;
import org.opensearch.script.ScoreScript;
import org.opensearch.script.ScriptEngine;
import org.opensearch.test.OpenSearchTestCase;

import java.util.Collections;
import java.util.List;

public class GroupingMixupPluginTests extends OpenSearchTestCase {

    private final GroupingMixupPlugin plugin = new GroupingMixupPlugin();

    public void testRegistersSingleRescorerUnderBuilderName() {
        List<SearchPlugin.RescorerSpec<?>> rescorers = plugin.getRescorers();
        assertEquals(1, rescorers.size());
        assertEquals("grouping_mixup", rescorers.get(0).getName().getPreferredName());
        assertEquals(GroupingMixupRescorerBuilder.NAME, rescorers.get(0).getName().getPreferredName());
    }

    public void testScriptEngineIsPositionRecipEngine() {
        ScriptEngine engine = plugin.getScriptEngine(
            Settings.EMPTY, Collections.singleton(ScoreScript.CONTEXT)
        );
        assertTrue(engine instanceof PositionRecipScriptEngine);
        assertEquals("grouping_mixup_scripts", engine.getType());
    }
}
