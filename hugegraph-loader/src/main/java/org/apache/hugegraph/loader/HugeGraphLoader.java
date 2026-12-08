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

package org.apache.hugegraph.loader;

import java.io.File;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.IdentityHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionException;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutorService;
import java.util.function.BiFunction;
import java.util.function.Supplier;
import java.util.stream.Collectors;
import java.util.stream.Stream;

import org.apache.commons.collections.CollectionUtils;
import org.apache.commons.io.FileUtils;
import org.apache.commons.lang3.StringUtils;
import org.apache.hugegraph.loader.progress.IncrementalRunGuard;
import org.apache.hugegraph.loader.progress.IncrementalRunGuard.Ownership;
import org.apache.hugegraph.loader.progress.InputProgress;
import org.apache.hugegraph.loader.progress.LoadProgress;
import org.apache.hugegraph.loader.task.GlobalExecutorManager;
import org.apache.hugegraph.loader.task.ParseTaskBuilder;
import org.apache.hugegraph.loader.task.ParseTaskBuilder.ParseTask;
import org.apache.hugegraph.loader.task.TaskManager;
import org.apache.hugegraph.loader.util.HugeClientHolder;
import org.apache.hugegraph.loader.util.LoadUtil;
import org.apache.hugegraph.loader.util.MappingUtil;
import org.apache.hugegraph.structure.schema.SchemaLabel;
import org.apache.hugegraph.util.ExecutorUtil;
import org.apache.hugegraph.loader.util.Printer;
import org.apache.hugegraph.structure.schema.EdgeLabel;
import org.apache.hugegraph.structure.schema.IndexLabel;
import org.apache.hugegraph.structure.schema.VertexLabel;
import org.slf4j.Logger;

import org.apache.hugegraph.driver.HugeClient;
import org.apache.hugegraph.exception.ServerException;
import org.apache.hugegraph.loader.builder.Record;
import org.apache.hugegraph.loader.constant.Constants;
import org.apache.hugegraph.loader.constant.ElemType;
import org.apache.hugegraph.loader.exception.InitException;
import org.apache.hugegraph.loader.exception.LoadException;
import org.apache.hugegraph.loader.exception.ReadException;
import org.apache.hugegraph.loader.executor.GroovyExecutor;
import org.apache.hugegraph.loader.executor.LoadContext;
import org.apache.hugegraph.loader.executor.LoadOptions;
import org.apache.hugegraph.loader.filter.util.SchemaManagerProxy;
import org.apache.hugegraph.loader.filter.util.ShortIdConfig;
import org.apache.hugegraph.loader.mapping.ElementMapping;
import org.apache.hugegraph.loader.mapping.InputStruct;
import org.apache.hugegraph.loader.mapping.LoadMapping;
import org.apache.hugegraph.loader.metrics.LoadMetrics;
import org.apache.hugegraph.loader.metrics.LoadSummary;
import org.apache.hugegraph.loader.reader.InputReader;
import org.apache.hugegraph.loader.reader.Readable;
import org.apache.hugegraph.loader.reader.file.LocalFileReader;
import org.apache.hugegraph.loader.reader.hdfs.HDFSFileReader;
import org.apache.hugegraph.loader.reader.kafka.KafkaReader;
import org.apache.hugegraph.loader.reader.kafka.KafkaReader.PolledWindow;
import org.apache.hugegraph.loader.reader.line.Line;
import org.apache.hugegraph.loader.source.InputSource;
import org.apache.hugegraph.loader.source.jdbc.JDBCSource;
import org.apache.hugegraph.loader.source.SourceType;
import org.apache.hugegraph.loader.source.file.Compression;
import org.apache.hugegraph.loader.source.file.FileFormat;
import org.apache.hugegraph.loader.source.file.FileSource;
import org.apache.hugegraph.loader.source.graph.GraphSource;
import org.apache.hugegraph.loader.source.hdfs.HDFSSource;
import org.apache.hugegraph.loader.source.kafka.KafkaSource;
import org.apache.hugegraph.structure.constant.HugeType;
import org.apache.hugegraph.structure.graph.UpdateStrategy;
import org.apache.hugegraph.structure.schema.PropertyKey;
import org.apache.hugegraph.util.Log;
import org.apache.hugegraph.util.JsonUtil;

import com.google.common.collect.ImmutableList;

public final class HugeGraphLoader {

    public static final Logger LOG = Log.logger(HugeGraphLoader.class);

    private final LoadContext context;
    private final LoadMapping mapping;
    private final TaskManager manager;
    private final LoadOptions options;
    private final Object readLimitLock = new Object();
    private final Map<Readable, InputProgress> filesEndedAtLimit = new ConcurrentHashMap<>();
    private final Thread shutdownHook;
    private volatile boolean loadStarted;
    private volatile boolean loadFinished;
    private volatile boolean shutdownHookStarted;
    private IncrementalRunGuard ordinaryCsvGuard;
    private final boolean saveProgress;
    private final Path progressDirectory;
    private final String guardedBinding;
    private final Ownership embeddedOwnership;
    private boolean embeddedLoadActive;

    public static class InputTaskItem {

        public final InputReader reader;
        public final InputStruct struct;
        public final int structIndex;
        public final int seqNumber;

        public InputTaskItem(InputStruct struct, InputReader reader,
                             int structIndex, int seq) {
            this.struct = struct;
            this.reader = reader;
            this.structIndex = structIndex;
            this.seqNumber = seq;
        }
    }

    public static void main(String[] args) {
        boolean success = false;
        try {
            LoadOptions options = LoadOptions.parseOptions(args);
            Path progressDirectory = Path.of(LoadUtil.getStructDirPrefix(options));
            try (Ownership ownership = IncrementalRunGuard.acquireOwnership(progressDirectory)) {
                success = loadFromCli(options, ownership.directory());
            }
        } catch (Throwable e) {
            success = false;
            Printer.printError("Failed to load data", e);
        }
        if (!success) {
            System.exit(1);
        }
    }

    private static boolean loadFromCli(LoadOptions options, Path progressDirectory) throws IOException {
        boolean reconciling = IncrementalRunGuard.requireClearForCli(progressDirectory, options.failureMode);
        LoadMapping mapping = LoadMapping.of(options.file);
        IncrementalRunGuard run = null;
        String guardedBinding = null;
        boolean ordinaryCsv = false;
        if (guardIncrementalRun(options, mapping, progressDirectory)) {
            guardedBinding = guardedCheckpointBinding(options, mapping, progressDirectory);
            if (options.migrateLegacyCsvCheckpoint) {
                InputStruct struct = mapping.structs().get(0);
                FileSource source = (FileSource) struct.input();
                LoadProgress.migrateLegacyCsv(options, mapping, progressDirectory, guardedBinding,
                                              protectedCsvFiles(source, progressDirectory));
                LOG.info("Migrated legacy CSV checkpoint in '{}'", progressDirectory);
                return true;
            }
            LoadProgress.validateGuardedCheckpoint(options, guardedBinding, progressDirectory.toString());
            run = IncrementalRunGuard.begin(progressDirectory);
        } else {
            if (options.migrateLegacyCsvCheckpoint) {
                throw new LoadException("Legacy migration requires a protected incremental SUM or APPEND CSV " +
                                        "mapping. Omit schema and graph setup options.");
            }
            ordinaryCsv = requiresCsvReconciliation(options, mapping);
        }
        HugeGraphLoader loader = new HugeGraphLoader(options, (file, directory) -> mapping, !reconciling,
                                                    guardedBinding, progressDirectory, false,
                                                    run != null || ordinaryCsv);
        configureExecutorThreads(options);

        boolean success;
        try {
            try {
                success = loader.load(true);
                if (ordinaryCsv) {
                    run = loader.ordinaryCsvGuard;
                }
            } finally {
                try {
                    loader.shutdown();
                } finally {
                    GlobalExecutorManager.shutdown(loader.options.shutdownTimeout);
                }
            }
        } catch (Throwable e) {
            if (!loader.context.closed()) {
                // Keep ownership until the process exits if write tasks did not stop.
                Printer.printError("Failed to drain Loader write tasks", e);
                System.exit(1);
            }
            throw e;
        }

        if (run != null) {
            if (!success || !loader.context.progressSaved() || loader.shutdownHookStarted ||
                Thread.currentThread().isInterrupted()) {
                Printer.printError("Incremental import did not finish with a confirmed checkpoint. " +
                                   "Reconcile the target before restarting.");
                return false;
            }
            run.complete();
        }
        return success;
    }

