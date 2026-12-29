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

import company.evo.opensearch.plugin.GroupingMixupPlugin;

import org.opensearch.Version;
import org.opensearch.common.io.stream.BytesStreamOutput;
import org.opensearch.common.settings.Settings;
import org.opensearch.common.xcontent.json.JsonXContent;
import org.opensearch.core.ParseField;
import org.opensearch.core.common.bytes.BytesReference;
import org.opensearch.core.common.io.stream.NamedWriteableRegistry;
import org.opensearch.core.common.io.stream.StreamInput;
import org.opensearch.core.xcontent.NamedXContentRegistry;
import org.opensearch.core.xcontent.XContentBuilder;
import org.opensearch.core.xcontent.XContentParser;
import org.opensearch.index.fielddata.IndexFieldData;
import org.opensearch.index.mapper.MappedFieldType;
import org.opensearch.index.query.QueryShardContext;
import org.opensearch.script.ScoreScript;
import org.opensearch.script.Script;
import org.opensearch.script.ScriptType;
import org.opensearch.search.SearchModule;
import org.opensearch.search.lookup.SearchLookup;
import org.opensearch.search.rescore.RescoreContext;
import org.opensearch.search.rescore.RescorerBuilder;
import org.opensearch.test.AbstractWireTestCase;

import java.io.IOException;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import static java.util.Collections.singletonList;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

public class GroupingMixupRescorerBuilderTests extends AbstractWireTestCase<GroupingMixupRescorerBuilder> {
    @Override
    public NamedXContentRegistry xContentRegistry() {
        return new NamedXContentRegistry(singletonList(
                new NamedXContentRegistry.Entry(
                        RescorerBuilder.class,
                        new ParseField(GroupingMixupRescorerBuilder.NAME),
                        GroupingMixupRescorerBuilder::fromXContent
                )
        ));
    }

    @Override
    protected GroupingMixupRescorerBuilder createTestInstance() {
        String groupingField = randomAlphaOfLength(5);
        Map<String, Object> scriptParams = new HashMap<>();
        GroupingMixupRescorerBuilder builder = new GroupingMixupRescorerBuilder(
                groupingField,
                new Script(ScriptType.INLINE, "grouping_mixup_scripts", "position_recip", scriptParams)
        );
        if (randomBoolean()) {
            builder.executionHint(randomFrom(ExecutionHint.values()));
        }
        return builder.windowSize(between(0, Integer.MAX_VALUE));
    }

    @Override
    protected GroupingMixupRescorerBuilder copyInstance(GroupingMixupRescorerBuilder instance, Version version)
            throws IOException
    {
        return (GroupingMixupRescorerBuilder) copyNamedWriteable(
                instance, pluginNamedWriteables(), RescorerBuilder.class, version);
    }

    /** The registry as a node with the plugin builds it. */
    private static NamedWriteableRegistry pluginNamedWriteables() {
        GroupingMixupPlugin plugin = new GroupingMixupPlugin();
        List<NamedWriteableRegistry.Entry> entries = new ArrayList<>(
                new SearchModule(Settings.EMPTY, singletonList(plugin)).getNamedWriteables());
        entries.addAll(plugin.getNamedWriteables());
        return new NamedWriteableRegistry(entries);
    }

    /** Plugins before the execution hint read the window size, the field and the script, and nothing more. */
    public void testWireFormatWithoutExecutionHintIsReadableByOldPlugin() throws IOException {
        Script script = positionScript(new HashMap<>());
        GroupingMixupRescorerBuilder builder = new GroupingMixupRescorerBuilder("brand", script).windowSize(42);
        try (BytesStreamOutput out = new BytesStreamOutput()) {
            out.writeNamedWriteable(builder);
            try (StreamInput in = out.bytes().streamInput()) {
                assertEquals("grouping_mixup", in.readString());
                assertEquals(Integer.valueOf(42), in.readOptionalVInt());
                assertEquals("brand", in.readString());
                assertEquals(script, new Script(in));
                assertEquals(0, in.available());
            }
        }
    }

