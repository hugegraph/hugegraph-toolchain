/*
 *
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

package org.apache.hugegraph.service.op;

import java.io.IOException;
import java.net.InetSocketAddress;
import java.time.format.DateTimeParseException;
import java.util.ArrayList;
import java.util.List;
import java.util.Queue;
import java.util.concurrent.ConcurrentLinkedQueue;

import org.apache.http.HttpHost;
import org.apache.hugegraph.entity.op.AuditEntity;
import org.apache.hugegraph.entity.op.LogEntity;
import org.apache.hugegraph.testutil.Assert;
import org.elasticsearch.client.RestClient;
import org.junit.After;
import org.junit.Before;
import org.junit.Test;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.sun.net.httpserver.HttpServer;

import co.elastic.clients.elasticsearch.ElasticsearchClient;
import co.elastic.clients.json.jackson.JacksonJsonpMapper;
import co.elastic.clients.transport.rest_client.RestClientTransport;

public class ESExportTest {

    private static final ObjectMapper JSON = new ObjectMapper();

    private final Queue<JsonNode> replies = new ConcurrentLinkedQueue<>();
    private final Queue<Request> requests = new ConcurrentLinkedQueue<>();

    private HttpServer server;
    private RestClientTransport transport;
    private ElasticsearchClient client;

    @Before
    public void startServer() throws IOException {
        this.server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        this.server.createContext("/", exchange -> {
            try {
                JsonNode request = JSON.readTree(exchange.getRequestBody());
                this.requests.add(new Request(exchange.getRequestMethod(), exchange.getRequestURI().toString(),
                                              request));
                JsonNode response = this.replies.poll();
                int status = response == null ? 500 : 200;
                byte[] body = JSON.writeValueAsBytes(response);
                exchange.getResponseHeaders().set("Content-Type", "application/json");
                exchange.getResponseHeaders().set("X-Elastic-Product", "Elasticsearch");
                exchange.sendResponseHeaders(status, body.length);
                exchange.getResponseBody().write(body);
            } finally {
                exchange.close();
            }
        });
        this.server.start();
        RestClient rest = RestClient.builder(new HttpHost("127.0.0.1", this.server.getAddress().getPort())).build();
        this.transport = new RestClientTransport(rest, new JacksonJsonpMapper());
        this.client = new ElasticsearchClient(this.transport);
    }

    @After
    public void closeServer() throws IOException {
        try {
            this.transport.close();
        } finally {
            this.server.stop(0);
        }
    }

    @Test
    public void testLogExportCapsResultsAndClearsLatestCursor() throws IOException {
        this.replies.add(page("first", 0, "one", "two"));
        this.replies.add(page("latest", 0, "three", "four"));
        this.replyToClear();

        LogService.LogReq params = new LogService.LogReq();
        params.services = List.of("ops");
        params.query = "test";
        List<LogEntity> result = this.logs(3).export(params);
        Assert.assertEquals(List.of("one", "two", "three"), result.stream().map(LogEntity::getMessage).toList());

        List<Request> seen = new ArrayList<>(this.requests);
        Assert.assertEquals(3, seen.size());
        Request first = seen.get(0);
        Assert.assertTrue(first.path().startsWith("/ops-*/_search?"));
        Assert.assertTrue(first.path().contains("scroll=1m"));
        Assert.assertEquals(2, first.body().get("size").asInt());
        Assert.assertFalse(first.body().has("from"));
        JsonNode sort = first.body().get("sort");
        Assert.assertTrue(sort.get(0).has("@timestamp"));
        Assert.assertTrue(sort.get(1).has("_doc"));
        Assert.assertEquals("test", first.body().at("/query/bool/must/0/match/message/query").asText());
        Assert.assertTrue(seen.get(1).path().startsWith("/_search/scroll"));
        Assert.assertEquals("first", seen.get(1).body().get("scroll_id").asText());
        assertCleared(seen.get(2), "latest");
    }

    @Test
    public void testAuditExportKeepsItsIndexAndServiceWithALimitBelowTheBatch() throws IOException {
        this.replies.add(page("audit", 0, "one"));
        this.replyToClear();

        AuditService.AuditReq params = new AuditService.AuditReq();
        params.services = List.of("ops");
        List<AuditEntity> result = this.audits(1).export(params);
        Assert.assertEquals(1, result.size());
        Assert.assertEquals("one", result.get(0).getOperation());
        Assert.assertEquals("ops", result.get(0).getService());
        List<Request> seen = new ArrayList<>(this.requests);
        Assert.assertEquals(2, seen.size());
        Assert.assertTrue(seen.get(0).path().startsWith("/ops_hugegraphaudit-*/_search?"));
        Assert.assertEquals(1, seen.get(0).body().get("size").asInt());
        assertCleared(seen.get(1), "audit");
    }

    @Test
    public void testExportRejectsPartialResultsButClearsReturnedCursor() {
        this.replies.add(page("first", 0, "one", "two"));
        this.replies.add(page("partial", 1, "three"));
        this.replyToClear();

        LogService.LogReq params = new LogService.LogReq();
        params.services = List.of("ops");
        Throwable failure = Assert.assertThrows(IOException.class, () -> this.logs(5).export(params));
        Assert.assertTrue(failure.getMessage().contains("incomplete export"));
        List<Request> seen = new ArrayList<>(this.requests);
        Assert.assertEquals(3, seen.size());
        assertCleared(seen.get(2), "partial");
    }

    @Test
    public void testLogExportClearsLatestCursorWhenTimestampConversionFails() {
        String invalidTimestamp = "not-a-timestamp";
        ObjectNode malformed = page("latest", 0, "three");
        ((ObjectNode) malformed.at("/hits/hits/0/_source")).put("@timestamp", invalidTimestamp);
        this.replies.add(page("first", 0, "one", "two"));
        this.replies.add(malformed);
        this.replyToClear();

        LogService.LogReq params = new LogService.LogReq();
        params.services = List.of("ops");
        DateTimeParseException failure = (DateTimeParseException) Assert.assertThrows(
                DateTimeParseException.class, () -> this.logs(5).export(params));
        Assert.assertEquals(invalidTimestamp, failure.getParsedString());

        List<Request> seen = new ArrayList<>(this.requests);
        Assert.assertEquals(3, seen.size());
        Assert.assertEquals("first", seen.get(1).body().get("scroll_id").asText());
        assertCleared(seen.get(2), "latest");
    }

    @Test
    public void testUnmatchedWildcardHasNoCursorToClose() throws IOException {
        this.replies.add(page(null, 0));

        LogService.LogReq params = new LogService.LogReq();
        params.services = List.of("missing");
        Assert.assertTrue(this.logs(5).export(params).isEmpty());
        Assert.assertEquals(1, this.requests.size());
    }

    private LogService logs(int count) {
        return new LogService() {
            @Override
            public ElasticsearchClient esClient() {
                return client;
            }

            @Override
            protected int maxResultWindow() {
                return 2;
            }

            @Override
            protected int exportCountLimit() {
                return count;
            }
        };
    }

    private AuditService audits(int count) {
        return new AuditService() {
            @Override
            public ElasticsearchClient esClient() {
                return client;
            }

            @Override
            protected String logAuditPattern() {
                return "hugegraphaudit";
            }

            @Override
            protected int maxResultWindow() {
                return 2;
            }

            @Override
            protected int exportCountLimit() {
                return count;
            }
        };
    }

    private static ObjectNode page(String cursor, int failedShards, String... rows) {
        ObjectNode response = JSON.createObjectNode();
        if (cursor != null) {
            response.put("_scroll_id", cursor);
        }
        response.put("took", 1).put("timed_out", false);
        response.putObject("_shards").put("total", 1).put("successful", 1 - failedShards)
                .put("skipped", 0).put("failed", failedShards);
        ObjectNode metadata = response.putObject("hits");
        metadata.putObject("total").put("value", rows.length).put("relation", "eq");
        ArrayNode hits = metadata.putArray("hits");
        for (String row : rows) {
            ObjectNode source = hits.addObject().put("_index", "ops_hugegraphaudit-2026").put("_id", row)
                                    .putObject("_source");
            source.put("@timestamp", "2026-01-01T00:00:00.000Z").put("message", row)
                  .putObject("json").put("audit_operation", row);
        }
        return response;
    }

    private void replyToClear() {
        this.replies.add(JSON.createObjectNode().put("succeeded", true).put("num_freed", 1));
    }

    private static void assertCleared(Request request, String expectedCursor) {
        Assert.assertEquals("DELETE", request.method());
        Assert.assertEquals("/_search/scroll", request.path());
        Assert.assertEquals(expectedCursor, request.body().get("scroll_id").get(0).asText());
    }

    private record Request(String method, String path, JsonNode body) {
    }
}