    private static boolean requiresCsvReconciliation(LoadOptions options, LoadMapping mapping) {
        return options.incrementalMode && !options.failureMode && !options.dryRun &&
               mapping.structs().stream().anyMatch(
                       struct -> !skipInput(struct) && struct.input() instanceof FileSource source &&
                                 source.type() == SourceType.FILE && source.format() == FileFormat.CSV);
    }

    private static boolean guardIncrementalRun(LoadOptions options, LoadMapping mapping,
                                               Path progressDirectory) {
        if (!options.incrementalMode || options.checkVertex || options.dryRun || options.restore ||
            options.clearAllData || options.createGraph || options.startFile != 0 || options.endFile != -1 ||
            options.direct || StringUtils.isNotEmpty(options.pdPeers) || StringUtils.isNotEmpty(options.schema) ||
            mapping.structs().size() != 1) {
            return false;
        }

        InputStruct struct = mapping.structs().get(0);
        if (skipInput(struct) || !(struct.input() instanceof FileSource source)) {
            return false;
        }
        return source.type() == SourceType.FILE && source.format() == FileFormat.CSV &&
               source.compression() == Compression.NONE && source.splitCount() <= 1 &&
               (LoadProgress.parse(options).guarded() ||
                hasAdditiveUpdates(struct) &&
                (Files.isRegularFile(Path.of(source.path())) || options.maxReadLines != Constants.NO_LIMIT ||
                 options.migrateLegacyCsvCheckpoint));
    }

    private static String guardedCheckpointBinding(LoadOptions options, LoadMapping mapping,
                                                   Path progressDirectory) throws IOException {
        if (options.usePrefilter || options.vertexEdgeLimit > 0 || !options.shorterIDConfigs.isEmpty()) {
            throw new LoadException("Protected incremental CSV import does not support --use-prefilter, " +
                                    "--vertex-edge-limit or --short-id because their state cannot be resumed");
        }
        FileSource source = (FileSource) mapping.structs().get(0).input();
        Path path = Path.of(source.path());
        if (Files.isDirectory(path)) {
            return LoadProgress.csvDirectoryBinding(mapping, path, protectedCsvFiles(source, progressDirectory));
        }
        return LoadProgress.csvBinding(mapping, path);
    }

    private static List<Path> protectedCsvFiles(FileSource source, Path progressDirectory) throws IOException {
        Path path = Path.of(source.path());
        boolean shared = Files.isDirectory(path) && Files.isSameFile(path, progressDirectory);
        try (LocalFileReader reader = new LocalFileReader(source, shared, false)) {
            return reader.checkpointFiles();
        }
    }

    public HugeGraphLoader(String[] args) {
        this(LoadOptions.parseOptions(args));
    }

    public HugeGraphLoader(LoadOptions options) {
        this(options, true);
    }

    /** Embedded callers may close resources without persisting parsed offsets. */
    public HugeGraphLoader(LoadOptions options, boolean saveProgress) {
        this(options, (file, directory) -> LoadMapping.of(file), saveProgress, null, null, true, false);
    }

    private static void configureExecutorThreads(LoadOptions options) {
        GlobalExecutorManager.setBatchThreadCount(options.batchInsertThreads);
        GlobalExecutorManager.setSingleThreadCount(options.singleInsertThreads);
    }

    public HugeGraphLoader(LoadOptions options, LoadMapping mapping) {
        this(options, mapping, true);
    }

    public HugeGraphLoader(LoadOptions options, LoadMapping mapping, boolean saveProgress) {
        this(options, (file, directory) -> mapping, saveProgress, null, null, false, false);
    }

    /**
     * Publish a mapping for a new import and open its Loader under the same directory ownership.
     */
    public static HugeGraphLoader withPublishedMapping(LoadOptions options, Supplier<LoadMapping> buildMapping,
                                                       boolean saveProgress) {
        requireNewImport(options);
        return new HugeGraphLoader(options, (file, directory) -> {
            if (directory == null) {
                throw new LoadException("Loader has no progress directory");
            }
            LoadProgress.parseForLoad(options, null, directory.toString());
            LoadMapping mapping = buildMapping.get();
            requireNewImport(options);
            return publishMapping(mapping, Path.of(file).toAbsolutePath());
        }, saveProgress, null, null, true, false);
    }

    private static void requireNewImport(LoadOptions options) {
        if (options.incrementalMode || options.failureMode) {
            throw new LoadException("Cannot publish an import mapping during recovery");
        }
    }

    private static LoadMapping publishMapping(LoadMapping mapping, Path file) {
        try {
            Path temporary = Files.createTempFile(file.getParent(), ".loader-mapping-", ".json");
            try {
                MappingUtil.write(mapping, temporary.toString());
                LoadMapping published = LoadMapping.of(temporary.toString());
                Files.move(temporary, file, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING);
                return published;
            } finally {
                Files.deleteIfExists(temporary);
            }
        } catch (IOException e) {
            throw new LoadException("Failed to publish import mapping '%s'", e, file);
        }
    }

    private HugeGraphLoader(LoadOptions options, BiFunction<String, Path, LoadMapping> getMapping,
                            boolean saveProgress, String guardedBinding,
                            Path cliDirectory, boolean configureThreads, boolean durableCheckpoint) {
        this.saveProgress = saveProgress;
        String mappingFile = options.file;
        Path embeddedDirectory = cliDirectory == null && mappingFile != null &&
                                 mappingFile.endsWith(Constants.JSON_SUFFIX) ?
                                 Path.of(LoadUtil.getStructDirPrefix(mappingFile)) : null;
        this.embeddedOwnership = acquireEmbeddedOwnership(embeddedDirectory);
        this.progressDirectory = this.embeddedOwnership == null ? cliDirectory : this.embeddedOwnership.directory();
        this.guardedBinding = guardedBinding;
        this.options = options;
        LoadContext initializedContext = null;
        TaskManager initializedManager = null;
        try {
            this.mapping = getMapping.apply(mappingFile, this.progressDirectory);
            if (!options.failureMode && options.startFile <= 0 && options.endFile == -1) {
                requireJdbcTableImports(this.mapping.structs().stream().filter(struct -> !skipInput(struct))
                                                   .map(InputStruct::input));
            }
            initializedContext = LoadContext.forLoader(options, guardedBinding,
                                                       this.progressDirectory == null ? null :
                                                       this.progressDirectory.toString(), durableCheckpoint);
            this.context = initializedContext;
            initializedManager = new TaskManager(this.context);
            this.manager = initializedManager;
            if (configureThreads) {
                configureExecutorThreads(options);
            }
            this.shutdownHook = new Thread(() -> {
                this.shutdownHookStarted = true;
                LOG.info("Shutdown hook was triggered");
                this.stopThenShutdown();
            });
            Runtime.getRuntime().addShutdownHook(this.shutdownHook);
        } catch (RuntimeException | Error failure) {
            try {
                if (initializedManager != null) {
                    initializedManager.shutdown();
                }
            } catch (Throwable cleanup) {
                suppressCleanupFailure(failure, cleanup);
            }
            try {
                if (initializedContext != null) {
                    initializedContext.close(false);
                }
            } catch (Throwable cleanup) {
                suppressCleanupFailure(failure, cleanup);
            } finally {
                releaseEmbeddedOwnership(this.embeddedOwnership, failure);
            }
            throw failure;
        }
    }

