/*
 * Licensed to the Apache Software Foundation (ASF) under one or more
 * contributor license agreements.  See the NOTICE file distributed with
 * this work for additional information regarding copyright ownership.
 * The ASF licenses this file to You under the Apache License, Version 2.0
 * (the "License"); you may not use this file except in compliance with
 * the License.  You may obtain a copy of the License at
 *
 *     http://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License.
 */

package org.apache.hugegraph.loader.reader.kafka;

import java.io.IOException;
import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Method;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;

import org.apache.hugegraph.loader.HugeGraphLoader;
import org.apache.hugegraph.loader.exception.LoadException;
import org.apache.hugegraph.loader.executor.LoadOptions;
import org.apache.hugegraph.loader.mapping.EdgeMapping;
import org.apache.hugegraph.loader.mapping.InputStruct;
import org.apache.hugegraph.loader.mapping.LoadMapping;
import org.apache.hugegraph.loader.mapping.VertexMapping;
import org.apache.hugegraph.loader.metrics.LoadMetrics;
import org.apache.hugegraph.loader.reader.InputReader;
import org.apache.hugegraph.loader.reader.file.LocalFileReader;
import org.apache.hugegraph.loader.reader.line.Line;
import org.apache.hugegraph.loader.source.file.FileFormat;
import org.apache.hugegraph.loader.source.file.FileSource;
import org.apache.hugegraph.loader.source.kafka.KafkaSource;
import org.apache.hugegraph.testutil.Assert;
import org.apache.kafka.clients.consumer.ConsumerRecord;
import org.apache.kafka.clients.consumer.ConsumerRecords;
import org.apache.kafka.clients.consumer.MockConsumer;
import org.apache.kafka.clients.consumer.OffsetResetStrategy;
import org.apache.kafka.common.TopicPartition;
import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;

import com.sun.net.httpserver.HttpServer;

public class HugeGraphLoaderReadLimitTest {

    @Rule
    public TemporaryFolder folder = new TemporaryFolder();

    @Test
    public void testBlockedKafkaPollLeavesBudgetForOtherInput() throws Exception {
        FileSource fileSource = new FileSource();
        Path input = this.folder.newFile("rows.csv").toPath();
        Files.writeString(input, "name\nfile-first\nfile-second\n", StandardCharsets.UTF_8);
        fileSource.path(input.toString());
        InputStruct file = new InputStruct(null, null);
        file.id("file");
        file.input(fileSource);

        TopicPartition partition = new TopicPartition("input", 0);
        KafkaSource source = new KafkaSource();
        source.setTopic(partition.topic());
        source.setFormat(FileFormat.JSON);
        source.setFromBeginning(true);
        InputStruct kafka = new InputStruct(null, null);
        kafka.id("kafka");
        kafka.input(source);

        GateConsumer consumer = new GateConsumer();
        HttpServer server = versionsServer();
        HugeGraphLoader loader = null;
        try (InputReader fileReader = new LocalFileReader(fileSource).split().get(0);
             KafkaReader kafkaReader = new KafkaReader(source, consumer)) {
            consumer.rebalance(List.of(partition));
            consumer.updateBeginningOffsets(Map.of(partition, 10L));
            consumer.addRecord(new ConsumerRecord<>(partition.topic(), 0, 10L, null, "{\"name\":\"one\"}"));
            consumer.addRecord(new ConsumerRecord<>(partition.topic(), 0, 11L, null, "{\"name\":\"two\"}"));

            LoadOptions options = new LoadOptions();
            options.host = "127.0.0.1";
            options.port = server.getAddress().getPort();
            options.file = input.toString();
            options.maxReadLines = 2;
            LoadMapping mapping = new LoadMapping(List.of(file, kafka));
            loader = new HugeGraphLoader(options, mapping, false);
            loader.context().summary().initMetrics(mapping);
            fileReader.init(loader.context(), file);
            HugeGraphLoader runningLoader = loader;

            Method readKafka = HugeGraphLoader.class.getDeclaredMethod("readKafkaWindowWithinLimit",
                                  InputStruct.class, KafkaReader.class, LoadMetrics.class);
            Method readFile = HugeGraphLoader.class.getDeclaredMethod("readLineWithinLimit",
                                  InputStruct.class, InputReader.class, LoadMetrics.class, List.class);
            readKafka.setAccessible(true);
            readFile.setAccessible(true);
            LoadMetrics kafkaMetrics = loader.context().summary().metrics(kafka);
            LoadMetrics fileMetrics = loader.context().summary().metrics(file);
            ExecutorService readers = Executors.newFixedThreadPool(2);
            try {
                Future<KafkaReader.Window> kafkaRead = readers.submit(() ->
                        (KafkaReader.Window) readKafka.invoke(runningLoader, kafka, kafkaReader, kafkaMetrics));
                Assert.assertTrue(consumer.pollEntered.await(5, TimeUnit.SECONDS));

                List<Line> lines = new ArrayList<>();
                Future<Boolean> fileRead = readers.submit(() ->
                        (Boolean) readFile.invoke(runningLoader, file, fileReader, fileMetrics, lines));
                Assert.assertTrue(fileRead.get(5, TimeUnit.SECONDS));
                Assert.assertEquals("file-first", lines.get(0).rawLine());

                consumer.releasePoll.countDown();
                KafkaReader.Window admitted = kafkaRead.get(5, TimeUnit.SECONDS);
                Assert.assertEquals(1, admitted.lines().size());
                Assert.assertEquals(11L, admitted.offsets().get(partition).offset());
                Assert.assertEquals(2L, loader.context().summary().totalReadLines());
                Assert.assertFalse((Boolean) readFile.invoke(loader, file, fileReader, fileMetrics, lines));
                Assert.assertEquals("file-second", fileReader.next().rawLine());
            } finally {
                consumer.releasePoll.countDown();
                readers.shutdownNow();
                Assert.assertTrue(readers.awaitTermination(5, TimeUnit.SECONDS));
            }
        } finally {
            try {
                if (loader != null) {
                    loader.shutdown();
                }
            } finally {
                server.stop(0);
            }
        }
    }

