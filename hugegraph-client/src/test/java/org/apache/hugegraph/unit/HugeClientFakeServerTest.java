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

package org.apache.hugegraph.unit;

import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.ConnectException;
import java.net.InetSocketAddress;
import java.net.SocketTimeoutException;
import java.net.URI;
import java.net.URLDecoder;
import java.nio.charset.StandardCharsets;
import java.util.Arrays;
import java.util.Iterator;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.zip.GZIPInputStream;

import org.apache.hugegraph.driver.HugeClient;
import org.apache.hugegraph.exception.NotAllCreatedException;
import org.apache.hugegraph.exception.ServerException;
import org.apache.hugegraph.rest.SerializeException;
import org.apache.hugegraph.structure.graph.Edge;
import org.apache.hugegraph.structure.graph.Vertex;
import org.apache.hugegraph.testutil.Assert;
import org.junit.After;
import org.junit.Before;
import org.junit.Test;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;

/**
 * Request and failure contracts at the HTTP boundary, served by a local fake server.
 * Transport failures are rethrown by the rest client as the original
 * IOException rather than wrapped in a ClientException.
 */
public class HugeClientFakeServerTest extends BaseUnitTest {

    private static final String VERSIONS =
            "{\"versions\":{\"version\":\"v1\",\"core\":\"1.8.0\"," +
            "\"gremlin\":\"3.8.1\",\"api\":\"0.72.0.0\"}}";
    private static final String LEGACY_VERSIONS =
            "{\"versions\":{\"version\":\"v1\",\"core\":\"1.5.0\",\"api\":\"0.71\"}}";
    private static final long NUMERIC_ID = 4294967297L;
    private static final String STRING_ID = "4294967297";

    private HttpServer server;
    private ExecutorService executor;
    private final CountDownLatch release = new CountDownLatch(1);
    private final List<String> paths = new CopyOnWriteArrayList<>();
    private volatile Handler versions;
    private volatile Handler others;

    @Before
    public void setup() throws IOException {
        this.versions = exchange -> reply(exchange, 200, VERSIONS);
        this.others = exchange -> reply(exchange, 200, "{}");
        this.server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        this.server.createContext("/", exchange -> {
            String path = exchange.getRequestURI().getPath();
            this.paths.add(path);
            if (path.endsWith("/versions")) {
                this.versions.handle(exchange);
            } else {
                this.others.handle(exchange);
            }
        });
        this.executor = Executors.newCachedThreadPool();
        this.server.setExecutor(this.executor);
        this.server.start();
    }

    @After
    public void teardown() {
        this.release.countDown();
        this.server.stop(0);
        this.executor.shutdownNow();
    }

    @Test
    public void testVersionsErrorWithHtmlBody() {
        String html = "<html><body>503 Service Unavailable</body></html>";
        this.versions = exchange -> reply(exchange, 503, html);

        ServerException e = (ServerException) Assert.assertThrows(ServerException.class,
                                                                  this::client);
        Assert.assertEquals(503, e.status());
        Assert.assertEquals(html, e.getMessage());
        Assert.assertNull(e.exception());
    }

    @Test
    public void testVersionsWithNonJsonBody() {
        this.versions = exchange -> reply(exchange, 200, "not json");

        Assert.assertThrows(SerializeException.class, this::client);
    }

    @Test
    public void testVersionsWithUnsupportedApiVersion() {
        this.versions = exchange -> reply(exchange, 200,
                                          "{\"versions\":{\"version\":\"v1\"," +
                                          "\"core\":\"0.9.0\",\"api\":\"0.20\"}}");

        Assert.assertThrows(IllegalStateException.class, this::client, e -> {
            Assert.assertContains("hugegraph-api in server", e.getMessage());
        });
    }

    @Test
    public void testVersionsConnectionDropped() {
        this.versions = HttpExchange::close;

        Assert.assertThrows(IOException.class, this::client);
    }

    @Test
    public void testServerErrorJsonOnGraphRequest() {
        this.others = exchange -> reply(exchange, 400,
                                        "{\"exception\":\"java.lang.IllegalArgumentException\"," +
                                        "\"message\":\"Invalid vertex id 'x'\"," +
                                        "\"cause\":\"\"}");

        try (HugeClient client = this.client()) {
            ServerException e = (ServerException) Assert.assertThrows(
                    ServerException.class, () -> client.graph().getVertex("x"));
            Assert.assertEquals(400, e.status());
            Assert.assertEquals("java.lang.IllegalArgumentException", e.exception());
            Assert.assertEquals("Invalid vertex id 'x'", e.getMessage());
            Assert.assertNull(e.getCause());
        }
        Assert.assertContains("/graphspaces/DEFAULT/graphs/hugegraph/graph/vertices/",
                              this.paths.get(this.paths.size() - 1));
    }