    private static Ownership acquireEmbeddedOwnership(Path directory) {
        if (directory == null) {
            return null;
        }
        Ownership lock = null;
        try {
            lock = IncrementalRunGuard.acquireOwnership(directory);
            IncrementalRunGuard.requireClear(lock.directory());
            return lock;
        } catch (IOException failure) {
            releaseEmbeddedOwnership(lock, failure);
            throw new LoadException("Failed to open Loader progress: %s", failure, failure.getMessage());
        } catch (RuntimeException | Error failure) {
            releaseEmbeddedOwnership(lock, failure);
            throw failure;
        }
    }

    private static void releaseEmbeddedOwnership(Ownership lock, Throwable failure) {
        if (lock == null) {
            return;
        }
        try {
            lock.close();
        } catch (IOException cleanup) {
            if (failure != null) {
                suppressCleanupFailure(failure, cleanup);
            } else {
                throw new LoadException("Failed to release Loader progress ownership", cleanup);
            }
        }
    }

    public LoadContext context() {
        return this.context;
    }

    private void checkGraphExists() {
        HugeClient client = this.context.indirectClient();
        String targetGraph = this.options.graph;
        if (this.options.createGraph &&
            !client.graphs().listGraph().contains(targetGraph)) {
            Map<String, String> conf = new HashMap<>();
            conf.put("store", targetGraph);
            conf.put("backend", this.options.backend);
            conf.put("serializer", this.options.serializer);
            conf.put("task.scheduler_type", this.options.schedulerType);
            conf.put("nickname", targetGraph);

            client.graphs().createGraph(targetGraph, JsonUtil.toJson(conf));
            LOG.info("Create graph " + targetGraph + " ......");
        }
    }

    private void setGraphMode() {
        // Set graph mode
        // If there is a Graph data source, all Inputs must be Graph data sources
        Supplier<Stream<InputSource>> inputsSupplier =
                () -> this.mapping.structs().stream().filter(struct -> !skipInput(struct))
                                  .map(InputStruct::input);

        boolean allMatch = inputsSupplier.get().allMatch(input ->
                           SourceType.GRAPH.equals(input.type()));
        boolean anyMatch = inputsSupplier.get().anyMatch(input ->
                           SourceType.GRAPH.equals(input.type()));

        if (anyMatch && !allMatch) {
            throw new LoadException("All inputs must be of Graph Type");
        }

        if (anyMatch || this.options.restore) {
            this.context().setRestoreMode();
        } else if (!allMatch) {
            this.context().setLoadingMode();
        }
    }

    public boolean load() {
        if (this.embeddedOwnership == null) {
            return this.load(false);
        }
        synchronized (this) {
            if (this.context.closed() || this.embeddedLoadActive) {
                throw new LoadException("Loader is closed or already loading");
            }
            this.embeddedLoadActive = true;
        }
        Throwable failure = null;
        try {
            return this.load(false);
        } catch (RuntimeException | Error cause) {
            failure = cause;
            throw cause;
        } finally {
            synchronized (this) {
                this.embeddedLoadActive = false;
                if (this.context.closed()) {
                    releaseEmbeddedOwnership(this.embeddedOwnership, failure);
                }
            }
        }
    }

    private boolean load(boolean standalone) {
        PreparedPhases prepared = this.prepareSelectedInputs();
        if (prepared != null) {
            try {
                HDFSFileReader.activateKerberosInputs(prepared.inputs(), standalone);
            } catch (RuntimeException | Error failure) {
                prepared.close(failure);
                throw failure;
            }
        }
        Throwable failure = null;
        try {
            if (this.guardedBinding != null) {
                FileSource source = (FileSource) this.mapping.structs().get(0).input();
                Path path = Path.of(source.path());
                List<Path> files;
                boolean sharedDirectory = this.sharesProgressDirectory(source);
                try (LocalFileReader reader = new LocalFileReader(source, sharedDirectory, false)) {
                    files = reader.checkpointFiles();
                }
                String binding = Files.isDirectory(path) ?
                                 LoadProgress.csvDirectoryBinding(this.mapping, path, files) :
                                 files.size() == 1 ? LoadProgress.csvBinding(this.mapping, files.get(0)) : null;
                if (!this.guardedBinding.equals(binding)) {
                    throw new LoadException("Protected CSV inputs changed before reading");
                }
                prepared = new PreparedPhases();
                prepared.primary = this.prepareTaskItems(this.mapping.structs(), true);
                List<Path> planned = prepared.primary.stream().map(task -> ((LocalFileReader) task.reader).splitPath())
                                             .toList();
                if (!new HashSet<>(files).equals(new HashSet<>(planned))) {
                    throw new LoadException("Protected CSV input files changed before reading");
                }
            }
            if (this.context.durableCheckpoint() && this.guardedBinding == null) {
                this.ordinaryCsvGuard = IncrementalRunGuard.beginOrdinaryCsv(this.progressDirectory);
            }
            this.loadStarted = true;
            this.options.dumpParams();
            // check graph exists
            this.checkGraphExists();
            // set GraphMode
            this.setGraphMode();
            // Clear schema if needed
            this.clearAllDataIfNeeded();
            // Create schema
            this.createSchema();
            this.loadInputs(prepared);
            // Print load summary
            Printer.printSummary(this.context);
        } catch (Throwable t) {
            failure = t;
            this.context.failLoading(t);

            if (t instanceof ServerException e) {
                String logMessage =
                        "Log ServerException: \n" + e.exception() + "\n";
                if (e.trace() != null) {
                    logMessage += StringUtils.join((List<String>) e.trace(),
                                                   "\n");
                }
                LOG.warn(logMessage);
            }

            throw LoadUtil.targetRuntimeException(t);
        } finally {
            if (prepared != null) {
                prepared.close(failure);
            }
        }

        this.loadFinished = true;
        return this.context.noError();
    }

    private static boolean hasAdditiveUpdates(InputStruct struct) {
        return Stream.concat(struct.vertices().stream(), struct.edges().stream())
                     .filter(mapping -> !mapping.skip() && mapping.updateStrategies() != null)
                     .flatMap(mapping -> mapping.updateStrategies().values().stream())
                     .anyMatch(strategy -> strategy == UpdateStrategy.SUM || strategy == UpdateStrategy.APPEND);
    }

    private PreparedPhases prepareSelectedInputs() {
        if (this.options.failureMode) {
            return null;
        }
        List<InputStruct> inputs = this.mapping.structs();
        boolean hasKafka = inputs.stream().anyMatch(HugeGraphLoader::activeKafkaInput);
        if (hasKafka && this.options.dryRun) {
            throw new LoadException("Dry run does not support live Kafka input");
        }
        SplitInputStructs split = this.options.checkVertex ? this.splitStructs(inputs) : null;
        boolean overlappingKafka = hasKafka && split != null &&
                                   shareKafkaSources(split.vertexInputStructs.stream(),
                                                     split.edgeInputStructs.stream());
        boolean securedHdfs = inputs.stream().filter(struct -> !skipInput(struct))
                                   .map(InputStruct::input).anyMatch(HDFSFileReader::secured);
        boolean checkJdbcRange = inputs.stream().filter(struct -> !skipInput(struct)).map(InputStruct::input)
                                       .anyMatch(source -> source instanceof JDBCSource jdbc &&
                                                           StringUtils.isNotBlank(jdbc.customSQL()));
        boolean checkProgressRange = this.hasFileRange() &&
                                     inputs.stream().filter(struct -> !skipInput(struct)).map(InputStruct::input)
                                           .anyMatch(this::sharesProgressDirectory);
        if (!overlappingKafka && !securedHdfs && !checkJdbcRange && !checkProgressRange) {
            return null;
        }
        if (overlappingKafka && this.options.startFile <= 0 && this.options.endFile == -1) {
            throw kafkaPhaseConflict();
        }

        // Reuse the scanned splits for loading so a directory change cannot shift phase indices.
        PreparedPhases prepared = new PreparedPhases();
        try {
            prepared.primary = this.prepareTaskItems(split == null ? inputs : split.vertexInputStructs, true);
            if (split != null) {
                prepared.edges = this.prepareTaskItems(split.edgeInputStructs, true);
            }
            if (overlappingKafka && shareKafkaSources(prepared.primary.stream().map(item -> item.struct),
                                                      prepared.edges.stream().map(item -> item.struct))) {
                throw kafkaPhaseConflict();
            }
            if (checkJdbcRange) {
                requireJdbcTableImports(prepared.inputs());
            }
            return prepared;
        } catch (RuntimeException | Error failure) {
            prepared.close(failure);
            throw failure;
        }
    }

