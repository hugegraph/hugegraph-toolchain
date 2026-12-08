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

package org.apache.hugegraph.loader.test.unit;

import java.io.BufferedWriter;
import java.io.File;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.io.OutputStreamWriter;
import java.io.UncheckedIOException;
import java.io.StringWriter;
import java.lang.reflect.Constructor;
import java.lang.reflect.Field;
import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Method;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.nio.file.AccessDeniedException;
import java.nio.file.Files;
import java.nio.file.attribute.FileTime;
import java.nio.file.Path;
import java.nio.file.attribute.PosixFilePermission;
import java.nio.file.attribute.PosixFilePermissions;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.HashMap;
import java.util.IdentityHashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.Supplier;
import java.util.zip.GZIPInputStream;
import java.util.zip.GZIPOutputStream;

import org.apache.hadoop.conf.Configuration;
import org.apache.hadoop.hive.ql.io.orc.OrcFile;
import org.apache.hadoop.hive.ql.io.orc.Writer;
import org.apache.hadoop.hive.serde2.typeinfo.TypeInfoUtils;
import org.apache.hugegraph.driver.GraphsManager;
import org.apache.hugegraph.driver.HugeClient;
import org.apache.hugegraph.driver.HugeClientBuilder;
import org.apache.hugegraph.exception.ServerException;
import org.apache.hugegraph.exception.InvalidResponseException;
import org.apache.hugegraph.loader.HugeGraphLoader;
import org.apache.hugegraph.loader.HugeGraphLoader.InputTaskItem;
import org.apache.hugegraph.loader.builder.SchemaCache;
import org.apache.hugegraph.loader.constant.Constants;
import org.apache.hugegraph.loader.constant.ElemType;
import org.apache.hugegraph.loader.exception.InitException;
import org.apache.hugegraph.loader.exception.InsertException;
import org.apache.hugegraph.loader.exception.LoadException;
import org.apache.hugegraph.loader.exception.ParseException;
import org.apache.hugegraph.loader.executor.LoadContext;
import org.apache.hugegraph.loader.executor.LoadOptions;
import org.apache.hugegraph.loader.failure.FailLogger;
import org.apache.hugegraph.loader.failure.FailWriter;
import org.apache.hugegraph.loader.mapping.InputStruct;
import org.apache.hugegraph.loader.mapping.LoadMapping;
import org.apache.hugegraph.loader.mapping.VertexMapping;
import org.apache.hugegraph.loader.metrics.LoadSummary;
import org.apache.hugegraph.loader.progress.IncrementalRunGuard;
import org.apache.hugegraph.loader.progress.InputProgress;
import org.apache.hugegraph.loader.progress.LoadProgress;
import org.apache.hugegraph.loader.reader.AbstractReader;
import org.apache.hugegraph.loader.reader.hdfs.HDFSFileReader;
import org.apache.hugegraph.loader.reader.jdbc.JDBCFetcher;
import org.apache.hugegraph.loader.reader.jdbc.JDBCReader;
import org.apache.hugegraph.loader.reader.line.Line;
import org.apache.hugegraph.loader.source.file.Compression;
import org.apache.hugegraph.loader.source.file.FileSource;
import org.apache.hugegraph.loader.source.graph.GraphSource;
import org.apache.hugegraph.loader.source.jdbc.JDBCSource;
import org.apache.hugegraph.loader.source.kafka.KafkaSource;
import org.apache.hugegraph.structure.LoadingModeOwner;
import org.apache.hugegraph.structure.constant.GraphMode;
import org.apache.hugegraph.util.JsonUtil;
import org.apache.log4j.AppenderSkeleton;
import org.apache.log4j.Level;
import org.apache.log4j.Logger;
import org.apache.log4j.spi.LoggingEvent;
import org.apache.hugegraph.testutil.Assert;
import org.apache.parquet.example.data.Group;
import org.apache.parquet.example.data.simple.SimpleGroupFactory;
import org.apache.parquet.hadoop.ParquetWriter;
import org.apache.parquet.hadoop.example.ExampleParquetWriter;
import org.apache.parquet.hadoop.metadata.CompressionCodecName;
import org.apache.parquet.schema.MessageType;
import org.apache.parquet.schema.MessageTypeParser;
import org.junit.Assume;
import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;

import com.sun.net.httpserver.HttpServer;

import okhttp3.OkHttpClient;

public class LoadContextTest {

    @Rule
    public TemporaryFolder folder = new TemporaryFolder();

    @Test
    public void testUnboundedCustomJdbcSqlFailsBeforeOpeningGraphOrSource() throws Exception {
        Path file = this.folder.newFile("custom-jdbc.json").toPath();
        Files.writeString(file, JsonUtil.toJson(Map.of("version", "2.0", "structs", List.of(unsupportedJdbc()))));
        LoadMapping mapping = LoadMapping.of(file.toString());
        LoadOptions options = new LoadOptions();
        options.file = file.toString();
        options.clearAllData = true;
        HttpServer graph = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        AtomicInteger requests = new AtomicInteger();
        graph.createContext("/", exchange -> {
            requests.incrementAndGet();
            exchange.sendResponseHeaders(503, -1);
            exchange.close();
        });
        graph.start();
        try {
            options.host = "127.0.0.1";
            options.port = graph.getAddress().getPort();
            options.timeout = 2;
            Throwable loader = Assert.assertThrows(LoadException.class, () -> new HugeGraphLoader(options, mapping));
            Assert.assertTrue(loader.getMessage().contains("JDBC custom_sql is not supported"));
            Assert.assertEquals(0, requests.get());

            JDBCSource source = (JDBCSource) mapping.structs().get(0).input();
            Throwable reader = Assert.assertThrows(LoadException.class, () -> new JDBCReader(source));
            Assert.assertEquals(loader.getMessage(), reader.getMessage());
            Throwable fetcher = Assert.assertThrows(LoadException.class, () -> new JDBCFetcher(source));
            Assert.assertEquals(loader.getMessage(), fetcher.getMessage());
        } finally {
            graph.stop(0);
        }
    }

    @Test
    public void testFileRangeSkipsLeadingAndTrailingUnsupportedJdbcSources() throws Exception {
        Path source = this.folder.newFile("only.csv").toPath();
        Files.writeString(source, "id\ninside\n");
        for (boolean jdbcFirst : List.of(true, false)) {
            try (ModeServer server = new ModeServer()) {
                Path file = this.folder.newFile("excluded-jdbc-" + jdbcFirst + ".json").toPath();
                List<Map<String, Object>> sources = jdbcFirst ? List.of(unsupportedJdbc(), localCsv(source)) :
                                                    List.of(localCsv(source), unsupportedJdbc());
                Files.writeString(file, JsonUtil.toJson(Map.of("version", "2.0", "structs", sources)));
                LoadOptions options = finiteFileOptions(server, file);
                if (jdbcFirst) {
                    options.startFile = 1;
                } else {
                    options.endFile = 1;
                }
                this.loadFile(options);
                Assert.assertEquals(List.of("inside"), List.copyOf(server.submittedVertexIds));
            }
        }
    }

    @Test
    public void testFileRangeRejectsSelectedUnsupportedJdbcBeforeGraphWrites() throws Exception {
        Path source = this.folder.newFile("preceding.csv").toPath();
        Files.writeString(source, "id\ninside\n");
        for (boolean checkVertex : List.of(false, true)) {
            try (ModeServer server = new ModeServer()) {
                Path file = this.folder.newFile("selected-jdbc-" + checkVertex + ".json").toPath();
                Map<String, Object> jdbc = checkVertex ?
                                           Map.of("id", "jdbc", "input", unsupportedJdbc().get("input"),
                                                  "edges", List.of(Map.of(
                                                          "label", "knows", "source", List.of("src"),
                                                          "target", List.of("dst")))) : unsupportedJdbc();
                Files.writeString(file, JsonUtil.toJson(Map.of("version", "2.0", "structs",
                                                              List.of(localCsv(source), jdbc))));
                LoadOptions options = finiteFileOptions(server, file);
                options.checkVertex = checkVertex;
                // Each phase counts files independently; the edge-only JDBC is slot zero.
                options.startFile = checkVertex ? 0 : 1;
                options.endFile = checkVertex ? 1 : 2;
                options.clearAllData = true;
                HugeGraphLoader loader = new HugeGraphLoader(options, LoadMapping.of(options.file));
                try {
                    Throwable error = Assert.assertThrows(LoadException.class, loader::load);
                    Assert.assertTrue(error.getMessage().contains("JDBC custom_sql is not supported"));
                    Assert.assertEquals(0, server.modeWrites);
                    Assert.assertEquals(0, server.ownerWrites);
                    Assert.assertTrue(server.submittedVertexIds.isEmpty());
                    Assert.assertTrue(server.submittedEdgeIds.isEmpty());
                } finally {
                    loader.shutdown();
                }
            }
        }
    }

    @Test
    public void testFailureModeReplaysLocalRowsWithoutOpeningTheirJdbcSource() throws Exception {
        try (ModeServer server = new ModeServer()) {
            Path file = this.folder.newFile("jdbc-replay.json").toPath();
            Files.writeString(file, JsonUtil.toJson(Map.of("version", "2.0", "structs", List.of(unsupportedJdbc()))));
            Path replay = Files.createDirectories(file.resolveSibling("jdbc-replay").resolve("failure-data"));
            Files.writeString(replay.resolve("jdbc.header"), "[\"id\"]");
            Files.writeString(replay.resolve("jdbc.error"), "retry\n");

            LoadOptions options = finiteFileOptions(server, file);
            options.failureMode = true;
            options.incrementalMode = false;
            this.loadFile(options);
            Assert.assertEquals(List.of("retry"), List.copyOf(server.submittedVertexIds));
        }
    }

    private static Map<String, Object> unsupportedJdbc() {
        return Map.of("id", "jdbc", "input",
                      Map.of("type", "JDBC", "vendor", "ORACLE", "url", "jdbc:fixture:", "database", "unused",
                             "driver", "fixture.MissingDriver", "username", "fixture", "password", "",
                             "table", "people", "custom_sql", "SELECT id FROM people WHERE id = 'inside'"),
                      "vertices", List.of(Map.of("label", "person", "id", "id")));
    }

    private static Map<String, Object> localCsv(Path source) {
        return Map.of("id", "csv", "input", Map.of("type", "FILE", "path", source.toString()),
                      "vertices", List.of(Map.of("label", "person", "id", "id")));
    }

    @Test
    public void testOfflineContextDoesNotCreateClientsOrSaveProgress() throws IOException {
        LoadOptions options = new LoadOptions();
        options.host = null;
        options.direct = true;
        options.file = this.folder.newFile("offline.json").getAbsolutePath();
        SchemaCache schemaCache = new SchemaCache(Collections.emptyList(),
                                                  Collections.emptyList(),
                                                  Collections.emptyList());
        LoadContext context = LoadContext.forOffline(options, schemaCache);
        Assert.assertSame(schemaCache, context.schemaCache());
        Assert.assertNull(context.client());
        Assert.assertNull(context.indirectClient());
        Assert.assertNotNull(context.filterGroup());
        context.close();
        context.close();
        Assert.assertTrue(context.closed());
        Assert.assertFalse(new File(LoadProgress.format(options, context.timestamp())).exists());
    }

    @Test
    public void testReadLimitStopPreservesSuccess() throws Exception {
        LoadContext context = this.readLimitContext();
        context.stopLoadingAtReadLimit();
        Assert.assertTrue(context.stopped());
        Assert.assertTrue(context.stoppedAtReadLimit());
        Assert.assertTrue(context.noError());
        context.throwIfFailed();
        context.stopLoading();
        Assert.assertTrue(context.stopped());
        Assert.assertFalse(context.stoppedAtReadLimit());
        Assert.assertTrue(context.noError());
    }

    @Test
    public void testErrorsOverrideReadLimitStop() throws Exception {
        LoadContext context = this.readLimitContext();
        context.stopLoadingAtReadLimit();
        context.occurredError();
        Assert.assertTrue(context.stopped());
        Assert.assertFalse(context.stoppedAtReadLimit());
        Assert.assertFalse(context.noError());
        context.stopLoadingAtReadLimit();
        Assert.assertFalse(context.stoppedAtReadLimit());
    }

    @Test
    public void testReadLimitDoesNotOverrideEarlierErrorOrStop() throws Exception {
        LoadContext context = this.readLimitContext();
        context.occurredError();
        Assert.assertFalse(context.stopped());
        context.stopLoadingAtReadLimit();
        Assert.assertTrue(context.stopped());
        Assert.assertFalse(context.stoppedAtReadLimit());
        Assert.assertFalse(context.noError());

        LoadContext stopped = this.readLimitContext();
        stopped.stopLoading();
        stopped.stopLoadingAtReadLimit();
        Assert.assertFalse(stopped.stoppedAtReadLimit());
    }

    private LoadContext readLimitContext() throws IOException {
        LoadOptions options = new LoadOptions();
        options.file = this.folder.newFile().getAbsolutePath();
        return LoadContext.forOffline(options, new SchemaCache(Collections.emptyList(),
                                                               Collections.emptyList(),
                                                               Collections.emptyList()));
    }

    @Test
    public void testCloseDistinctClientsOnce() throws Exception {
        RecordingClient client = allocate(RecordingClient.class);
        RecordingClient indirect = allocate(RecordingClient.class);
        LoadContext context = this.context(client, indirect);
        context.close();
        context.close();
        Assert.assertEquals(1, client.closeCalls);
        Assert.assertEquals(1, indirect.closeCalls);
        Assert.assertTrue(context.closed());
    }

    @Test
    public void testCloseSharedClientOnce() throws Exception {
        RecordingClient client = allocate(RecordingClient.class);
        LoadContext context = this.context(client, client);
        context.close();
        context.close();
        Assert.assertEquals(1, client.closeCalls);
    }

    @Test
    public void testCloseIndirectClientWhenPrimaryCloseFails() throws Exception {
        RecordingClient client = allocate(RecordingClient.class);
        RecordingClient indirect = allocate(RecordingClient.class);
        client.closeFailure = "Primary close failed";
        LoadContext context = this.context(client, indirect);
        try {
            context.close();
            Assert.fail("Expected primary close failure");
        } catch (IllegalStateException expected) {
            Assert.assertEquals("Primary close failed", expected.getMessage());
            Assert.assertEquals(0, expected.getSuppressed().length);
        }
        assertClosedWithoutRetrying(context, client, indirect);
    }

    @Test
    public void testCloseRemainsClosedWhenSecondaryCloseFails() throws Exception {
        RecordingClient client = allocate(RecordingClient.class);
        RecordingClient indirect = allocate(RecordingClient.class);
        indirect.closeFailure = "Indirect close failed";
        LoadContext context = this.context(client, indirect);
        try {
            context.close();
            Assert.fail("Expected indirect close failure");
        } catch (IllegalStateException expected) {
            Assert.assertEquals("Indirect close failed", expected.getMessage());
            Assert.assertEquals(0, expected.getSuppressed().length);
        }
        assertClosedWithoutRetrying(context, client, indirect);
    }

    @Test
    public void testPreservePrimaryFailureWhenBothClosesFail() throws Exception {
        RecordingClient client = allocate(RecordingClient.class);
        RecordingClient indirect = allocate(RecordingClient.class);
        client.closeFailure = "Primary close failed";
        indirect.closeFailure = "Indirect close failed";
        LoadContext context = this.context(client, indirect);
        try {
            context.close();
            Assert.fail("Expected primary close failure");
        } catch (IllegalStateException expected) {
            Assert.assertEquals("Primary close failed", expected.getMessage());
            Assert.assertEquals(1, expected.getSuppressed().length);
            Assert.assertEquals("Indirect close failed", expected.getSuppressed()[0].getMessage());
        }
        assertClosedWithoutRetrying(context, client, indirect);
    }

    @Test
    public void testLoggerFailureClosesClientsWithoutSavingProgress() throws Exception {
        RecordingClient client = allocate(RecordingClient.class);
        RecordingClient indirect = allocate(RecordingClient.class);
        client.closeFailure = "Primary close failed";
        indirect.closeFailure = "Indirect close failed";
        LoadContext context = this.context(client, indirect);
        FileSource source = new FileSource();
        source.header(new String[]{"name"});
        InputStruct struct = new InputStruct(null, null);
        struct.id("broken");
        struct.input(source);
        FailLogger logger = allocate(FailLogger.class);
        set(logger, "struct", struct);
        set(logger, "file", this.folder.newFile("broken.error"));
        // A directory at the header's file path makes the actual header write fail.
        this.folder.newFolder("broken.header");
        HashMap<String, FailLogger> loggers = new HashMap<>();
        loggers.put("broken", logger);
        set(context, "loggers", loggers);
        try {
            context.close();
            Assert.fail("Expected failure logger close failure");
        } catch (LoadException expected) {
            Assert.assertTrue(expected.getMessage().contains("Failed to write header"));
            Assert.assertTrue(expected.getCause() instanceof IOException);
            Assert.assertEquals(2, expected.getSuppressed().length);
            Assert.assertEquals("Primary close failed", expected.getSuppressed()[0].getMessage());
            Assert.assertEquals("Indirect close failed", expected.getSuppressed()[1].getMessage());
        }
        Assert.assertTrue(context.closed());
        context.close();
        Assert.assertEquals(1, client.closeCalls);
        Assert.assertEquals(1, indirect.closeCalls);
        Assert.assertEquals(0L, context.newProgress().vertexLoaded());
        Assert.assertEquals(0L, context.newProgress().edgeLoaded());
        Assert.assertFalse(new File(LoadProgress.format(context.options(), "test")).exists());
    }

    @Test
    public void testProgressFailureStillClosesBothClients() throws Exception {
        RecordingClient client = allocate(RecordingClient.class);
        RecordingClient indirect = allocate(RecordingClient.class);
        client.closeFailure = "Primary close failed";
        indirect.closeFailure = "Indirect close failed";
        LoadContext context = this.context(client, indirect);
        context.options().file = "invalid-mapping-suffix";
        try {
            context.close();
            Assert.fail("Expected invalid mapping filename");
        } catch (IllegalArgumentException expected) {
            Assert.assertTrue(expected.getMessage().contains("mapping description file name"));
            Assert.assertEquals(2, expected.getSuppressed().length);
            Assert.assertEquals("Primary close failed", expected.getSuppressed()[0].getMessage());
            Assert.assertEquals("Indirect close failed", expected.getSuppressed()[1].getMessage());
        }
        assertClosedWithoutRetrying(context, client, indirect);
    }

    @Test
    public void testProgressWriteFailureIsReportedAndClosesClients() throws Exception {
        RecordingClient client = allocate(RecordingClient.class);
        RecordingClient indirect = allocate(RecordingClient.class);
        LoadContext context = this.context(client, indirect);
        File progress = new File(LoadProgress.format(context.options(), "test"));
        Assert.assertTrue(progress.mkdirs());
        try {
            context.close();
            Assert.fail("Expected progress write failure");
        } catch (LoadException expected) {
            Assert.assertTrue(expected.getMessage().contains("Failed to write load progress"));
            Assert.assertTrue(expected.getCause() instanceof IOException);
        }
        assertClosedWithoutRetrying(context, client, indirect);
    }