    /** The bytes are fixed: released plugins have to read them. An old node fails on the unknown name. */
    public void testWireFormatWithExecutionHint() throws IOException {
        Script script = positionScript(new HashMap<>());
        for (ExecutionHint hint : ExecutionHint.values()) {
            GroupingMixupRescorerBuilder builder =
                    new GroupingMixupRescorerBuilder("brand", script).executionHint(hint).windowSize(42);
            try (BytesStreamOutput out = new BytesStreamOutput()) {
                out.writeNamedWriteable(builder);
                try (StreamInput in = out.bytes().streamInput()) {
                    assertEquals("grouping_mixup_versioned", in.readString());
                    assertEquals(Integer.valueOf(42), in.readOptionalVInt());
                    assertEquals(1, in.readVInt());
                    assertEquals("brand", in.readString());
                    assertEquals(script, new Script(in));
                    assertEquals(hint.toString(), in.readOptionalString());
                    assertEquals(0, in.available());
                }
            }
        }
    }

    public void testNewerFormatVersionIsRejected() throws IOException {
        try (BytesStreamOutput out = new BytesStreamOutput()) {
            out.writeOptionalVInt(42);
            out.writeVInt(2);
            try (StreamInput in = out.bytes().streamInput()) {
                IllegalArgumentException e = expectThrows(
                        IllegalArgumentException.class, () -> GroupingMixupRescorerBuilder.readVersioned(in));
                assertTrue(e.getMessage(), e.getMessage().startsWith(
                        "Unsupported format version of [grouping_mixup] rescorer: [2], the latest supported is [1]"));
            }
        }
    }

    public void testSerializationDeserialization() throws IOException {
        String json = "{" +
                "\"window_size\":5000," +
                "\"grouping_mixup\":{" +
                    "\"field\":\"manufacturer\"," +
                    "\"rescore_script\":{" +
                        "\"source\":\"position_recip\"," +
                        "\"lang\":\"grouping_mixup_scripts\"" +
                "}}}";
        XContentParser parser = createParser(JsonXContent.jsonXContent, json);
        assertEquals(XContentParser.Token.START_OBJECT, parser.nextToken());
        GroupingMixupRescorerBuilder rescorerBuilder = (GroupingMixupRescorerBuilder) RescorerBuilder.parseFromXContent(parser);
        XContentBuilder contentBuilder = JsonXContent.contentBuilder();
        rescorerBuilder.toXContent(contentBuilder, null);
        String serializedJson = BytesReference.bytes(contentBuilder).utf8ToString();
        assertEquals(json, serializedJson);
    }

    public void testSerializationDeserializationWithExecutionHint() throws IOException {
        for (String hint : new String[] {"global_ordinals", "map"}) {
            String json = "{" +
                    "\"window_size\":5000," +
                    "\"grouping_mixup\":{" +
                        "\"field\":\"manufacturer\"," +
                        "\"rescore_script\":{" +
                            "\"source\":\"position_recip\"," +
                            "\"lang\":\"grouping_mixup_scripts\"" +
                        "}," +
                        "\"execution_hint\":\"" + hint + "\"" +
                    "}}";
            XContentParser parser = createParser(JsonXContent.jsonXContent, json);
            assertEquals(XContentParser.Token.START_OBJECT, parser.nextToken());
            GroupingMixupRescorerBuilder rescorerBuilder =
                    (GroupingMixupRescorerBuilder) RescorerBuilder.parseFromXContent(parser);
            assertEquals(ExecutionHint.fromString(hint), rescorerBuilder.executionHint());
            XContentBuilder contentBuilder = JsonXContent.contentBuilder();
            rescorerBuilder.toXContent(contentBuilder, null);
            assertEquals(json, BytesReference.bytes(contentBuilder).utf8ToString());
        }
    }

    public void testUnknownExecutionHintIsRejected() throws IOException {
        String json = "{\"grouping_mixup\":{" +
                "\"field\":\"manufacturer\"," +
                "\"rescore_script\":{\"source\":\"position_recip\",\"lang\":\"grouping_mixup_scripts\"}," +
                "\"execution_hint\":\"global_ordinals_hash\"" +
                "}}";
        XContentParser parser = createParser(JsonXContent.jsonXContent, json);
        assertEquals(XContentParser.Token.START_OBJECT, parser.nextToken());
        Exception e = expectThrows(Exception.class, () -> RescorerBuilder.parseFromXContent(parser));
        Throwable cause = e;
        while (cause.getCause() != null) {
            cause = cause.getCause();
        }
        assertEquals(
                "Unknown `execution_hint`: [global_ordinals_hash], expected any of [global_ordinals, map]",
                cause.getMessage()
        );
    }

