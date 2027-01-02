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

package org.apache.hugegraph.snapshot;

import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;

import org.apache.commons.io.FileUtils;
import org.apache.hugegraph.cmd.HugeGraphCommand;
import org.apache.hugegraph.driver.GraphManager;
import org.apache.hugegraph.driver.HugeClient;
import org.apache.hugegraph.driver.SchemaManager;
import org.apache.hugegraph.structure.constant.T;
import org.apache.hugegraph.structure.graph.Edge;
import org.apache.hugegraph.structure.graph.Vertex;
import org.junit.Assert;
import org.junit.Assume;
import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;

/**
 * Destructive real-Server acceptance test. It is deliberately named *IT so
 * the normal unit-test run does not touch a user's graph.
 *
 * <p>Run with a disposable unauthenticated HugeGraph 1.8+ instance:
 * {@code -Dsnapshot.it.disposable=true
 * -Dsnapshot.it.url=http://127.0.0.1:8080
 * -Dsnapshot.it.snapshotDir=<server>/rocksdb-data/snapshot_data}
 * and {@code -Dtest=SnapshotBackupIT}.
 */
public class SnapshotBackupIT {

    private static final String CLEAR_MESSAGE = "I'm sure to delete all data";

    @Rule
    public TemporaryFolder temporary = new TemporaryFolder();

    @Test(timeout = 180_000)
    public void testIncrementalBackupAndPointInTimeRestore()
                                                          throws Exception {
        Assume.assumeTrue(
                "SnapshotBackupIT wipes a graph; set " +
                "-Dsnapshot.it.disposable=true only for a disposable Server",
                "true".equals(System.getProperty(
                        "snapshot.it.disposable")));
        String url = System.getProperty("snapshot.it.url");
        String snapshotValue =
                System.getProperty("snapshot.it.snapshotDir");
        Assume.assumeTrue("Set -Dsnapshot.it.url",
                          url != null && !url.trim().isEmpty());
        Assume.assumeTrue("Set -Dsnapshot.it.snapshotDir",
                          snapshotValue != null &&
                          !snapshotValue.trim().isEmpty());
        String graph = System.getProperty("snapshot.it.graph", "hugegraph");
        Path snapshotDir = Paths.get(snapshotValue)
                                .toAbsolutePath().normalize();
        Assert.assertFalse(
                "Snapshot checkpoint directory already exists; clean it " +
                "before running SnapshotBackupIT: " + snapshotDir,
                Files.exists(snapshotDir));

        Path backupDir = this.temporary.newFolder("backups").toPath();
        try (HugeClient client = this.client(url, graph)) {
            seed(client, graph);
            this.command(url, graph, "snapshot-backup",
                         "--directory", backupDir.toString(),
                         "--snapshot-dir", snapshotDir.toString(),
                         "--mode", "incremental", "--keep-num", "0");
            Assert.assertFalse(Files.exists(snapshotDir));
            verify(client, 1);
        }

        try (HugeClient client = this.client(url, graph)) {
            mutate(client);
            this.command(url, graph, "snapshot-backup",
                         "--directory", backupDir.toString(),
                         "--snapshot-dir", snapshotDir.toString(),
                         "--mode", "incremental", "--keep-num", "0");
            Assert.assertFalse(Files.exists(snapshotDir));
            verify(client, 2);
        }

        Path wrongSnapshotDir = snapshotDir.resolveSibling(
                "snapshot_wrong_path");
        try (HugeClient client = this.client(url, graph)) {
            // Leave the Server's real checkpoint directory occupied, then
            // point restore at a different empty snapshot_* directory. The
            // probe must reveal the mismatch before snapshot_resume and the
            // graph must keep its current data. The probe itself may replace
            // the occupied real checkpoint, so remove it afterward.
            client.graphs().createSnapshot(graph);
            Assert.assertTrue(Files.isDirectory(snapshotDir));
            RuntimeException failure = null;
            try {
                this.command(
                        url, graph, "snapshot-restore",
                        "--directory", backupDir.toString(),
                        "--snapshot-dir", wrongSnapshotDir.toString(),
                        "--version", "1", "--confirm");
            } catch (RuntimeException e) {
                failure = e;
            }
            Assert.assertNotNull("Restore should have been rejected",
                                 failure);
            Assert.assertTrue(failure.getMessage(),
                              failure.getMessage().contains(
                                      "Restore aborted before snapshot_resume"));
            Assert.assertFalse(Files.exists(wrongSnapshotDir));
            verify(client, 2);
            FileUtils.deleteDirectory(snapshotDir.toFile());
            Files.deleteIfExists(snapshotDir.resolveSibling(
                    "." + snapshotDir.getFileName() +
                    ".hg-snapshot.lock"));
            Files.deleteIfExists(wrongSnapshotDir.resolveSibling(
                    "." + wrongSnapshotDir.getFileName() +
                    ".hg-snapshot.lock"));
        }

        String secondBackupId;
        try (SnapshotRepository repository =
                     new SnapshotRepository(backupDir, graph)) {
            secondBackupId = repository.select(null, null).getBackupId();
        }

        try (HugeClient client = this.client(url, graph)) {
            interfere(client);
            this.command(url, graph, "snapshot-restore",
                         "--directory", backupDir.toString(),
                         "--snapshot-dir", snapshotDir.toString(),
                         "--version", "1", "--confirm");
            Assert.assertFalse(Files.exists(snapshotDir));
            verify(client, 1);

            this.command(url, graph, "snapshot-restore",
                         "--directory", backupDir.toString(),
                         "--snapshot-dir", snapshotDir.toString(),
                         "--backup-id", secondBackupId, "--confirm");
            Assert.assertFalse(Files.exists(snapshotDir));
            verify(client, 2);
        }
    }