    @Test
    public void testCloseAttemptsEveryFailureLoggerAndPreservesErrors() throws Exception {
        RecordingClient client = allocate(RecordingClient.class);
        RecordingClient indirect = allocate(RecordingClient.class);
        client.closeFailure = "Primary close failed";
        indirect.closeFailure = "Indirect close failed";
        LoadContext context = this.context(client, indirect);
        InputStruct struct = new InputStruct(null, null);
        struct.id("healthy");
        struct.input(new FileSource());
        FailLogger healthy = new FailLogger(context, struct);
        healthy.write(new InsertException("recover-me", "insert failed"));
        File healthyFile = new File(context.options().file.replace(".json", ""),
                                    "failure-data/healthy.error");
        Assert.assertEquals(0L, healthyFile.length());
        LinkedHashMap<String, FailLogger> loggers = new LinkedHashMap<>();
        loggers.put("first", this.loggerWithCloseFailure("first"));
        loggers.put("second", this.loggerWithCloseFailure("second"));
        loggers.put("healthy", healthy);
        set(context, "loggers", loggers);
        try {
            context.close();
            Assert.fail("Expected failure logger close errors");
        } catch (LoadException expected) {
            Assert.assertTrue("Healthy failure data must be flushed",
                              Files.readAllLines(healthyFile.toPath()).contains("recover-me"));
            Assert.assertEquals("first close failed", expected.getCause().getMessage());
            Assert.assertEquals(3, expected.getSuppressed().length);
            Assert.assertEquals("second close failed", expected.getSuppressed()[0].getCause().getMessage());
            Assert.assertEquals("Primary close failed", expected.getSuppressed()[1].getMessage());
            Assert.assertEquals("Indirect close failed", expected.getSuppressed()[2].getMessage());
        }
        Assert.assertTrue(Files.readAllLines(healthyFile.toPath()).contains("recover-me"));
        Assert.assertEquals(1, client.closeCalls);
        Assert.assertEquals(1, indirect.closeCalls);
        Assert.assertFalse(context.noError());
        Assert.assertFalse(new File(LoadProgress.format(context.options(), "test")).exists());
    }

    private FailLogger loggerWithCloseFailure(String name) throws Exception {
        File file = this.folder.newFile(name + ".error");
        BufferedWriter buffer = new BufferedWriter(new OutputStreamWriter(new FileOutputStream(file) {
            @Override
            public void close() throws IOException {
                super.close();
                throw new IOException(name + " close failed");
            }
        }, StandardCharsets.UTF_8));
        FailWriter writer = allocate(FailWriter.class);
        set(writer, "file", file);
        set(writer, "writer", buffer);
        writer.write(new InsertException(name + "-raw", "insert failed"));
        InputStruct struct = new InputStruct(null, null);
        struct.input(new FileSource());
        FailLogger logger = allocate(FailLogger.class);
        set(logger, "struct", struct);
        set(logger, "file", file);
        set(logger, "writer", writer);
        return logger;
    }

    @Test
    public void testFailureLogFlushErrorPreventsProgress() throws Exception {
        RecordingClient client = allocate(RecordingClient.class);
        LoadContext context = this.context(client, client);
        FileSource source = new FileSource();
        InputStruct struct = new InputStruct(null, null);
        struct.input(source);
        File file = this.folder.newFile("flush.error");
        FailWriter writer = allocate(FailWriter.class);
        set(writer, "file", file);
        set(writer, "writer", new BufferedWriter(new StringWriter()) {
            @Override
            public void close() throws IOException {
                throw new IOException("Failure data flush failed");
            }
        });
        FailLogger logger = allocate(FailLogger.class);
        set(logger, "struct", struct);
        set(logger, "file", file);
        set(logger, "writer", writer);
        HashMap<String, FailLogger> loggers = new HashMap<>();
        loggers.put("flush", logger);
        set(context, "loggers", loggers);
        try {
            context.close();
            Assert.fail("Expected failure data flush error");
        } catch (LoadException expected) {
            Assert.assertTrue(expected.getCause() instanceof IOException);
        }
        Assert.assertFalse(context.noError());
        Assert.assertEquals(1, client.closeCalls);
        Assert.assertFalse(new File(LoadProgress.format(context.options(), "test")).exists());
    }

    @Test
    public void testParseFailureKeepsOriginalExceptionAndPreventsProgress() throws Exception {
        RecordingClient client = allocate(RecordingClient.class);
        RecordingClient indirect = allocate(RecordingClient.class);
        LoadContext context = this.context(client, indirect);
        ParseException failure = new ParseException("invalid-row", "original parse error");
        context.failLoading(failure);
        context.failLoading(new LoadException("later failure"));
        try {
            context.throwIfFailed();
            Assert.fail("Expected original parse failure");
        } catch (ParseException expected) {
            Assert.assertSame(failure, expected);
        }
        try {
            context.close();
            Assert.fail("Expected original parse failure during close");
        } catch (ParseException expected) {
            Assert.assertSame(failure, expected);
            Assert.assertEquals("original parse error", expected.getMessage());
        }
        Assert.assertFalse(context.noError());
        Assert.assertTrue(context.stopped());
        Assert.assertTrue(context.closed());
        Assert.assertEquals(1, client.closeCalls);
        Assert.assertEquals(1, indirect.closeCalls);
        Assert.assertEquals(0L, context.newProgress().vertexLoaded());
        Assert.assertFalse(new File(LoadProgress.format(context.options(), "test")).exists());
    }

    @Test
    public void testUnrecoverableWorkerErrorPreventsProgressAndClosesClients() throws Exception {
        RecordingClient client = allocate(RecordingClient.class);
        RecordingClient indirect = allocate(RecordingClient.class);
        LoadContext context = this.context(client, indirect);
        IOException failure = new IOException("failure data unavailable");
        context.failLoading(failure);
        try {
            context.close();
            Assert.fail("Expected worker failure");
        } catch (LoadException expected) {
            Assert.assertSame(failure, expected.getCause());
        }
        Assert.assertFalse(context.noError());
        Assert.assertTrue(context.closed());
        Assert.assertEquals(1, client.closeCalls);
        Assert.assertEquals(1, indirect.closeCalls);
        Assert.assertEquals(0L, context.newProgress().vertexLoaded());
        Assert.assertFalse(new File(LoadProgress.format(context.options(), "test")).exists());
    }

    @Test
    public void testMixedSourceStartupDoesNotClearAnotherLoadingMode() throws Exception {
        try (ModeServer server = new ModeServer(); HugeClient client = server.client()) {
            LoadContext context = this.context(client, client);
            InputStruct graph = new InputStruct(null, null);
            graph.input(new GraphSource());
            InputStruct file = new InputStruct(null, null);
            file.input(new FileSource());
            HugeGraphLoader loader = loader(context, graph, file);
            try {
                loader.load();
                Assert.fail("Expected mixed Graph and File startup failure");
            } catch (LoadException expected) {
                Assert.assertEquals("All inputs must be of Graph Type", expected.getMessage());
            }
            try {
                loader.shutdown();
                Assert.fail("Expected the original startup failure during close");
            } catch (LoadException expected) {
                Assert.assertEquals("All inputs must be of Graph Type", expected.getMessage());
            }
            loader.shutdown();
            Assert.assertTrue(context.closed());
            Assert.assertEquals(GraphMode.LOADING, server.mode);
            Assert.assertEquals(0, server.modeReads);
            Assert.assertEquals(0, server.modeWrites);
        }
    }

    @Test
    public void testSkippedKafkaInputDoesNotBlockGraphRestore() throws Exception {
        try (ModeServer server = new ModeServer(); HugeClient client = server.client()) {
            LoadContext context = this.context(client, client);
            InputStruct graph = new InputStruct(null, null);
            graph.input(new GraphSource());
            InputStruct kafka = new InputStruct(null, null);
            kafka.input(new KafkaSource());
            VertexMapping skipped = new VertexMapping("id", false);
            skipped.skip(true);
            kafka.vertices().add(skipped);
            HugeGraphLoader loader = loader(context, graph, kafka);
            server.failure = "Stop after the restore request";

            Throwable failure = Assert.assertThrows(RuntimeException.class, loader::load);

            Assert.assertEquals(1, server.modeWrites);
            Assert.assertTrue(failure.getMessage().contains("Stop after the restore request"));
            Assert.assertThrows(RuntimeException.class, loader::shutdown);
        }
    }

    @Test
    public void testAllSkippedKafkaInputsDoNotSwitchGraphMode() throws Exception {
        try (ModeServer server = new ModeServer()) {
            VertexMapping skipped = new VertexMapping("id", false);
            skipped.skip(true);
            InputStruct kafka = new InputStruct(List.of(skipped), null);
            kafka.id("skip-kafka");
            kafka.input(new KafkaSource());
            LoadOptions options = finiteFileOptions(server, this.folder.newFile("skipped.json").toPath());
            options.dryRun = true;
            HugeGraphLoader loader = new HugeGraphLoader(options, new LoadMapping(List.of(kafka)));
            try {
                Assert.assertTrue(loader.load());
            } finally {
                loader.shutdown();
            }

            Assert.assertEquals(0, server.modeWrites);
            Assert.assertEquals(GraphMode.LOADING, server.mode);
        }
    }

    @Test
    public void testFailedLoadingModeSetDoesNotClearAnotherLoadingMode() throws Exception {
        try (ModeServer server = new ModeServer(); HugeClient client = server.client()) {
            LoadContext context = this.context(client, client);
            server.failure = "Mode change denied";
            try {
                context.setLoadingMode();
                Assert.fail("Expected mode set failure");
            } catch (ServerException expected) {
                Assert.assertEquals("Mode change denied", expected.getMessage());
            }
            server.failure = null;
            context.unsetLoadingMode();
            Assert.assertEquals(GraphMode.LOADING, server.mode);
            Assert.assertEquals(0, server.modeReads);
            Assert.assertEquals(1, server.modeWrites);
        }
    }

    @Test
    public void testUnsupportedLoadingModeDoesNotAcquireCleanup() throws Exception {
        try (ModeServer server = new ModeServer(); HugeClient client = server.client()) {
            LoadContext context = this.context(client, client);
            server.failure = "Can not deserialize value of type GraphMode";
            context.setLoadingMode();
            server.failure = null;
            context.unsetLoadingMode();
            Assert.assertEquals(GraphMode.LOADING, server.mode);
            Assert.assertEquals(0, server.modeReads);
            Assert.assertEquals(1, server.modeWrites);
        }
    }

    @Test
    public void testSuccessfulLoadingModeCleanupRunsOnce() throws Exception {
        try (ModeServer server = new ModeServer(); HugeClient client = server.client()) {
            LoadContext context = this.context(client, client);
            server.mode = GraphMode.NONE;
            context.setLoadingMode();
            Assert.assertEquals(GraphMode.LOADING, server.mode);
            context.unsetLoadingMode();
            Assert.assertEquals(GraphMode.NONE, server.mode);
            // Another Loader starts after this context has finished cleanup.
            server.mode = GraphMode.LOADING;
            context.unsetLoadingMode();
            Assert.assertEquals(GraphMode.LOADING, server.mode);
            Assert.assertEquals(1, server.modeReads);
            Assert.assertEquals(2, server.modeWrites);
        }
    }

    @Test
    public void testLoadingCleanupPreservesOtherMode() throws Exception {
        try (ModeServer server = new ModeServer(); HugeClient client = server.client()) {
            LoadContext context = this.context(client, client);
            context.setLoadingMode();
            server.mode = GraphMode.RESTORING;
            context.unsetLoadingMode();
            Assert.assertEquals(GraphMode.RESTORING, server.mode);
            server.mode = GraphMode.LOADING;
            context.unsetLoadingMode();
            Assert.assertEquals(GraphMode.LOADING, server.mode);
            Assert.assertEquals(1, server.modeReads);
            Assert.assertEquals(1, server.modeWrites);
        }
    }

    @Test
    public void testRestoreModeDoesNotAcquireLoadingCleanup() throws Exception {
        try (ModeServer server = new ModeServer(); HugeClient client = server.client()) {
            LoadContext context = this.context(client, client);
            context.setRestoreMode();
            Assert.assertEquals(GraphMode.RESTORING, server.mode);
            server.mode = GraphMode.LOADING;
            context.unsetLoadingMode();
            Assert.assertEquals(GraphMode.LOADING, server.mode);
            Assert.assertEquals(0, server.modeReads);
            Assert.assertEquals(1, server.modeWrites);
        }
    }

    @Test
    public void testClonedContextDoesNotInheritLoadingCleanup() throws Exception {
        try (ModeServer server = new ModeServer(); HugeClient client = server.client()) {
            LoadContext context = this.context(client, client);
            context.setLoadingMode();
            LoadContext cloned = (LoadContext) context.clone();
            cloned.unsetLoadingMode();
            Assert.assertEquals(GraphMode.LOADING, server.mode);
            Assert.assertEquals(0, server.modeReads);
            Assert.assertEquals(1, server.modeWrites);
            context.unsetLoadingMode();
            Assert.assertEquals(GraphMode.NONE, server.mode);
        }
    }

    @Test
    public void testCleanupReadFailureCanBeRetried() throws Exception {
        this.assertCleanupFailureCanBeRetried(true);
    }

    @Test
    public void testCleanupWriteFailureCanBeRetried() throws Exception {
        this.assertCleanupFailureCanBeRetried(false);
    }

    private void assertCleanupFailureCanBeRetried(boolean readFailure) throws Exception {
        try (ModeServer server = new ModeServer(); HugeClient client = server.client()) {
            LoadContext context = this.context(client, client);
            context.setLoadingMode();
            if (readFailure) {
                server.readFailure = "Cleanup read denied";
            } else {
                server.failure = "Cleanup write denied";
            }
            try {
                context.unsetLoadingMode();
                Assert.fail("Expected cleanup failure");
            } catch (LoadException expected) {
                Assert.assertTrue(expected.getCause() instanceof ServerException);
            }
            Assert.assertEquals(GraphMode.LOADING, server.mode);
            server.readFailure = null;
            server.failure = null;
            context.unsetLoadingMode();
            Assert.assertEquals(GraphMode.NONE, server.mode);
            Assert.assertEquals(2, server.modeReads);
            Assert.assertEquals(readFailure ? 2 : 3, server.modeWrites);
            // A completed retry must not acquire cleanup of a subsequent import.
            server.mode = GraphMode.LOADING;
            context.unsetLoadingMode();
            Assert.assertEquals(GraphMode.LOADING, server.mode);
            Assert.assertEquals(2, server.modeReads);
            Assert.assertEquals(readFailure ? 2 : 3, server.modeWrites);
        }
    }

    @Test
    public void testUnconfirmedModeSetPreservesModeAndStartupFailure() throws Exception {
        Logger logger = Logger.getLogger(LoadContext.class.getName());
        CapturingAppender appender = new CapturingAppender();
        appender.setThreshold(Level.ERROR);
        logger.addAppender(appender);
        try (ModeServer server = new ModeServer(); HugeClient client = server.client()) {
            LoadContext context = this.context(client, client);
            InputStruct file = new InputStruct(null, null);
            file.input(new FileSource());
            HugeGraphLoader loader = loader(context, file);
            server.mode = GraphMode.NONE;
            server.dropModeResponse = true;
            IOException failure = null;
            try {
                loader.load();
                Assert.fail("Expected failure after the mode change was applied");
            } catch (RuntimeException expected) {
                Assert.assertTrue(expected.getCause() instanceof IOException);
                failure = (IOException) expected.getCause();
            }
            Assert.assertNotNull(failure);
            Assert.assertTrue(appender.contains("graph 'hugegraph'"));
            Assert.assertTrue(appender.contains("may still be in LOADING mode"));
            Assert.assertTrue(appender.contains("no imports are active"));
            Assert.assertTrue(appender.contains("manually reset it to NONE"));
            Assert.assertEquals(GraphMode.LOADING, server.mode);
            int writes = server.modeWrites;
            Assert.assertTrue(writes > 0);
            server.dropModeResponse = false;
            try {
                loader.shutdown();
                Assert.fail("Expected the original unconfirmed mode change failure");
            } catch (LoadException expected) {
                Assert.assertSame(failure, expected.getCause());
            }
            loader.shutdown();
            Assert.assertTrue(context.closed());
            Assert.assertEquals(GraphMode.LOADING, server.mode);
            Assert.assertEquals(0, server.modeReads);
            Assert.assertEquals(writes, server.modeWrites);
        } finally {
            logger.removeAppender(appender);
        }
    }

    @Test
    public void testShutdownPreservesOwnerRequestWithoutLeakingToken() throws Exception {
        try (ModeServer server = new ModeServer(); HugeClient client = server.client()) {
            server.enableOwnership();
            server.dropOwnerReply = true;
            LoadContext context = this.context(client, client);
            InputStruct input = new InputStruct(null, null);
            input.input(new FileSource());
            HugeGraphLoader loader = loader(context, input);
            RuntimeException loading = (RuntimeException) Assert.assertThrows(RuntimeException.class, loader::load);
            Map<String, Object> acquired = new HashMap<>(server.lastOwner);
            String identity = acquired.get("instance") + "/" + acquired.get("epoch");
            LoadException shutdown = (LoadException) Assert.assertThrows(LoadException.class, loader::shutdown);
            Assert.assertTrue(shutdown.getMessage().contains("Failed to release LOADING owner " + identity));
            Assert.assertFalse(shutdown.getMessage().contains((String) acquired.get("token")));
            Assert.assertEquals(1, shutdown.getSuppressed().length);
            Assert.assertSame(loading.getCause(), shutdown.getSuppressed()[0].getCause());
            Assert.assertTrue(shutdown.getCause() instanceof IOException);
            Assert.assertEquals("release", server.lastOwner.remove("action"));
            acquired.remove("action");
            Assert.assertEquals(acquired, server.lastOwner);
            Assert.assertTrue(context.closed());
            int writes = server.ownerWrites;
            loader.shutdown();
            Assert.assertEquals(writes, server.ownerWrites);
            Assert.assertEquals(0, server.modeWrites);
        }
    }

    @Test
    public void testShutdownPreservesReleaseFailureWhenLoggerCloseFails() throws Exception {
        try (ModeServer server = new ModeServer(); HugeClient client = server.client()) {
            server.enableOwnership();
            LoadContext context = this.context(client, client);
            context.setLoadingMode();
            String identity = server.lastOwner.get("instance") + "/" + server.lastOwner.get("epoch");
            FileSource source = new FileSource();
            source.header(new String[]{"name"});
            InputStruct input = new InputStruct(null, null);
            input.input(source);
            input.id("broken");
            FailLogger logger = allocate(FailLogger.class);
            set(logger, "struct", input);
            set(logger, "file", this.folder.newFile("broken.error"));
            this.folder.newFolder("broken.header");
            set(context, "loggers", Map.of("broken", logger));
            server.dropOwnerReply = true;
            LoadException shutdown = (LoadException) Assert.assertThrows(LoadException.class,
                    loader(context, input)::shutdown);
            Assert.assertTrue(shutdown.getMessage().contains("Failed to release LOADING owner " + identity));
            Assert.assertEquals(1, shutdown.getSuppressed().length);
            Assert.assertTrue(shutdown.getSuppressed()[0].getMessage().contains("Failed to write header"));
            Assert.assertTrue(context.closed());
        }
    }

    @Test
    public void testShutdownReportsCloseFailureAfterSuccessfulRelease() throws Exception {
        try (ModeServer server = new ModeServer(); HugeClient client = server.client()) {
            server.enableOwnership();
            LoadContext context = this.context(client, client);
            context.setLoadingMode();
            RuntimeException loading = new IllegalStateException("original loading failure");
            context.failLoading(loading);
            HugeGraphLoader loader = loader(context);
            Assert.assertSame(loading, Assert.assertThrows(RuntimeException.class, loader::shutdown));
            Assert.assertEquals(0, loading.getSuppressed().length);
            Assert.assertTrue(context.closed());
            loader.shutdown();
            Assert.assertEquals(2, server.ownerWrites);
        }
    }