    private static void requireJdbcTableImports(Stream<InputSource> sources) {
        sources.filter(JDBCSource.class::isInstance).map(JDBCSource.class::cast)
               .forEach(JDBCSource::requireTableImport);
    }

    private static boolean activeKafkaInput(InputStruct struct) {
        return struct.input() instanceof KafkaSource && !skipInput(struct);
    }

    private static boolean shareKafkaSources(Stream<InputStruct> vertices, Stream<InputStruct> edges) {
        return !Collections.disjoint(kafkaKeys(vertices), kafkaKeys(edges));
    }

    private static Set<List<String>> kafkaKeys(Stream<InputStruct> inputs) {
        Set<List<String>> keys = new HashSet<>();
        inputs.filter(HugeGraphLoader::activeKafkaInput).forEach(struct -> {
            KafkaSource source = (KafkaSource) struct.input();
            for (String endpoint : source.getBootstrapServer().split(",")) {
                String broker = endpoint.trim();
                if (!broker.isEmpty()) {
                    keys.add(List.of(broker.toLowerCase(Locale.ROOT), source.getGroup().trim(), source.getTopic()));
                }
            }
        });
        return keys;
    }

    private static LoadException kafkaPhaseConflict() {
        return new LoadException("Vertex and edge phases cannot share a live Kafka consumer group and topic");
    }

    private static boolean skipInput(InputStruct struct) {
        return struct.skip() ||
               (struct.input().type() == SourceType.KAFKA &&
                Stream.concat(struct.vertices().stream(), struct.edges().stream()).allMatch(ElementMapping::skip));
    }

    public void shutdown() {
        this.stopThenShutdown();
    }

    private void clearAllDataIfNeeded() {
        if (!options.clearAllData) {
            return;
        }

        int requestTimeout = options.timeout;
        options.timeout = options.clearTimeout;
        HugeClient client = HugeClientHolder.create(options);

        try {
            LOG.info("Prepare to clear the data of graph '{}'", options.graph);
            client.graphs().clearGraph(options.graph, "I'm sure to delete all data");
            LOG.info("The graph '{}' has been cleared successfully",
                     options.graph);
        } catch (Exception e) {
            LOG.error("Failed to clear data for graph '{}': {}", options.graph, e.getMessage(), e);
            throw e;
        } finally {
            options.timeout = requestTimeout;
        }
    }

    private void createSchema() {
        if (!StringUtils.isEmpty(options.schema)) {
            File file = FileUtils.getFile(options.schema);
            HugeClient client = this.context.client();
            GroovyExecutor groovyExecutor = new GroovyExecutor();
            if (!options.shorterIDConfigs.isEmpty()) {
                SchemaManagerProxy.proxy(client, options);
            }
            groovyExecutor.bind(Constants.GROOVY_SCHEMA, client.schema());
            String script;
            try {
                script = FileUtils.readFileToString(file, Constants.CHARSET);
            } catch (IOException e) {
                throw new LoadException("Failed to read schema file '%s'", e,
                                        options.schema);
            }

            if (!options.shorterIDConfigs.isEmpty()) {
                for (ShortIdConfig config : options.shorterIDConfigs) {
                    PropertyKey propertyKey = client.schema().propertyKey(config.getIdFieldName())
                                                    .ifNotExist()
                                                    .dataType(config.getIdFieldType())
                                                    .build();
                    client.schema().addPropertyKey(propertyKey);
                }
                groovyExecutor.execute(script, client);
                List<VertexLabel> vertexLabels = client.schema().getVertexLabels();
                for (VertexLabel vertexLabel : vertexLabels) {
                    ShortIdConfig config;
                    if ((config = options.getShortIdConfig(vertexLabel.name())) != null) {
                        config.setLabelID(vertexLabel.id());
                        IndexLabel indexLabel = client.schema()
                                                      .indexLabel(config.getVertexLabel() + "By" +
                                                                  config.getIdFieldName())
                                                      .onV(config.getVertexLabel())
                                                      .by(config.getIdFieldName())
                                                      .secondary()
                                                      .ifNotExist()
                                                      .build();
                        client.schema().addIndexLabel(indexLabel);
                    }
                }
            } else {
                groovyExecutor.execute(script, client);
            }
        }

        // create schema for Graph Source
        List<InputStruct> structs = this.mapping.structs();
        for (InputStruct struct : structs) {
            if (SourceType.GRAPH.equals(struct.input().type())) {
                GraphSource graphSouce = (GraphSource) struct.input();
                if (StringUtils.isEmpty(graphSouce.getPdPeers())) {
                    graphSouce.setPdPeers(this.options.pdPeers);
                }
                if (StringUtils.isEmpty(graphSouce.getMetaEndPoints())) {
                    graphSouce.setMetaEndPoints(this.options.metaEndPoints);
                }
                if (StringUtils.isEmpty(graphSouce.getCluster())) {
                    graphSouce.setCluster(this.options.cluster);
                }
                if (StringUtils.isEmpty(graphSouce.getUsername())) {
                    graphSouce.setUsername(this.options.username);
                }
                if (StringUtils.isEmpty(graphSouce.getPassword())) {
                    graphSouce.setPassword(this.options.password);
                }

                GraphSource graphSource = (GraphSource) struct.input();
                createGraphSourceSchema(graphSource);
            }
        }

        this.context.updateSchemaCache();
    }

    /**
     * create schema like graphdb when source is graphdb;
     *
     * @param graphSource
     */
    private void createGraphSourceSchema(GraphSource graphSource) {
        try (HugeClient sourceClient = graphSource.createHugeClient();
             HugeClient client = HugeClientHolder.create(this.options, false)) {
            createGraphSourceVertexLabel(sourceClient, client, graphSource);
            createGraphSourceEdgeLabel(sourceClient, client, graphSource);
            createGraphSourceIndexLabel(sourceClient, client, graphSource);
        } catch (Exception e) {
            LOG.error("Failed to create graph source schema for {}: {}",
                      graphSource.getGraph(), e.getMessage(), e);
            throw new LoadException("Schema creation failed", e);
        }
    }

    // handles labels (can be used for both VertexLabel and EdgeLabel)
    private void createGraphSourceLabels(
            HugeClient sourceClient,
            HugeClient targetClient,
            List<? extends SchemaLabel> labels, // VertexLabel or EdgeLabel
            Map<String, GraphSource.SelectedLabelDes> selectedMap,
            Map<String, GraphSource.IgnoredLabelDes> ignoredMap,
            boolean isVertex) {

        for (SchemaLabel label : labels) {
            if (ignoredMap.containsKey(label.name())) {
                GraphSource.IgnoredLabelDes des
                        = ignoredMap.get(label.name());

                if (des.getProperties() != null) {
                    des.getProperties()
                        .forEach((p) -> label.properties().remove(p));
                }
            }

            Set<String> existedPKs =
                    targetClient.schema().getPropertyKeys().stream()
                                .map(pk -> pk.name()).collect(Collectors.toSet());

            for (String pkName : label.properties()) {
                PropertyKey pk = sourceClient.schema()
                                             .getPropertyKey(pkName);
                if (!existedPKs.contains(pk.name())) {
                    targetClient.schema().addPropertyKey(pk);
                }
            }

            if (isVertex) {
                if (!(label instanceof VertexLabel)) {
                    throw new IllegalArgumentException("Expected VertexLabel but got " +
                                                       label.getClass());
                }
                targetClient.schema().addVertexLabel((VertexLabel) label);
            } else {
                if (!(label instanceof EdgeLabel)) {
                    throw new IllegalArgumentException("Expected EdgeLabel but got " +
                                                       label.getClass());
                }
                targetClient.schema().addEdgeLabel((EdgeLabel) label);
            }
        }
    }

