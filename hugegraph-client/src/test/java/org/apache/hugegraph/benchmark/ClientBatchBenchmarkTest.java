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

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.stream.Stream;

import org.apache.hugegraph.driver.GraphManager;
import org.apache.hugegraph.driver.HugeClient;
import org.apache.hugegraph.driver.SchemaManager;
import org.apache.hugegraph.driver.TaskManager;
import org.apache.hugegraph.rest.ClientException;
import org.apache.hugegraph.structure.graph.Vertex;
import org.apache.hugegraph.structure.schema.VertexLabel;
import org.apache.hugegraph.testutil.Assert;
import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;
import org.mockito.Mockito;

public class ClientBatchBenchmarkTest {

    private static final String LABEL = "benchmark_fixture";
    private static final ClientBatchBenchmark.Settings SETTINGS = new ClientBatchBenchmark.Settings(1, 1, 1);

    @Rule
    public final TemporaryFolder reports = new TemporaryFolder();

    @Test
    public void testReportsVerifiedRunWhenLabelRemovalFails() throws Exception {
        HugeClient client = this.client();
        Mockito.when(client.schema().removeVertexLabelAsync(LABEL))
               .thenThrow(new ClientException("fixture deletion failed"));

        Path directory = this.reports.getRoot().toPath();
        ClientBatchBenchmark.benchmarkServer(client, LABEL, SETTINGS, directory);

        try (Stream<Path> files = Files.list(directory)) {
            List<Path> reports = files.toList();
            Assert.assertEquals(1, reports.size());
            Assert.assertTrue(Files.readString(reports.get(0)).contains("\"mode\":\"server\""));
        }
    }

    @Test
    public void testKeepsMeasurementErrorWhenCleanupWaitFails() throws Exception {
        HugeClient client = this.client();
        ClientException measurementFailure = new ClientException("fixture measurement failed");
        Mockito.when(client.graph().addVertices(Mockito.anyList())).thenThrow(measurementFailure);
        Mockito.when(client.schema().removeVertexLabelAsync(LABEL)).thenReturn(42L);
        Mockito.when(client.task().waitUntilTaskCompleted(42L, 5L))
               .thenThrow(new ClientException("fixture cleanup timeout"));

        Path directory = this.reports.getRoot().toPath();
        Assert.assertThrows(ClientException.class,
                            () -> ClientBatchBenchmark.benchmarkServer(client, LABEL, SETTINGS, directory),
                            error -> Assert.assertSame(measurementFailure, error));
        Mockito.verify(client.task()).waitUntilTaskCompleted(42L, 5L);
        try (Stream<Path> files = Files.list(directory)) {
            Assert.assertEquals(0, files.count());
        }
    }

    private HugeClient client() {
        HugeClient client = Mockito.mock(HugeClient.class);
        GraphManager graph = Mockito.mock(GraphManager.class);
        SchemaManager schema = Mockito.mock(SchemaManager.class);
        TaskManager tasks = Mockito.mock(TaskManager.class);
        VertexLabel.Builder label = Mockito.mock(VertexLabel.Builder.class);
        Mockito.when(client.graph()).thenReturn(graph);
        Mockito.when(client.schema()).thenReturn(schema);
        Mockito.when(client.task()).thenReturn(tasks);
        Mockito.when(schema.vertexLabel(LABEL)).thenReturn(label);
        Mockito.when(label.useCustomizeNumberId()).thenReturn(label);
        List<Vertex> vertices = new ArrayList<>();
        Mockito.when(graph.addVertices(Mockito.anyList())).thenAnswer(invocation -> {
            List<Vertex> batch = invocation.getArgument(0);
            vertices.addAll(batch);
            return batch;
        });
        Mockito.when(graph.iterateVertices(LABEL, 256)).thenAnswer(invocation -> vertices.iterator());
        return client;
    }
}