    public void testEqualsAndHashCodeDifferWhenOnlyExecutionHintDiffers() {
        GroupingMixupRescorerBuilder a = new GroupingMixupRescorerBuilder("brand", positionScript(new HashMap<>()));
        GroupingMixupRescorerBuilder b = new GroupingMixupRescorerBuilder("brand", positionScript(new HashMap<>()))
                .executionHint(ExecutionHint.MAP);
        GroupingMixupRescorerBuilder c = new GroupingMixupRescorerBuilder("brand", positionScript(new HashMap<>()))
                .executionHint(ExecutionHint.GLOBAL_ORDINALS);
        assertNotEquals(a, b);
        assertNotEquals(a.hashCode(), b.hashCode());
        assertNotEquals(b, c);
        assertNotEquals(b.hashCode(), c.hashCode());
    }

    private static Script positionScript(Map<String, Object> params) {
        return new Script(ScriptType.INLINE, "grouping_mixup_scripts", "position_recip", params);
    }

    public void testWriteableName() {
        assertEquals("grouping_mixup", new GroupingMixupRescorerBuilder("f", positionScript(new HashMap<>())).getWriteableName());
    }

    public void testRewriteReturnsSameInstance() {
        GroupingMixupRescorerBuilder builder = new GroupingMixupRescorerBuilder("f", positionScript(new HashMap<>()));
        assertSame(builder, builder.rewrite(null));
    }

    public void testEqualsAndHashCodeDifferWhenOnlyFieldDiffers() {
        GroupingMixupRescorerBuilder a = new GroupingMixupRescorerBuilder("brand", positionScript(new HashMap<>()));
        GroupingMixupRescorerBuilder b = new GroupingMixupRescorerBuilder("seller", positionScript(new HashMap<>()));
        assertNotEquals(a, b);
        assertNotEquals(a.hashCode(), b.hashCode());
    }

    public void testEqualsAndHashCodeDifferWhenOnlyScriptDiffers() {
        Map<String, Object> params = new HashMap<>();
        params.put("m", 2.0);
        GroupingMixupRescorerBuilder a = new GroupingMixupRescorerBuilder("brand", positionScript(new HashMap<>()));
        GroupingMixupRescorerBuilder b = new GroupingMixupRescorerBuilder("brand", positionScript(params));
        assertNotEquals(a, b);
        assertNotEquals(a.hashCode(), b.hashCode());
    }

    public void testEqualsAndHashCodeSameWhenFieldAndScriptEqual() {
        GroupingMixupRescorerBuilder a = new GroupingMixupRescorerBuilder("brand", positionScript(new HashMap<>()));
        GroupingMixupRescorerBuilder b = new GroupingMixupRescorerBuilder("brand", positionScript(new HashMap<>()));
        assertEquals(a, b);
        assertEquals(a.hashCode(), b.hashCode());
    }

    public void testInnerBuildContextPassesWindowSizeAndScriptParams() throws IOException {
        Map<String, Object> params = new HashMap<>();
        params.put("m", 2.0);
        Script script = positionScript(params);
        GroupingMixupRescorerBuilder builder = new GroupingMixupRescorerBuilder("brand", script);

        QueryShardContext shardContext = mock(QueryShardContext.class);
        MappedFieldType fieldType = mock(MappedFieldType.class);
        IndexFieldData<?> fieldData = mock(IndexFieldData.class);
        ScoreScript.Factory factory = mock(ScoreScript.Factory.class);
        ScoreScript.LeafFactory leafFactory = mock(ScoreScript.LeafFactory.class);
        SearchLookup lookup = mock(SearchLookup.class);
        when(shardContext.fieldMapper("brand")).thenReturn(fieldType);
        when(shardContext.getForField(fieldType)).thenReturn((IndexFieldData) fieldData);
        when(shardContext.compile(script, ScoreScript.CONTEXT)).thenReturn(factory);
        when(shardContext.lookup()).thenReturn(lookup);
        when(factory.newFactory(any(), any(), any())).thenReturn(leafFactory);

        RescoreContext context = builder.innerBuildContext(42, shardContext);

        assertEquals(42, context.getWindowSize());
        assertEquals(ExecutionHint.MAP, ((GroupingMixupRescorer.Context) context).executionHint);
        verify(shardContext).fieldMapper("brand");
        verify(shardContext).getForField(fieldType);
        verify(factory).newFactory(params, lookup, null);

        builder.executionHint(ExecutionHint.GLOBAL_ORDINALS);
        RescoreContext ordinalsContext = builder.innerBuildContext(42, shardContext);
        assertEquals(ExecutionHint.GLOBAL_ORDINALS, ((GroupingMixupRescorer.Context) ordinalsContext).executionHint);
    }
}
