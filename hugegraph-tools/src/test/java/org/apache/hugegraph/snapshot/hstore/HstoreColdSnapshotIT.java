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
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.nio.file.StandardOpenOption;
import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.TreeSet;
import java.util.UUID;

import org.apache.hugegraph.driver.GraphManager;
import org.apache.hugegraph.driver.HugeClient;
import org.apache.hugegraph.driver.SchemaManager;
import org.apache.hugegraph.snapshot.SnapshotManifest;
import org.apache.hugegraph.snapshot.SnapshotRepository;
import org.apache.hugegraph.structure.constant.T;
import org.apache.hugegraph.structure.graph.Edge;
import org.apache.hugegraph.structure.graph.Vertex;
import org.apache.hugegraph.structure.schema.EdgeLabel;
import org.apache.hugegraph.structure.schema.IndexLabel;
import org.apache.hugegraph.structure.schema.PropertyKey;
import org.apache.hugegraph.structure.schema.VertexLabel;
import org.apache.hugegraph.testutil.Assert;
import org.junit.Assume;
import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;

public class HstoreColdSnapshotIT {

    private static final String CLEAR_MESSAGE = "I'm sure to delete all data";

    @Rule
    public TemporaryFolder temporary = new TemporaryFolder();

    @Test(timeout = 900_000)
    public void testColdBackupRestoreAndCorruptionRejection()
                                                        throws Exception {
        Assume.assumeTrue(
                "Set -Dsnapshot.hstore.it=true only for a disposable HStore " +
                "PoC cluster",
                "true".equals(System.getProperty("snapshot.hstore.it")));
        Path composeFile = Paths.get(this.required(
                "snapshot.hstore.composeFile"));
        String pdSecret = this.required("snapshot.hstore.pdSecret");
        String graph = System.getProperty("snapshot.hstore.graph",
                                          "hugegraph");
        URI server = URI.create(System.getProperty(
                "snapshot.hstore.serverUrl", "http://127.0.0.1:8080"));
        URI pd = URI.create(System.getProperty(
                "snapshot.hstore.pdUrl", "http://127.0.0.1:8620"));
        String backupValue = System.getProperty(
                "snapshot.hstore.backupDir");
        Path backup = backupValue == null ?
                      this.temporary.newFolder("backup").toPath() :
                      Paths.get(backupValue).toAbsolutePath().normalize();

        DockerComposeHstoreCluster cluster = new DockerComposeHstoreCluster(
                composeFile, graph, server, pd, pdSecret);
        HstoreColdSnapshot snapshot = new HstoreColdSnapshot(cluster, backup);
        cluster.startAll();
        try {
            Map<String, Set<String>> schemaBefore;
            try (HugeClient client = this.client(server, graph)) {
                seed(client, graph);
                schemaBefore = schemaSnapshot(client);
                verifySchema(client, schemaBefore);
                verify(client, 1);
            }

            SnapshotManifest manifest = snapshot.backup();
            long version = manifest.getVersion();
            Assert.assertTrue(version > 0);
            Assert.assertTrue(this.hasFile(manifest, "cluster.json"));
            Assert.assertTrue(this.hasFile(manifest, "nodes/pd"));
            Assert.assertTrue(this.hasFile(manifest, "nodes/store0"));
            Assert.assertTrue(this.hasFile(manifest, "nodes/store1"));
            Assert.assertTrue(this.hasFile(manifest, "nodes/store2"));
            this.verifyMetadata(manifest, backup, graph);

            try (HugeClient client = this.client(server, graph)) {
                verifySchema(client, schemaBefore);
                verify(client, 1);
            }
            try (HugeClient client = this.client(server, graph)) {
                mutate(client);
                verifySchema(client, schemaBefore);
                verify(client, 2);
            }
            SnapshotManifest afterDelete = snapshot.backup();
            Assert.assertTrue(afterDelete.getVersion() > version);
            try (HugeClient client = this.client(server, graph)) {
                verifySchema(client, schemaBefore);
                verify(client, 2);
            }

            Path corruptBase = this.temporary.getRoot().toPath()
                                             .resolve("corrupt-backup-" +
                                                      UUID.randomUUID());
            FileTree.copyDirectory(backup, corruptBase);
            this.corruptObject(corruptBase, graph, afterDelete);
            HstoreColdSnapshot corrupt = new HstoreColdSnapshot(
                    cluster, corruptBase);
            Assert.assertThrows(IOException.class,
                                () -> corrupt.restore(
                                        afterDelete.getVersion(), null));
            try (HugeClient client = this.client(server, graph)) {
                verifySchema(client, schemaBefore);
                verify(client, 2);
            }

            HstoreRestoreResult afterDeleteResult = snapshot.restore(
                    afterDelete.getVersion(), null);
            Assert.assertEquals(afterDelete.getVersion(),
                                afterDeleteResult.getManifest().getVersion());
            Assert.assertTrue(Files.isDirectory(
                    afterDeleteResult.getRollbackDirectory()));
            try (HugeClient client = this.client(server, graph)) {
                verifySchema(client, schemaBefore);
                verify(client, 2);
            }

            HstoreRestoreResult baselineResult = snapshot.restore(
                    version, null);
            Assert.assertEquals(version,
                                baselineResult.getManifest().getVersion());
            Assert.assertTrue(Files.isDirectory(
                    baselineResult.getRollbackDirectory()));
            try (HugeClient client = this.client(server, graph)) {
                verifySchema(client, schemaBefore);
                verify(client, 1);
            }
        } finally {
            cluster.stopAll();
        }
    }