    private void createGraphSourceVertexLabel(HugeClient sourceClient,
                                              HugeClient targetClient,
                                              GraphSource graphSource) {

        sourceClient.assignGraph(graphSource.getGraphSpace(),
                                 graphSource.getGraph());

        // Create Vertex Schema
        List<VertexLabel> vertexLabels = new ArrayList<>();
        if (graphSource.getSelectedVertices() != null) {
            List<String> selectedVertexLabels =
                    graphSource.getSelectedVertices()
                               .stream().map((des) -> des.getLabel())
                               .collect(Collectors.toList());

            if (!CollectionUtils.isEmpty(selectedVertexLabels)) {
                vertexLabels =
                        sourceClient.schema()
                                    .getVertexLabels(selectedVertexLabels);
            }
        } else {
            vertexLabels = sourceClient.schema().getVertexLabels();
        }

        Map<String, GraphSource.SelectedLabelDes> mapSelectedVertices
                = new HashMap<>();
        if (graphSource.getSelectedVertices() != null) {
            for (GraphSource.SelectedLabelDes des :
                    graphSource.getSelectedVertices()) {
                mapSelectedVertices.put(des.getLabel(), des);
            }
        }

        for (VertexLabel label : vertexLabels) {
            if (mapSelectedVertices.getOrDefault(label.name(),
                                                 null) != null) {
                List<String> selectedProperties = mapSelectedVertices.get(
                        label.name()).getProperties();

                if (selectedProperties != null) {
                    label.properties().clear();
                    label.properties().addAll(selectedProperties);
                }
            }
        }

        Map<String, GraphSource.IgnoredLabelDes> mapIgnoredVertices
                = new HashMap<>();
        if (graphSource.getIgnoredVertices() != null) {
            for (GraphSource.IgnoredLabelDes des :
                    graphSource.getIgnoredVertices()) {
                mapIgnoredVertices.put(des.getLabel(), des);
            }
        }

        createGraphSourceLabels(sourceClient, targetClient, vertexLabels, mapSelectedVertices,
                                mapIgnoredVertices, true);
    }

    private void createGraphSourceEdgeLabel(HugeClient sourceClient,
                                            HugeClient targetClient,
                                            GraphSource graphSource) {
        // Create Edge Schema
        List<EdgeLabel> edgeLabels = new ArrayList<>();
        if (graphSource.getSelectedEdges() != null) {
            List<String> selectedEdgeLabels =
                    graphSource.getSelectedEdges()
                               .stream().map((des) -> des.getLabel())
                               .collect(Collectors.toList());

            if (!CollectionUtils.isEmpty(selectedEdgeLabels)) {
                edgeLabels =
                        sourceClient.schema()
                                    .getEdgeLabels(selectedEdgeLabels);
            }
        } else {
            edgeLabels = sourceClient.schema().getEdgeLabels();
        }

        Map<String, GraphSource.SelectedLabelDes> mapSelectedEdges
                = new HashMap<>();
        if (graphSource.getSelectedEdges() != null) {
            for (GraphSource.SelectedLabelDes des :
                    graphSource.getSelectedEdges()) {
                mapSelectedEdges.put(des.getLabel(), des);
            }
        }

        for (EdgeLabel label : edgeLabels) {
            if (mapSelectedEdges.getOrDefault(label.name(), null) != null) {
                List<String> selectedProperties = mapSelectedEdges.get(
                        label.name()).getProperties();

                if (selectedProperties != null) {
                    label.properties().clear();
                    label.properties().addAll(selectedProperties);
                }
            }
        }

        Map<String, GraphSource.IgnoredLabelDes> mapIgnoredEdges
                = new HashMap<>();
        if (graphSource.getIgnoredEdges() != null) {
            for (GraphSource.IgnoredLabelDes des :
                    graphSource.getIgnoredEdges()) {
                mapIgnoredEdges.put(des.getLabel(), des);
            }
        }

        createGraphSourceLabels(sourceClient, targetClient, edgeLabels, mapSelectedEdges,
                                mapIgnoredEdges, false);
    }

    private void createGraphSourceIndexLabel(HugeClient sourceClient,
                                             HugeClient targetClient,
                                             GraphSource graphSource) {
        Set<String> existedVertexLabels
                = targetClient.schema().getVertexLabels().stream()
                              .map(v -> v.name()).collect(Collectors.toSet());

        Set<String> existedEdgeLabels
                = targetClient.schema().getEdgeLabels().stream()
                              .map(v -> v.name()).collect(Collectors.toSet());

        List<IndexLabel> indexLabels = sourceClient.schema()
                                                   .getIndexLabels();
        for (IndexLabel indexLabel : indexLabels) {

            HugeType baseType = indexLabel.baseType();
            String baseValue = indexLabel.baseValue();
            Set<String> sourceIndexFields =
                    new HashSet(indexLabel.indexFields());

            if (baseType.equals(HugeType.VERTEX_LABEL) &&
                existedVertexLabels.contains(baseValue)) {
                // Create Vertex Index

                Set<String> curFields = targetClient.schema()
                                                    .getVertexLabel(baseValue)
                                                    .properties();
                if (curFields.containsAll(sourceIndexFields)) {
                    targetClient.schema().addIndexLabel(indexLabel);
                }
            }

            if (baseType.equals(HugeType.EDGE_LABEL) &&
                existedEdgeLabels.contains(baseValue)) {
                // Create Edge Index
                Set<String> curFields = targetClient.schema()
                                                    .getEdgeLabel(baseValue)
                                                    .properties();
                if (curFields.containsAll(sourceIndexFields)) {
                    targetClient.schema().addIndexLabel(indexLabel);
                }
            }
        }
    }

    private void loadInputs(PreparedPhases prepared) {
        Printer.printRealtimeProgress(this.context);
        LoadOptions options = this.context.options();
        LoadSummary summary = this.context.summary();
        summary.initMetrics(this.mapping);

        summary.startTotalTimer();
        boolean keepPartialProgress = false;
        try {
            List<InputStruct> inputs = options.failureMode ?
                                       this.mapping.structsForFailure(this.context.progressDirectory()) :
                                      this.mapping.structs();
            boolean resumableCsv = this.loadInputs(inputs, prepared);
            this.manager.waitFinished();
            boolean clean = !options.failureMode && !options.dryRun && this.context.noError();
            keepPartialProgress = (resumableCsv || this.context.guardedIncremental()) &&
                                  options.incrementalMode &&
                                  clean && this.context.stoppedAtReadLimit();
            if (!this.filesEndedAtLimit.isEmpty() && this.context.stoppedAtReadLimit() && this.context.noError() &&
                summary.totalReadFailures() == 0L && summary.totalParseFailures() == 0L &&
                summary.totalInsertFailures() == 0L) {
                this.filesEndedAtLimit.forEach((file, progress) -> progress.markLoaded(file, true));
            }
        } finally {
            this.filesEndedAtLimit.clear();
            this.cleanupEmptyProgress(keepPartialProgress);
            summary.calculateTotalTime(ElemType.VERTEX);
            summary.calculateTotalTime(ElemType.EDGE);
            summary.stopTotalTimer();
        }
        if (keepPartialProgress && this.context.durableCheckpoint()) {
            Map<String, InputProgress> next = this.context.newProgress().inputProgress();
            this.context.oldProgress().inputProgress()
                .forEach((id, progress) -> next.merge(id, progress, (current, saved) -> {
                    current.retainUnvisitedFiles(saved);
                    return current;
                }));
        }
        Printer.printFinalProgress(this.context);
    }

