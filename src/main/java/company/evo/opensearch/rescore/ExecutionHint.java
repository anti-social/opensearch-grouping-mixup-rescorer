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

import java.util.Arrays;
import java.util.Locale;

/**
 * How hits are grouped by a field with ordinals ({@code keyword}), like {@code execution_hint} of the
 * {@code terms} aggregation. Numeric fields have no ordinals and are always grouped by their values.
 */
public enum ExecutionHint {
    /**
     * Group by global ordinals. They are cached until the next refresh, and the first search after a refresh
     * builds them, unless the field has {@code eager_global_ordinals}.
     */
    GLOBAL_ORDINALS,

    /** Group by the values themselves. Nothing to build after a refresh, but slower for every search. The default. */
    MAP;

    public static final ExecutionHint DEFAULT = MAP;

    public static ExecutionHint fromString(String value) {
        for (ExecutionHint hint : values()) {
            if (hint.toString().equals(value)) {
                return hint;
            }
        }
        throw new IllegalArgumentException(
            "Unknown `execution_hint`: [" + value + "], expected any of " + Arrays.toString(values())
        );
    }

    @Override
    public String toString() {
        return name().toLowerCase(Locale.ROOT);
    }
}
