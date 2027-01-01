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

package org.apache.hugegraph.snapshot.hstore;

import java.net.URI;
import java.nio.file.Path;
import java.util.Arrays;
import java.util.List;

import com.fasterxml.jackson.databind.JsonNode;
import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
import org.apache.hugegraph.testutil.Assert;
import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;

public class DockerComposeHstoreClusterTest {

    @Rule
    public TemporaryFolder temporary = new TemporaryFolder();

    @Test
    public void testInventoryAndLifecycleOrder() throws Exception {
        Path composeFile = this.temporary.newFile("docker-compose.yml")
                                         .toPath();
        DockerComposeHstoreCluster cluster = this.cluster(composeFile);

        Assert.assertEquals(Arrays.asList(
                "server", "store0", "store1", "store2", "pd"),
                cluster.stopOrder());
        Assert.assertEquals(Arrays.asList(
                "pd", "store0", "store1", "store2", "server"),
                cluster.startOrder());
        Assert.assertEquals(4, cluster.nodes().size());
        Assert.assertEquals("pd", cluster.nodes().get(0).service());
        Assert.assertEquals("store", cluster.nodes().get(1).role());
        Path data = composeFile.getParent().resolve("data");
        Assert.assertEquals(data.resolve("pd"),
                            cluster.nodes().get(0).dataDirectory());
        Assert.assertEquals(data.resolve("store2"),
                            cluster.nodes().get(3).dataDirectory());
        Assert.assertEquals("hugegraph", cluster.graph());
    }

    @Test
    public void testComposeCommandDoesNotContainSecret() throws Exception {
        Path composeFile = this.temporary.newFile("compose.yml").toPath();
        DockerComposeHstoreCluster cluster = this.cluster(composeFile);

        List<String> command = cluster.composeCommand(
                "ps", "--status", "running", "--services");

        Assert.assertEquals("docker", command.get(0));
        Assert.assertEquals("compose", command.get(1));
        Assert.assertEquals("-f", command.get(2));
        Assert.assertEquals(composeFile.toAbsolutePath().normalize()
                                     .toString(), command.get(3));
        Assert.assertEquals(
                Arrays.asList("ps", "--status", "running", "--services"),
                command.subList(4, command.size()));
        Assert.assertFalse(command.contains("very-secret"));
    }

    @Test
    public void testHealthRequestAcceptsPlainTextAndUsesBasicAuth()
                                                               throws Exception {
        Path composeFile = this.temporary.newFile("health.yml").toPath();
        DockerComposeHstoreCluster cluster = this.cluster(composeFile);
        HttpServer server = HttpServer.create(
                new java.net.InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/v1/health", exchange -> {
            String expected = "Basic " + java.util.Base64.getEncoder()
                    .encodeToString("hg:very-secret".getBytes(
                            java.nio.charset.StandardCharsets.UTF_8));
            if (!expected.equals(exchange.getRequestHeaders()
                                         .getFirst("Authorization"))) {
                this.respond(exchange, 401, "Unauthorized");
            } else if (exchange.getRequestHeaders().getFirst("Accept") != null) {
                this.respond(exchange, 406, "Not Acceptable");
            } else {
                this.respond(exchange, 200, "");
            }
        });
        server.start();
        try {
            URI uri = URI.create("http://127.0.0.1:" +
                                 server.getAddress().getPort() +
                                 "/v1/health");

            JsonNode health = cluster.getJson(uri, true);

            Assert.assertEquals("", health.asText());
        } finally {
            server.stop(0);
        }
    }

    private void respond(HttpExchange exchange, int status, String body)
                                                               throws java.io.IOException {
        byte[] bytes = body.getBytes(
                java.nio.charset.StandardCharsets.UTF_8);
        exchange.sendResponseHeaders(status, bytes.length);
        exchange.getResponseBody().write(bytes);
        exchange.close();
    }

    private DockerComposeHstoreCluster cluster(Path composeFile) {
        return new DockerComposeHstoreCluster(
                composeFile, "hugegraph",
                URI.create("http://127.0.0.1:8080"),
                URI.create("http://127.0.0.1:8620"),
                "very-secret");
    }
}
