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

package org.apache.hugegraph.functional;

import java.util.ArrayList;
import java.util.HashSet;
import java.util.Iterator;
import java.util.List;
import java.util.NoSuchElementException;
import java.util.Set;
import java.util.function.Function;

import org.apache.hugegraph.structure.GraphElement;
import org.apache.hugegraph.structure.graph.Edge;
import org.apache.hugegraph.structure.graph.Vertex;
import org.apache.hugegraph.testutil.Assert;
import org.junit.After;
import org.junit.Before;
import org.junit.Test;

public class GraphBatchCompatibilityTest extends BaseFuncTest {

    private static final List<Long> VERTEX_IDS = List.of(4294967297L, 4294967298L,
                                                         4294967299L, 4294967300L,
                                                         4294967301L, 4294967302L);
    private List<String> edgeIds;

    @Before
    public void setup() {
        schema().vertexLabel("page_vertex").useCustomizeNumberId().create();
        schema().edgeLabel("page_edge").link("page_vertex", "page_vertex").create();

        List<Vertex> vertices = new ArrayList<>();
        for (long id : VERTEX_IDS) {
            Vertex vertex = new Vertex("page_vertex");
            vertex.id(id);
            vertices.add(vertex);
        }
        graph().addVertices(vertices);
        Assert.assertEquals(VERTEX_IDS, vertices.stream().map(Vertex::id).toList());

        List<Edge> edges = new ArrayList<>();
        for (int i = 0; i < vertices.size(); i++) {
            Vertex source = vertices.get(i);
            Vertex target = vertices.get((i + 1) % vertices.size());
            edges.add(new Edge("page_edge").source(source).target(target));
        }
        this.edgeIds = graph().addEdges(edges).stream().map(Edge::id).toList();
        Assert.assertEquals(edges.size(), Set.copyOf(this.edgeIds).size());
    }

    @After
    public void teardown() throws Exception {
        BaseFuncTest.clearData();
    }

    @Test
    public void testIterateVerticesAfterBatchWrite() {
        for (int pageSize : List.of(1, 6, 100)) {
            assertCursorIds(graph().iterateVertices(pageSize), VERTEX_IDS);
        }
    }

    @Test
    public void testIterateEdgesAfterBatchWrite() {
        Set<List<Object>> expectedEndpoints = new HashSet<>();
        for (int i = 0; i < VERTEX_IDS.size(); i++) {
            expectedEndpoints.add(List.of(VERTEX_IDS.get(i),
                                          VERTEX_IDS.get((i + 1) % VERTEX_IDS.size())));
        }
        Set<List<Object>> actualEndpoints = new HashSet<>();
        for (String id : this.edgeIds) {
            Edge edge = graph().getEdge(id);
            actualEndpoints.add(List.of(edge.sourceId(), edge.targetId()));
        }
        Assert.assertEquals(expectedEndpoints, actualEndpoints);

        for (int pageSize : List.of(1, 6, 100)) {
            assertCursorIds(graph().iterateEdges(pageSize), this.edgeIds);
        }
    }

    @Test
    public void testOffsetWindowsCoverAllBatchIds() {
        assertOffsetIds(offset -> graph().listVertices(offset, 2), VERTEX_IDS);
        assertOffsetIds(offset -> graph().listEdges(offset, 2), this.edgeIds);
    }

    private static void assertCursorIds(Iterator<? extends GraphElement> cursor,
                                        List<?> expected) {
        Set<Object> seen = new HashSet<>();
        for (int i = 0; i < expected.size(); i++) {
            Assert.assertTrue("Cursor stopped after " + i + " IDs", cursor.hasNext());
            Object id = cursor.next().id();
            Assert.assertTrue("Duplicate cursor ID: " + id, seen.add(id));
        }
        Assert.assertEquals(Set.copyOf(expected), seen);
        Assert.assertFalse("Cursor should be exhausted", cursor.hasNext());
        Assert.assertThrows(NoSuchElementException.class, cursor::next);
    }

    private static void assertOffsetIds(Function<Integer, List<? extends GraphElement>> page,
                                        List<?> expected) {
        Set<Object> seen = new HashSet<>();
        for (int offset = 0; offset < expected.size(); offset += 2) {
            List<? extends GraphElement> window = page.apply(offset);
            Assert.assertEquals("Unexpected window size at offset " + offset, 2, window.size());
            for (GraphElement element : window) {
                Assert.assertTrue("Duplicate offset ID: " + element.id(), seen.add(element.id()));
            }
        }
        Assert.assertEquals(Set.copyOf(expected), seen);
        Assert.assertTrue("Offset past last ID should be empty", page.apply(expected.size()).isEmpty());
    }
}
