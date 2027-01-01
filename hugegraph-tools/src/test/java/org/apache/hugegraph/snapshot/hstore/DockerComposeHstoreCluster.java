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

import java.io.IOException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Base64;
import java.util.Collections;
import java.util.HashSet;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Objects;
import java.util.Set;
import java.util.concurrent.TimeUnit;
import java.util.stream.Collectors;
import java.util.stream.Stream;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.TextNode;

final class DockerComposeHstoreCluster implements HstoreCluster {

    private static final Duration COMMAND_TIMEOUT = Duration.ofMinutes(10);
    private static final Duration HTTP_TIMEOUT = Duration.ofSeconds(30);
    private static final List<String> START_ORDER =
            Collections.unmodifiableList(Arrays.asList(
                    "pd", "store0", "store1", "store2", "server"));
    private static final List<String> STOP_ORDER =
            Collections.unmodifiableList(Arrays.asList(
                    "server", "store0", "store1", "store2", "pd"));

    private final Path composeFile;
    private final Path dataDirectory;
    private final String graph;
    private final URI serverBase;
    private final URI pdBase;
    private final String pdSecret;
    private final HttpClient http;
    private final ObjectMapper mapper = new ObjectMapper();

    DockerComposeHstoreCluster(Path composeFile, String graph,
                               URI serverBase, URI pdBase,
                               String pdSecret) {
        this.composeFile = Objects.requireNonNull(composeFile, "compose file")
                                  .toAbsolutePath().normalize();
        if (!Files.isRegularFile(this.composeFile)) {
            throw new IllegalArgumentException(
                    "Compose file does not exist: " + this.composeFile);
        }
        this.graph = Objects.requireNonNull(graph, "graph");
        this.serverBase = Objects.requireNonNull(serverBase, "server URI");
        this.pdBase = Objects.requireNonNull(pdBase, "PD URI");
        this.pdSecret = Objects.requireNonNull(pdSecret, "PD secret");
        if (this.graph.trim().isEmpty() || this.pdSecret.trim().isEmpty()) {
            throw new IllegalArgumentException(
                    "Graph and PD secret must not be blank");
        }
        this.dataDirectory = this.composeFile.getParent().resolve("data");
        this.http = HttpClient.newBuilder()
                              .connectTimeout(HTTP_TIMEOUT)
                              .build();
    }

    @Override
    public String graph() {
        return this.graph;
    }

    @Override
    public List<HstoreClusterNode> nodes() {
        return Arrays.asList(
                new HstoreClusterNode("pd", "pd",
                                      this.dataDirectory.resolve("pd")),
                new HstoreClusterNode("store0", "store",
                                      this.dataDirectory.resolve("store0")),
                new HstoreClusterNode("store1", "store",
                                      this.dataDirectory.resolve("store1")),
                new HstoreClusterNode("store2", "store",
                                      this.dataDirectory.resolve("store2")));
    }

    @Override
    public HstoreClusterTopology captureTopology()
                                                 throws IOException,
                                                 InterruptedException {
        HstoreClusterTopology topology = new HstoreClusterTopology();
        topology.setPdHealth(this.getJson(
                this.endpoint(this.pdBase, "v1/health"), false));
        topology.setPdMembers(this.getJson(
                this.endpoint(this.pdBase, "v1/members"), true));
        topology.setPdStores(this.getJson(
                this.endpoint(this.pdBase, "v1/stores"), true));
        topology.setPdPartitions(this.getJson(
                this.endpoint(this.pdBase, "v1/partitions"), true));
        topology.setPdGraphs(this.getJson(
                this.endpoint(this.pdBase, "v1/graphs"), true));
        topology.setServerVersions(this.getJson(
                this.endpoint(this.serverBase, "versions"), false));
        topology.setImages(this.images());
        return topology;
    }

    @Override
    public void stopAll() throws IOException {
        for (String service : STOP_ORDER) {
            this.runCompose("stop", "-t", "60", service);
        }
        Set<String> running = this.runningServices();
        for (String service : STOP_ORDER) {
            if (running.contains(service)) {
                throw new IOException(
                        "Service is still running after stop: " + service);
            }
        }
    }

    @Override
    public void startAll() throws IOException {
        this.runCompose("up", "-d", "--wait", "--wait-timeout", "300");
        Set<String> running = this.runningServices();
        if (!running.containsAll(START_ORDER)) {
            throw new IOException(
                    "Not all HStore PoC services are running: " + running);
        }
    }

    List<String> stopOrder() {
        return STOP_ORDER;
    }

    List<String> startOrder() {
        return START_ORDER;
    }