    @Test
    public void testServerErrorHtmlOnGraphRequest() {
        String html = "<html>502 Bad Gateway</html>";
        this.others = exchange -> reply(exchange, 502, html);

        try (HugeClient client = this.client()) {
            ServerException e = (ServerException) Assert.assertThrows(
                    ServerException.class, () -> client.graph().getVertex("x"));
            Assert.assertEquals(502, e.status());
            Assert.assertEquals(html, e.getMessage());
        }
    }

    @Test
    public void testNonJsonBodyOnGraphRequest() {
        this.others = exchange -> reply(exchange, 200, "<html>ok</html>");

        try (HugeClient client = this.client()) {
            Assert.assertThrows(SerializeException.class,
                                () -> client.graph().getVertex("x"));
        }
    }

    @Test
    public void testSlowGraphRequestTimesOut() {
        this.others = exchange -> {
            try {
                // Released by teardown, or after 10s at most
                this.release.await(10L, TimeUnit.SECONDS);
            } catch (InterruptedException ignored) {
                Thread.currentThread().interrupt();
            }
            reply(exchange, 200, "{}");
        };

        try (HugeClient client = this.client()) {
            long start = System.currentTimeMillis();
            Assert.assertThrows(SocketTimeoutException.class,
                                () -> client.graph().getVertex("x"));
            Assert.assertTrue(System.currentTimeMillis() - start < 8000L);
        }
    }

    @Test
    public void testGraphRequestConnectionDropped() {
        this.others = HttpExchange::close;

        try (HugeClient client = this.client()) {
            Assert.assertThrows(IOException.class,
                                () -> client.graph().getVertex("x"));
        }
    }

    @Test
    public void testLegacyServerRequestsOmitDefaultGraphSpace() {
        this.versions = exchange -> reply(exchange, 200, LEGACY_VERSIONS);
        this.others = exchange -> reply(exchange, 200,
                                        "{\"id\":\"1:marko\",\"label\":\"person\"," +
                                        "\"type\":\"vertex\",\"properties\":{}}");

        try (HugeClient client = this.client()) {
            Assert.assertEquals("1:marko", client.graph().getVertex("1:marko").id());
        }
        String path = this.paths.get(this.paths.size() - 1);
        Assert.assertTrue(path, path.startsWith("/graphs/hugegraph/graph/vertices/"));
    }

    @Test
    public void testScopedGzipBatchRequests() throws IOException {
        this.assertGzipBatchRequests("/graphspaces/DEFAULT/graphs/hugegraph/graph");
    }

    @Test
    public void testLegacyGzipBatchRequests() throws IOException {
        this.versions = exchange -> reply(exchange, 200, LEGACY_VERSIONS);
        this.assertGzipBatchRequests("/graphs/hugegraph/graph");
    }

    @Test
    public void testIncompleteBatchResponseRetainsPartialIds() {
        this.others = exchange -> {
            exchange.getRequestBody().readAllBytes();
            boolean vertices = exchange.getRequestURI().getPath().endsWith("/vertices/batch");
            reply(exchange, 201, vertices ? "[4294967297]" : "[\"edge-1\"]");
        };

        try (HugeClient client = this.client()) {
            List<Vertex> vertices = batchVertices();
            NotAllCreatedException vertexError = (NotAllCreatedException) Assert.assertThrows(
                    NotAllCreatedException.class, () -> client.graph().addVertices(vertices));
            Assert.assertEquals(List.of(NUMERIC_ID), vertexError.ids());

            List<Edge> edges = List.of(batchEdge(vertices.get(0), vertices.get(1)),
                                       batchEdge(vertices.get(1), vertices.get(0)));
            NotAllCreatedException edgeError = (NotAllCreatedException) Assert.assertThrows(
                    NotAllCreatedException.class, () -> client.graph().addEdges(edges));
            Assert.assertEquals(List.of("edge-1"), edgeError.ids());
        }
        String graphPath = "/graphspaces/DEFAULT/graphs/hugegraph/graph";
        this.assertGraphPaths(List.of(graphPath + "/vertices/batch", graphPath + "/edges/batch"));
    }

    @Test
    public void testCursorAndOffsetQueries() {
        List<List<String>> queries = new CopyOnWriteArrayList<>();
        this.others = exchange -> {
            List<String> query = Arrays.stream(exchange.getRequestURI().getRawQuery().split("&"))
                                       .map(param -> URLDecoder.decode(param, StandardCharsets.UTF_8))
                                       .sorted()
                                       .toList();
            queries.add(query);
            String body = switch (queries.size()) {
                case 1 -> "{\"vertices\":[{\"id\":4294967297,\"label\":\"account\"}]," +
                          "\"page\":\"opaque+/=\"}";
                case 2 -> "{\"vertices\":[{\"id\":\"4294967297\",\"label\":\"alias\"}]," +
                          "\"page\":null}";
                default -> "{\"vertices\":[]}";
            };
            reply(exchange, 200, body);
        };

        try (HugeClient client = this.client()) {
            Iterator<Vertex> cursor = client.graph().iterateVertices(1);
            Assert.assertEquals(NUMERIC_ID, cursor.next().id());
            Assert.assertEquals(STRING_ID, cursor.next().id());
            Assert.assertFalse(cursor.hasNext());
            Assert.assertTrue(client.graph().listVertices(2, 1).isEmpty());
        }
        Assert.assertEquals(List.of(List.of("keep_start_p=false", "limit=1", "offset=0", "page="),
                                    List.of("keep_start_p=false", "limit=1", "offset=0", "page=opaque+/="),
                                    List.of("keep_start_p=false", "limit=1", "offset=2")),
                            queries);
        String path = "/graphspaces/DEFAULT/graphs/hugegraph/graph/vertices";
        this.assertGraphPaths(List.of(path, path, path));
    }

