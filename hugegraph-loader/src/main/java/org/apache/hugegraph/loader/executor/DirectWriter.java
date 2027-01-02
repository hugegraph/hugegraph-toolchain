/*
 * Licensed to the Apache Software Foundation (ASF) under one or more
 * contributor license agreements. See the NOTICE file distributed with this
 * work for additional information regarding copyright ownership. The ASF
 * licenses this file to You under the Apache License, Version 2.0 (the
 * "License"); you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 *     http://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS, WITHOUT
 * WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied. See the
 * License for the specific language governing permissions and limitations
 * under the License.
 */

package org.apache.hugegraph.loader.executor;

import java.lang.reflect.Constructor;
import java.lang.reflect.InvocationTargetException;
import java.util.List;
import java.util.stream.Stream;

import org.apache.hugegraph.loader.builder.Record;
import org.apache.hugegraph.loader.builder.SchemaCache;
import org.apache.hugegraph.loader.exception.LoadException;
import org.apache.hugegraph.loader.mapping.InputStruct;
import org.apache.hugegraph.loader.source.SourceType;

/** Optional HStore insert path. Only the bypass distribution includes Struct and the Store client. */
public interface DirectWriter extends AutoCloseable {

    void validate(String label, boolean vertices);

    void write(List<Record> batch, boolean vertices);

    @Override
    void close();

    static Constructor<? extends DirectWriter> validate(LoadOptions options, List<InputStruct> structs) {
        if (options.pdPeers == null || options.pdPeers.isBlank()) {
            throw new LoadException("--direct requires --pd-peers");
        }
        if (options.checkVertex || options.restore || options.dryRun ||
            structs.stream().anyMatch(s -> !s.skip() && s.input().type() == SourceType.GRAPH)) {
            throw new LoadException("--direct does not support vertex checks, restore, dry run or graph sources");
        }
        for (InputStruct struct : structs) {
            if (!struct.skip() && Stream.concat(struct.vertices().stream(), struct.edges().stream())
                                        .anyMatch(m -> !m.skip() && !m.updateStrategies().isEmpty())) {
                throw new LoadException("--direct supports inserts only, not update strategies");
            }
        }
        // Resolve before opening clients or changing the graph, instantiate after schema creation.
        try {
            return Class.forName("org.apache.hugegraph.loader.bypass.HstoreGraph", false,
                                 DirectWriter.class.getClassLoader())
                        .asSubclass(DirectWriter.class).getConstructor(LoadOptions.class, SchemaCache.class);
        } catch (ReflectiveOperationException | LinkageError e) {
            throw new LoadException("--direct requires a Loader built with -Pbypass", e);
        }
    }

    static DirectWriter open(Constructor<? extends DirectWriter> constructor, LoadOptions options, SchemaCache schema) {
        try {
            return constructor.newInstance(options, schema);
        } catch (InvocationTargetException e) {
            throw new LoadException("Failed to open HStore", e.getCause());
        } catch (ReflectiveOperationException e) {
            throw new LoadException("Cannot initialize HStore writer", e);
        }
    }
}