    private HugeClient client(String url, String graph) {
        return HugeClient.builder(url, graph).build();
    }

    private void command(String url, String graph, String command,
                         String... options) {
        List<String> args = new ArrayList<>();
        args.add("--url");
        args.add(url);
        args.add("--graph");
        args.add(graph);
        args.add("--throw-mode");
        args.add("true");
        args.add(command);
        Collections.addAll(args, options);
        HugeGraphCommand.main(args.toArray(new String[0]));
    }

    private static void seed(HugeClient client, String graph) {
        client.graphs().clearGraph(graph, CLEAR_MESSAGE);
        SchemaManager schema = client.schema();
        schema.propertyKey("name").asText().create();
        schema.vertexLabel("person").properties("name").primaryKeys("name")
              .create();
        schema.edgeLabel("knows").sourceLabel("person").targetLabel("person")
              .create();
        schema.propertyKey("title").asText().create();
        schema.propertyKey("value").asInt().create();
        schema.propertyKey("weight").asInt().create();
        schema.vertexLabel("memo").properties("title", "value")
              .primaryKeys("title").create();
        schema.edgeLabel("links").sourceLabel("person").targetLabel("person")
              .properties("weight").create();

        GraphManager graphManager = client.graph();
        Map<String, Vertex> people = new LinkedHashMap<>();
        for (String name : new String[]{"alice", "bob", "carol", "dave",
                                        "erin", "frank"}) {
            people.put(name, graphManager.addVertex(
                    T.LABEL, "person", "name", name));
        }
        graphManager.addVertex(T.LABEL, "memo", "title", "note-1",
                               "value", 100);
        graphManager.addVertex(T.LABEL, "memo", "title", "note-2",
                               "value", 200);
        graphManager.addEdge(people.get("alice"), "knows",
                             people.get("bob"));
        graphManager.addEdge(people.get("bob"), "knows",
                             people.get("carol"));
        graphManager.addEdge(people.get("carol"), "knows",
                             people.get("dave"));
        graphManager.addEdge(people.get("alice"), "links",
                             people.get("bob"), "weight", 10);
        graphManager.addEdge(people.get("bob"), "links",
                             people.get("carol"), "weight", 20);
        verify(client, 1);
    }