    @Test
    public void testDryRunIgnoresSkippedKafkaMappings() throws Exception {
        VertexMapping vertex = new VertexMapping("id", false);
        vertex.skip(true);
        InputStruct kafka = kafkaStruct(List.of(vertex));
        HttpServer server = versionsServer();
        HugeGraphLoader loader = null;
        try {
            LoadOptions options = new LoadOptions();
            options.host = "127.0.0.1";
            options.port = server.getAddress().getPort();
            options.file = this.folder.newFile("mapping.json").getAbsolutePath();
            options.dryRun = true;
            loader = new HugeGraphLoader(options, new LoadMapping(List.of(kafka)), false);
            prepareSelectedInputs(loader);

            vertex.skip(false);
            HugeGraphLoader active = loader;
            LoadException failure = (LoadException) Assert.assertThrows(LoadException.class,
                                                                       () -> prepareSelectedInputs(active));
            Assert.assertTrue(failure.getMessage().contains("Dry run does not support live Kafka input"));
        } finally {
            try {
                if (loader != null) {
                    loader.shutdown();
                }
            } finally {
                server.stop(0);
            }
        }
    }

    @Test
    public void testPhaseConflictRecognizesSharedKafkaBrokers() throws Exception {
        InputStruct vertex = kafkaStruct(List.of(new VertexMapping("id", false)));
        KafkaSource source = (KafkaSource) vertex.input();
        source.setBootstrapServer("first.invalid:9092,second.invalid:9092");
        InputStruct edge = new InputStruct(null, List.of(new EdgeMapping(List.of("src"), false,
                                                                        List.of("dst"), false)));
        edge.id("edges");
        KafkaSource edgeSource = new KafkaSource();
        edgeSource.setGroup(source.getGroup());
        edgeSource.setTopic(source.getTopic());
        edge.input(edgeSource);
        HttpServer server = versionsServer();
        try {
            LoadOptions options = new LoadOptions();
            options.host = "127.0.0.1";
            options.port = server.getAddress().getPort();
            options.file = this.folder.newFile("phase.json").getAbsolutePath();
            options.checkVertex = true;
            HugeGraphLoader loader = new HugeGraphLoader(options, new LoadMapping(List.of(vertex, edge)), false);
            try {
                for (String brokers : List.of("second.invalid:9092, first.invalid:9092", "second.invalid:9092")) {
                    edgeSource.setBootstrapServer(brokers);
                    Throwable failure = Assert.assertThrows(LoadException.class, loader::load);
                    Assert.assertTrue(failure.getMessage().contains("Vertex and edge phases cannot share"));
                }
                edgeSource.setBootstrapServer("different.invalid:9092");
                prepareSelectedInputs(loader);
            } finally {
                loader.shutdown();
            }
        } finally {
            server.stop(0);
        }
    }

