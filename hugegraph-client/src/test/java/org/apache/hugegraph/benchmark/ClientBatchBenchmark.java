/*
 * Licensed to the Apache Software Foundation (ASF) under one or more
 * contributor license agreements. See the NOTICE file distributed with this
 * work for additional information regarding copyright ownership. The ASF
 * licenses this file to you under the Apache License, Version 2.0 (the
 * "License"); you may not use this file except in compliance with the
 * License. You may obtain a copy of the License at
 *
 *     http://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License.
 */

package org.apache.hugegraph.benchmark;

import java.io.IOException;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.BitSet;
import java.util.Iterator;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.stream.Collectors;
import java.util.stream.LongStream;

import org.apache.hugegraph.driver.HugeClient;
import org.apache.hugegraph.structure.graph.Vertex;
import org.apache.hugegraph.testutil.Assert;
import org.apache.hugegraph.util.JsonUtil;
import org.apache.hugegraph.util.Log;
import org.junit.Test;
import org.slf4j.Logger;

import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;

public class ClientBatchBenchmark {

    private static final Logger LOG = Log.logger(ClientBatchBenchmark.class);
    private static final long FIRST_ID = 4294967297L;
    private static final int CLIENT_TIMEOUT_SECONDS = 5;

    @Test(timeout = 120_000)
    public void loopback() throws IOException {
        Settings settings = new Settings();
        List<byte[]> responses = new ArrayList<>();
        for (int batch = 0; batch < settings.totalBatches(); batch++) {
            long first = FIRST_ID + (long) batch * settings.batchSize();
            String ids = LongStream.range(first, first + settings.batchSize())
                                   .mapToObj(Long::toString)
                                   .collect(Collectors.joining(",", "[", "]"));
            responses.add(ids.getBytes(StandardCharsets.UTF_8));
        }

        AtomicInteger requests = new AtomicInteger();
        HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        String versions = "{\"versions\":{\"version\":\"v1\",\"core\":\"1.8.0\",\"api\":\"0.72.0.0\"}}";
        byte[] versionResponse = versions.getBytes(StandardCharsets.UTF_8);
        server.createContext("/versions", exchange -> respond(exchange, 200, versionResponse));
        server.createContext("/graphspaces/DEFAULT/graphs/hugegraph/graph/vertices/batch", exchange -> {
            exchange.getRequestBody().transferTo(OutputStream.nullOutputStream());
            int index = requests.getAndIncrement();
            respond(exchange, 201, responses.get(index));
        });
        server.start();
        String endpoint = "http://127.0.0.1:" + server.getAddress().getPort();
        try (HugeClient client = HugeClient.builder(endpoint, "DEFAULT", "hugegraph")
                                           .configTimeout(CLIENT_TIMEOUT_SECONDS)
                                           .build()) {
            Measurement measurement = measure(client, "client_batch_bench", settings);
            Assert.assertEquals(settings.totalBatches(), requests.get());
            writeReport("loopback", settings, measurement, reportDirectory());
        } finally {
            server.stop(0);
        }
    }

    @Test(timeout = 120_000)
    public void disposableServer() throws IOException {
        Assert.assertTrue("Use the isolated Server fixture before setting hugegraph.bench.disposable",
                          Boolean.getBoolean("hugegraph.bench.disposable"));
        Settings settings = new Settings();
        String label = "client_batch_bench_" + UUID.randomUUID().toString().replace("-", "");
        try (HugeClient client = HugeClient.builder("http://127.0.0.1:8080", "DEFAULT", "hugegraph")
                                           .configTimeout(CLIENT_TIMEOUT_SECONDS)
                                           .configUser("admin", "pa")
                                           .build()) {
            benchmarkServer(client, label, settings, reportDirectory());
        }
    }

    static void benchmarkServer(HugeClient client, String label, Settings settings, Path reportDirectory)
                                throws IOException {
        Assert.assertTrue("The benchmark graph must be empty",
                          client.graph().listVertices(1).isEmpty() &&
                          client.graph().listEdges(1).isEmpty());
        client.schema().vertexLabel(label).useCustomizeNumberId().create();
        Measurement measurement;
        try {
            measurement = measure(client, label, settings);
            verifyWrittenVertices(client, label, settings.totalBatches() * settings.batchSize());
        } finally {
            try {
                long task = client.schema().removeVertexLabelAsync(label);
                client.task().waitUntilTaskCompleted(task, 5L);
            } catch (RuntimeException e) {
                // The runner tears down its disposable Server even when label removal fails.
                LOG.warn("Could not clean up benchmark label {}", label, e);
            }
        }
        writeReport("server", settings, measurement, reportDirectory);
    }