    @Test
    public void testCapabilityFailuresDoNotFallBackToLegacyMode() throws Exception {
        try (ModeServer server = new ModeServer(); HugeClient client = server.client()) {
            for (int status : new int[]{403, 404, 500}) {
                server.ownerStatus = status;
                server.ownerCapability = "{\"exception\":\"class jakarta.ws.rs.NotFoundException\"," +
                                         "\"message\":\"Graph does not exist\"}";
                LoadContext context = this.context(client, client);
                Assert.assertThrows(ServerException.class, context::setLoadingMode);
                context.unsetLoadingMode();
            }
            server.ownerStatus = 200;
            server.ownerCapability = "{}";
            LoadContext invalid = this.context(client, client);
            Assert.assertThrows(InvalidResponseException.class, invalid::setLoadingMode);
            server.dropCapabilityReply = true;
            Assert.assertThrows(IOException.class, invalid::setLoadingMode);
            invalid.unsetLoadingMode();
            Assert.assertEquals(0, server.modeWrites);
            Assert.assertEquals(0, server.ownerWrites);
        }
    }

    @Test
    public void testCapabilityRevisionKeepsOrdinaryOwnerRequestsCompatible() throws Exception {
        try (ModeServer server = new ModeServer(); HugeClient client = server.client()) {
            server.enableOwnership();
            Map<String, Object> capability = JsonUtil.fromJson(server.ownerCapability, Map.class);
            capability.put("revision", 7L);
            server.ownerCapability = JsonUtil.toJson(capability);
            LoadingModeOwner owner = client.graphs().newLoadingOwner("hugegraph");
            client.graphs().acquireLoadingOwner("hugegraph", owner);
            Assert.assertEquals(Set.of("action", "instance", "epoch", "token"), server.lastOwner.keySet());
            Assert.assertEquals(capability.get("instance"), server.lastOwner.get("instance"));
            Assert.assertEquals(capability.get("epoch"), server.lastOwner.get("epoch"));
            Map<String, Object> acquired = new HashMap<>(server.lastOwner);
            client.graphs().releaseLoadingOwner("hugegraph", owner);
            acquired.put("action", "release");
            Assert.assertEquals(acquired, server.lastOwner);
        }
    }

    @Test
    public void testManualRestoringModeRejectionDoesNotFallBack() throws Exception {
        try (ModeServer server = new ModeServer(); HugeClient client = server.client()) {
            server.enableOwnership();
            server.mode = GraphMode.RESTORING;
            server.ownerWriteStatus = 400;
            server.ownerFailure = "Cannot acquire loading ownership of manually set graph mode RESTORING";
            LoadContext context = this.context(client, client);
            ServerException failure = (ServerException) Assert.assertThrows(ServerException.class,
                    context::setLoadingMode);
            Assert.assertEquals(server.ownerFailure, failure.getMessage());
            Assert.assertEquals(GraphMode.RESTORING, server.mode);
            Assert.assertEquals(0, server.modeWrites);
            server.ownerWriteStatus = 200;
            server.ownerFailure = null;
            context.unsetLoadingMode();
            Assert.assertEquals("release", server.lastOwner.get("action"));
            Assert.assertEquals(0, server.modeWrites);
        }
    }

    @Test
    public void testOwnerRecoveryLogDoesNotExposeToken() throws Exception {
        Logger logger = Logger.getLogger(LoadContext.class.getName());
        CapturingAppender appender = new CapturingAppender();
        Level original = logger.getLevel();
        logger.setLevel(Level.INFO);
        logger.addAppender(appender);
        try (ModeServer server = new ModeServer(); HugeClient client = server.client()) {
            server.enableOwnership();
            LoadContext context = this.context(client, client);
            context.setLoadingMode();
            String identity = server.lastOwner.get("instance") + "/" + server.lastOwner.get("epoch");
            Assert.assertTrue(appender.contains("Preparing LOADING owner " + identity));
            Assert.assertTrue(appender.contains("Server loading-owner recovery procedure"));
            Assert.assertFalse(appender.contains((String) server.lastOwner.get("token")));
            context.unsetLoadingMode();
        } finally {
            logger.removeAppender(appender);
            logger.setLevel(original);
        }
    }

    @Test
    public void testOwnerCleanupRetriesSameTupleAndNeverUsesEnumCleanup() throws Exception {
        try (ModeServer server = new ModeServer(); HugeClient client = server.client()) {
            server.enableOwnership();
            LoadContext context = this.context(client, client);
            context.setLoadingMode();
            Map<String, Object> acquired = new HashMap<>(server.lastOwner);
            ((LoadContext) context.clone()).unsetLoadingMode();
            server.dropOwnerReply = true;
            Assert.assertThrows(LoadException.class, context::unsetLoadingMode);
            server.dropOwnerReply = false;
            context.unsetLoadingMode();
            Assert.assertEquals("release", server.lastOwner.remove("action"));
            acquired.remove("action");
            Assert.assertEquals(acquired, server.lastOwner);
            int writes = server.ownerWrites;
            context.unsetLoadingMode();
            Assert.assertEquals(writes, server.ownerWrites);
            Assert.assertThrows(LoadException.class, context::setLoadingMode);
            Assert.assertEquals(GraphMode.LOADING, server.mode);
            Assert.assertEquals(0, server.modeWrites);
        }
    }

    @Test
    public void testLostOrDeniedAcquireKeepsTupleForCleanupWithoutFallback() throws Exception {
        try (ModeServer server = new ModeServer(); HugeClient client = server.client()) {
            server.enableOwnership();
            for (boolean lostReply : new boolean[]{false, true}) {
                LoadContext context = this.context(client, client);
                server.dropOwnerReply = lostReply;
                server.ownerWriteStatus = lostReply ? 200 : 403;
                Assert.assertThrows(lostReply ? IOException.class : ServerException.class, context::setLoadingMode);
                Map<String, Object> acquired = new HashMap<>(server.lastOwner);
                server.dropOwnerReply = false;
                server.ownerWriteStatus = 200;
                context.unsetLoadingMode();
                Assert.assertEquals("release", server.lastOwner.remove("action"));
                acquired.remove("action");
                Assert.assertEquals(acquired, server.lastOwner);
            }
            Assert.assertEquals(0, server.modeWrites);
        }
    }

    private static final class CapturingAppender extends AppenderSkeleton {

        private final StringBuilder messages = new StringBuilder();

        @Override
        protected void append(LoggingEvent event) {
            this.messages.append(event.getRenderedMessage()).append('\n');
        }

        private boolean contains(String text) {
            return this.messages.toString().contains(text);
        }

        @Override
        public void close() {
            // No resources owned by this appender.
        }

        @Override
        public boolean requiresLayout() {
            return false;
        }
    }

    private static HugeGraphLoader loader(LoadContext context, InputStruct... inputs) throws Exception {
        HugeGraphLoader loader = allocate(HugeGraphLoader.class);
        set(loader, "context", context);
        set(loader, "options", context.options());
        set(loader, "mapping", new LoadMapping(Arrays.asList(inputs)));
        return loader;
    }

    @Test
    public void testReaderTasksCloseOnceAfterSuccessfulLoading() throws Exception {
        LoadContext context = this.readLimitContext();
        InputStruct struct = readerTaskStruct(context);
        TrackingReader first = new TrackingReader();
        TrackingReader second = new TrackingReader();
        first.onRead = () -> Assert.assertEquals(1, second.initCalls);
        try {
            runReaderTasks(loader(context, struct), struct, first, second);
            Assert.assertEquals(1, first.readCalls.get());
            Assert.assertEquals(1, second.readCalls.get());
            Assert.assertEquals(1, first.closeCalls.get());
            Assert.assertEquals(1, second.closeCalls.get());
        } finally {
            context.close(false);
        }
    }

    @Test
    public void testReaderSetupFailureClosesAllReadersWithoutStartingThem() throws Exception {
        LoadContext context = this.readLimitContext();
        InputStruct struct = readerTaskStruct(context);
        TrackingReader ready = new TrackingReader();
        TrackingReader failing = new TrackingReader();
        TrackingReader untouched = new TrackingReader();

        CountDownLatch readStarted = new CountDownLatch(1);
        ready.onRead = readStarted::countDown;
        InitException setupFailure = new InitException("later reader could not initialize");
        IllegalStateException closeFailure = new IllegalStateException("prepared reader could not close");
        ready.onClose = () -> {
            throw closeFailure;
        };
        failing.onInit = () -> {
            try {
                Assert.assertFalse(readStarted.await(500, TimeUnit.MILLISECONDS));
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                throw new AssertionError(e);
            }
            throw setupFailure;
        };

        try {
            InvocationTargetException failure = (InvocationTargetException) Assert.assertThrows(
                    InvocationTargetException.class,
                    () -> runReaderTasks(loader(context, struct), struct, ready, failing, untouched));

            Assert.assertSame(setupFailure, failure.getCause());
            Assert.assertEquals(List.of(closeFailure), List.of(setupFailure.getSuppressed()));
            Assert.assertEquals(1, ready.initCalls);
            Assert.assertEquals(1, failing.initCalls);
            Assert.assertEquals(0, untouched.initCalls);
            for (TrackingReader reader : List.of(ready, failing, untouched)) {
                Assert.assertEquals(0, reader.readCalls.get());
                Assert.assertEquals(1, reader.closeCalls.get());
            }
        } finally {
            context.close(false);
        }
    }

    @Test
    public void testReaderSubmissionFailureWaitsForAcceptedReadersToClose() throws Exception {
        LoadContext context = this.readLimitContext();
        InputStruct struct = readerTaskStruct(context);
        HugeGraphLoader loader = loader(context, struct);
        TrackingReader running = new TrackingReader();
        TrackingReader queued = new TrackingReader();
        TrackingReader rejected = new TrackingReader();
        TrackingReader untouched = new TrackingReader();
        CountDownLatch runningStarted = new CountDownLatch(1);
        CountDownLatch releaseRunning = new CountDownLatch(1);
        CountDownLatch unsubmittedClosed = new CountDownLatch(2);
        AtomicInteger submissions = new AtomicInteger();
        RejectedExecutionException rejection = new RejectedExecutionException("third task rejected");
        IllegalStateException drainFailure = new IllegalStateException("queued close failed");
        ExecutorService readers = new ThreadPoolExecutor(1, 1, 0L, TimeUnit.MILLISECONDS,
                                                          new LinkedBlockingQueue<>()) {
            @Override
            public void execute(Runnable task) {
                if (submissions.incrementAndGet() == 3) {
                    awaitGate(runningStarted);
                    throw rejection;
                }
                super.execute(task);
            }
        };
        running.onRead = () -> {
            runningStarted.countDown();
            awaitGate(releaseRunning);
        };
        queued.onClose = () -> {
            throw drainFailure;
        };
        rejected.onClose = unsubmittedClosed::countDown;
        untouched.onClose = unsubmittedClosed::countDown;
        ExecutorService caller = Executors.newSingleThreadExecutor();
        try {
            Method method = HugeGraphLoader.class.getDeclaredMethod("runReaderTasks", List.class, Supplier.class);
            method.setAccessible(true);
            List<InputTaskItem> items = readerTaskItems(struct, running, queued, rejected, untouched);
            Supplier<ExecutorService> executor = () -> readers;
            Future<Throwable> result = caller.submit(() -> {
                InvocationTargetException failure = (InvocationTargetException) Assert.assertThrows(
                        InvocationTargetException.class, () -> method.invoke(loader, items, executor));
                return failure.getCause();
            });

            awaitGate(unsubmittedClosed);
            Assert.assertTrue(context.stopped());
            Assert.assertThrows(TimeoutException.class, () -> result.get(100, TimeUnit.MILLISECONDS));
            Assert.assertEquals(0, running.closeCalls.get());
            Assert.assertEquals(0, queued.closeCalls.get());

            releaseRunning.countDown();
            Assert.assertSame(rejection, result.get(5, TimeUnit.SECONDS));
            Assert.assertSame(rejection, Assert.assertThrows(RejectedExecutionException.class, context::throwIfFailed));
            Assert.assertEquals(List.of(drainFailure), List.of(rejection.getSuppressed()));
            Assert.assertEquals(1, running.readCalls.get());
            Assert.assertEquals(0, queued.readCalls.get());
            Assert.assertEquals(0, rejected.readCalls.get());
            Assert.assertEquals(0, untouched.readCalls.get());
            for (TrackingReader reader : List.of(running, queued, rejected, untouched)) {
                Assert.assertEquals(1, reader.initCalls);
                Assert.assertEquals(1, reader.closeCalls.get());
            }
            Assert.assertTrue(readers.isShutdown());
        } finally {
            releaseRunning.countDown();
            caller.shutdown();
            try {
                Assert.assertTrue(caller.awaitTermination(5, TimeUnit.SECONDS));
            } finally {
                readers.shutdownNow();
                try {
                    context.close(false);
                } catch (RejectedExecutionException failure) {
                    Assert.assertSame(rejection, failure);
                }
            }
        }
    }

    private static void awaitGate(CountDownLatch gate) {
        awaitGate(gate, 5);
    }

    private static void awaitGate(CountDownLatch gate, int seconds) {
        try {
            Assert.assertTrue(gate.await(seconds, TimeUnit.SECONDS));
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new AssertionError(e);
        }
    }

    private static InputStruct readerTaskStruct(LoadContext context) {
        InputStruct struct = new InputStruct(null, null);
        struct.id("reader-setup");
        struct.input(new FileSource());
        context.summary().initMetrics(new LoadMapping(List.of(struct)));
        return struct;
    }

    private static void runReaderTasks(HugeGraphLoader loader, InputStruct struct, TrackingReader... readers)
                                       throws Exception {
        Method method = HugeGraphLoader.class.getDeclaredMethod("runReaderTasks", List.class, int.class);
        method.setAccessible(true);
        method.invoke(loader, readerTaskItems(struct, readers), 1);
    }

    private static List<InputTaskItem> readerTaskItems(InputStruct struct, TrackingReader... readers) {
        return Arrays.stream(readers).map(reader -> new InputTaskItem(struct, reader, 0, 0)).toList();
    }

    private static final class TrackingReader extends AbstractReader {
        private final AtomicInteger readCalls = new AtomicInteger();
        private final AtomicInteger closeCalls = new AtomicInteger();
        private int initCalls;
        private Runnable onInit = () -> {};
        private Runnable onRead = () -> {};
        private Runnable onClose = () -> {};

        @Override
        public void init(LoadContext context, InputStruct struct) {
            this.initCalls += 1;
            this.onInit.run();
            this.progress(context, struct);
        }

        @Override
        public boolean hasNext() {
            this.readCalls.incrementAndGet();
            this.onRead.run();
            return false;
        }

        @Override
        public Line next() {
            throw new AssertionError("The fixture reader has no records");
        }

        @Override
        public void confirmOffset() {
        }

        @Override
        public void close() {
            this.closeCalls.incrementAndGet();
            this.onClose.run();
        }

        @Override
        public boolean multiReaders() {
            return false;
        }
    }

    @Test
    public void testPreparedPhaseCleanupClosesOnlyUnclaimedReaders() throws Exception {
        Class<?> phases = Class.forName(HugeGraphLoader.class.getName() + "$PreparedPhases");
        Constructor<?> constructor = phases.getDeclaredConstructor();
        constructor.setAccessible(true);
        Method takePrimary = phases.getDeclaredMethod("takePrimary");
        takePrimary.setAccessible(true);
        Method close = phases.getDeclaredMethod("close", Throwable.class);
        close.setAccessible(true);
        Method run = HugeGraphLoader.class.getDeclaredMethod("runReaderTasks", List.class, int.class);
        run.setAccessible(true);

        for (boolean executeVertices : List.of(true, false)) {
            LoadContext context = this.readLimitContext();
            InputStruct struct = readerTaskStruct(context);
            TrackingReader vertex = new TrackingReader();
            TrackingReader edge = new TrackingReader();
            IllegalStateException closeFailure = new IllegalStateException("unused edge could not close");
            edge.onClose = () -> {
                throw closeFailure;
            };
            LoadException failure = new LoadException("could not finish Kafka phase setup");
            try (AutoCloseable prepared = (AutoCloseable) constructor.newInstance()) {
                set(prepared, "primary", readerTaskItems(struct, vertex));
                set(prepared, "edges", readerTaskItems(struct, edge));
                if (executeVertices) {
                    run.invoke(loader(context, struct), takePrimary.invoke(prepared), 1);
                }
                close.invoke(prepared, failure);
                prepared.close();

                Assert.assertEquals(executeVertices ? 1 : 0, vertex.readCalls.get());
                Assert.assertEquals(0, edge.readCalls.get());
                Assert.assertEquals(1, vertex.closeCalls.get());
                Assert.assertEquals(1, edge.closeCalls.get());
                Assert.assertEquals(List.of(closeFailure), List.of(failure.getSuppressed()));
            } finally {
                context.close(false);
            }
        }
    }

    @Test
    public void testKafkaPhaseRangeLoadsOriginalFileSelectionAfterDirectoryChange() throws Exception {
        try (ModeServer server = new ModeServer()) {
            Path files = this.folder.newFolder("phase-inputs").toPath();
            Files.writeString(files.resolve("10.csv"), "id,src,dst\noriginal,original,original\n");
            Files.writeString(files.resolve("20.csv"), "id,src,dst\nlater,later,later\n");
            Path added = files.resolve("00.csv");
            server.beforeLoadingModeWrite = () -> {
                try {
                    Files.writeString(added, "id,src,dst\nadded,added,added\n");
                } catch (IOException e) {
                    throw new UncheckedIOException(e);
                }
            };

            Path mapping = this.folder.newFile("phases.json").toPath();
            List<Map<String, Object>> vertices = List.of(Map.of(
                    "label", "person", "id", "id", "ignored", List.of("src", "dst")));
            List<Map<String, Object>> edges = List.of(Map.of(
                    "label", "knows", "source", List.of("src"), "target", List.of("dst"), "ignored", List.of("id")));
            Files.writeString(mapping, JsonUtil.toJson(Map.of("version", "2.0", "structs", List.of(
                    Map.of("id", "files", "input", Map.of("type", "FILE", "path", files.toString()),
                           "vertices", vertices, "edges", edges),
                    Map.of("id", "kafka", "input", Map.of("type", "KAFKA", "format", "JSON",
                                                         "bootstrap_server", "invalid-bootstrap-address",
                                                         "group", "fixture", "topic", "input"),
                           "vertices", vertices, "edges", edges)))));

            LoadOptions options = finiteFileOptions(server, mapping);
            options.checkVertex = true;
            options.endFile = 1;
            options.maxReadLines = -1;
            this.loadFile(options);

            Assert.assertTrue(Files.exists(added));
            Assert.assertEquals(List.of("original"), List.copyOf(server.submittedVertexIds));
            Assert.assertEquals(List.of("original->original"), List.copyOf(server.submittedEdgeIds));
        }
    }