    @Test
    public void testKafkaPhasePreflightCountsSplitFilesBeforeKafka() throws Exception {
        Path directory = this.folder.newFolder("edge-inputs").toPath();
        Files.writeString(directory.resolve("01.csv"), "id\none\n");
        Files.writeString(directory.resolve("02.csv"), "id\ntwo\n");
        FileSource fileSource = new FileSource();
        fileSource.path(directory.toString());
        EdgeMapping edge = new EdgeMapping(List.of("src"), false, List.of("dst"), false);
        InputStruct files = new InputStruct(null, List.of(edge));
        files.id("files");
        files.input(fileSource);
        InputStruct vertexKafka = kafkaStruct(List.of(new VertexMapping("id", false)));
        ((KafkaSource) vertexKafka.input()).setBootstrapServer("other.invalid:9092,BROKER.invalid:9092");
        InputStruct edgeKafka = new InputStruct(null, List.of(edge));
        edgeKafka.id("kafka-edges");
        KafkaSource source = new KafkaSource();
        source.setBootstrapServer(" broker.invalid:9092 ");
        source.setGroup(" fixture ");
        source.setTopic("input");
        source.setFormat(FileFormat.JSON);
        edgeKafka.input(source);

        HttpServer server = versionsServer();
        try {
            LoadOptions options = new LoadOptions();
            options.host = "127.0.0.1";
            options.port = server.getAddress().getPort();
            options.file = this.folder.newFile("range.json").getAbsolutePath();
            options.checkVertex = true;
            HugeGraphLoader loader = new HugeGraphLoader(
                    options, new LoadMapping(List.of(files, vertexKafka, edgeKafka)), false);
            try {
                options.endFile = 2;
                try (AutoCloseable prepared = (AutoCloseable) prepareSelectedInputs(loader)) {
                    Assert.assertNotNull(prepared);
                }

                options.startFile = 2;
                options.endFile = -1;
                try (AutoCloseable prepared = (AutoCloseable) prepareSelectedInputs(loader)) {
                    Assert.assertNotNull(prepared);
                }

                options.startFile = 0;
                options.endFile = 3;
                Throwable failure = Assert.assertThrows(LoadException.class, loader::load);
                Assert.assertTrue(failure.getMessage().contains("Vertex and edge phases cannot share"));
            } finally {
                loader.shutdown();
            }
        } finally {
            server.stop(0);
        }
    }

    private static InputStruct kafkaStruct(List<VertexMapping> vertices) {
        KafkaSource source = new KafkaSource();
        source.setBootstrapServer("invalid-bootstrap-address");
        source.setGroup("fixture");
        source.setTopic("input");
        source.setFormat(FileFormat.JSON);
        InputStruct input = new InputStruct(vertices, null);
        input.id("kafka");
        input.input(source);
        return input;
    }

    private static Object prepareSelectedInputs(HugeGraphLoader loader) throws Exception {
        Method method = HugeGraphLoader.class.getDeclaredMethod("prepareSelectedInputs");
        method.setAccessible(true);
        try {
            return method.invoke(loader);
        } catch (InvocationTargetException e) {
            if (e.getCause() instanceof LoadException failure) {
                throw failure;
            }
            throw e;
        }
    }

    private static HttpServer versionsServer() throws IOException {
        HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/versions", exchange -> {
            byte[] response = ("{\"versions\":{\"version\":\"v1\",\"core\":\"1.8.0\"," +
                               "\"gremlin\":\"3.8.1\",\"api\":\"0.72.0.0\"}}").getBytes(StandardCharsets.UTF_8);
            exchange.getResponseHeaders().set("Content-Type", "application/json");
            try (exchange) {
                exchange.sendResponseHeaders(200, response.length);
                exchange.getResponseBody().write(response);
            }
        });
        server.start();
        return server;
    }

    private static class GateConsumer extends MockConsumer<String, String> {

        private final CountDownLatch pollEntered = new CountDownLatch(1);
        private final CountDownLatch releasePoll = new CountDownLatch(1);

        GateConsumer() {
            super(OffsetResetStrategy.EARLIEST);
        }

        @Override
        public ConsumerRecords<String, String> poll(Duration timeout) {
            this.pollEntered.countDown();
            try {
                Assert.assertTrue(this.releasePoll.await(10, TimeUnit.SECONDS));
            } catch (InterruptedException interrupted) {
                Thread.currentThread().interrupt();
                throw new AssertionError(interrupted);
            }
            return super.poll(timeout);
        }
    }
}
