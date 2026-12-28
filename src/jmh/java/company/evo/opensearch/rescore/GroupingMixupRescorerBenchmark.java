/*
 * Licensed to the Apache Software Foundation (ASF) under one
 * or more contributor license agreements.  See the NOTICE file
 * distributed with this work for additional information
 * regarding copyright ownership.  The ASF licenses this file
 * to you under the Apache License, Version 2.0 (the
 * "License"); you may not use this file except in compliance
 * with the License.  You may obtain a copy of the License at
 *
 *   http://www.apache.org/licenses/LICENSE-2.0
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
import org.apache.lucene.search.TopDocs;
import org.opensearch.index.fielddata.IndexFieldData;
import org.opensearch.script.ScoreScript;
import org.openjdk.jmh.annotations.Benchmark;
import org.openjdk.jmh.annotations.BenchmarkMode;
import org.openjdk.jmh.annotations.Fork;
import org.openjdk.jmh.annotations.Level;
import org.openjdk.jmh.annotations.Measurement;
import org.openjdk.jmh.annotations.Mode;
import org.openjdk.jmh.annotations.OutputTimeUnit;
import org.openjdk.jmh.annotations.Param;
import org.openjdk.jmh.annotations.Scope;
import org.openjdk.jmh.annotations.Setup;
import org.openjdk.jmh.annotations.State;
import org.openjdk.jmh.annotations.TearDown;
import org.openjdk.jmh.annotations.Warmup;

import java.io.IOException;
import java.util.Arrays;
import java.util.HashMap;
import java.util.Map;
import java.util.concurrent.TimeUnit;

/**
 * One {@code rescore()} call on a window of hits, as {@code grouping_mixup} runs it on each shard.
 * The TopDocs copy is part of the measured operation (the rescorer sorts the array in place).
 *
 * The decline script is the plugin's own {@code position_recip} script (the cheapest possible script).
 * Painless decline scripts are not run here; {@code scriptCost} adds a fixed amount of work per execution instead.
 */
@BenchmarkMode(Mode.AverageTime)
@OutputTimeUnit(TimeUnit.MICROSECONDS)
@Warmup(iterations = 5, time = 1)
@Measurement(iterations = 5, time = 1)
@Fork(value = 1, jvmArgsAppend = {"-Xms2g", "-Xmx2g", "-XX:+UnlockDiagnosticVMOptions", "-XX:+DebugNonSafepoints"})
@State(Scope.Benchmark)
public class GroupingMixupRescorerBenchmark {

    /**
     * KEYWORD groups by the values ({@code execution_hint: map}), so it builds nothing.
     * KEYWORD_ORDINALS groups by global ordinals ({@code execution_hint: global_ordinals}), built once and kept
     * between ops, as the node's field data cache does.
     */
    public enum GroupField { INT, KEYWORD, KEYWORD_ORDINALS }

    /** Number of segments in the index. */
    @Param({"10", "1"})
    public int numSegments;

    /** Typical rescore windows. */
    @Param({"10000"})
    public int windowSize;

    @Param({"1000"})
    public int numGroups;

    @Param({"INT", "KEYWORD", "KEYWORD_ORDINALS"})
    public GroupField groupField;

    private BenchIndex index;
    private GroupingMixupRescorer.Context ctx;
    private TopDocs topDocs;

    @Setup(Level.Trial)
    public void setup() throws IOException {
        index = new BenchIndex(500_000, numSegments, windowSize, numGroups, 0.05, 42);
        final IndexFieldData<?> fieldData = switch (groupField) {
            case INT -> BenchIndex.intGroupFieldData();
            case KEYWORD, KEYWORD_ORDINALS -> BenchIndex.keywordGroupFieldData();
        };
        final ExecutionHint executionHint = groupField == GroupField.KEYWORD_ORDINALS
            ? ExecutionHint.GLOBAL_ORDINALS
            : ExecutionHint.MAP;
        final ScoreScript.LeafFactory declineScript = positionRecipLeafFactory(index);
        ctx = new GroupingMixupRescorer.Context(windowSize, fieldData, declineScript, executionHint);
        topDocs = index.topDocs();
    }

    /**
     * Same formula as {@code PositionRecipScript} (m=1, a=1, b=1, c=0, i.e. {@code 1 / (_pos + 1)}), with the
     * default parameters. {@code PositionRecipScript} itself needs a {@code SearchLookup} from a search context
     * to call {@code setDocument}, so it cannot run here; the lookup-free copy below keeps the same
     * parameter map and boxing per execution.
     */
    static ScoreScript.LeafFactory positionRecipLeafFactory(BenchIndex index) {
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
                        // no doc values needed by the formula
                    }

                    @Override
                    public double execute(ExplanationHolder explanation) {
                        // m / (a * _pos + b) + c
                        final double pos = (Double) params.get(GroupingMixupRescorer.POSITION_PARAMETER_NAME);
                        return 1.0 / (1.0 * pos + 1.0) + 0.0;
                    }
                };
            }

            @Override
            public boolean needs_score() {
                return false;
            }
        };
    }

    @TearDown(Level.Trial)
    public void tearDown() throws IOException {
        index.close();
    }

    @Benchmark
    public TopDocs rescore() throws IOException {
        final var topDocs = new TopDocs(
            this.topDocs.totalHits,
            Arrays.copyOf(this.topDocs.scoreDocs, this.topDocs.scoreDocs.length)
        );
        return GroupingMixupRescorer.INSTANCE.rescore(topDocs, index.searcher, ctx);
    }
}