    List<String> composeCommand(String... args) {
        List<String> command = new ArrayList<>();
        command.add("docker");
        command.add("compose");
        command.add("-f");
        command.add(this.composeFile.toString());
        command.addAll(Arrays.asList(args));
        return command;
    }

    private Set<String> runningServices() throws IOException {
        String output = this.runCompose(
                "ps", "--status", "running", "--services");
        Set<String> services = new HashSet<>();
        for (String line : output.split("\\r?\\n")) {
            String service = line.trim();
            if (!service.isEmpty()) {
                services.add(service);
            }
        }
        return services;
    }

    private List<String> images() throws IOException {
        String output = this.runCompose("config", "--images");
        Set<String> images = new LinkedHashSet<>();
        for (String line : output.split("\\r?\\n")) {
            String image = line.trim();
            if (!image.isEmpty()) {
                images.add(image);
            }
        }
        return new ArrayList<>(images);
    }

    private JsonNode getJson(URI uri, boolean authenticate)
                                                      throws IOException,
                                                      InterruptedException {
        HttpRequest.Builder builder = HttpRequest.newBuilder(uri)
                                                .timeout(HTTP_TIMEOUT)
                                                .header("Accept",
                                                        "application/json")
                                                .GET();
        if (authenticate) {
            String credentials = "hg:" + this.pdSecret;
            String encoded = Base64.getEncoder().encodeToString(
                    credentials.getBytes(StandardCharsets.UTF_8));
            builder.header("Authorization", "Basic " + encoded);
        }
        HttpResponse<String> response = this.http.send(
                builder.build(), HttpResponse.BodyHandlers.ofString(
                        StandardCharsets.UTF_8));
        if (response.statusCode() < 200 || response.statusCode() >= 300) {
            throw new IOException(String.format(
                    "Request failed for %s with HTTP %d: %s",
                    uri, response.statusCode(), response.body()));
        }
        return this.parseNode(response.body());
    }

    private JsonNode parseNode(String body) {
        if (body == null || body.trim().isEmpty()) {
            return TextNode.valueOf(body == null ? "" : body);
        }
        try {
            JsonNode node = this.mapper.readTree(body);
            return node == null ? TextNode.valueOf("") : node;
        } catch (JsonProcessingException e) {
            return TextNode.valueOf(body);
        }
    }

    private URI endpoint(URI base, String path) throws IOException {
        String value = base.toString();
        if (value.endsWith("/")) {
            value = value.substring(0, value.length() - 1);
        }
        try {
            return URI.create(value + "/" + path);
        } catch (IllegalArgumentException e) {
            throw new IOException("Invalid HTTP endpoint: " + base, e);
        }
    }

    private String runCompose(String... args) throws IOException {
        Path stdout = null;
        Path stderr = null;
        try {
            stdout = Files.createTempFile("hstore-poc-compose-", ".out");
            stderr = Files.createTempFile("hstore-poc-compose-", ".err");
            List<String> command = this.composeCommand(args);
            ProcessBuilder builder = new ProcessBuilder(command);
            builder.directory(this.composeFile.getParent().toFile());
            builder.environment().put("HG_PD_AUTH_SECRET_KEY",
                                      this.pdSecret);
            builder.redirectOutput(stdout.toFile());
            builder.redirectError(stderr.toFile());
            Process process = builder.start();
            if (!process.waitFor(COMMAND_TIMEOUT.toMillis(),
                                 TimeUnit.MILLISECONDS)) {
                process.destroyForcibly();
                process.waitFor(10, TimeUnit.SECONDS);
                throw new IOException(
                        "Docker Compose command timed out: " +
                        String.join(" ", command) + "\n" +
                        this.readOutput(stdout) + "\n" +
                        this.readOutput(stderr));
            }
            String out = this.readOutput(stdout);
            String err = this.readOutput(stderr);
            if (process.exitValue() != 0) {
                throw new IOException(
                        "Docker Compose command failed with exit code " +
                        process.exitValue() + ": " +
                        String.join(" ", command) + "\n" + out + "\n" + err);
            }
            return out;
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new IOException(
                    "Docker Compose command was interrupted", e);
        } finally {
            if (stdout != null) {
                Files.deleteIfExists(stdout);
            }
            if (stderr != null) {
                Files.deleteIfExists(stderr);
            }
        }
    }

    private String readOutput(Path file) throws IOException {
        try (Stream<String> lines = Files.lines(
                file, StandardCharsets.UTF_8)) {
            return lines.collect(Collectors.joining("\n"));
        }
    }
}