    private boolean loadInputs(List<InputStruct> structs, PreparedPhases prepared) {
        if (this.context.options().checkVertex) {
            LOG.info("Forced to load vertices before edges since set " +
                     "option check-vertex=true");
            SplitInputStructs split = this.splitStructs(structs);
            // Load all vertex structs
            this.loadStructs(split.vertexInputStructs, prepared == null ? null : prepared.takePrimary());
            // Point and edge passes reuse the same input checkpoint key.
            this.cleanupEmptyProgress(false);
            this.manager.waitFinished("vertex insert tasks");
            this.loadStructs(split.edgeInputStructs, prepared == null ? null : prepared.takeEdges());
            return false;
        }
        return this.loadStructs(structs, prepared == null ? null : prepared.takePrimary());
    }

    private List<InputTaskItem> prepareTaskItems(List<InputStruct> structs, boolean preflight) {
        ArrayList<InputTaskItem> tasks = new ArrayList<>();
        int curFile = 0;
        int curIndex = 0;
        for (InputStruct struct : structs) {
            if (preflight && this.options.endFile != -1 && curFile >= this.options.endFile) {
                break;
            }
            if (skipInput(struct)) {
                continue;
            }

            try {
                LOG.info("Start loading: '{}'", struct);

                List<InputReader> readerList = prepareReaders(struct.input(), preflight);

                LOG.info("total {} found in '{}'", readerList.size(), struct);
                tasks.ensureCapacity(tasks.size() + readerList.size());
                int seq = 0;
                for (InputReader r : readerList) {
                    boolean beforeRangeEnd = this.options.endFile == -1 || curFile < this.options.endFile;
                    if (beforeRangeEnd && r == null && struct.input().type() == SourceType.FILE) {
                        throw new LoadException("File range includes Loader progress at position %s or selects " +
                                                "files after it. Check the range or use a file filter.", curFile);
                    }
                    if (beforeRangeEnd && curFile >= this.options.startFile) {
                        // Load data from current input mapping
                        tasks.add(new InputTaskItem(struct, r, seq, curIndex));
                    } else {
                        closeReader(r, null);
                    }
                    seq += 1;
                    curFile += 1;
                }
                if (this.context.options().endFile != -1 &&
                    curFile >= this.context.options().endFile) {
                    break;
                }
            } catch (RuntimeException | Error failure) {
                closeReaders(tasks, failure);
                if (failure instanceof InitException) {
                    throw new LoadException("Failed to init input reader", failure);
                }
                throw failure;
            }
            curIndex += 1;
        }
        // sort by seqNumber to allow scatter loading from different sources
        if (this.options.scatterSources) {
            tasks.sort(Comparator.comparingInt((InputTaskItem o) -> o.structIndex)
                                 .thenComparingInt(o -> o.seqNumber));
        }

        return tasks;
    }

    private boolean hasFileRange() {
        return this.options.startFile > 0 || this.options.endFile != -1;
    }

    private boolean sharesProgressDirectory(InputSource source) {
        if (source.type() != SourceType.FILE || this.progressDirectory == null ||
            !Files.isDirectory(this.progressDirectory)) {
            return false;
        }
        Path input = Path.of(((FileSource) source).path());
        if (!Files.isDirectory(input)) {
            return false;
        }
        try {
            return Files.isSameFile(input, this.progressDirectory);
        } catch (IOException e) {
            throw new LoadException("Failed to compare input and progress directories for '%s'", e, input);
        }
    }

    private List<InputReader> prepareReaders(InputSource source, boolean preflight) {
        if (preflight) {
            switch (source.type()) {
                case KAFKA, JDBC, GRAPH:
                    // A non-file input occupies one slot. Open it only if selected for loading.
                    return Collections.singletonList(null);
                case HDFS:
                    if (HDFSFileReader.secured(source)) {
                        return HDFSFileReader.planSplits((HDFSSource) source);
                    }
                    break;
                case FILE:
                    break;
                default:
                    throw new AssertionError("Unsupported input source " + source.type());
            }
        }
        InputReader reader = this.sharesProgressDirectory(source) ?
                             new LocalFileReader((FileSource) source, true, this.hasFileRange()) :
                             InputReader.create(source);
        return splitReader(reader);
    }

    private static List<InputReader> splitReader(InputReader reader) {
        if (!reader.multiReaders()) {
            return ImmutableList.of(reader);
        }
        try (reader) {
            return reader.split();
        }
    }

    private static void closeReaders(List<InputTaskItem> tasks, Throwable failure) {
        for (InputTaskItem task : tasks) {
            closeReader(task.reader, failure);
        }
    }

    private static void closeReader(InputReader reader, Throwable failure) {
        if (reader == null) {
            return;
        }
        try {
            reader.close();
        } catch (RuntimeException | Error closeFailure) {
            if (failure != null) {
                suppressCleanupFailure(failure, closeFailure);
            } else {
                LOG.warn("Failed to close reader", closeFailure);
            }
        }
    }

    private boolean loadStructs(List<InputStruct> structs, List<InputTaskItem> prepared) {
        int parseThreads = this.context.options().parseThreads;
        if (structs.size() == 0) {
            return false;
        }

        boolean scatter = this.context.options().scatterSources;

        LOG.info("{} parser threads for loading {} structs, from {} to {} in {} mode",
                 parseThreads, structs.size(), this.context.options().startFile,
                 this.context.options().endFile,
                 scatter ? "scatter" : "sequential");

        try {
            List<InputTaskItem> taskItems = prepared == null ? this.prepareTaskItems(structs, false) : prepared;

            boolean resumableCsv = singleResumableCsv(taskItems) || this.resumableCsvDirectory(taskItems);
            if (this.context.guardedIncremental() && (prepared == null || taskItems.isEmpty())) {
                LoadException failure = new LoadException("The protected incremental input changed before reading");
                closeReaders(taskItems, failure);
                throw failure;
            }
            if (taskItems.isEmpty()) {
                LOG.info("No tasks to execute after filtering");
                return false;
            }

            this.runReaderTasks(taskItems, parseThreads);
            if (this.reachedMaxReadLines()) {
                this.context.stopLoadingAtReadLimit();
            }
            return resumableCsv;
        } catch (CompletionException e) {
            Throwable cause = e.getCause();
            if (cause instanceof RuntimeException runtimeException) {
                // Also covers ParseException and LoadException
                throw runtimeException;
            } else if (cause != null) {
                throw new RuntimeException(cause);
            } else {
                throw e;
            }
        } finally {
            LOG.info("Load end");
        }
    }

    private static boolean singleResumableCsv(List<InputTaskItem> tasks) {
        if (tasks.size() == 1 && tasks.get(0).reader instanceof LocalFileReader reader) {
            FileSource source = reader.source();
            return source.format() == FileFormat.CSV && source.compression() == Compression.NONE;
        }
        return false;
    }

    private boolean resumableCsvDirectory(List<InputTaskItem> tasks) {
        return this.context.durableCheckpoint() && tasks.size() > 1 && this.mapping.structs().size() == 1 &&
               !this.hasFileRange() && !this.options.restore && !this.options.clearAllData &&
               !this.options.createGraph && StringUtils.isEmpty(this.options.schema) &&
               !this.options.usePrefilter && this.options.vertexEdgeLimit <= 0 &&
               this.options.shorterIDConfigs.isEmpty() && tasks.stream().allMatch(
                       task -> task.reader instanceof LocalFileReader reader &&
                               reader.source().format() == FileFormat.CSV &&
                               reader.source().compression() == Compression.NONE &&
                               reader.source().splitCount() <= 1);
    }

    private void runReaderTasks(List<InputTaskItem> taskItems, int parseThreads) {
        this.runReaderTasks(taskItems, () -> ExecutorUtil.newFixedThreadPool(parseThreads, "loader"));
    }

