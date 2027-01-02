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
import org.apache.hugegraph.loader.constant.Constants;
import org.apache.hugegraph.loader.exception.LoadException;
import org.apache.hugegraph.loader.mapping.InputStruct;
import org.apache.hugegraph.loader.source.SourceType;

/** Optional HStore insert path. Only the bypass distribution includes Struct and the Store client. */
public interface DirectWriter extends AutoCloseable {

    String FAST_LOADER_CLASS = "org.apache.hugegraph.loader.bypass.HstoreFastFileLoader";

    void validate(String label, boolean vertices);

    void write(List<Record> batch, boolean vertices);

    default boolean loadDirectFast(LoadContext context, List<InputStruct> structs) {
        return false;
    }

    @Override
    void close();

    static Constructor<? extends DirectWriter> validate(LoadOptions options, List<InputStruct> structs) {
        if (!options.direct && (options.directFastPath || options.directSrcCache)) {
            throw new LoadException("--direct-fast-path and --direct-src-cache require --direct true");
        }
        if (options.directSrcCache && !options.directFastPath) {
            throw new LoadException("--direct-src-cache requires --direct-fast-path true");
        }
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
        if (options.directFastPath) {
            validateFastPathOptions(options);
            invokeFastLoader("validate", new Class<?>[]{LoadOptions.class, List.class}, options, structs);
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

    static void validateFastPathOptions(LoadOptions options) {
        if (options.failureMode || options.incrementalMode || options.usePrefilter ||
            options.maxReadLines != Constants.NO_LIMIT || options.startFile != 0 || options.endFile != -1 ||
            options.vertexEdgeLimit != Constants.NO_LIMIT || !options.shorterIDConfigs.isEmpty()) {
            throw new LoadException("--direct-fast-path does not support failure/incremental mode, " +
                                    "read/file/edge limits, prefilters or short IDs");
        }
    }

    static void loadFast(DirectWriter writer, LoadContext context, List<InputStruct> structs) {
        if (writer.loadDirectFast(context, structs)) {
            return;
        }
        invokeFastLoader("load", new Class<?>[]{DirectWriter.class, LoadContext.class, List.class},
                         writer, context, structs);
    }

    private static void invokeFastLoader(String method, Class<?>[] paramTypes, Object... args) {
        try {
            Class.forName(FAST_LOADER_CLASS, false, DirectWriter.class.getClassLoader())
                 .getMethod(method, paramTypes)
                 .invoke(null, args);
        } catch (InvocationTargetException e) {
            Throwable cause = e.getCause();
            if (cause instanceof RuntimeException runtime) {
                throw runtime;
            }
            if (cause instanceof Error error) {
                throw error;
            }
            throw new LoadException("Failed to execute --direct-fast-path", cause);
        } catch (ReflectiveOperationException | LinkageError e) {
            throw new LoadException("--direct-fast-path requires a Loader built with -Pbypass", e);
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