    @Test
    public void testKafkaPhaseRangeUsesSecuredHdfsSplitsBeforeSelectingKafka() throws Exception {
        try (ModeServer server = new ModeServer()) {
            Path files = this.folder.newFolder("hdfs-phase-inputs").toPath();
            Path coreSite = this.folder.newFile("phase-core-site.xml").toPath();
            Files.writeString(coreSite, """
                    <configuration>
                      <property><name>fs.defaultFS</name><value>file:///</value></property>
                      <property><name>hadoop.security.authentication</name><value>simple</value></property>
                    </configuration>
                    """);
            Path krb5 = this.folder.newFile("phase-krb5.conf").toPath();
            Path keytab = this.folder.newFile("phase.keytab").toPath();
            Path mapping = this.folder.newFile("hdfs-phases.json").toPath();
            List<Map<String, Object>> vertices = List.of(Map.of(
                    "label", "person", "id", "id", "ignored", List.of("src", "dst")));
            List<Map<String, Object>> edges = List.of(Map.of(
                    "label", "knows", "source", List.of("src"), "target", List.of("dst"), "ignored", List.of("id")));
            List<Map<String, Object>> structs = List.of(
                    Map.of("id", "hdfs", "input", Map.of(
                            "type", "HDFS", "path", files.toString(), "core_site_path", coreSite.toString(),
                            "kerberos_config", Map.of("enable", true, "krb5_conf", krb5.toString(),
                                                      "principal", "unused", "keytab", keytab.toString())),
                           "vertices", vertices, "edges", edges),
                    Map.of("id", "other", "input", Map.of(
                            "type", "HDFS", "path", files.toString(), "core_site_path", coreSite.toString(),
                            "kerberos_config", Map.of("enable", true, "krb5_conf", krb5.toString(),
                                                      "principal", "other", "keytab", keytab.toString())),
                           "edges", edges),
                    Map.of("id", "kafka", "input", Map.of("type", "KAFKA", "format", "JSON",
                                                         "bootstrap_server", "invalid-bootstrap-address",
                                                         "group", "fixture", "topic", "input"),
                           "vertices", vertices, "edges", edges));
            Files.writeString(mapping, JsonUtil.toJson(Map.of("version", "2.0", "structs", structs)));

            LoadOptions options = finiteFileOptions(server, mapping);
            options.checkVertex = true;
            options.endFile = 1;
            String originalKerberosConfig = System.getProperty("java.security.krb5.conf");
            HugeGraphLoader loader = new HugeGraphLoader(options, LoadMapping.of(options.file));
            try {
                // Empty HDFS occupies no slot, so both phases select Kafka.
                LoadException conflict = (LoadException) Assert.assertThrows(LoadException.class, loader::load);
                Assert.assertTrue(conflict.getMessage().contains("cannot share a live Kafka"));
                Assert.assertEquals(0, server.modeWrites);
                Assert.assertEquals(originalKerberosConfig, System.getProperty("java.security.krb5.conf"));

                Files.writeString(files.resolve("10.csv"), "id,src,dst\na,a,a\n");
                Method prepareSelectedInputs = HugeGraphLoader.class.getDeclaredMethod("prepareSelectedInputs");
                prepareSelectedInputs.setAccessible(true);
                try (AutoCloseable prepared = (AutoCloseable) prepareSelectedInputs.invoke(loader)) {
                    for (String field : List.of("primary", "edges")) {
                        Field tasks = prepared.getClass().getDeclaredField(field);
                        tasks.setAccessible(true);
                        List<?> selected = (List<?>) tasks.get(prepared);
                        Assert.assertEquals(1, selected.size());
                        Assert.assertTrue(((InputTaskItem) selected.get(0)).reader instanceof HDFSFileReader);
                    }
                }
                options.endFile = 2;
                LoadException identities = (LoadException) Assert.assertThrows(LoadException.class, loader::load);
                Assert.assertTrue(identities.getMessage().contains("same Kerberos and Hadoop configuration"));
                Assert.assertEquals(originalKerberosConfig, System.getProperty("java.security.krb5.conf"));
                Assert.assertEquals(0, server.modeWrites);
            } finally {
                loader.shutdown();
            }

            Files.writeString(mapping, JsonUtil.toJson(Map.of("version", "2.0", "structs", structs.subList(0, 2))));
            options.checkVertex = false;
            options.clearAllData = true;
            HugeGraphLoader ordinary = new HugeGraphLoader(options, LoadMapping.of(options.file));
            try {
                LoadException identities = (LoadException) Assert.assertThrows(LoadException.class, ordinary::load);
                Assert.assertTrue(identities.getMessage().contains("same Kerberos and Hadoop configuration"));
                Assert.assertEquals(originalKerberosConfig, System.getProperty("java.security.krb5.conf"));
                Assert.assertEquals(0, server.modeWrites);
            } finally {
                ordinary.shutdown();
            }
        }
    }

    @Test
    public void testGuardedProgressRefusesUnreadableDirectory() throws Exception {
        Path directory = this.folder.newFolder("progress-enumeration").toPath();
        Assume.assumeTrue(Files.getFileStore(directory).supportsFileAttributeView("posix"));
        Files.writeString(directory.resolve("load-progress_existing"), "{}");
        LoadOptions options = new LoadOptions();
        options.file = directory + ".json";
        options.incrementalMode = true;

        Set<PosixFilePermission> original = Files.getPosixFilePermissions(directory);
        try {
            Files.setPosixFilePermissions(directory, PosixFilePermissions.fromString("-wx------"));
            Assume.assumeFalse(Files.isReadable(directory));
            Assert.assertThrows(LoadException.class, () -> LoadProgress.parseForLoad(options, "directory-test"),
                                error -> Assert.assertTrue(error.getCause() instanceof AccessDeniedException));
        } finally {
            Files.setPosixFilePermissions(directory, original);
        }
    }

    @Test
    public void testCsvDirectoryProgressMovesToNextFileAtExactLimit() throws Exception {
        Path directory = this.folder.newFolder("csv-limit-boundary").toPath();
        Files.write(directory.resolve("first.csv"), List.of("id", "a", "b"));
        Files.write(directory.resolve("second.csv"), List.of("id", "c", "d", "e"));
        try (ModeServer server = new ModeServer()) {
            Path mapping = this.folder.newFile("csv-limit-boundary-mapping.json").toPath();
            writePersonFileMapping(mapping, directory, Compression.NONE);
            LoadOptions options = finiteFileOptions(server, mapping);
            this.loadFile(options);
            this.loadFile(options);
            Assert.assertEquals(List.of("a", "b", "c", "d"), List.copyOf(server.submittedVertexIds));
            Assert.assertEquals(Set.of("first.csv"), LoadProgress.parse(options).get("people").loadedItems().keySet());
        }
    }

    @Test
    public void testCsvDirectoryDoesNotReadItsOwnCheckpoints() throws Exception {
        Path source = this.folder.newFolder("csv-with-checkpoint").toPath();
        Files.write(source.resolve(".checkpoint-user.tmp"), List.of("id", "a", "b"));
        Files.write(source.resolve("second.csv"), List.of("id", "c", "d"));
        Path mapping = this.folder.newFile("csv-with-checkpoint.json").toPath();
        writePersonFileMapping(mapping, source, Compression.NONE);
        try (ModeServer server = new ModeServer()) {
            LoadOptions options = finiteFileOptions(server, mapping);
            this.loadFile(options);
            Assert.assertEquals(List.of("a", "b"), List.copyOf(server.submittedVertexIds));

            Path journal = Files.createDirectory(source.resolve("failure-data")).resolve("people.error");
            Files.writeString(journal, "previous failure");
            this.loadFile(options);
            this.loadFile(options);
            InputProgress progress = LoadProgress.parse(options).get("people");
            Assert.assertEquals(Set.of(".checkpoint-user.tmp", "second.csv"), progress.loadedItems().keySet());
            Assert.assertEquals(List.of("a", "b", "c", "d"), List.copyOf(server.submittedVertexIds));
        }
    }

    @Test
    public void testCsvDirectoryKeepsCheckpointLikeDataOutsideProgressDirectory() throws Exception {
        Path source = this.folder.newFolder("csv-data").toPath();
        Files.write(source.resolve("load-progress_20261208-010000"), List.of("id", "a", "b"));
        Path mapping = this.folder.newFile("csv-import.json").toPath();
        writePersonFileMapping(mapping, source, Compression.NONE);
        try (ModeServer server = new ModeServer()) {
            this.loadFile(finiteFileOptions(server, mapping));
            Assert.assertEquals(List.of("a", "b"), List.copyOf(server.submittedVertexIds));
        }
    }

    @Test
    public void testCsvDirectoryKeepsCheckpointLikeDataAlongsideProgress() throws Exception {
        Path source = this.folder.newFolder("csv-import").toPath();
        Files.write(source.resolve("load-progress_20010101-010000"), List.of("id", "a", "b"));
        Path mapping = this.folder.newFile("csv-import.json").toPath();
        writePersonFileMapping(mapping, source, Compression.NONE);
        try (ModeServer server = new ModeServer()) {
            LoadOptions options = finiteFileOptions(server, mapping);
            options.incrementalMode = false;
            this.loadFile(options);
            Assert.assertEquals(List.of("a", "b"), List.copyOf(server.submittedVertexIds));
        }
    }

    @Test
    public void testCsvRangeRejectsNewCheckpointSlotBeforeChangingGraph() throws Exception {
        Path source = this.folder.newFolder("csv-range-shift").toPath();
        Files.write(source.resolve("z.csv"), List.of("id", "z"));
        Path mapping = this.folder.newFile("csv-range-shift.json").toPath();
        writePersonFileMapping(mapping, source, Compression.NONE);
        try (ModeServer server = new ModeServer()) {
            LoadOptions options = finiteFileOptions(server, mapping);
            options.endFile = 1;
            this.loadFile(options);
            Assert.assertEquals(List.of("z"), List.copyOf(server.submittedVertexIds));
            Path checkpoint;
            try (var files = Files.list(source)) {
                checkpoint = files.filter(file -> file.getFileName().toString().startsWith(Constants.LOAD_PROGRESS))
                                  .findFirst().orElseThrow();
            }
            byte[] original = Files.readAllBytes(checkpoint);
            int writes = server.modeWrites;

            Throwable rejected = Assert.assertThrows(LoadException.class, () -> this.loadFile(options));
            Assert.assertTrue(rejected.getMessage().contains("File range includes Loader progress"));
            Assert.assertEquals(writes, server.modeWrites);
            Assert.assertArrayEquals(original, Files.readAllBytes(checkpoint));
            Assert.assertEquals(Set.of("z.csv"), LoadProgress.parse(options).get("people").loadedItems().keySet());
            Assert.assertEquals(List.of("z"), List.copyOf(server.submittedVertexIds));
        }
    }

    @Test
    public void testCsvRangeRejectsCheckpointBeforeSelection() throws Exception {
        Path source = this.folder.newFolder("csv-range-prefix").toPath();
        Files.write(source.resolve("x.csv"), List.of("id", "x"));
        Files.write(source.resolve("y.csv"), List.of("id", "y"));
        Path mapping = this.folder.newFile("csv-range-prefix.json").toPath();
        writePersonFileMapping(mapping, source, Compression.NONE);
        try (ModeServer server = new ModeServer()) {
            LoadOptions options = finiteFileOptions(server, mapping);
            options.startFile = 1;
            options.endFile = 2;
            this.loadFile(options);
            Assert.assertEquals(List.of("y"), List.copyOf(server.submittedVertexIds));
            int writes = server.modeWrites;

            LoadException rejected = null;
            try {
                this.loadFile(options);
            } catch (LoadException failure) {
                rejected = failure;
            }
            Assert.assertEquals(List.of("y"), List.copyOf(server.submittedVertexIds));
            Assert.assertNotNull("A checkpoint changed the requested range", rejected);
            Assert.assertTrue(rejected.getMessage().contains("File range includes Loader progress"));
            Assert.assertEquals(writes, server.modeWrites);
            Assert.assertEquals(Set.of("y.csv"), LoadProgress.parse(options).get("people").loadedItems().keySet());
        }
    }

    @Test
    public void testCsvRangeCanResumeWithCheckpointAfterSelection() throws Exception {
        Path source = this.folder.newFolder("csv-range-tail").toPath();
        Files.write(source.resolve("first.csv"), List.of("id", "a"));
        Files.write(source.resolve("second.csv"), List.of("id", "b"));
        Path mapping = this.folder.newFile("csv-range-tail.json").toPath();
        writePersonFileMapping(mapping, source, Compression.NONE);
        try (ModeServer server = new ModeServer()) {
            LoadOptions options = finiteFileOptions(server, mapping);
            options.endFile = 1;
            this.loadFile(options);
            this.loadFile(options);
            Assert.assertEquals(List.of("a"), List.copyOf(server.submittedVertexIds));
            Assert.assertEquals(Set.of("first.csv"), LoadProgress.parse(options).get("people").loadedItems().keySet());
        }
    }

    @Test
    public void testCsvDefaultIgnoredTailDoesNotStallNextFile() throws Exception {
        this.assertIgnoredTailDoesNotStall(Compression.NONE, null, List.of("", "# comment", "// note"));
    }

    @Test
    public void testExactCapCompletesRelativeCsvWithColonInName() throws Exception {
        Assume.assumeTrue(File.separatorChar != '\\');
        Path source = Files.createTempFile(Path.of("."), "people:", ".csv").getFileName();
        try (ModeServer server = new ModeServer()) {
            Files.write(source, List.of("id", "a", "b", "# comment"));
            Path mapping = this.folder.newFile("relative-csv-with-colon.json").toPath();
            writePersonFileMapping(mapping, source, Compression.NONE);
            LoadOptions options = finiteFileOptions(server, mapping);

            this.loadFile(options);
            Assert.assertEquals(List.of("a", "b"), List.copyOf(server.submittedVertexIds));
            InputProgress progress = LoadProgress.parse(options).get("people");
            Assert.assertEquals(3L, progress.loadedItem(source.toString()).offset());

            this.loadFile(options);
            Assert.assertEquals(List.of("a", "b"), List.copyOf(server.submittedVertexIds));
        } finally {
            Files.deleteIfExists(source);
        }
    }

    @Test
    public void testGzipCsvCustomIgnoredTailDoesNotStallNextFile() throws Exception {
        this.assertIgnoredTailDoesNotStall(Compression.GZIP, "@ignore.*",
                                           List.of("@ignore short\r\n@ignore second",
                                                   "@ignore " + "x".repeat(8192)));
    }

    private void assertIgnoredTailDoesNotStall(Compression compression, String regex, List<String> tail)
                                               throws Exception {
        String extension = compression == Compression.GZIP ? ".csv.gz" : ".csv";
        Path directory = this.folder.newFolder("csv-ignored-tail").toPath();
        String first = "first" + extension;
        List<String> firstLines = new ArrayList<>(List.of("id", "a", "b"));
        firstLines.addAll(tail);
        writeCsv(directory.resolve(first), firstLines, compression);
        writeCsv(directory.resolve("second" + extension), List.of("id", "c", "d", "e"), compression);
        try (ModeServer server = new ModeServer()) {
            Path mapping = this.folder.newFile("csv-ignored-tail-mapping.json").toPath();
            writePersonFileMapping(mapping, directory, compression, regex);
            LoadOptions options = finiteFileOptions(server, mapping);
            this.loadFile(options);
            Assert.assertEquals(List.of("a", "b"), List.copyOf(server.submittedVertexIds));
            InputProgress checkpoint = LoadProgress.parse(options).get("people");

            this.loadFile(options);
            Assert.assertEquals(List.of("a", "b", "c", "d"), List.copyOf(server.submittedVertexIds));
            Assert.assertEquals(Set.of(first), checkpoint.loadedItems().keySet());
            Assert.assertEquals(3L, checkpoint.loadedItem(first).offset());
        }
    }

    private static void writeCsv(Path file, List<String> lines, Compression compression) throws IOException {
        if (compression == Compression.GZIP) {
            try (GZIPOutputStream stream = new GZIPOutputStream(Files.newOutputStream(file))) {
                stream.write(String.join(System.lineSeparator(), lines).getBytes(StandardCharsets.UTF_8));
            }
        } else {
            Files.write(file, lines);
        }
    }

    @Test
    public void testIgnoredTailProbeDoesNotParseAnUnadmittedMalformedRow() throws Exception {
        Path source = this.folder.newFile("ignored-then-malformed.csv").toPath();
        Files.write(source, List.of("id", "a", "b", "", "# comment", "c,unexpected"));
        try (ModeServer server = new ModeServer()) {
            Path mapping = this.folder.newFile("ignored-then-malformed-mapping.json").toPath();
            writePersonFileMapping(mapping, source, Compression.NONE);
            LoadOptions options = finiteFileOptions(server, mapping);
            HugeGraphLoader loader = new HugeGraphLoader(options, LoadMapping.of(options.file));
            try {
                Assert.assertTrue(loader.load());
                Assert.assertEquals(2L, loader.context().summary().totalReadLines());
            } finally {
                loader.shutdown();
            }
            Assert.assertEquals(List.of("a", "b"), List.copyOf(server.submittedVertexIds));
            InputProgress progress = LoadProgress.parse(options).get("people");
            Assert.assertTrue(progress.loadedItems().isEmpty());
            Assert.assertEquals(3L, progress.loadingItem("ignored-then-malformed.csv").offset());
        }
    }

    @Test
    public void testIgnoredTailProbeStopsAtGzipLookaheadLimit() throws Exception {
        Path source = this.folder.newFile("oversized-tail.csv.gz").toPath();
        writeCsv(source, List.of("id", "a", "b", "@ignore " + "x".repeat(2 * 1024 * 1024)),
                 Compression.GZIP);
        try (ModeServer server = new ModeServer()) {
            Path mapping = this.folder.newFile("oversized-tail-mapping.json").toPath();
            writePersonFileMapping(mapping, source, Compression.GZIP, "@ignore.*");
            LoadOptions options = finiteFileOptions(server, mapping);
            HugeGraphLoader loader = new HugeGraphLoader(options, LoadMapping.of(options.file));
            try {
                Assert.assertTrue(loader.load());
                Assert.assertEquals(2L, loader.context().summary().totalReadLines());
            } finally {
                loader.shutdown();
            }
            Assert.assertEquals(List.of("a", "b"), List.copyOf(server.submittedVertexIds));
            // The unfinished GZIP file has no durable partial cursor on this path.
            Assert.assertNull(LoadProgress.parse(options).get("people"));
        }
    }

    @Test
    public void testCsvDirectoryRetainsCompletedFilesAcrossIncreasingCaps() throws Exception {
        Path directory = this.folder.newFolder("csv-increasing-limit").toPath();
        Files.write(directory.resolve("first.csv"), List.of("id", "a"));
        Files.write(directory.resolve("second.csv"), List.of("id", "b", "c"));
        Files.write(directory.resolve("third.csv"), List.of("id", "d", "e", "f"));
        List<String> files = List.of("first.csv", "second.csv", "third.csv");
        List<String> ids = List.of("a", "b", "c", "d", "e", "f");
        try (ModeServer server = new ModeServer()) {
            Path mapping = this.folder.newFile("csv-increasing-limit-mapping.json").toPath();
            writePersonFileMapping(mapping, directory, Compression.NONE);
            LoadOptions options = finiteFileOptions(server, mapping);
            for (int cap = 1; cap <= 3; cap++) {
                options.maxReadLines = cap;
                this.loadFile(options);
                Assert.assertEquals(ids.subList(0, cap * (cap + 1) / 2), List.copyOf(server.submittedVertexIds));
                InputProgress progress = LoadProgress.parse(options).get("people");
                Assert.assertEquals(Set.copyOf(files.subList(0, cap)), progress.loadedItems().keySet());
                Assert.assertTrue(progress.loadingItems().isEmpty());
            }
        }
    }

    @Test
    public void testExactCapProbeDoesNotWriteOrConfirmAdditionalSumRecord() throws Exception {
        Path source = this.folder.newFile("sum-limit.csv").toPath();
        Files.write(source, List.of("id,amount", "a,5", "b,5", "c,5"));
        try (ModeServer server = new ModeServer()) {
            server.sumAmounts = true;
            Path mapping = this.folder.newFile("sum-limit-mapping.json").toPath();
            Files.writeString(mapping, JsonUtil.toJson(Map.of("version", "2.0", "structs", List.of(Map.of(
                    "id", "people", "input", Map.of("type", "FILE", "path", source.toString()),
                    "vertices", List.of(Map.of("label", "person", "id", "id",
                                               "update_strategies", Map.of("amount", "SUM"))))))));
            LoadOptions options = finiteFileOptions(server, mapping);
            options.timeout = 2;
            options.retryTimes = 0;
            this.loadFile(options);
            Assert.assertEquals(Map.of("a", 5, "b", 5), server.vertexAmounts);
            InputProgress progress = LoadProgress.parse(options).get("people");
            Assert.assertTrue(progress.loadedItems().isEmpty());
            Assert.assertEquals(3L, progress.loadingItem("sum-limit.csv").offset());

            options.maxReadLines = 1;
            this.loadFile(options);
            Assert.assertEquals(Map.of("a", 5, "b", 5, "c", 5), server.vertexAmounts);
            Assert.assertEquals(Set.of("sum-limit.csv"),
                                LoadProgress.parse(options).get("people").loadedItems().keySet());
        }
    }