    private HugeClient client(URI server, String graph) {
        return HugeClient.builder(server.toString(), graph).build();
    }

    private String required(String property) {
        String value = System.getProperty(property);
        if (value == null || value.trim().isEmpty()) {
            throw new IllegalArgumentException(
                    "Set system property -D" + property + "=...");
        }
        return value;
    }

    private boolean hasFile(SnapshotManifest manifest, String path) {
        return manifest.getFiles().stream().anyMatch(entry ->
                entry.getPath().equals(path) ||
                entry.getPath().startsWith(path + "/"));
    }

    private void verifyMetadata(SnapshotManifest manifest, Path backup,
                                String graph) throws IOException {
        Path inspect = this.temporary.getRoot().toPath()
                                    .resolve("inspect-" + UUID.randomUUID());
        HstoreSnapshotMetadata metadata;
        try (SnapshotRepository repository =
                     new SnapshotRepository(backup, graph)) {
            repository.materialize(manifest, inspect);
        }
        metadata = new com.fasterxml.jackson.databind.ObjectMapper().readValue(
                inspect.resolve(HstoreColdSnapshot.METADATA_FILE).toFile(),
                HstoreSnapshotMetadata.class);
        Assert.assertEquals(4, metadata.getNodes().size());
        Assert.assertEquals("pre-stop", metadata.getTopologyPhase());
        Assert.assertNotNull(metadata.getTopologyCapturedAt());
        Assert.assertNotNull(metadata.getTopology().getPdHealth());
        Assert.assertNotNull(metadata.getTopology().getPdMembers());
        Assert.assertNotNull(metadata.getTopology().getPdStores());
        Assert.assertNotNull(metadata.getTopology().getPdPartitions());
        Assert.assertNotNull(metadata.getTopology().getPdGraphs());
        Assert.assertNotNull(metadata.getTopology().getServerVersions());
        Assert.assertFalse(metadata.getTopology().getImages().isEmpty());
    }

    private void corruptObject(Path backup, String graph,
                               SnapshotManifest manifest) throws IOException {
        String sha256 = manifest.getFiles().get(0).getSha256();
        Path object;
        try (SnapshotRepository repository =
                     new SnapshotRepository(backup, graph)) {
            object = repository.root().resolve("objects").resolve(sha256);
        }
        Files.writeString(object, "corrupt", StandardCharsets.UTF_8,
                          StandardOpenOption.APPEND);
    }