    private static void mutate(HugeClient client) {
        GraphManager graph = client.graph();
        findVertex(client, "memo", "title", "note-1")
                .property("value", 150);
        Vertex grace = graph.addVertex(T.LABEL, "person", "name", "grace");
        graph.addEdge(grace, "knows",
                      findVertex(client, "person", "name", "alice"));
        graph.removeVertex(findVertex(client, "person", "name", "frank").id());
        graph.removeVertex(findVertex(client, "memo", "title", "note-2").id());
        for (Edge edge : graph.listEdges("links")) {
            if (Integer.valueOf(10).equals(edge.property("weight"))) {
                graph.deleteEdge(edge.id());
            }
        }
        verify(client, 2);
    }

    private static void interfere(HugeClient client) {
        GraphManager graph = client.graph();
        graph.addVertex(T.LABEL, "person", "name", "mallory");
        graph.removeVertex(findVertex(client, "person", "name", "bob").id());
        Assert.assertNotNull(
                findVertex(client, "person", "name", "mallory"));
    }

    private static void verify(HugeClient client, int version) {
        GraphManager graph = client.graph();
        List<Vertex> vertices = graph.listVertices(-1);
        List<Edge> edges = graph.listEdges(-1);
        List<String> people = new ArrayList<>();
        Map<String, Integer> memos = new LinkedHashMap<>();
        Map<Object, String> vertexNames = new HashMap<>();
        for (Vertex vertex : vertices) {
            if ("person".equals(vertex.label())) {
                String name = String.valueOf(vertex.property("name"));
                people.add(name);
                vertexNames.put(vertex.id(), name);
            } else if ("memo".equals(vertex.label())) {
                String title = String.valueOf(vertex.property("title"));
                memos.put(title,
                          ((Number) vertex.property("value")).intValue());
                vertexNames.put(vertex.id(), title);
            }
        }
        Collections.sort(people);
        Set<String> knowsEdges = new LinkedHashSet<>();
        Set<String> linkEdges = new LinkedHashSet<>();
        for (Edge edge : edges) {
            String source = vertexNames.get(edge.sourceId());
            String target = vertexNames.get(edge.targetId());
            Assert.assertNotNull(
                    String.format("Edge '%s' has a missing source vertex",
                                  edge.id()), source);
            Assert.assertNotNull(
                    String.format("Edge '%s' has a missing target vertex",
                                  edge.id()), target);
            if ("knows".equals(edge.label())) {
                knowsEdges.add(source + "->" + target);
            } else if ("links".equals(edge.label())) {
                linkEdges.add(source + "->" + target + ":" +
                              ((Number) edge.property("weight")).intValue());
            }
        }

        if (version == 1) {
            Assert.assertEquals(
                    List.of("alice", "bob", "carol", "dave", "erin", "frank"),
                    people);
            Assert.assertEquals(Map.of("note-1", 100, "note-2", 200), memos);
            Assert.assertEquals(Set.of("alice->bob", "bob->carol",
                                       "carol->dave"), knowsEdges);
            Assert.assertEquals(Set.of("alice->bob:10", "bob->carol:20"),
                                linkEdges);
            Assert.assertEquals(8, vertices.size());
            Assert.assertEquals(5, edges.size());
        } else {
            Assert.assertEquals(
                    List.of("alice", "bob", "carol", "dave", "erin", "grace"),
                    people);
            Assert.assertEquals(Map.of("note-1", 150), memos);
            Assert.assertEquals(Set.of("alice->bob", "bob->carol",
                                       "carol->dave", "grace->alice"),
                                knowsEdges);
            Assert.assertEquals(Set.of("bob->carol:20"), linkEdges);
            Assert.assertEquals(7, vertices.size());
            Assert.assertEquals(5, edges.size());
        }
    }

    private static Vertex findVertex(HugeClient client, String label,
                                     String key, Object value) {
        for (Vertex vertex : client.graph().listVertices(label, -1)) {
            if (Objects.equals(vertex.property(key), value)) {
                return vertex;
            }
        }
        throw new AssertionError("Vertex not found: " + label + "/" + key +
                                 "=" + value);
    }
}