    @Test
    public void testFailedExactCapDrainDoesNotPublishCompletedFile() throws Exception {
        Path directory = this.folder.newFolder("failed-cap-end").toPath();
        Files.write(directory.resolve("first.csv"), List.of("id", "a", "b"));
        Files.write(directory.resolve("second.csv"), List.of("id", "c"));
        try (ModeServer server = new ModeServer()) {
            Path mapping = this.folder.newFile("failed-cap-end-mapping.json").toPath();
            writePersonFileMapping(mapping, directory, Compression.NONE);
            LoadOptions options = finiteFileOptions(server, mapping);
            options.retryTimes = 0;
            options.batchFailureFallback = false;
            server.rejectVertices = true;
            HugeGraphLoader loader = new HugeGraphLoader(options, LoadMapping.of(options.file));
            try {
                Assert.assertFalse(loader.load());
            } finally {
                loader.shutdown();
            }
            InputProgress progress = LoadProgress.parse(options).get("people");
            Assert.assertTrue(progress == null || progress.loadedItems().isEmpty());

            server.rejectVertices = false;
            this.loadFile(options);
            Assert.assertEquals(List.of("a", "b"), List.copyOf(server.submittedVertexIds));
            Assert.assertEquals(Set.of("first.csv"),
                                LoadProgress.parse(options).get("people").loadedItems().keySet());
        }
    }

    @Test
    public void testIncrementalCsvResumesAfterFiniteLimit() throws Exception {
        try (ModeServer server = new ModeServer()) {
            Path source = this.folder.newFile("people.csv").toPath();
            Files.write(source, List.of("id", "a", "b", "c", "d"));
            Path mapping = this.folder.newFile("people.json").toPath();
            writePersonFileMapping(mapping, source, Compression.NONE);

            LoadOptions options = finiteFileOptions(server, mapping);
            this.loadFile(options);
            Assert.assertEquals(List.of("a", "b"), List.copyOf(server.submittedVertexIds));
            InputProgress firstCheckpoint = LoadProgress.parse(options).get("people");

            options.maxReadLines = -1;
            this.loadFile(options);
            Assert.assertEquals(List.of("a", "b", "c", "d"), List.copyOf(server.submittedVertexIds));
            Assert.assertNotNull(firstCheckpoint);
            Assert.assertTrue(firstCheckpoint.loadedItems().isEmpty());
            Assert.assertTrue(firstCheckpoint.loadingItem("people.csv").offset() > 0L);
        }
    }

    @Test
    public void testIncrementalCliResumesAfterCleanCap() throws Exception {
        try (ModeServer server = new ModeServer()) {
            Path mapping = this.writeIncrementalCliInput(server);
            LoadOptions options = finiteFileOptions(server, mapping);
            this.runIncrementalCli(server, mapping, 0, "--incremental-mode", "true", "--max-read-lines", "2");
            Assert.assertEquals(Map.of("a", 5, "b", 5), server.vertexAmounts);
            InputProgress first = LoadProgress.parse(options).get("people");
            Assert.assertEquals(3L, first.loadingItem("cli-people.csv").offset());

            this.runIncrementalCli(server, mapping, 0, "--incremental-mode", "true");
            Assert.assertEquals(Map.of("a", 5, "b", 5, "c", 5, "d", 5), server.vertexAmounts);
            Assert.assertEquals(List.of("a", "b", "c", "d"), List.copyOf(server.submittedVertexIds));
            InputProgress finished = LoadProgress.parse(options).get("people");
            Assert.assertEquals(Set.of("cli-people.csv"), finished.loadedItems().keySet());
            Assert.assertTrue(finished.loadingItems().isEmpty());
        }
    }

    @Test
    public void testIncrementalCliRejectsChangedValueMapping() throws Exception {
        try (ModeServer server = new ModeServer()) {
            Path mapping = this.writeIncrementalCliInput(server);
            byte[] originalMapping = Files.readAllBytes(mapping);
            this.runIncrementalCli(server, mapping, 0, "--incremental-mode", "true", "--max-read-lines", "2");
            Assert.assertEquals(Map.of("a", 5, "b", 5), server.vertexAmounts);

            Path source = mapping.resolveSibling("cli-people.csv");
            writeIncrementalCliMapping(mapping, source, Map.of("amount", Map.of("5", 9)));
            this.assertIncrementalCliConfigRejected(server, mapping,
                                                    "Checkpoint import mapping or Loader options do not match");

            Files.write(mapping, originalMapping);
            this.runIncrementalCli(server, mapping, 0, "--incremental-mode", "true");
            Assert.assertEquals(List.of("a", "b", "c", "d"), List.copyOf(server.submittedVertexIds));
            Assert.assertEquals(Map.of("a", 5, "b", 5, "c", 5, "d", 5), server.vertexAmounts);
        }
    }

    @Test
    public void testIncrementalCliRejectsChangedCsvContents() throws Exception {
        try (ModeServer server = new ModeServer()) {
            Path mapping = this.writeIncrementalCliInput(server);
            Path source = mapping.resolveSibling("cli-people.csv");
            String original = Files.readString(source);
            FileTime originalTimestamp = Files.getLastModifiedTime(source);
            this.runIncrementalCli(server, mapping, 0, "--incremental-mode", "true", "--max-read-lines", "2");
            Assert.assertEquals(Map.of("a", 5, "b", 5), server.vertexAmounts);

            Path checkpoint = incrementalCliCheckpoint(finiteFileOptions(server, mapping));
            String originalCheckpoint = Files.readString(checkpoint);
            Assert.assertTrue(originalCheckpoint.contains("guarded-endpoint-v3"));
            Files.writeString(checkpoint, originalCheckpoint.replace("guarded-endpoint-v3", "guarded-endpoint-v2"));
            this.assertIncrementalCliConfigRejected(server, mapping, "Unsupported protected CSV source");
            Files.writeString(checkpoint, originalCheckpoint);

            Files.writeString(source, original.replace("a,5", "a,9"));
            Files.setLastModifiedTime(source, originalTimestamp);
            this.assertIncrementalCliConfigRejected(server, mapping, "CSV source");
            Assert.assertEquals(Map.of("a", 5, "b", 5), server.vertexAmounts);

            Files.writeString(source, original);
            Files.setLastModifiedTime(source, FileTime.fromMillis(originalTimestamp.toMillis() + 60_000L));
            this.assertIncrementalCliConfigRejected(server, mapping, "CSV source");
            Assert.assertEquals(Map.of("a", 5, "b", 5), server.vertexAmounts);

            Files.setLastModifiedTime(source, originalTimestamp);
            this.runIncrementalCli(server, mapping, 0, "--incremental-mode", "true");
            Assert.assertEquals(List.of("a", "b", "c", "d"), List.copyOf(server.submittedVertexIds));
            Assert.assertEquals(Map.of("a", 5, "b", 5, "c", 5, "d", 5), server.vertexAmounts);
        }
    }

    @Test
    public void testIncrementalCliStopsIfCsvChangesBeforeReading() throws Exception {
        try (ModeServer server = new ModeServer()) {
            Path mapping = this.writeIncrementalCliInput(server);
            Path source = mapping.resolveSibling("cli-people.csv");
            String changed = Files.readString(source).replace("a,5", "a,9");
            this.runIncrementalCli(server, mapping, 0, "--incremental-mode", "true", "--max-read-lines", "2");
            Path checkpoint = incrementalCliCheckpoint(finiteFileOptions(server, mapping));
            byte[] saved = Files.readAllBytes(checkpoint);

            server.beforeLoadingModeWrite = () -> {
                try {
                    Files.writeString(source, changed);
                } catch (IOException e) {
                    throw new UncheckedIOException(e);
                }
            };
            String rejected = this.runIncrementalCli(server, mapping, 1, "--incremental-mode", "true");
            Assert.assertTrue(rejected, rejected.contains("changed after checkpoint validation"));
            Assert.assertEquals(changed, Files.readString(source));
            Assert.assertEquals(Map.of("a", 5, "b", 5), server.vertexAmounts);
            Assert.assertArrayEquals(saved, Files.readAllBytes(checkpoint));
            Assert.assertThrows(IOException.class,
                                () -> IncrementalRunGuard.requireClear(checkpoint.getParent()));
        }
    }

    @Test
    public void testIncrementalCliResumesEquivalentCsvPath() throws Exception {
        try (ModeServer server = new ModeServer()) {
            Path mapping = this.writeIncrementalCliInput(server);
            Path source = mapping.resolveSibling("cli-people.csv").toAbsolutePath();
            Path cwd = Path.of("").toAbsolutePath();
            Assume.assumeTrue(cwd.getRoot().equals(source.getRoot()));
            this.runIncrementalCli(server, mapping, 0, "--incremental-mode", "true", "--max-read-lines", "2");

            writeIncrementalCliMapping(mapping, cwd.relativize(source), Map.of());
            this.runIncrementalCli(server, mapping, 0, "--incremental-mode", "true");

            Assert.assertEquals(List.of("a", "b", "c", "d"), List.copyOf(server.submittedVertexIds));
            Assert.assertEquals(Map.of("a", 5, "b", 5, "c", 5, "d", 5), server.vertexAmounts);
        }
    }

    @Test
    public void testIncrementalCliRejectsStatefulFilters() throws Exception {
        try (ModeServer server = new ModeServer()) {
            Path mapping = this.writeIncrementalCliInput(server);
            this.runIncrementalCli(server, mapping, 0, "--incremental-mode", "true", "--max-read-lines", "2");

            String diagnostic = "Protected incremental CSV import does not support";
            this.assertIncrementalCliConfigRejected(server, mapping, diagnostic, "--vertex-edge-limit", "1");
            this.assertIncrementalCliConfigRejected(server, mapping, diagnostic, "--use-prefilter", "true");
            this.assertIncrementalCliConfigRejected(server, mapping, diagnostic, "--short-id", "person:id:text");
        }
    }

    @Test
    public void testGuardedCliResumesDirectoryBeforeCompletingAnyCsv() throws Exception {
        try (ModeServer server = new ModeServer()) {
            server.sumAmounts = true;
            Path inputs = this.folder.newFolder("guarded-csv-directory").toPath();
            Files.write(inputs.resolve("a.csv"), List.of("id,amount", "a,5", "b,5", "c,5"));
            Path later = Files.write(inputs.resolve("b.csv"), List.of("id,amount", "d,5", "e,5"));
            Path mapping = this.folder.newFile("guarded-directory-mapping.json").toPath();
            writeIncrementalCliMapping(mapping, inputs, Map.of());

            String[] limit = {"--incremental-mode", "true", "--max-read-lines", "2"};
            this.runIncrementalCli(server, mapping, 0, limit);
            Assert.assertEquals(Map.of("a", 5, "b", 5), server.vertexAmounts);
            InputProgress first = LoadProgress.parse(finiteFileOptions(server, mapping)).get("people");
            Assert.assertTrue(first.loadedItems().isEmpty());
            Assert.assertNotNull(first.loadingItem("a.csv"));

            FileTime timestamp = Files.getLastModifiedTime(later);
            String original = Files.readString(later);
            Files.writeString(later, original.replace("e,5", "e,9"));
            Files.setLastModifiedTime(later, timestamp);
            this.assertIncrementalCliConfigRejected(server, mapping, "CSV source", "--max-read-lines", "2");
            Files.writeString(later, original);
            Files.setLastModifiedTime(later, timestamp);

            this.runIncrementalCli(server, mapping, 0, limit);
            Assert.assertEquals(Map.of("a", 5, "b", 5, "c", 5, "d", 5), server.vertexAmounts);
            this.runIncrementalCli(server, mapping, 0, "--incremental-mode", "true");
            this.runIncrementalCli(server, mapping, 0, "--incremental-mode", "true");
            Assert.assertEquals(List.of("a", "b", "c", "d", "e"), List.copyOf(server.submittedVertexIds));
            Assert.assertEquals(Map.of("a", 5, "b", 5, "c", 5, "d", 5, "e", 5), server.vertexAmounts);
        }
    }

    @Test
    public void testGuardedCsvDirectorySharingProgressBlocksUnknownOutcome() throws Exception {
        try (ModeServer server = new ModeServer()) {
            server.sumAmounts = true;
            Path inputs = this.folder.newFolder("guarded-shared-directory").toPath();
            Files.write(inputs.resolve("a.csv"), List.of("id,amount", "a,5", "b,5", "c,5", "d,5"));
            Files.write(inputs.resolve("b.csv"), List.of("id,amount", "e,5"));
            Path mapping = this.folder.newFile("guarded-shared-directory.json").toPath();
            writeIncrementalCliMapping(mapping, inputs, Map.of());

            String[] limit = {"--incremental-mode", "true", "--max-read-lines", "2"};
            this.runIncrementalCli(server, mapping, 0, limit);
            Assert.assertEquals(Map.of("a", 5, "b", 5), server.vertexAmounts);
            LoadOptions options = finiteFileOptions(server, mapping);
            Path checkpoint = incrementalCliCheckpoint(options);
            byte[] saved = Files.readAllBytes(checkpoint);

            server.dropVertexWriteResponse = true;
            String failed = this.runIncrementalCli(server, mapping, 1, limit);
            Assert.assertTrue(failed, failed.contains("Reconcile the target"));
            Assert.assertEquals(Map.of("a", 5, "b", 5, "c", 5, "d", 5), server.vertexAmounts);
            Assert.assertArrayEquals(saved, Files.readAllBytes(checkpoint));
            Assert.assertEquals(3L, LoadProgress.parse(options).get("people").loadingItem("a.csv").offset());

            server.dropVertexWriteResponse = false;
            int requests = server.requests;
            String retry = this.runIncrementalCli(server, mapping, 1, limit);
            Assert.assertTrue(retry, retry.contains("before removing"));
            Assert.assertEquals(requests, server.requests);
            Assert.assertArrayEquals(saved, Files.readAllBytes(checkpoint));
        }
    }

    @Test
    public void testUncappedAdditiveCsvDirectoryAllowsAppendingFiles() throws Exception {
        try (ModeServer server = new ModeServer()) {
            server.sumAmounts = true;
            Path inputs = this.folder.newFolder("uncapped-csv").toPath();
            Files.write(inputs.resolve("a.csv"), List.of("id,amount", "a,5"));
            Path mapping = this.folder.newFile("uncapped-csv-mapping.json").toPath();
            writeIncrementalCliMapping(mapping, inputs, Map.of());
            this.runIncrementalCli(server, mapping, 0, "--incremental-mode", "true");
            Assert.assertFalse(LoadProgress.parse(finiteFileOptions(server, mapping)).guarded());

            Files.write(inputs.resolve("b.csv"), List.of("id,amount", "b,5"));
            this.runIncrementalCli(server, mapping, 0, "--incremental-mode", "true");
            Assert.assertEquals(List.of("a", "b"), List.copyOf(server.submittedVertexIds));
            Assert.assertEquals(Map.of("a", 5, "b", 5), server.vertexAmounts);
        }
    }

    private void assertIncrementalCliConfigRejected(ModeServer server, Path mapping, String diagnostic,
                                                    String... changedArgs) throws Exception {
        Path checkpoint = incrementalCliCheckpoint(finiteFileOptions(server, mapping));
        byte[] checkpointBytes = Files.readAllBytes(checkpoint);
        int requests = server.requests;
        List<String> args = new ArrayList<>(List.of("--incremental-mode", "true"));
        args.addAll(Arrays.asList(changedArgs));

        String rejected = this.runIncrementalCli(server, mapping, 1, args.toArray(String[]::new));

        Assert.assertTrue(rejected, rejected.contains(diagnostic));
        Assert.assertEquals(requests, server.requests);
        Assert.assertArrayEquals(checkpointBytes, Files.readAllBytes(checkpoint));
        IncrementalRunGuard.requireClear(checkpoint.getParent());
    }

    @Test
    public void testGuardedCliExcludesAliasedProgressDirectoryUntilItExits() throws Exception {
        try (ModeServer owner = new ModeServer(); ModeServer contender = new ModeServer()) {
            Path sourceMapping = this.writeIncrementalCliInput(owner);
            Path ownerDirectory = this.folder.newFolder("lock-owner").toPath();
            Path mapping = Files.move(sourceMapping, ownerDirectory.resolve(sourceMapping.getFileName()));
            Path alias = this.folder.getRoot().toPath().resolve("lock-owner-alias");
            Files.createSymbolicLink(alias, ownerDirectory);
            try {
                this.assertConcurrentCliRejected(owner, mapping, true, contender,
                                                 alias.resolve(mapping.getFileName()), "--dry-run", "true");
            } finally {
                Files.deleteIfExists(alias);
            }
            Assert.assertEquals(List.of("a", "b"), List.copyOf(owner.submittedVertexIds));

            this.runIncrementalCli(owner, mapping, 0, "--incremental-mode", "true");
            Assert.assertEquals(List.of("a", "b", "c", "d"), List.copyOf(owner.submittedVertexIds));
            Assert.assertEquals(Map.of("a", 5, "b", 5, "c", 5, "d", 5), owner.vertexAmounts);
        }
    }

    @Test
    public void testUnguardedCliExcludesConcurrentFailureReplay() throws Exception {
        try (ModeServer owner = new ModeServer(); ModeServer contender = new ModeServer()) {
            Path mapping = this.writeIncrementalCliInput(owner);
            this.assertConcurrentCliRejected(owner, mapping, false, contender, mapping, "--failure-mode", "true");
            Assert.assertEquals(List.of("a", "b"), List.copyOf(owner.submittedVertexIds));
        }
    }

    @Test
    public void testUnstartedEmbeddedLoaderExcludesCliUntilShutdown() throws Exception {
        try (ModeServer owner = new ModeServer(); ModeServer contender = new ModeServer()) {
            Path mapping = this.writeIncrementalCliInput(owner);
            contender.sumAmounts = true;
            LoadOptions options = finiteFileOptions(owner, mapping);
            HugeGraphLoader loader = new HugeGraphLoader(options, false);
            try {
                Throwable overlapping = Assert.assertThrows(LoadException.class, () -> {
                    HugeGraphLoader sameJvm = new HugeGraphLoader(finiteFileOptions(contender, mapping), false);
                    sameJvm.shutdown();
                });
                Assert.assertTrue(overlapping.getMessage(),
                                  overlapping.getMessage().contains("Another Loader run is using progress directory"));
                Assert.assertEquals(0, contender.requests);

                String rejected = this.runIncrementalCli(contender, mapping, 1, "--incremental-mode", "true");
                Assert.assertTrue(rejected, rejected.contains("Another Loader run is using progress directory"));
                Assert.assertEquals(0, contender.requests);
                Assert.assertTrue(owner.submittedVertexIds.isEmpty());
            } finally {
                loader.shutdown();
            }

            this.runIncrementalCli(contender, mapping, 0, "--incremental-mode", "true", "--max-read-lines", "2");
            Assert.assertEquals(List.of("a", "b"), List.copyOf(contender.submittedVertexIds));
        }
    }