    private static void seed(HugeClient client, String graph) {
        client.graphs().clearGraph(graph, CLEAR_MESSAGE);
        clearSchema(client);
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

    private static void clearSchema(HugeClient client) {
        SchemaManager schema = client.schema();
        for (IndexLabel label : schema.getIndexLabels()) {
            schema.removeIndexLabel(label.name());
        }
        for (EdgeLabel label : schema.getEdgeLabels()) {
            schema.removeEdgeLabel(label.name());
        }
        for (VertexLabel label : schema.getVertexLabels()) {
            schema.removeVertexLabel(label.name());
        }
        for (PropertyKey key : schema.getPropertyKeys()) {
            schema.removePropertyKey(key.name());
        }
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

    private Map<String, Set<String>> schemaSnapshot(HugeClient client) {
        SchemaManager schema = client.schema();
        Map<String, Set<String>> result = new LinkedHashMap<>();
        Set<String> propertyKeys = new TreeSet<>();
        for (PropertyKey key : schema.getPropertyKeys()) {
            propertyKeys.add(key.name());
        }
        result.put("propertyKeys", propertyKeys);
        Set<String> vertexLabels = new TreeSet<>();
        for (VertexLabel label : schema.getVertexLabels()) {
            vertexLabels.add(label.name());
        }
        result.put("vertexLabels", vertexLabels);
        Set<String> edgeLabels = new TreeSet<>();
        for (EdgeLabel label : schema.getEdgeLabels()) {
            edgeLabels.add(label.name());
        }
        result.put("edgeLabels", edgeLabels);
        Set<String> indexLabels = new TreeSet<>();
        for (IndexLabel label : schema.getIndexLabels()) {
            indexLabels.add(label.name());
        }
        result.put("indexLabels", indexLabels);
        return result;
    }

    private void verifySchema(HugeClient client,
                              Map<String, Set<String>> expected) {
        Assert.assertEquals(Set.of("name", "title", "value", "weight"),
                            expected.get("propertyKeys"));
        Assert.assertEquals(Set.of("person", "memo"),
                            expected.get("vertexLabels"));
        Assert.assertEquals(Set.of("knows", "links"),
                            expected.get("edgeLabels"));
        Assert.assertTrue(expected.get("indexLabels").isEmpty());
        Assert.assertEquals(expected, schemaSnapshot(client));
    }

    private static void verify(HugeClient client, int version) {
        GraphManager graph = client.graph();
        List<Vertex> vertices = graph.listVertices(-1);
        List<Edge> edges = graph.listEdges(-1);
        List<String> people = new ArrayList<>();
        Map<String, Integer> memos = new LinkedHashMap<>();
        for (Vertex vertex : vertices) {
            if ("person".equals(vertex.label())) {
                people.add(String.valueOf(vertex.property("name")));
            } else if ("memo".equals(vertex.label())) {
                memos.put(String.valueOf(vertex.property("title")),
                          ((Number) vertex.property("value")).intValue());
            }
        }
        Collections.sort(people);
        int knows = 0;
        List<Integer> linkWeights = new ArrayList<>();
        for (Edge edge : edges) {
            if ("knows".equals(edge.label())) {
                knows++;
            } else if ("links".equals(edge.label())) {
                linkWeights.add(
                        ((Number) edge.property("weight")).intValue());
            }
        }
        Collections.sort(linkWeights);

        if (version == 1) {
            Assert.assertEquals(
                    List.of("alice", "bob", "carol", "dave", "erin", "frank"),
                    people);
            Assert.assertEquals(Map.of("note-1", 100, "note-2", 200), memos);
            Assert.assertEquals(List.of(10, 20), linkWeights);
            Assert.assertEquals(8, vertices.size());
            Assert.assertEquals(5, edges.size());
            Assert.assertEquals(3, knows);
        } else {
            Assert.assertEquals(
                    List.of("alice", "bob", "carol", "dave", "erin", "grace"),
                    people);
            Assert.assertEquals(Map.of("note-1", 150), memos);
            Assert.assertEquals(List.of(20), linkWeights);
            Assert.assertEquals(7, vertices.size());
            Assert.assertEquals(5, edges.size());
            Assert.assertEquals(4, knows);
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