    private static Measurement measure(HugeClient client, String label, Settings settings) {
        long[] samples = new long[settings.samples()];
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(100);
        long steadyStart = 0;
        for (int batch = 0; batch < settings.totalBatches(); batch++) {
            Assert.assertTrue("Benchmark measurement exceeded its time budget",
                              !Thread.currentThread().isInterrupted() &&
                              System.nanoTime() - deadline < 0);
            if (batch == settings.warmup()) {
                steadyStart = System.nanoTime();
            }
            List<Vertex> vertices = new ArrayList<>(settings.batchSize());
            long first = FIRST_ID + (long) batch * settings.batchSize();
            for (int i = 0; i < settings.batchSize(); i++) {
                Vertex vertex = new Vertex(label);
                vertex.id(first + i);
                vertices.add(vertex);
            }
            long start = System.nanoTime();
            List<Vertex> written = client.graph().addVertices(vertices);
            long elapsed = System.nanoTime() - start;
            Assert.assertEquals(settings.batchSize(), written.size());
            for (int i = 0; i < written.size(); i++) {
                Assert.assertEquals(first + i, written.get(i).id());
            }
            if (batch >= settings.warmup()) {
                samples[batch - settings.warmup()] = elapsed;
            }
        }
        return new Measurement(samples, System.nanoTime() - steadyStart);
    }

    private static void verifyWrittenVertices(HugeClient client, String label, int expectedCount) {
        BitSet seen = new BitSet(expectedCount);
        Iterator<Vertex> vertices = client.graph().iterateVertices(label, 256);
        for (int index = 0; index < expectedCount; index++) {
            Assert.assertTrue("Server returned only " + index + " of " + expectedCount + " vertices",
                              vertices.hasNext());
            Vertex vertex = vertices.next();
            Object id = vertex.id();
            Assert.assertEquals(label, vertex.label());
            Assert.assertTrue("Expected a numeric vertex ID, got " + id, id instanceof Long);
            long offset = (Long) id - FIRST_ID;
            Assert.assertTrue("Unexpected vertex ID " + id, offset >= 0 && offset < expectedCount);
            Assert.assertFalse("Duplicate vertex ID " + id, seen.get((int) offset));
            seen.set((int) offset);
        }
        Assert.assertFalse("Unexpected extra vertices", vertices.hasNext());
    }

    private static void writeReport(String mode, Settings settings, Measurement measurement,
                                    Path directory) throws IOException {
        long[] sorted = measurement.latencies().clone();
        Arrays.sort(sorted);
        double duration = measurement.wallNanos() / 1_000_000_000.0;
        Map<String, ?> report = Map.of(
                "mode", mode,
                "batch_size", settings.batchSize(),
                "warmup_requests", settings.warmup(),
                "samples", settings.samples(),
                "latency_ns", measurement.latencies(),
                "measurement_wall_ns", measurement.wallNanos(),
                "p50_ns", percentile(sorted, 0.50),
                "p95_ns", percentile(sorted, 0.95),
                "requests_per_second", settings.samples() / duration,
                "vertices_per_second", settings.samples() * settings.batchSize() / duration);
        Path path = Files.createTempFile(directory, "client-batch-" + mode + "-", ".json");
        Files.writeString(path, JsonUtil.toJson(report) + "\n");
        LOG.info("Client batch benchmark report: {}", path.toAbsolutePath());
    }

    private record Measurement(long[] latencies, long wallNanos) {
    }

    private static long percentile(long[] sorted, double quantile) {
        int index = (int) Math.ceil(sorted.length * quantile) - 1;
        return sorted[index];
    }

    private static void respond(HttpExchange exchange, int status, byte[] bytes) throws IOException {
        exchange.getResponseHeaders().set("Content-Type", "application/json");
        exchange.sendResponseHeaders(status, bytes.length);
        try (OutputStream body = exchange.getResponseBody()) {
            body.write(bytes);
        }
    }

    private static Path reportDirectory() {
        return Path.of(System.getProperty("hugegraph.bench.reportDir", "target"));
    }

    record Settings(int batchSize, int warmup, int samples) {

        Settings() {
            this(readSetting("batchSize", 16, 100), readSetting("warmup", 4, 100),
                 readSetting("samples", 20, 500));
        }

        int totalBatches() {
            return this.warmup + this.samples;
        }

        private static int readSetting(String name, int defaultValue, int max) {
            String key = "hugegraph.bench." + name;
            int value = Integer.parseInt(System.getProperty(key, String.valueOf(defaultValue)));
            Assert.assertTrue(key + " must be between 1 and " + max, value >= 1 && value <= max);
            return value;
        }
    }
}