    @Test
    public void testEmbeddedCheckpointStaysInOwnedDirectoryAfterOptionsFileChanges() throws Exception {
        try (ModeServer server = new ModeServer()) {
            Path firstMapping = this.writeIncrementalCliInput(server);
            Path secondMapping = this.folder.getRoot().toPath().resolve("second-owner.json");
            Files.copy(firstMapping, secondMapping);
            LoadOptions firstOptions = finiteFileOptions(server, firstMapping);
            LoadOptions secondOptions = finiteFileOptions(server, secondMapping);
            Path secondCheckpoint = Path.of(LoadProgress.format(secondOptions, "2000-01-01"));
            Files.createDirectories(secondCheckpoint.getParent());
            byte[] originalSecondCheckpoint = "{\"vertex_progress\":13,\"edge_progress\":0,\"input_progress\":{}}"
                                              .getBytes(StandardCharsets.UTF_8);
            Files.write(secondCheckpoint, originalSecondCheckpoint);

            HugeGraphLoader first = new HugeGraphLoader(firstOptions);
            try {
                HugeGraphLoader second = new HugeGraphLoader(secondOptions, false);
                try {
                    firstOptions.file = secondMapping.toString();
                    try {
                        Assert.assertTrue(first.load());
                    } finally {
                        first.shutdown();
                    }
                    Assert.assertEquals(List.of("a", "b"), List.copyOf(server.submittedVertexIds));
                    Assert.assertFalse(second.context().closed());
                    Assert.assertArrayEquals(originalSecondCheckpoint, Files.readAllBytes(secondCheckpoint));
                    Assert.assertEquals(13L, LoadProgress.parse(secondOptions).vertexLoaded());
                    LoadProgress firstCheckpoint = LoadProgress.parse(finiteFileOptions(server, firstMapping));
                    Assert.assertEquals(2L, firstCheckpoint.vertexLoaded());
                    Assert.assertEquals(3L, firstCheckpoint.get("people").loadingItem("cli-people.csv").offset());

                    int requests = server.requests;
                    String blocked = this.runIncrementalCli(server, secondMapping, 1, "--dry-run", "true");
                    Assert.assertTrue(blocked, blocked.contains("Another Loader run is using progress directory"));
                    Assert.assertEquals(requests, server.requests);
                } finally {
                    second.shutdown();
                }
            } finally {
                first.shutdown();
            }
        }
    }

    @Test
    public void testEmbeddedLoaderCannotAdoptProgressDirectoryAfterConstruction() throws Exception {
        try (ModeServer server = new ModeServer()) {
            Path mapping = this.writeIncrementalCliInput(server);
            LoadOptions ownerOptions = finiteFileOptions(server, mapping);
            Path checkpoint = Path.of(LoadProgress.format(ownerOptions, "2000-01-01"));
            Files.createDirectories(checkpoint.getParent());
            byte[] priorCheckpoint = "{\"vertex_progress\":13,\"edge_progress\":0,\"input_progress\":{}}"
                                     .getBytes(StandardCharsets.UTF_8);
            Files.write(checkpoint, priorCheckpoint);

            LoadOptions options = finiteFileOptions(server, mapping);
            options.file = null;
            options.incrementalMode = false;
            HugeGraphLoader owner = new HugeGraphLoader(ownerOptions, false);
            try {
                HugeGraphLoader loader = new HugeGraphLoader(options, LoadMapping.of(mapping.toString()), true);
                try {
                    options.file = mapping.toString();
                    Assert.assertTrue(loader.load());
                    Assert.assertEquals(List.of("a", "b"), List.copyOf(server.submittedVertexIds));

                    LoadException rejected = null;
                    try {
                        loader.shutdown();
                    } catch (LoadException e) {
                        rejected = e;
                    }
                    Assert.assertTrue(loader.context().closed());
                    Assert.assertArrayEquals(priorCheckpoint, Files.readAllBytes(checkpoint));
                    Assert.assertEquals(13L, LoadProgress.parse(ownerOptions).vertexLoaded());
                    Assert.assertNotNull(rejected);
                    Assert.assertTrue(rejected.getMessage(),
                                      rejected.getMessage().contains("Loader has no progress directory"));
                } finally {
                    loader.shutdown();
                }
            } finally {
                owner.shutdown();
            }
        }
    }

    private void assertConcurrentCliRejected(ModeServer owner, Path mapping, boolean incremental,
                                             ModeServer contender, Path contenderMapping, String... contenderArgs)
                                             throws Exception {
        CountDownLatch entered = new CountDownLatch(1);
        CountDownLatch release = new CountDownLatch(1);
        owner.beforeLoadingModeWrite = () -> {
            entered.countDown();
            awaitGate(release, 30);
        };
        Path log = this.folder.newFile().toPath();
        Process process = this.startIncrementalCli(owner, mapping, log, 40, "--incremental-mode",
                                                   Boolean.toString(incremental), "--max-read-lines", "2");
        try {
            Assert.assertTrue("Owner did not reach loading mode", entered.await(10, TimeUnit.SECONDS));
            String rejected = this.runIncrementalCli(contender, contenderMapping, 1, contenderArgs);
            Assert.assertTrue(rejected, rejected.contains("Another Loader run is using progress directory"));
            LoadOptions embeddedOptions = finiteFileOptions(contender, contenderMapping);
            Throwable embeddedRejection =
                    Assert.assertThrows(LoadException.class, () -> new HugeGraphLoader(embeddedOptions));
            Assert.assertTrue(embeddedRejection.getMessage(),
                              embeddedRejection.getMessage().contains("Another Loader run is using progress directory"));
            Assert.assertEquals(0, contender.requests);
            Assert.assertTrue("Owner exited before the contender was rejected", process.isAlive());
            release.countDown();
            awaitIncrementalCli(process, log, 0);
        } finally {
            release.countDown();
            stopIncrementalCli(process);
        }
    }

    @Test
    public void testIncrementalCliRejectsCheckpointForDifferentServer() throws Exception {
        try (ModeServer first = new ModeServer(); ModeServer second = new ModeServer()) {
            Path mapping = this.writeIncrementalCliInput(first);
            second.sumAmounts = true;
            LoadOptions options = finiteFileOptions(first, mapping);
            this.runIncrementalCli(first, mapping, 0, "--incremental-mode", "true", "--max-read-lines", "2");
            Assert.assertEquals(List.of("a", "b"), List.copyOf(first.submittedVertexIds));
            Path checkpoint = incrementalCliCheckpoint(options);
            byte[] priorCheckpoint = Files.readAllBytes(checkpoint);

            String rejected = this.runIncrementalCli(second, mapping, 1, "--incremental-mode", "true");

            Assert.assertEquals(0, second.requests);
            Assert.assertArrayEquals(priorCheckpoint, Files.readAllBytes(checkpoint));
            Assert.assertTrue(rejected, rejected.contains("Checkpoint target does not match"));

            int firstRequests = first.requests;
            String unguarded = this.runIncrementalCli(first, mapping, 1, "--incremental-mode", "false");
            Assert.assertTrue(unguarded, unguarded.contains("Checkpoint has a guarded target binding"));
            Assert.assertEquals(firstRequests, first.requests);
            Assert.assertArrayEquals(priorCheckpoint, Files.readAllBytes(checkpoint));

            LoadOptions offline = new LoadOptions();
            offline.file = mapping.toString();
            SchemaCache schema = new SchemaCache(List.of(), List.of(), List.of());
            LoadContext offlineContext = LoadContext.forOffline(offline, schema);
            Assert.assertNull(offlineContext.client());
            offlineContext.close();
            Assert.assertEquals(firstRequests, first.requests);
            Assert.assertArrayEquals(priorCheckpoint, Files.readAllBytes(checkpoint));

            this.runIncrementalCli(first, mapping, 0, "--incremental-mode", "true");
            Assert.assertEquals(List.of("a", "b", "c", "d"), List.copyOf(first.submittedVertexIds));
        }
    }

    @Test
    public void testIncrementalCliRejectsLegacyUnboundCheckpoint() throws Exception {
        try (ModeServer server = new ModeServer()) {
            Path mapping = this.writeIncrementalCliInput(server);
            LoadOptions options = finiteFileOptions(server, mapping);
            Path checkpoint = Path.of(LoadProgress.format(options, "2000-01-01"));
            Files.createDirectories(checkpoint.getParent());
            byte[] priorCheckpoint = "{\"vertex_progress\":7,\"edge_progress\":0,\"input_progress\":{}}"
                                     .getBytes(StandardCharsets.UTF_8);
            Files.write(checkpoint, priorCheckpoint);
            Assert.assertEquals(7L, LoadProgress.read(checkpoint.toFile()).vertexLoaded());

            String rejected = this.runIncrementalCli(server, mapping, 1, "--incremental-mode", "true",
                                                     "--max-read-lines", "2");

            Assert.assertEquals(0, server.requests);
            Assert.assertArrayEquals(priorCheckpoint, Files.readAllBytes(checkpoint));
            Assert.assertTrue(rejected, rejected.contains("Checkpoint has no guarded target binding"));
            IncrementalRunGuard.requireClear(checkpoint.getParent());
        }
    }

    @Test
    public void testOrdinarySingleCsvResumesLegacyProgressWithoutCap() throws Exception {
        try (ModeServer server = new ModeServer()) {
            Path source = this.folder.newFile("legacy-upsert.csv").toPath();
            Files.write(source, List.of("id", "a", "b", "c", "d"));
            Path mapping = this.folder.newFile("legacy-upsert.json").toPath();
            writePersonFileMapping(mapping, source, Compression.NONE);
            LoadOptions options = finiteFileOptions(server, mapping);
            this.loadFile(options);
            Assert.assertFalse(LoadProgress.parse(options).guarded());

            this.runIncrementalCli(server, mapping, 0, "--incremental-mode", "true");
            Assert.assertEquals(List.of("a", "b", "c", "d"), List.copyOf(server.submittedVertexIds));
            Assert.assertFalse(LoadProgress.parse(options).guarded());
        }
    }

    @Test
    public void testProtectedCsvMigratesLegacySchemaRunAndResumes() throws Exception {
        try (ModeServer server = new ModeServer()) {
            Path mapping = this.writeIncrementalCliInput(server);
            Path schema = this.folder.newFile("existing-schema.groovy").toPath();
            this.runIncrementalCli(server, mapping, 0, "--incremental-mode", "true", "--max-read-lines", "2",
                                   "--schema", schema.toString());
            LoadOptions options = finiteFileOptions(server, mapping);
            Path checkpoint = incrementalCliCheckpoint(options);
            byte[] legacy = Files.readAllBytes(checkpoint);
            Assert.assertEquals(List.of("a", "b"), List.copyOf(server.submittedVertexIds));
            Assert.assertFalse(LoadProgress.parse(options).guarded());

            int requests = server.requests;
            this.runIncrementalCli(server, mapping, 0, "--incremental-mode", "true",
                                   "--migrate-legacy-csv-checkpoint", "true");
            Assert.assertEquals(requests, server.requests);
            LoadProgress migrated = LoadProgress.read(checkpoint.toFile());
            Assert.assertTrue(migrated.guarded());
            Assert.assertEquals(3L, migrated.get("people").loadingItem("cli-people.csv").offset());
            byte[] bound = Files.readAllBytes(checkpoint);
            String repeated = this.runIncrementalCli(server, mapping, 1, "--incremental-mode", "true",
                                                     "--migrate-legacy-csv-checkpoint", "true");
            Assert.assertTrue(repeated, repeated.contains("already has a target binding"));
            Assert.assertArrayEquals(bound, Files.readAllBytes(checkpoint));
            Assert.assertEquals(requests, server.requests);
            Path keep = checkpoint.getParent().resolve(".loader-checkpoint-staging");
            try (var backups = Files.list(keep)) {
                Path backup = backups.filter(path -> path.getFileName().toString().startsWith("legacy-"))
                                     .findFirst().orElseThrow();
                Assert.assertArrayEquals(legacy, Files.readAllBytes(backup));
            }
            this.runIncrementalCli(server, mapping, 0, "--incremental-mode", "true");
            Assert.assertEquals(List.of("a", "b", "c", "d"), List.copyOf(server.submittedVertexIds));
            Assert.assertEquals(Map.of("a", 5, "b", 5, "c", 5, "d", 5), server.vertexAmounts);
        }
    }

    @Test
    public void testLegacyMigrationRejectsInvalidSourceProgress() throws Exception {
        try (ModeServer server = new ModeServer()) {
            Path mapping = this.writeIncrementalCliInput(server);
            Path schema = this.folder.newFile("previous-schema.groovy").toPath();
            this.runIncrementalCli(server, mapping, 0, "--incremental-mode", "true", "--max-read-lines", "2",
                                   "--schema", schema.toString());
            Path source = mapping.resolveSibling("cli-people.csv");
            Path checkpoint = incrementalCliCheckpoint(finiteFileOptions(server, mapping));
            String[] migrate = {"--incremental-mode", "true", "--migrate-legacy-csv-checkpoint", "true"};
            byte[] originalSource = Files.readAllBytes(source);
            FileTime modified = Files.getLastModifiedTime(source);
            Files.writeString(source, "id,amount\na,5\nb,5\nc,6\nd,5\n");
            Files.setLastModifiedTime(source, modified);
            byte[] originalCheckpoint = Files.readAllBytes(checkpoint);
            int requests = server.requests;
            String changed = this.runIncrementalCli(server, mapping, 1, migrate);
            Assert.assertTrue(changed, changed.contains("does not match the legacy checkpoint"));
            Assert.assertArrayEquals(originalCheckpoint, Files.readAllBytes(checkpoint));

            Files.write(source, originalSource);
            Files.setLastModifiedTime(source, modified);
            String invalid = new String(originalCheckpoint, StandardCharsets.UTF_8)
                             .replaceAll("\"offset\"\\s*:\\s*3", "\"offset\":99");
            Files.writeString(checkpoint, invalid);
            String beyondEof = this.runIncrementalCli(server, mapping, 1, migrate);
            Assert.assertTrue(beyondEof, beyondEof.contains("beyond the end of CSV file"));
            Assert.assertEquals(invalid, Files.readString(checkpoint));

            Files.write(checkpoint, originalCheckpoint);
            LoadProgress legacy = LoadProgress.read(checkpoint.toFile());
            InputProgress input = legacy.get("people");
            input.addLoadedItem("cli-people.csv", input.loadingItems().remove("cli-people.csv"));
            String earlyCompletion = JsonUtil.toJson(legacy);
            Files.writeString(checkpoint, earlyCompletion);
            String premature = this.runIncrementalCli(server, mapping, 1, migrate);
            Assert.assertTrue(premature, premature.contains("complete before EOF"));
            Assert.assertEquals(earlyCompletion, Files.readString(checkpoint));
            Assert.assertEquals(requests, server.requests);
            IncrementalRunGuard.requireClear(checkpoint.getParent());
        }
    }

    @Test
    public void testIncrementalCliBlocksRetryAfterLostWriteResponse() throws Exception {
        try (ModeServer server = new ModeServer()) {
            Path mapping = this.writeIncrementalCliInput(server);
            LoadOptions options = finiteFileOptions(server, mapping);
            this.runIncrementalCli(server, mapping, 0, "--incremental-mode", "true", "--max-read-lines", "2");
            Path checkpoint = incrementalCliCheckpoint(options);
            byte[] priorCheckpoint = Files.readAllBytes(checkpoint);

            server.dropVertexWriteResponse = true;
            String failed = this.runIncrementalCli(server, mapping, 1, "--incremental-mode", "true");
            Assert.assertEquals(Map.of("a", 5, "b", 5, "c", 5, "d", 5), server.vertexAmounts);
            Assert.assertEquals(List.of("a", "b", "c", "d"), List.copyOf(server.submittedVertexIds));
            Assert.assertArrayEquals(priorCheckpoint, Files.readAllBytes(checkpoint));
            InputProgress remaining = LoadProgress.parse(options).get("people");
            Assert.assertEquals(3L, remaining.loadingItem("cli-people.csv").offset());
            Assert.assertTrue(failed, failed.contains("Reconcile the target"));

            int requestsAfterFailure = server.requests;
            server.dropVertexWriteResponse = false;
            String retry = this.runIncrementalCli(server, mapping, 1, "--incremental-mode", "true");
            String replay = this.runIncrementalCli(server, mapping, 1, "--failure-mode", "true");
            Assert.assertEquals(requestsAfterFailure, server.requests);
            Assert.assertTrue(retry, retry.contains("before removing"));
            Assert.assertTrue(replay, replay.contains("before removing"));
        }
    }

    @Test
    public void testEmbeddedLoaderRefusesFirstUncertainGuardedWrite() throws Exception {
        try (ModeServer server = new ModeServer()) {
            Path mapping = this.writeIncrementalCliInput(server);
            LoadOptions options = finiteFileOptions(server, mapping);
            options.incrementalMode = false;
            server.dropVertexWriteResponse = true;
            String failed = this.runIncrementalCli(server, mapping, 1, "--incremental-mode", "true",
                                                   "--max-read-lines", "2");
            Assert.assertTrue(failed, failed.contains("Reconcile the target"));
            Assert.assertEquals(2, server.vertexAmounts.size());
            int requests = server.requests;
            Throwable rejected = Assert.assertThrows(LoadException.class, () -> new HugeGraphLoader(options));
            Assert.assertTrue(rejected.getMessage(), rejected.getMessage().contains("before removing"));
            Assert.assertEquals(requests, server.requests);
        }
    }

    private static Path incrementalCliCheckpoint(LoadOptions options) throws IOException {
        Path progressDir = Path.of(LoadProgress.format(options, "unused")).getParent();
        try (var files = Files.list(progressDir)) {
            return files.filter(path -> path.getFileName().toString().startsWith(Constants.LOAD_PROGRESS))
                        .findFirst().orElseThrow();
        }
    }

    @Test
    public void testOrdinaryCsvRejectionKeepsCheckpointAndAllowsFailureReplay() throws Exception {
        try (ModeServer server = new ModeServer()) {
            Path inputs = this.folder.newFolder("ordinary-recovery").toPath();
            Files.write(inputs.resolve("a.csv"), List.of("id", "a", "b"));
            Path mapping = this.folder.newFile("resume-ordinary.json").toPath();
            writePersonFileMapping(mapping, inputs, Compression.NONE);
            String[] capped = {"--incremental-mode", "true", "--max-read-lines", "2",
                               "--batch-failure-fallback", "false"};
            this.runIncrementalCli(server, mapping, 0, capped);
            Path checkpoint = incrementalCliCheckpoint(finiteFileOptions(server, mapping));
            Path directory = checkpoint.getParent();
            byte[] confirmed = Files.readAllBytes(checkpoint);
            Assert.assertFalse(LoadProgress.read(checkpoint.toFile()).guarded());
            IncrementalRunGuard.requireClear(directory);
            // A later file can be added to an ordinary directory between successful imports.
            Files.write(inputs.resolve("b.csv"), List.of("id", "c", "d"));

            server.rejectVertices = true;
            String failed = this.runIncrementalCli(server, mapping, 1, "--incremental-mode", "true",
                                                   "--batch-failure-fallback", "false");
            Assert.assertTrue(failed, failed.contains("Reconcile the target"));
            Assert.assertEquals(List.of("a", "b"), List.copyOf(server.submittedVertexIds));
            Assert.assertArrayEquals(confirmed, Files.readAllBytes(checkpoint));

            server.rejectVertices = false;
            int requests = server.requests;
            String blocked = this.runIncrementalCli(server, mapping, 1, capped);
            Assert.assertTrue(blocked, blocked.contains("before removing"));
            Assert.assertEquals(requests, server.requests);

            this.runIncrementalCli(server, mapping, 0, "--failure-mode", "true");
            Assert.assertEquals(List.of("a", "b", "c", "d"), List.copyOf(server.submittedVertexIds));
            assertOnlyCheckpoint(checkpoint, confirmed);
            Assert.assertThrows(IOException.class, () -> IncrementalRunGuard.requireClear(directory));
        }
    }