    @Test
    public void testServerUnreachable() {
        String url = this.url();
        this.server.stop(0);

        Assert.assertThrows(ConnectException.class, () -> {
            HugeClient.builder(url, "DEFAULT", "hugegraph").configTimeout(1).build();
        });
    }

    private void assertGzipBatchRequests(String graphPath) throws IOException {
        List<BatchRequest> requests = new CopyOnWriteArrayList<>();
        this.others = exchange -> {
            URI uri = exchange.getRequestURI();
            requests.add(new BatchRequest(exchange.getRequestMethod(), uri,
                                          exchange.getRequestHeaders().getFirst("Content-Encoding"),
                                          exchange.getRequestBody().readAllBytes()));
            boolean vertices = uri.getPath().endsWith("/vertices/batch");
            reply(exchange, 201, vertices ? "[4294967297,\"4294967297\"]" : "[\"edge-1\"]");
        };

        try (HugeClient client = this.client()) {
            List<Vertex> vertices = client.graph().addVertices(batchVertices());
            Assert.assertEquals(NUMERIC_ID, vertices.get(0).id());
            Assert.assertEquals(STRING_ID, vertices.get(1).id());

            Edge checked = batchEdge(vertices.get(0), vertices.get(1));
            Edge unchecked = batchEdge(vertices.get(0), vertices.get(1));
            Assert.assertEquals("edge-1", client.graph().addEdges(List.of(checked)).get(0).id());
            Assert.assertEquals("edge-1", client.graph().addEdges(List.of(unchecked), false).get(0).id());
        }

        ObjectMapper mapper = new ObjectMapper();
        JsonNode fixture;
        try (InputStream source = this.getClass().getResourceAsStream("/batch-wire-contract.json")) {
            fixture = mapper.readTree(source);
        }
        this.assertGraphPaths(List.of(graphPath + "/vertices/batch", graphPath + "/edges/batch",
                                      graphPath + "/edges/batch"));
        assertBatchRequest(requests.get(0), null, fixture.get("vertices"), mapper);
        assertBatchRequest(requests.get(1), "check_vertex=true", fixture.get("edges"), mapper);
        assertBatchRequest(requests.get(2), "check_vertex=false", fixture.get("edges"), mapper);
    }

    private void assertGraphPaths(List<String> paths) {
        Assert.assertEquals("/versions", this.paths.get(0));
        Assert.assertEquals(paths, this.paths.stream().filter(path -> !"/versions".equals(path)).toList());
    }

    private static void assertBatchRequest(BatchRequest request, String query, JsonNode expected,
                                           ObjectMapper mapper) throws IOException {
        Assert.assertEquals("POST", request.method());
        Assert.assertEquals(query, request.uri().getRawQuery());
        Assert.assertEquals("gzip", request.encoding());
        try (InputStream body = new GZIPInputStream(new ByteArrayInputStream(request.body()))) {
            Assert.assertEquals(expected, mapper.readTree(body));
        }
    }

    private static List<Vertex> batchVertices() {
        Vertex numeric = new Vertex("account").property("name", "数値");
        numeric.id(NUMERIC_ID);
        Vertex textual = new Vertex("alias").property("name", "text");
        textual.id(STRING_ID);
        return List.of(numeric, textual);
    }

    private static Edge batchEdge(Vertex source, Vertex target) {
        Edge edge = new Edge("links").source(source).target(target);
        edge.property("weight", 3);
        return edge;
    }

    private HugeClient client() {
        return HugeClient.builder(this.url(), "DEFAULT", "hugegraph")
                         .configTimeout(1)
                         .build();
    }

    private String url() {
        return "http://127.0.0.1:" + this.server.getAddress().getPort();
    }

    private static void reply(HttpExchange exchange, int status, String body)
                              throws IOException {
        byte[] bytes = body.getBytes(StandardCharsets.UTF_8);
        exchange.getResponseHeaders().set("Content-Type", "application/json");
        exchange.sendResponseHeaders(status, bytes.length);
        try (OutputStream output = exchange.getResponseBody()) {
            output.write(bytes);
        }
    }

    private record BatchRequest(String method, URI uri, String encoding, byte[] body) {
    }

    @FunctionalInterface
    private interface Handler {

        void handle(HttpExchange exchange) throws IOException;
    }
}
