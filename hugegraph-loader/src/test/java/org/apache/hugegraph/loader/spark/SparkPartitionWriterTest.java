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

package org.apache.hugegraph.loader.spark;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.ObjectInputStream;
import java.io.ObjectOutputStream;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Collections;
import java.util.Map;
import java.util.Set;
import java.util.stream.Collectors;

import com.sun.net.httpserver.HttpServer;
import org.apache.hugegraph.loader.executor.LoadOptions;
import org.apache.hugegraph.loader.filter.util.ShortIdConfig;
import org.apache.hugegraph.loader.mapping.InputStruct;
import org.apache.hugegraph.loader.progress.IncrementalRunGuard;
import org.apache.hugegraph.loader.util.JsonUtil;
import org.apache.hugegraph.loader.util.MappingUtil;
import org.junit.Assert;
import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;

public class SparkPartitionWriterTest {

    @Rule
    public TemporaryFolder folder = new TemporaryFolder();

    @Test
    public void testPartitionIgnoresCliProgress() throws Exception {
        Path mapping = this.folder.newFile("mapping.json").toPath();
        Path directory = mapping.resolveSibling("mapping");
        Map<String, String> schema = Map.of("propertykeys", "{\"propertykeys\":[]}",
                                            "vertexlabels", "{\"vertexlabels\":[]}",
                                            "edgelabels", "{\"edgelabels\":[]}");
        HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/", exchange -> {
            String path = exchange.getRequestURI().getPath();
            String endpoint = path.substring(path.lastIndexOf('/') + 1);
            String response = schema.getOrDefault(endpoint,
                    "{\"versions\":{\"core\":\"1.8.0\",\"api\":\"0.74\"}}");
            byte[] body = response.getBytes(StandardCharsets.UTF_8);
            exchange.getResponseHeaders().set("Content-Type", "application/json");
            exchange.sendResponseHeaders(200, body.length);
            try (var output = exchange.getResponseBody()) {
                output.write(body);
            }
        });
        server.start();
        try (var ownership = IncrementalRunGuard.acquireOwnership(directory)) {
            Path checkpoint = directory.resolve("load-progress_2000-01-01");
            String saved = "{\"checkpoint_target\":{}}";
            Files.writeString(checkpoint, saved);
            LoadOptions options = new LoadOptions();
            options.file = mapping.toString();
            options.host = "http://127.0.0.1";
            options.port = server.getAddress().getPort();
            options.graph = "fixture";
            new HugeGraphSparkLoader.PartitionWriter(options, InputStruct.EMPTY)
                    .call(Collections.emptyIterator());
            try (var files = Files.list(directory)) {
                Set<String> progressFiles = files.map(path -> path.getFileName().toString())
                                                 .filter(name -> name.startsWith("load-progress"))
                                                 .collect(Collectors.toSet());
                Assert.assertEquals(Set.of(checkpoint.getFileName().toString()), progressFiles);
            }
            Assert.assertEquals(saved, Files.readString(checkpoint));
        } finally {
            server.stop(0);
        }
    }

    @Test
    public void testPartitionClosureCanCrossExecutorBoundary() throws Exception {
        LoadOptions options = new LoadOptions();
        options.host = "http://serialization-probe.invalid";
        options.port = 18080;
        options.graph = "serialization_graph";
        options.username = "fixture-user";
        options.password = "fixture-password";
        options.dryRun = true;
        options.shorterIDConfigs.add(new ShortIdConfig.ShortIdConfigConverter()
                                    .convert("person:name:text"));
        String mapping = "{\"vertices\":[{\"label\":\"person\",\"id\":\"name\","
                         + "\"input\":{\"type\":\"file\",\"format\":\"JSON\","
                         + "\"path\":\"persons.json\",\"header\":[\"name\"]}}]}";
        InputStruct struct = MappingUtil.parse(mapping).structs().get(0);
        HugeGraphSparkLoader.PartitionWriter writer =
                new HugeGraphSparkLoader.PartitionWriter(options, struct);
        ByteArrayOutputStream bytes = new ByteArrayOutputStream();
        try (ObjectOutputStream out = new ObjectOutputStream(bytes)) {
            out.writeObject(writer);
        }
        try (ObjectInputStream in = new ObjectInputStream(
                new ByteArrayInputStream(bytes.toByteArray()))) {
            Object restored = in.readObject();
            Assert.assertEquals(writer.getClass(), restored.getClass());
            Assert.assertNotSame(writer, restored);
            HugeGraphSparkLoader.PartitionWriter restoredWriter =
                    (HugeGraphSparkLoader.PartitionWriter) restored;
            LoadOptions restoredOptions = JsonUtil.fromJson(restoredWriter.optionsJson, LoadOptions.class);
            Assert.assertEquals(options.host, restoredOptions.host);
            Assert.assertEquals(options.port, restoredOptions.port);
            Assert.assertEquals(options.graph, restoredOptions.graph);
            Assert.assertEquals(options.username, restoredOptions.username);
            Assert.assertEquals(options.password, restoredOptions.password);
            Assert.assertTrue(restoredOptions.dryRun);
            Assert.assertEquals(1, restoredOptions.shorterIDConfigs.size());
            ShortIdConfig shortId = restoredOptions.getShortIdConfig("person");
            Assert.assertEquals("name", shortId.getIdFieldName());
            Assert.assertEquals(options.shorterIDConfigs.get(0).getIdFieldType(), shortId.getIdFieldType());
            InputStruct restoredStruct = JsonUtil.fromJson(restoredWriter.structJson, InputStruct.class);
            Assert.assertEquals("person", restoredStruct.vertices().get(0).label());
            Assert.assertEquals("persons.json", restoredStruct.input().asFileSource().path());
            Assert.assertArrayEquals(new String[]{"name"}, restoredStruct.input().asFileSource().header());
        }
    }
}