    @Test
    public void testOrdinaryCsvDirectoryResumesBeforeFirstFileCompletes() throws Exception {
        try (ModeServer server = new ModeServer()) {
            Path inputs = this.folder.newFolder("ordinary-capped").toPath();
            Files.write(inputs.resolve("a.csv"), List.of("id", "a", "b", "c", "d"));
            Files.write(inputs.resolve("b.csv"), List.of("id", "e", "f"));
            Path mapping = this.folder.newFile("capped-ordinary.json").toPath();
            writePersonFileMapping(mapping, inputs, Compression.NONE);
            String[] capped = {"--incremental-mode", "true", "--max-read-lines", "2"};

            this.runIncrementalCli(server, mapping, 0, capped);
            InputProgress progress = LoadProgress.parse(finiteFileOptions(server, mapping)).get("people");
            Assert.assertTrue(progress.loadedItems().isEmpty());
            Assert.assertEquals(3L, progress.loadingItem("a.csv").offset());
            this.runIncrementalCli(server, mapping, 0, capped);
            this.runIncrementalCli(server, mapping, 0, capped);
            Assert.assertEquals(List.of("a", "b", "c", "d", "e", "f"), List.copyOf(server.submittedVertexIds));
        }
    }

    @Test
    public void testOrdinaryCsvShutdownKeepsPreviousCheckpoint() throws Exception {
        try (ModeServer server = new ModeServer()) {
            Path inputs = this.folder.newFolder("ordinary-shutdown").toPath();
            Files.write(inputs.resolve("a.csv"), List.of("id", "a", "b"));
            Path mapping = this.folder.newFile("shutdown-ordinary.json").toPath();
            writePersonFileMapping(mapping, inputs, Compression.NONE);
            String[] capped = {"--incremental-mode", "true", "--max-read-lines", "2"};
            this.runIncrementalCli(server, mapping, 0, capped);
            LoadOptions options = finiteFileOptions(server, mapping);
            Path checkpoint = incrementalCliCheckpoint(options);
            byte[] confirmed = Files.readAllBytes(checkpoint);
            Files.write(inputs.resolve("b.csv"), List.of("id", "c", "d"));
            CountDownLatch entered = new CountDownLatch(1);
            CountDownLatch release = new CountDownLatch(1);
            server.afterVertexWrite = () -> {
                entered.countDown();
                awaitGate(release, 20);
            };
            Path log = this.folder.newFile().toPath();
            Process process = this.startIncrementalCli(server, mapping, log, 3, capped);
            try {
                Assert.assertTrue("Server never applied the batch", entered.await(10, TimeUnit.SECONDS));
                process.destroy();
                // Keep the response pending until the process has shut down.
                Assert.assertTrue("Loader did not exit", process.waitFor(15, TimeUnit.SECONDS));
                Assert.assertNotEquals(0, process.exitValue());
                Assert.assertEquals(List.of("a", "b", "c", "d"), List.copyOf(server.submittedVertexIds));
                assertOnlyCheckpoint(checkpoint, confirmed);
                Assert.assertThrows(IOException.class,
                                    () -> IncrementalRunGuard.requireClear(checkpoint.getParent()));
            } finally {
                release.countDown();
                stopIncrementalCli(process);
            }
        }
    }

    private static void assertOnlyCheckpoint(Path checkpoint, byte[] contents) throws IOException {
        try (var files = Files.list(checkpoint.getParent())) {
            Assert.assertEquals(List.of(checkpoint),
                                files.filter(path -> path.getFileName().toString().startsWith(Constants.LOAD_PROGRESS))
                                     .toList());
        }
        Assert.assertArrayEquals(contents, Files.readAllBytes(checkpoint));
    }

    private Path writeIncrementalCliInput(ModeServer server) throws IOException {
        server.sumAmounts = true;
        Path source = this.folder.newFile("cli-people.csv").toPath();
        Files.write(source, List.of("id,amount", "a,5", "b,5", "c,5", "d,5"));
        Path mapping = this.folder.newFile("cli-people.json").toPath();
        writeIncrementalCliMapping(mapping, source, Map.of());
        return mapping;
    }

    private static void writeIncrementalCliMapping(Path mapping, Path source,
                                                   Map<String, Map<String, Object>> valueMapping) throws IOException {
        Files.writeString(mapping, JsonUtil.toJson(Map.of("version", "2.0", "structs", List.of(Map.of(
                "id", "people", "input", Map.of("type", "FILE", "format", "CSV", "path", source.toString()),
                "vertices", List.of(Map.of("label", "person", "id", "id", "value_mapping", valueMapping,
                                           "update_strategies", Map.of("amount", "SUM"))))))));
    }

    private String runIncrementalCli(ModeServer server, Path mapping, int exit, String... args) throws Exception {
        Path log = this.folder.newFile().toPath();
        Process process = this.startIncrementalCli(server, mapping, log, 2, args);
        try {
            return awaitIncrementalCli(process, log, exit);
        } finally {
            stopIncrementalCli(process);
        }
    }

    private Process startIncrementalCli(ModeServer server, Path mapping, Path log, int timeout, String... args)
                                        throws IOException {
        Path java = Path.of(System.getProperty("java.home"), "bin", "java");
        String classPath = System.getProperty("surefire.test.class.path", System.getProperty("java.class.path"));
        List<String> command = new ArrayList<>(List.of(java.toString(), "-Xmx128m", "-XX:ActiveProcessorCount=2",
                "-cp", classPath, HugeGraphLoader.class.getName(), "--host", "127.0.0.1",
                "--port", Integer.toString(server.server.getAddress().getPort()), "--graph", "hugegraph",
                "--file", mapping.toString(), "--batch-size", "2", "--batch-insert-threads", "1",
                "--single-insert-threads", "1", "--parser-threads", "1", "--retry-interval", "1",
                "--timeout", Integer.toString(timeout), "--print-progress", "false"));
        command.addAll(Arrays.asList(args));
        return new ProcessBuilder(command).redirectErrorStream(true).redirectOutput(log.toFile()).start();
    }

    private static String awaitIncrementalCli(Process process, Path log, int exit) throws Exception {
        Assert.assertTrue("Loader subprocess did not exit", process.waitFor(20, TimeUnit.SECONDS));
        String output = Files.readString(log);
        Assert.assertEquals(output, exit, process.exitValue());
        return output;
    }

    private static void stopIncrementalCli(Process process) throws InterruptedException {
        if (process.isAlive()) {
            process.destroyForcibly();
            process.waitFor(5, TimeUnit.SECONDS);
        }
    }

    @Test
    public void testIncrementalSplitCsvDoesNotSkipEdgePrefix() throws Exception {
        try (ModeServer server = new ModeServer()) {
            Path source = this.folder.newFile("mixed.csv").toPath();
            Files.write(source, List.of("id,src,dst", "a,a,a", "b,b,a", "c,c,a", "d,d,a"));
            Path mapping = this.folder.newFile("mixed.json").toPath();
            Files.writeString(mapping, JsonUtil.toJson(Map.of(
                    "version", "2.0", "structs", List.of(Map.of(
                            "id", "mixed", "input", Map.of("type", "FILE", "path", source.toString()),
                            "vertices", List.of(Map.of("label", "person", "id", "id",
                                                       "ignored", List.of("src", "dst"))),
                            "edges", List.of(Map.of("label", "knows", "source", List.of("src"),
                                                    "target", List.of("dst"), "ignored", List.of("id"))))))));

            LoadOptions options = finiteFileOptions(server, mapping);
            options.checkVertex = true;
            this.loadFile(options);
            Assert.assertEquals(List.of("a", "b"), List.copyOf(server.submittedVertexIds));
            Assert.assertTrue(server.submittedEdgeIds.isEmpty());
            InputProgress firstCheckpoint = LoadProgress.parse(options).get("mixed");

            options.maxReadLines = -1;
            this.loadFile(options);
            Assert.assertEquals(List.of("a->a", "b->a", "c->a", "d->a"), List.copyOf(server.submittedEdgeIds));
            Assert.assertNull(firstCheckpoint);
        }
    }

    @Test
    public void testFiniteCsvDoesNotKeepPartialCheckpointAfterWriteFailure() throws Exception {
        try (ModeServer server = new ModeServer()) {
            server.rejectVertices = true;
            Path source = this.folder.newFile("rejected.csv").toPath();
            Files.write(source, List.of("id", "a", "b", "c"));
            Path mapping = this.folder.newFile("rejected.json").toPath();
            writePersonFileMapping(mapping, source, Compression.NONE);
            LoadOptions options = finiteFileOptions(server, mapping);
            options.retryTimes = 0;
            options.batchFailureFallback = false;
            HugeGraphLoader loader = new HugeGraphLoader(options, LoadMapping.of(options.file));

            try {
                Assert.assertFalse(loader.load());
            } finally {
                loader.shutdown();
            }
            Assert.assertNull(LoadProgress.parse(options).get("people"));
        }
    }

    @Test
    public void testFiniteOrcDoesNotKeepPartialCheckpoint() throws Exception {
        Path source = this.folder.getRoot().toPath().resolve("people.orc");
        writeOrcRows(source, List.of("a", "b", "c"));
        this.assertColumnarCheckpointDiscarded(source, Compression.ORC);
    }

    private static void writeOrcRows(Path source, List<String> ids) throws IOException {
        OrcFile.WriterOptions writerOptions = OrcFile.writerOptions(new Configuration())
                .inspector(TypeInfoUtils.getStandardJavaObjectInspectorFromTypeInfo(
                        TypeInfoUtils.getTypeInfoFromTypeString("struct<id:string>")));
        try (Writer writer = OrcFile.createWriter(new org.apache.hadoop.fs.Path(source.toUri()), writerOptions)) {
            for (String id : ids) {
                writer.addRow(List.of(id));
            }
        }
    }

    @Test
    public void testFiniteParquetDoesNotKeepPartialCheckpoint() throws Exception {
        Path source = this.folder.getRoot().toPath().resolve("people.parquet");
        writeParquetRows(source, List.of("a", "b", "c"));
        this.assertColumnarCheckpointDiscarded(source, Compression.PARQUET);
    }

    private static void writeParquetRows(Path source, List<String> ids) throws IOException {
        Configuration conf = new Configuration();
        conf.set("fs.file.impl", "org.apache.hadoop.fs.RawLocalFileSystem");
        MessageType schema = MessageTypeParser.parseMessageType("message person { required binary id (UTF8); }");
        SimpleGroupFactory rows = new SimpleGroupFactory(schema);
        try (ParquetWriter<Group> writer = ExampleParquetWriter
                .builder(new org.apache.hadoop.fs.Path(source.toUri()))
                .withConf(conf).withType(schema).withCompressionCodec(CompressionCodecName.SNAPPY).build()) {
            for (String id : ids) {
                writer.write(rows.newGroup().append("id", id));
            }
        }
    }

    @Test
    public void testFiniteOrcDirectoryRetainsOnlyCompletedFiles() throws Exception {
        Path source = this.folder.newFolder("orc-files").toPath();
        writeOrcRows(source.resolve("first.orc"), List.of("a"));
        writeOrcRows(source.resolve("second.orc"), List.of("b", "c", "d"));
        this.assertColumnarDirectoryResumes(source, Compression.ORC, "first.orc");
    }

    @Test
    public void testFiniteParquetDirectoryRetainsOnlyCompletedFiles() throws Exception {
        Path source = this.folder.newFolder("parquet-files").toPath();
        writeParquetRows(source.resolve("first.parquet"), List.of("a"));
        writeParquetRows(source.resolve("second.parquet"), List.of("b", "c", "d"));
        this.assertColumnarDirectoryResumes(source, Compression.PARQUET, "first.parquet");
    }

    private void assertColumnarDirectoryResumes(Path source, Compression compression, String completed)
                                                throws Exception {
        try (ModeServer server = new ModeServer()) {
            Path mapping = this.folder.newFile("columnar.json").toPath();
            writePersonFileMapping(mapping, source, compression);
            LoadOptions options = finiteFileOptions(server, mapping);

            this.loadFile(options);
            Assert.assertEquals(List.of("a", "b"), List.copyOf(server.submittedVertexIds));
            InputProgress checkpoint = LoadProgress.parse(options).get("people");
            Assert.assertNotNull(checkpoint);
            Assert.assertEquals(Set.of(completed), checkpoint.loadedItems().keySet());

            options.maxReadLines = -1;
            this.loadFile(options);
            Assert.assertEquals(List.of("a", "b", "b", "c", "d"), List.copyOf(server.submittedVertexIds));
            Assert.assertTrue(checkpoint.loadingItems().isEmpty());
        }
    }

    private void assertColumnarCheckpointDiscarded(Path source, Compression compression) throws Exception {
        try (ModeServer server = new ModeServer()) {
            Path mapping = this.folder.newFile("people.json").toPath();
            writePersonFileMapping(mapping, source, compression);
            LoadOptions options = finiteFileOptions(server, mapping);

            this.loadFile(options);
            Assert.assertEquals(List.of("a", "b"), List.copyOf(server.submittedVertexIds));
            Assert.assertNull(LoadProgress.parse(options).get("people"));

            options.maxReadLines = -1;
            this.loadFile(options);
            Assert.assertEquals(List.of("a", "b", "a", "b", "c"), List.copyOf(server.submittedVertexIds));
        }
    }

    private static void writePersonFileMapping(Path mapping, Path source, Compression compression)
                                               throws IOException {
        writePersonFileMapping(mapping, source, compression, null);
    }

    private static void writePersonFileMapping(Path mapping, Path source, Compression compression, String skipRegex)
                                               throws IOException {
        Map<String, Object> input = new HashMap<>();
        input.put("type", "FILE");
        input.put("path", source.toString());
        input.put("format", "CSV");
        input.put("compression", compression.name());
        if (skipRegex != null) {
            input.put("skipped_line", Map.of("regex", skipRegex));
        }
        if (compression == Compression.ORC || compression == Compression.PARQUET) {
            input.put("file_filter", Map.of("extensions", List.of(compression.string())));
        }
        Files.writeString(mapping, JsonUtil.toJson(Map.of(
                "version", "2.0", "structs", List.of(Map.of(
                        "id", "people", "input", input,
                        "vertices", List.of(Map.of("label", "person", "id", "id")))))));
    }

    private static LoadOptions finiteFileOptions(ModeServer server, Path mapping) {
        LoadOptions options = new LoadOptions();
        options.host = "127.0.0.1";
        options.port = server.server.getAddress().getPort();
        options.file = mapping.toString();
        options.incrementalMode = true;
        options.testMode = true;
        options.printProgress = false;
        options.parseThreads = 1;
        options.batchInsertThreads = 1;
        options.batchSize = 2;
        options.maxReadLines = 2;
        return options;
    }

    private void loadFile(LoadOptions options) {
        HugeGraphLoader loader = new HugeGraphLoader(options, LoadMapping.of(options.file));
        try {
            Assert.assertTrue(loader.load());
        } finally {
            loader.shutdown();
        }
    }

    @Test
    public void testUnstartedShutdownPreservesCheckpoint() throws Exception {
        try (ModeServer server = new ModeServer()) {
            LoadOptions options = new LoadOptions();
            options.host = "127.0.0.1";
            options.port = server.server.getAddress().getPort();
            options.file = this.folder.newFile("unstarted.json").getAbsolutePath();
            options.incrementalMode = true;
            File checkpoint = new File(LoadProgress.format(options, "2000-01-01"));
            Files.createDirectories(checkpoint.toPath().getParent());
            String saved = "{\"vertex_progress\":7,\"edge_progress\":0,\"input_progress\":{}}";
            Files.writeString(checkpoint.toPath(), saved);
            HugeGraphLoader loader = new HugeGraphLoader(options, new LoadMapping(Collections.emptyList()));
            Assert.assertEquals(7L, loader.context().oldProgress().vertexLoaded());

            loader.shutdown();

            Assert.assertTrue(loader.context().closed());
            Assert.assertEquals(saved, Files.readString(checkpoint.toPath()));
            Assert.assertFalse(new File(LoadProgress.format(options, loader.context().timestamp())).exists());
        }
    }

    @Test
    public void testEmbeddedShutdownHookDoesNotReplaceExistingCheckpoint() throws Exception {
        try (ModeServer server = new ModeServer()) {
            LoadOptions options = new LoadOptions();
            options.host = "127.0.0.1";
            options.port = server.server.getAddress().getPort();
            options.file = this.folder.newFile("embedded.json").getAbsolutePath();
            options.incrementalMode = true;
            File checkpoint = new File(LoadProgress.format(options, "2000-01-01"));
            Files.createDirectories(checkpoint.toPath().getParent());
            String saved = "{\"vertex_progress\":7,\"edge_progress\":0,\"input_progress\":{}}";
            Files.writeString(checkpoint.toPath(), saved);
            HugeGraphLoader loader = new HugeGraphLoader(options, new LoadMapping(Collections.emptyList()), false);
            Assert.assertEquals(7L, loader.context().oldProgress().vertexLoaded());
            set(loader, "loadStarted", true);
            loader.context().newProgress().plusVertexLoaded(99);

            ((Thread) field(loader, "shutdownHook")).run();

            Assert.assertTrue(loader.context().closed());
            Assert.assertEquals(saved, Files.readString(checkpoint.toPath()));
            Assert.assertFalse(new File(LoadProgress.format(options, loader.context().timestamp())).exists());
        }
    }

    @Test
    public void testDefaultLoaderShutdownStillWritesProgress() throws Exception {
        try (ModeServer server = new ModeServer()) {
            LoadOptions options = new LoadOptions();
            options.host = "127.0.0.1";
            options.port = server.server.getAddress().getPort();
            options.file = this.folder.newFile("standalone.json").getAbsolutePath();
            HugeGraphLoader loader = new HugeGraphLoader(options, new LoadMapping(Collections.emptyList()));
            set(loader, "loadStarted", true);
            loader.context().newProgress().plusVertexLoaded(7);

            loader.shutdown();

            File checkpoint = new File(LoadProgress.format(options, loader.context().timestamp()));
            Assert.assertTrue(loader.context().closed());
            Assert.assertEquals(7L, LoadProgress.read(checkpoint).vertexLoaded());
        }
    }

    @Test
    public void testClosedLoaderUnregistersOwnHook() throws Exception {
        for (boolean failed : new boolean[]{false, true}) {
            try (ModeServer server = new ModeServer()) {
                LoadOptions options = new LoadOptions();
                options.host = "127.0.0.1";
                options.port = server.server.getAddress().getPort();
                options.file = this.folder.newFile("hook-" + failed + ".json").getAbsolutePath();
                HugeGraphLoader loader = new HugeGraphLoader(options, new LoadMapping(Collections.emptyList()));
                Field field = HugeGraphLoader.class.getDeclaredField("shutdownHook");
                field.setAccessible(true);
                Thread hook = (Thread) field.get(loader);
                RuntimeException failure = new IllegalStateException("loading failed");
                try {
                    if (failed) {
                        loader.context().failLoading(failure);
                        try {
                            loader.shutdown();
                            Assert.fail("shutdown must retain the loading failure");
                        } catch (RuntimeException actual) {
                            Assert.assertSame(failure, actual);
                        }
                    } else {
                        loader.shutdown();
                    }
                    Assert.assertTrue(loader.context().closed());
                    Assert.assertFalse(Runtime.getRuntime().removeShutdownHook(hook));
                    loader.shutdown();
                } finally {
                    Runtime.getRuntime().removeShutdownHook(hook);
                }
            }
        }
    }

    @Test
    public void testLoaderResetFailurePreservesIndependentAndLoadingFailures() throws Exception {
        this.assertLoaderShutdownFailure(true);
    }

    @Test
    public void testLoaderSuccessfulResetPreservesLoadingFailureIdentity() throws Exception {
        this.assertLoaderShutdownFailure(false);
    }