    private void runReaderTasks(List<InputTaskItem> taskItems, Supplier<ExecutorService> executor) {
        ExecutorService loadService = null;
        List<CompletableFuture<Void>> loadTasks = new ArrayList<>(taskItems.size());
        try {
            // Finish setup before a parser can start or use the graph clients.
            for (int i = 0; i < taskItems.size(); i++) {
                InputTaskItem item = taskItems.get(i);
                if (item.reader == null) {
                    InputReader reader = InputReader.create(item.struct.input());
                    item = new InputTaskItem(item.struct, reader, item.structIndex, item.seqNumber);
                    taskItems.set(i, item);
                }
                item.reader.init(this.context, item.struct);
            }

            loadService = executor.get();
            for (InputTaskItem item : taskItems) {
                loadTasks.add(this.asyncLoadStruct(item.struct, item.reader, loadService));
            }

            LOG.info("waiting for loading finish {}", loadTasks.size());
            awaitReaderTasks(loadTasks);
        } catch (RuntimeException | Error failure) {
            if (loadTasks.size() < taskItems.size()) {
                if (!loadTasks.isEmpty()) {
                    this.context.failLoading(failure);
                }
                closeReaders(taskItems.subList(loadTasks.size(), taskItems.size()), failure);
                // Accepted tasks still own their readers, including those waiting in the queue.
                try {
                    awaitReaderTasks(loadTasks);
                } catch (CompletionException drainFailure) {
                    Throwable cause = drainFailure.getCause();
                    suppressCleanupFailure(failure, cause != null ? cause : drainFailure);
                }
            }
            throw failure;
        } finally {
            if (loadService != null) {
                loadService.shutdown();
            }
        }
    }

    private static void awaitReaderTasks(List<CompletableFuture<Void>> loadTasks) {
        CompletableFuture.allOf(loadTasks.toArray(new CompletableFuture<?>[0])).join();
    }

    private CompletableFuture<Void> asyncLoadStruct(
            InputStruct struct, InputReader reader, ExecutorService service) {
        return CompletableFuture.runAsync(() -> {
            try (reader) {
                if (!this.context.stopped()) {
                    this.loadStruct(struct, reader);
                }
            } catch (RuntimeException | Error failure) {
                // Unblock the other inputs before waiting for the group of readers.
                this.context.failLoading(failure);
                throw failure;
            }
        }, service);
    }

    /**
     * TODO: Separate classes: ReadHandler -> ParseHandler -> InsertHandler
     * Let load task worked in pipeline mode
     */
    private void loadStruct(InputStruct struct, InputReader reader) {
        if (reader instanceof KafkaReader kafka) {
            this.loadKafkaStruct(struct, kafka);
            return;
        }
        LOG.info("Start loading '{}'", struct);
        LoadMetrics metrics = this.context.summary().metrics(struct);
        metrics.startInFlight();

        ParseTaskBuilder taskBuilder = new ParseTaskBuilder(this.context, struct);
        final int batchSize = this.context.options().batchSize;
        List<Line> lines = new ArrayList<>(batchSize);
        long batchStartTime = System.currentTimeMillis();

        for (boolean finished = false; !finished; ) {
            if (this.context.stopped()) {
                break;
            }
            boolean exhausted = !this.readLineWithinLimit(struct, reader, metrics, lines);
            // If read max allowed lines, stop loading
            boolean reachedMaxReadLines = this.reachedMaxReadLines();
            finished = exhausted || reachedMaxReadLines;
            if (lines.size() >= batchSize ||
                // Flush a nonempty buffer even if reads are slow.
                (lines.size() > 0 &&
                 System.currentTimeMillis() > batchStartTime + 5000) ||
                finished) {
                List<ParseTask> tasks = taskBuilder.build(lines);
                for (ParseTask task : tasks) {
                    this.executeParseTask(struct, task.mapping(), task);
                }
                // Confirm offset to avoid lost records
                reader.confirmOffset();
                boolean fullyRead = exhausted && !reachedMaxReadLines && !this.context.stopped();
                this.context.newProgress().markLoaded(struct, reader, fullyRead);
                if (reachedMaxReadLines && !this.context.stopped() && this.options.incrementalMode &&
                    !this.options.checkVertex && !this.options.failureMode && !this.options.dryRun &&
                    reader instanceof LocalFileReader fileReader &&
                    fileReader.source().compression() != Compression.ORC &&
                    fileReader.source().compression() != Compression.PARQUET && fileReader.atEndOfReadable()) {
                    // The read cap can be an exact EOF. Only commit that completion after draining writes.
                    this.filesEndedAtLimit.put(fileReader.readable(), this.context.newProgress().get(struct.id()));
                }

                this.handleParseFailure();
                lines = new ArrayList<>(batchSize);
                batchStartTime = System.currentTimeMillis();
            }
        }

        metrics.stopInFlight();
        LOG.info("Finish loading '{}'", struct);
    }

    private boolean readLineWithinLimit(InputStruct struct, InputReader reader, LoadMetrics metrics,
                                        List<Line> lines) {
        if (this.options.maxReadLines == Constants.NO_LIMIT) {
            return this.readLine(struct, reader, metrics, lines);
        }
        synchronized (this.readLimitLock) {
            return !this.context.stopped() && !this.reachedMaxReadLines() &&
                   this.readLine(struct, reader, metrics, lines);
        }
    }

    private boolean readLine(InputStruct struct, InputReader reader, LoadMetrics metrics, List<Line> lines) {
        try {
            if (!reader.hasNext()) {
                return false;
            }
            Line next = reader.next();
            if (next != null) {
                lines.add(next);
                metrics.increaseReadSuccess();
            }
        } catch (ReadException e) {
            metrics.increaseReadFailure();
            this.handleReadFailure(struct, e);
        }
        return true;
    }

    private void loadKafkaStruct(InputStruct struct, KafkaReader reader) {
        LoadMetrics metrics = this.context.summary().metrics(struct);
        ParseTaskBuilder builder = new ParseTaskBuilder(this.context, struct);
        metrics.startInFlight();
        try {
            while (!this.context.stopped() && reader.hasNext()) {
                KafkaReader.Window window = this.readKafkaWindowWithinLimit(struct, reader, metrics);
                if (window == null) {
                    return;
                }
                if (window.lines().isEmpty()) {
                    continue;
                }
                List<CompletableFuture<Boolean>> writes = new ArrayList<>();
                for (ParseTask task : builder.build(window.lines())) {
                    long failures = metrics.parseFailure(task.mapping());
                    List<List<Record>> batches = this.parseBatch(task.mapping(), task);
                    if (metrics.parseFailure(task.mapping()) != failures) {
                        throw new LoadException("Kafka window contained a parse failure");
                    }
                    for (List<Record> batch : batches) {
                        writes.add(this.manager.submitAcknowledgedBatch(struct, task.mapping(), batch));
                    }
                }
                reader.confirm(window, writes, this.context::stopped);
                this.context.newProgress().markLoaded(struct, reader, false);
            }
        } finally {
            metrics.stopInFlight();
        }
    }

    private KafkaReader.Window readKafkaWindowWithinLimit(InputStruct struct, KafkaReader reader,
                                                           LoadMetrics metrics) {
        if (this.context.stopped() || this.reachedMaxReadLines()) {
            return null;
        }
        PolledWindow polled = reader.pollWindow();
        if (this.options.maxReadLines == Constants.NO_LIMIT) {
            return this.readKafkaWindow(struct, reader, metrics, polled);
        }
        // Admit and count a Kafka prefix under the same budget as other readers.
        synchronized (this.readLimitLock) {
            return this.readKafkaWindow(struct, reader, metrics, polled);
        }
    }

    private KafkaReader.Window readKafkaWindow(InputStruct struct, KafkaReader reader, LoadMetrics metrics,
                                               PolledWindow polled) {
        long maximum = this.options.maxReadLines;
        long remaining = maximum == Constants.NO_LIMIT ? Long.MAX_VALUE :
                         maximum - this.context.summary().totalReadLines();
        if (remaining <= 0L || this.context.stopped()) {
            return null;
        }
        try {
            KafkaReader.Window window = reader.readWindow(polled, remaining);
            metrics.plusReadSuccess(window.lines().size());
            return window;
        } catch (ReadException e) {
            metrics.increaseReadFailure();
            this.handleReadFailure(struct, e);
            throw e;
        }
    }

