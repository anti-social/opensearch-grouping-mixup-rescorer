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

import org.opensearch.core.ParseField;
import org.opensearch.core.common.ParsingException;
import org.opensearch.core.common.io.stream.StreamInput;
import org.opensearch.core.common.io.stream.StreamOutput;
import org.opensearch.core.xcontent.ConstructingObjectParser;
import org.opensearch.core.xcontent.XContentBuilder;
import org.opensearch.core.xcontent.XContentParser;
import org.opensearch.index.fielddata.IndexFieldData;
import org.opensearch.index.query.QueryRewriteContext;
import org.opensearch.index.query.QueryShardContext;
import org.opensearch.script.ScoreScript;
import org.opensearch.script.Script;
import org.opensearch.search.rescore.RescoreContext;
import org.opensearch.search.rescore.RescorerBuilder;

import java.io.IOException;
import java.util.Objects;

public class GroupingMixupRescorerBuilder extends RescorerBuilder<GroupingMixupRescorerBuilder> {
    public static final String NAME = "grouping_mixup";
    /**
     * Name on the wire of a rescorer with options that the original format of {@link #NAME} has no place for.
     * The stream version is the version of OpenSearch, not of the plugin, so this format has its own version.
     * A rescorer is sent in the oldest format that can hold its options: requests without new options work during
     * a rolling upgrade, and old nodes reject only the others. It is not a name for search requests.
     */
    public static final String NAME_VERSIONED = "grouping_mixup_versioned";

    /** The format of {@link #NAME}, which must never change. Its version is not written. */
    private static final int FORMAT_ORIGINAL = 0;
    /** Adds the execution hint. */
    private static final int FORMAT_EXECUTION_HINT = 1;
    /**
     * To add an option: add a format, return it from {@link #formatVersion} when the option is set, and write and read
     * the option after all the others if the version is not older. An option must be optional on the wire,
     * as a later format is also used when only later options are set.
     */
    private static final int FORMAT_LATEST = FORMAT_EXECUTION_HINT;

    private static ParseField GROUPING_FIELD_FIELD = new ParseField("field", "group_field");
    private static ParseField RESCORE_SCRIPT_FIELD = new ParseField("rescore_script", "decline_script");
    private static ParseField EXECUTION_HINT_FIELD = new ParseField("execution_hint");

    private static final ConstructingObjectParser<GroupingMixupRescorerBuilder, Void> PARSER =
           new ConstructingObjectParser<>(
                   NAME,
                   args -> new GroupingMixupRescorerBuilder((String) args[0], (Script) args[1])
           );
    static {
        PARSER.declareString(ConstructingObjectParser.constructorArg(), GROUPING_FIELD_FIELD);
        PARSER.declareObject(ConstructingObjectParser.constructorArg(), (p, c) -> Script.parse(p), RESCORE_SCRIPT_FIELD);
        PARSER.declareString(
            (builder, hint) -> builder.executionHint(ExecutionHint.fromString(hint)), EXECUTION_HINT_FIELD
        );
    }

    private final String groupByField;
    private final Script rescoreScript;
    /** {@code null} when not set in the request: {@link ExecutionHint#DEFAULT} is used. */
    private ExecutionHint executionHint;

    GroupingMixupRescorerBuilder(String groupByField, Script rescoreScript) {
        super();
        this.groupByField = groupByField;
        this.rescoreScript = rescoreScript;
    }

    /** Reads the original format, written under {@link #NAME}. */
    public GroupingMixupRescorerBuilder(StreamInput in) throws IOException {
        this(in, false);
    }

    private GroupingMixupRescorerBuilder(StreamInput in, boolean versioned) throws IOException {
        super(in);
        final int version = versioned ? in.readVInt() : FORMAT_ORIGINAL;
        if (version > FORMAT_LATEST) {
            throw new IllegalArgumentException(
                "Unsupported format version of [" + NAME + "] rescorer: [" + version + "], the latest supported is ["
                    + FORMAT_LATEST + "]. All nodes must have the plugin version that supports the requested options"
            );
        }
        this.groupByField = in.readString();
        this.rescoreScript = new Script(in);
        if (version >= FORMAT_EXECUTION_HINT) {
            final String hint = in.readOptionalString();
            this.executionHint = hint != null ? ExecutionHint.fromString(hint) : null;
        }
    }

    /** Reads what is written under {@link #NAME_VERSIONED}. */
    public static GroupingMixupRescorerBuilder readVersioned(StreamInput in) throws IOException {
        return new GroupingMixupRescorerBuilder(in, true);
    }

    /** The oldest format that can hold all the options that are set. */
    private int formatVersion() {
        return executionHint != null ? FORMAT_EXECUTION_HINT : FORMAT_ORIGINAL;
    }

    GroupingMixupRescorerBuilder executionHint(ExecutionHint executionHint) {
        this.executionHint = executionHint;
        return this;
    }

    ExecutionHint executionHint() {
        return executionHint;
    }

    @Override
    public void doWriteTo(StreamOutput out) throws IOException {
        final int version = formatVersion();
        if (version > FORMAT_ORIGINAL) {
            out.writeVInt(version);
        }
        out.writeString(groupByField);
        rescoreScript.writeTo(out);
        if (version >= FORMAT_EXECUTION_HINT) {
            out.writeOptionalString(executionHint != null ? executionHint.toString() : null);
        }
    }

    @Override
    public void doXContent(XContentBuilder builder, Params params) throws IOException {
        builder.startObject(NAME);
        builder.field(GROUPING_FIELD_FIELD.getPreferredName(), groupByField);
        builder.field(RESCORE_SCRIPT_FIELD.getPreferredName(), rescoreScript);
        if (executionHint != null) {
            builder.field(EXECUTION_HINT_FIELD.getPreferredName(), executionHint.toString());
        }
        builder.endObject();
    }

    @Override
    public String getWriteableName() {
        return formatVersion() > FORMAT_ORIGINAL ? NAME_VERSIONED : NAME;
    }

    @Override
    public RescorerBuilder<GroupingMixupRescorerBuilder> rewrite(QueryRewriteContext ctx) {
        return this;
    }

    @Override
    public RescoreContext innerBuildContext(int windowSize, QueryShardContext context) {
        IndexFieldData<?> groupingField =
                this.groupByField == null ? null : context.getForField(context.fieldMapper(this.groupByField));
        ScoreScript.LeafFactory scriptFactory = context.compile(rescoreScript, ScoreScript.CONTEXT)
                .newFactory(rescoreScript.getParams(), context.lookup(), context.searcher());
        return new GroupingMixupRescorer.Context(
            windowSize,
            groupingField,
            scriptFactory,
            executionHint != null ? executionHint : ExecutionHint.DEFAULT
        );
    }

    @Override
    public boolean equals(Object obj) {
        if (!super.equals(obj)) {
            return false;
        }
        GroupingMixupRescorerBuilder other = (GroupingMixupRescorerBuilder) obj;
        return groupByField.equals(other.groupByField)
                && rescoreScript.equals(other.rescoreScript)
                && executionHint == other.executionHint;
    }

    @Override
    public int hashCode() {
        return Objects.hash(super.hashCode(), groupByField, rescoreScript, executionHint);
    }

    public static GroupingMixupRescorerBuilder fromXContent(XContentParser parser)
            throws ParsingException
    {
        return PARSER.apply(parser, null);
    }
}