    private void assertLoaderShutdownFailure(boolean rejectReset) throws Exception {
        try (ModeServer server = new ModeServer()) {
            server.mode = GraphMode.NONE;
            LoadOptions options = new LoadOptions();
            options.host = "127.0.0.1";
            options.port = server.server.getAddress().getPort();
            options.file = this.folder.newFile("reset-" + rejectReset + ".json").getAbsolutePath();
            HugeGraphLoader loader = new HugeGraphLoader(options, new LoadMapping(Collections.emptyList()));
            Thread hook = (Thread) field(loader, "shutdownHook");
            LoadContext context = loader.context();
            Object manager = field(loader, "manager");
            ExecutorService batch = (ExecutorService) field(manager, "batchService");
            ExecutorService single = (ExecutorService) field(manager, "singleService");
            try {
                // Start both actual native pools; shutdown must drain and terminate them.
                batch.submit(() -> { }).get();
                single.submit(() -> { }).get();
                context.setLoadingMode();
                OkHttpClient transport = (OkHttpClient) field(field(context.client(), "client"), "client");
                RuntimeException original = new IllegalStateException("recorded loading failure");
                context.failLoading(original);
                if (rejectReset) {
                    server.failure = "Independent reset denied";
                }
                RuntimeException actual = null;
                try {
                    loader.shutdown();
                    Assert.fail("Shutdown must report the recorded failure");
                } catch (RuntimeException failure) {
                    actual = failure;
                }
                if (rejectReset) {
                    Assert.assertTrue("Reset failure must remain primary", actual instanceof LoadException);
                    Assert.assertNotSame(original, actual);
                    Assert.assertTrue(actual.getCause() instanceof ServerException);
                    Assert.assertEquals("Independent reset denied", actual.getCause().getMessage());
                    Assert.assertEquals(1, actual.getSuppressed().length);
                    Assert.assertSame(original, actual.getSuppressed()[0]);
                    Assert.assertEquals(GraphMode.LOADING, server.mode);
                    Assert.assertEquals(Boolean.TRUE, field(context, "loadingModeSet"));
                } else {
                    Assert.assertSame(original, actual);
                    Assert.assertEquals(0, actual.getSuppressed().length);
                    Assert.assertEquals(GraphMode.NONE, server.mode);
                    Assert.assertEquals(Boolean.FALSE, field(context, "loadingModeSet"));
                }
                assertAcyclic(actual, Collections.newSetFromMap(new IdentityHashMap<>()));
                Assert.assertTrue(context.closed());
                Assert.assertTrue(batch.isTerminated());
                Assert.assertTrue(single.isTerminated());
                Assert.assertTrue(transport.dispatcher().executorService().isShutdown());
                Assert.assertEquals(0, transport.connectionPool().connectionCount());
                Assert.assertFalse(Runtime.getRuntime().removeShutdownHook(hook));
                Assert.assertEquals(1, server.modeReads);
                Assert.assertEquals(2, server.modeWrites);
                loader.shutdown();
                Assert.assertEquals(1, server.modeReads);
                Assert.assertEquals(2, server.modeWrites);
            } finally {
                server.failure = null;
                try {
                    loader.shutdown();
                } catch (RuntimeException ignored) {
                    // Retain the original assertion while closing the actual native resources.
                }
                Runtime.getRuntime().removeShutdownHook(hook);
            }
        }
    }

    @Test
    public void testLoaderPromotesFatalCloseOverOrdinaryResetFailure() throws Exception {
        this.assertFatalLoaderShutdown(false, false, false);
    }

    @Test
    public void testLoaderPreservesFatalResetAndRecordedLoadingFailure() throws Exception {
        this.assertFatalLoaderShutdown(true, false, false);
    }

    @Test
    public void testLoaderDoesNotSuppressFatalFailureOnItself() throws Exception {
        this.assertFatalLoaderShutdown(true, true, false);
    }

    @Test
    public void testLoaderDoesNotCreateFatalResetCauseCycle() throws Exception {
        this.assertFatalLoaderShutdown(true, false, true);
    }

    private void assertFatalLoaderShutdown(boolean fatalReset, boolean sameError,
                                          boolean causeCycle) throws Exception {
        try (ModeServer server = new ModeServer()) {
            server.mode = GraphMode.NONE;
            LoadOptions options = new LoadOptions();
            options.host = "127.0.0.1";
            options.port = server.server.getAddress().getPort();
            options.file = this.folder.newFile().getAbsolutePath();
            HugeGraphLoader loader = new HugeGraphLoader(options, new LoadMapping(Collections.emptyList()));
            LoadContext context = loader.context();
            Thread hook = (Thread) field(loader, "shutdownHook");
            // Use real SDK clients; only the fatal accessor / post-close boundary is controlled.
            BoundaryClient primary = new BoundaryClient(server);
            HugeClient secondary = server.client();
            context.client().close();
            set(context, "client", primary);
            set(context, "indirectClient", secondary);
            OkHttpClient transport = (OkHttpClient) field(field(primary, "client"), "client");
            OkHttpClient secondaryTransport = (OkHttpClient) field(field(secondary, "client"), "client");
            Object manager = field(loader, "manager");
            ExecutorService batch = (ExecutorService) field(manager, "batchService");
            ExecutorService single = (ExecutorService) field(manager, "singleService");
            Error fatal = new AssertionError("fatal SDK cleanup boundary");
            RuntimeException original = causeCycle ? new IllegalStateException("loading failed", fatal) :
                                                   new IllegalStateException("recorded loading failure");
            try {
                batch.submit(() -> { }).get();
                single.submit(() -> { }).get();
                context.setLoadingMode();
                if (fatalReset) {
                    primary.resetFailure = fatal;
                    if (!sameError) {
                        context.failLoading(original);
                    }
                } else {
                    server.failure = "Independent reset denied";
                }
                primary.closeFailure = !fatalReset || sameError ? fatal : null;
                Throwable actual = null;
                try {
                    loader.shutdown();
                } catch (RuntimeException | Error failure) {
                    actual = failure;
                }
                Assert.assertSame("First fatal Error must escape with its identity", fatal, actual);
                if (causeCycle || sameError) {
                    Assert.assertEquals(0, fatal.getSuppressed().length);
                } else {
                    Assert.assertEquals(1, fatal.getSuppressed().length);
                    if (fatalReset) {
                        Assert.assertSame(original, fatal.getSuppressed()[0]);
                    } else {
                        Assert.assertTrue(fatal.getSuppressed()[0] instanceof LoadException);
                        Assert.assertEquals("Independent reset denied",
                                            fatal.getSuppressed()[0].getCause().getMessage());
                    }
                }
                if (fatalReset && !sameError) {
                    try {
                        context.throwIfFailed();
                        Assert.fail("Context must retain the original recorded failure");
                    } catch (RuntimeException failure) {
                        Assert.assertSame(original, failure);
                    }
                }
                assertAcyclic(fatal, Collections.newSetFromMap(new IdentityHashMap<>()));
                Assert.assertTrue(context.closed());
                Assert.assertTrue(batch.isTerminated());
                Assert.assertTrue(single.isTerminated());
                Assert.assertTrue(transport.dispatcher().executorService().isShutdown());
                Assert.assertEquals(0, transport.connectionPool().connectionCount());
                Assert.assertTrue(secondaryTransport.dispatcher().executorService().isShutdown());
                Assert.assertEquals(0, secondaryTransport.connectionPool().connectionCount());
                Assert.assertEquals(1, primary.closeCalls);
                Assert.assertEquals(GraphMode.LOADING, server.mode);
                Assert.assertEquals(Boolean.TRUE, field(context, "loadingModeSet"));
                Assert.assertFalse(Runtime.getRuntime().removeShutdownHook(hook));
                int reads = server.modeReads;
                int writes = server.modeWrites;
                loader.shutdown();
                Assert.assertEquals(reads, server.modeReads);
                Assert.assertEquals(writes, server.modeWrites);
                Assert.assertEquals(1, primary.closeCalls);
            } finally {
                server.failure = null;
                primary.resetFailure = null;
                primary.closeFailure = null;
                try {
                    loader.shutdown();
                } catch (RuntimeException | Error ignored) {
                    // Preserve assertions while tearing down the real native resources.
                }
                primary.close();
                secondary.close();
                Runtime.getRuntime().removeShutdownHook(hook);
            }
        }
    }

    private static class BoundaryClient extends HugeClient {

        private Error resetFailure;
        private Error closeFailure;
        private int closeCalls;

        private BoundaryClient(ModeServer server) {
            super(HugeClient.builder("http://127.0.0.1:" + server.server.getAddress().getPort(), "hugegraph"));
        }

        @Override
        public GraphsManager graphs() {
            if (this.resetFailure != null) {
                throw this.resetFailure;
            }
            return super.graphs();
        }

        @Override
        public void close() {
            this.closeCalls++;
            super.close();
            if (this.closeFailure != null) {
                throw this.closeFailure;
            }
        }
    }

    private static void assertAcyclic(Throwable failure, Set<Throwable> path) {
        if (failure == null) {
            return;
        }
        Assert.assertTrue("Failure graph must not contain cycles", path.add(failure));
        assertAcyclic(failure.getCause(), path);
        for (Throwable suppressed : failure.getSuppressed()) {
            assertAcyclic(suppressed, path);
        }
        path.remove(failure);
    }

    private static Object field(Object target, String name) throws Exception {
        for (Class<?> type = target.getClass(); type != null; type = type.getSuperclass()) {
            try {
                Field field = type.getDeclaredField(name);
                field.setAccessible(true);
                return field.get(target);
            } catch (NoSuchFieldException ignored) {
                // SDK transport fields are declared in its existing superclass.
            }
        }
        throw new NoSuchFieldException(name);
    }

    private static class ModeServer implements AutoCloseable {

        private final HttpServer server;
        private volatile GraphMode mode = GraphMode.LOADING;
        private final List<String> submittedVertexIds = Collections.synchronizedList(new ArrayList<>());
        private final List<String> submittedEdgeIds = Collections.synchronizedList(new ArrayList<>());
        private final Map<String, Integer> vertexAmounts = Collections.synchronizedMap(new HashMap<>());
        private volatile boolean rejectVertices;
        private volatile boolean dropVertexWriteResponse;
        private volatile int requests;
        private volatile boolean sumAmounts;
        private volatile String failure;
        private volatile String readFailure;
        private volatile boolean dropModeResponse;
        private volatile Runnable beforeLoadingModeWrite = () -> {};
        private volatile Runnable afterVertexWrite = () -> {};
        private volatile int modeReads;
        private volatile int modeWrites;
        private String ownerCapability;
        private int ownerStatus = 404;
        private boolean dropOwnerReply;
        private boolean dropCapabilityReply;
        private int ownerWriteStatus = 200;
        private String ownerFailure;
        private int ownerWrites;
        private Map<String, Object> lastOwner;

        private void enableOwnership() {
            this.ownerCapability = JsonUtil.toJson(Map.of("protocol", 1, "epoch", 0,
                                                        "instance", UUID.randomUUID().toString()));
            this.ownerStatus = 200;
        }

        private ModeServer() throws IOException {
            this.server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
            this.server.createContext("/", exchange -> {
                this.requests++;
                String response;
                int status = 200;
                String path = exchange.getRequestURI().getPath();
                if (path.equals("/versions")) {
                    response = "{\"versions\":{\"core\":\"1.8.0\",\"api\":\"0.74\"}}";
                } else if (path.equals("/graphspaces/DEFAULT/graphs/hugegraph/mode/owners")) {
                    status = this.ownerStatus;
                    response = this.ownerCapability == null ?
                               "{\"exception\":\"class jakarta.ws.rs.NotFoundException\"," +
                               "\"message\":\"HTTP 404 Not Found\"}" : this.ownerCapability;
                    if (exchange.getRequestMethod().equals("PUT")) {
                        status = this.ownerWriteStatus;
                        this.ownerWrites++;
                        String body = new String(exchange.getRequestBody().readAllBytes(), StandardCharsets.UTF_8);
                        this.lastOwner = JsonUtil.fromJson(body, Map.class);
                        Map<String, Object> receipt = new HashMap<>(this.lastOwner);
                        boolean acquire = "acquire".equals(receipt.remove("action"));
                        receipt.put("protocol", 1);
                        receipt.put("state", acquire ? "active" : "released");
                        receipt.put("mode", "LOADING");
                        response = this.ownerFailure == null ? JsonUtil.toJson(receipt) :
                                   JsonUtil.toJson(Collections.singletonMap("message", this.ownerFailure));
                    }
                    if (this.dropCapabilityReply || this.dropOwnerReply &&
                        exchange.getRequestMethod().equals("PUT")) {
                        exchange.close();
                        return;
                    }
                } else if (path.equals("/graphspaces/DEFAULT/graphs/hugegraph/mode")) {
                    if (exchange.getRequestMethod().equals("PUT")) {
                        this.modeWrites++;
                        if (this.failure != null) {
                            status = 400;
                            response = JsonUtil.toJson(Collections.singletonMap("message", this.failure));
                        } else {
                            String body = new String(exchange.getRequestBody().readAllBytes(), StandardCharsets.UTF_8);
                            this.mode = GraphMode.valueOf(JsonUtil.fromJson(body, String.class));
                            if (this.mode == GraphMode.LOADING) {
                                this.beforeLoadingModeWrite.run();
                            }
                            if (this.dropModeResponse) {
                                exchange.close();
                                return;
                            }
                            response = "{}";
                        }
                    } else {
                        this.modeReads++;
                        if (this.readFailure != null) {
                            status = 400;
                            response = JsonUtil.toJson(Collections.singletonMap("message", this.readFailure));
                        } else {
                            response = JsonUtil.toJson(Collections.singletonMap("mode", this.mode.name()));
                        }
                    }
                } else if (path.endsWith("/schema/propertykeys")) {
                    response = this.sumAmounts ? """
                            {"propertykeys":[{"id":1,"name":"amount","data_type":"INT",
                                              "cardinality":"SINGLE","aggregate_type":"SUM"}]}
                            """ : "{\"propertykeys\":[]}";
                } else if (path.endsWith("/schema/edgelabels")) {
                    response = "{\"edgelabels\":[{\"id\":2,\"name\":\"knows\",\"frequency\":\"SINGLE\"," +
                               "\"links\":[{\"person\":\"person\"}]}]}";
                } else if (path.endsWith("/schema/vertexlabels")) {
                    response = this.sumAmounts ? """
                            {"vertexlabels":[{"id":1,"name":"person","id_strategy":"CUSTOMIZE_STRING",
                                              "properties":["amount"]}]}
                            """ : "{\"vertexlabels\":[{\"id\":1,\"name\":\"person\"," +
                                  "\"id_strategy\":\"CUSTOMIZE_STRING\"}]}";
                } else if (path.endsWith("/graph/vertices/batch") &&
                           (exchange.getRequestMethod().equals("POST") ||
                            this.sumAmounts && exchange.getRequestMethod().equals("PUT"))) {
                    try (InputStream data = new GZIPInputStream(exchange.getRequestBody())) {
                        String body = new String(data.readAllBytes(), StandardCharsets.UTF_8);
                        List<?> vertices;
                        if (this.sumAmounts) {
                            if (!exchange.getRequestMethod().equals("PUT")) {
                                exchange.sendResponseHeaders(400, -1);
                                exchange.close();
                                return;
                            }
                            Map<?, ?> request = JsonUtil.fromJson(body, Map.class);
                            if (!Map.of("amount", "SUM").equals(request.get("update_strategies"))) {
                                exchange.sendResponseHeaders(400, -1);
                                exchange.close();
                                return;
                            }
                            vertices = (List<?>) request.get("vertices");
                        } else {
                            Assert.assertEquals("POST", exchange.getRequestMethod());
                            vertices = JsonUtil.fromJson(body, List.class);
                        }
                        List<String> ids = vertices.stream().map(row -> (String) ((Map<?, ?>) row).get("id")).toList();
                        if (this.rejectVertices) {
                            status = 400;
                            response = "{\"exception\":\"java.lang.IllegalArgumentException\",\"message\":\"Rejected\"}";
                        } else {
                            this.submittedVertexIds.addAll(ids);
                            if (this.sumAmounts) {
                                for (Object vertex : vertices) {
                                    Map<?, ?> row = (Map<?, ?>) vertex;
                                    Number amount = (Number) ((Map<?, ?>) row.get("properties")).get("amount");
                                    this.vertexAmounts.merge((String) row.get("id"), amount.intValue(), Integer::sum);
                                }
                            }
                            this.afterVertexWrite.run();
                            if (this.dropVertexWriteResponse) {
                                exchange.close();
                                return;
                            }
                            status = this.sumAmounts ? 200 : 201;
                            response = JsonUtil.toJson(this.sumAmounts ? Map.of("vertices", vertices) : ids);
                        }
                    }
                } else if (path.endsWith("/graph/edges/batch") && exchange.getRequestMethod().equals("POST")) {
                    try (InputStream data = new GZIPInputStream(exchange.getRequestBody())) {
                        List<?> edges = JsonUtil.fromJson(new String(data.readAllBytes(), StandardCharsets.UTF_8),
                                                         List.class);
                        List<String> ids = edges.stream().map(row -> {
                            Map<?, ?> edge = (Map<?, ?>) row;
                            return edge.get("outV") + "->" + edge.get("inV");
                        }).toList();
                        this.submittedEdgeIds.addAll(ids);
                        status = 201;
                        response = JsonUtil.toJson(ids);
                    }
                } else {
                    status = 404;
                    response = "{}";
                }
                byte[] body = response.getBytes(StandardCharsets.UTF_8);
                exchange.getResponseHeaders().add("Content-Type", "application/json");
                exchange.sendResponseHeaders(status, body.length);
                try (OutputStream output = exchange.getResponseBody()) {
                    output.write(body);
                }
            });
            this.server.start();
        }

        private HugeClient client() {
            return HugeClient.builder("http://127.0.0.1:" + this.server.getAddress().getPort(), "hugegraph")
                             .configTimeout(1).build();
        }

        @Override
        public void close() {
            this.server.stop(0);
        }
    }

    private static void assertClosedWithoutRetrying(LoadContext context, RecordingClient client,
                                                  RecordingClient indirect) {
        Assert.assertTrue(context.closed());
        context.close();
        Assert.assertEquals(1, client.closeCalls);
        Assert.assertEquals(1, indirect.closeCalls);
        Assert.assertEquals(2L, context.newProgress().vertexLoaded());
        Assert.assertEquals(3L, context.newProgress().edgeLoaded());
    }

    private LoadContext context(HugeClient client, HugeClient indirect) throws Exception {
        // Match the existing TaskManagerTest allocation seam: no network clients.
        LoadContext context = allocate(LoadContext.class);
        LoadOptions options = new LoadOptions();
        options.file = this.folder.newFile("mapping-" + UUID.randomUUID() + ".json").getAbsolutePath();
        set(context, "timestamp", "test");
        set(context, "options", options);
        LoadSummary summary = new LoadSummary();
        summary.plusLoaded(ElemType.VERTEX, 2);
        summary.plusLoaded(ElemType.EDGE, 3);
        set(context, "summary", summary);
        set(context, "newProgress", new LoadProgress());
        set(context, "loggers", new HashMap<>());
        set(context, "client", client);
        set(context, "indirectClient", indirect);
        return context;
    }

    private static <T> T allocate(Class<T> type) throws Exception {
        Class<?> unsafeClass = Class.forName("sun.misc.Unsafe");
        Field field = unsafeClass.getDeclaredField("theUnsafe");
        field.setAccessible(true);
        return type.cast(unsafeClass.getMethod("allocateInstance", Class.class)
                                    .invoke(field.get(null), type));
    }

    private static void set(Object target, String name, Object value) throws Exception {
        Field field = target.getClass().getDeclaredField(name);
        field.setAccessible(true);
        field.set(target, value);
    }

    private static class RecordingClient extends HugeClient {

        private int closeCalls;
        private String closeFailure;

        private RecordingClient() {
            super((HugeClientBuilder) null);
        }

        @Override
        public void close() {
            this.closeCalls++;
            if (this.closeFailure != null) {
                throw new IllegalStateException(this.closeFailure);
            }
        }
    }
}