    /**
     * Execute parse task sync
     */
    private void executeParseTask(InputStruct struct, ElementMapping mapping,
                                  ParseTaskBuilder.ParseTask task) {
        List<List<Record>> batches = this.parseBatch(mapping, task);
        if (this.context.options().dryRun || CollectionUtils.isEmpty(batches)) {
            return;
        }
        // Async load
        for (List<Record> batch : batches) {
            this.manager.submitBatch(struct, mapping, batch);
        }
    }

    private List<List<Record>> parseBatch(ElementMapping mapping, ParseTaskBuilder.ParseTask task) {
        long start = System.currentTimeMillis();
        List<List<Record>> batches = task.get();
        this.context.summary().addTimeRange(mapping.type(), start, System.currentTimeMillis());
        return batches;
    }

    private void handleReadFailure(InputStruct struct, ReadException e) {
        LOG.error("Read {} error", struct, e);
        this.context.occurredError();
        LoadOptions options = this.context.options();
        if (options.testMode) {
            throw e;
        }
        // Write to current mapping's read failure log
        this.context.failureLogger(struct).write(e);

        long failures = this.context.summary().totalReadFailures();
        if (options.maxReadErrors != Constants.NO_LIMIT &&
            failures >= options.maxReadErrors) {
            Printer.printError("More than %s read error, stop reading and " +
                               "waiting all parse/insert tasks stopped",
                               options.maxReadErrors);
            this.context.stopLoading();
        }
    }

    private void handleParseFailure() {
        LoadOptions options = this.context.options();
        long failures = this.context.summary().totalParseFailures();
        if (options.maxParseErrors != Constants.NO_LIMIT &&
            failures >= options.maxParseErrors) {
            if (this.context.stopped()) {
                return;
            }
            synchronized (this.context) {
                if (!this.context.stopped()) {
                    Printer.printError("More than %s parse error, stop " +
                                       "parsing and waiting all insert tasks " +
                                       "stopped", options.maxParseErrors);
                    this.context.stopLoading();
                }
            }
        }
    }

    private SplitInputStructs splitStructs(List<InputStruct> structs) {
        SplitInputStructs split = new SplitInputStructs();
        for (InputStruct struct : structs) {
            InputStruct result = struct.extractVertexStruct();
            if (result != InputStruct.EMPTY) {
                split.vertexInputStructs.add(result);
            }
        }
        for (InputStruct struct : structs) {
            InputStruct result = struct.extractEdgeStruct();
            if (result != InputStruct.EMPTY) {
                split.edgeInputStructs.add(result);
            }
        }
        return split;
    }

    private boolean reachedMaxReadLines() {
        final long maxReadLines = this.context.options().maxReadLines;
        if (maxReadLines == -1L) {
            return false;
        }
        return this.context.summary().totalReadLines() >= maxReadLines;
    }

    /**
     * TODO: How to distinguish load task finished normally or abnormally
     */
    private synchronized void stopThenShutdown() {
        Throwable failure = null;
        try {
            this.drainThenClose();
        } catch (RuntimeException | Error cause) {
            failure = cause;
            throw cause;
        } finally {
            if (this.context.closed() && this.shutdownHook != null) {
                try {
                    Runtime.getRuntime().removeShutdownHook(this.shutdownHook);
                } catch (IllegalStateException ignored) {
                    // JVM shutdown already started; this hook can finish closing.
                } finally {
                    if (!this.embeddedLoadActive) {
                        releaseEmbeddedOwnership(this.embeddedOwnership, failure);
                    }
                }
            }
        }
    }

    private void drainThenClose() {
        if (this.context.closed()) {
            return;
        }
        LOG.info("Stop loading then shutdown HugeGraphLoader");
        boolean tasksStopped = this.manager == null;
        boolean interrupted = Thread.currentThread().isInterrupted();
        try {
            this.context.stopLoading();
            if (this.manager != null) {
                // Wait all insert tasks stopped before exit
                try {
                    this.manager.waitFinished();
                } finally {
                    this.manager.shutdown();
                    tasksStopped = true;
                }
            }
        } finally {
            interrupted |= Thread.currentThread().isInterrupted();
            try {
                // Keep dependencies alive if cancellation could not terminate the workers.
                if (tasksStopped) {
                    boolean durable = this.context.durableCheckpoint();
                    boolean saveCheckpoint = this.loadStarted && this.saveProgress &&
                                             (!durable || (this.loadFinished && !interrupted &&
                                                           !this.shutdownHookStarted));
                    try {
                        this.context.unsetLoadingMode();
                    } catch (Throwable resetFailure) {
                        try {
                            this.context.close(saveCheckpoint && !durable);
                        } catch (Throwable closeFailure) {
                            if (closeFailure instanceof Error && !(resetFailure instanceof Error)) {
                                suppressCleanupFailure(closeFailure, resetFailure);
                                throw (Error) closeFailure;
                            }
                            suppressCleanupFailure(resetFailure, closeFailure);
                        }
                        throw resetFailure;
                    }
                    this.context.close(saveCheckpoint);
                }
            } finally {
                if (interrupted) {
                    Thread.currentThread().interrupt();
                }
            }
        }
    }

    private static void suppressCleanupFailure(Throwable primary, Throwable secondary) {
        Set<Throwable> seen = Collections.newSetFromMap(new IdentityHashMap<>());
        if (!containsFailure(secondary, primary, seen)) {
            primary.addSuppressed(secondary);
        }
    }

    private static boolean containsFailure(Throwable failure, Throwable target, Set<Throwable> seen) {
        if (failure == null || !seen.add(failure)) {
            return false;
        }
        if (failure == target || containsFailure(failure.getCause(), target, seen)) {
            return true;
        }
        for (Throwable suppressed : failure.getSuppressed()) {
            if (containsFailure(suppressed, target, seen)) {
                return true;
            }
        }
        return false;
    }

    private void cleanupEmptyProgress(boolean keepPartialProgress) {
        Map<String, InputProgress> inputProgressMap = this.context.newProgress().inputProgress();
        for (InputStruct struct : this.mapping.structs()) {
            if (struct.input() instanceof FileSource source &&
                (source.compression() == Compression.ORC || source.compression() == Compression.PARQUET)) {
                InputProgress progress = inputProgressMap.get(struct.id());
                if (progress != null) {
                    // Columnar readers on this path cannot resume a saved row offset.
                    progress.loadingItems().clear();
                }
            }
        }
        inputProgressMap.values().removeIf(progress -> progress.loadedItems().isEmpty() &&
                                                       (!keepPartialProgress || progress.loadingItems().isEmpty()));
    }

    private static final class PreparedPhases implements AutoCloseable {
        private List<InputTaskItem> primary = List.of();
        private List<InputTaskItem> edges = List.of();

        private Stream<InputSource> inputs() {
            return Stream.concat(this.primary.stream(), this.edges.stream()).map(item -> item.struct.input())
                         .distinct();
        }

        private List<InputTaskItem> takePrimary() {
            List<InputTaskItem> tasks = this.primary;
            this.primary = List.of();
            return tasks;
        }

        private List<InputTaskItem> takeEdges() {
            List<InputTaskItem> tasks = this.edges;
            this.edges = List.of();
            return tasks;
        }

        @Override
        public void close() {
            this.close(null);
        }

        private void close(Throwable failure) {
            closeReaders(this.takePrimary(), failure);
            closeReaders(this.takeEdges(), failure);
        }
    }

    private static class SplitInputStructs {

        private final List<InputStruct> vertexInputStructs;
        private final List<InputStruct> edgeInputStructs;

        public SplitInputStructs() {
            this.vertexInputStructs = new ArrayList<>();
            this.edgeInputStructs = new ArrayList<>();
        }
    }
}
