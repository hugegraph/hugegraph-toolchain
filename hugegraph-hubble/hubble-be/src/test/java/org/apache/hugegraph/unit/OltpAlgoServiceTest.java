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
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License.
 */

package org.apache.hugegraph.unit;

import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.util.Arrays;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ThreadLocalRandom;
import java.util.concurrent.atomic.AtomicInteger;

import org.junit.Assume;
import org.junit.Test;
import org.mockito.Mockito;

import org.apache.hugegraph.api.gremlin.GremlinRequest;
import org.apache.hugegraph.config.HugeConfig;
import org.apache.hugegraph.driver.GraphManager;
import org.apache.hugegraph.driver.GremlinManager;
import org.apache.hugegraph.driver.HugeClient;
import org.apache.hugegraph.driver.TraverserManager;
import org.apache.hugegraph.entity.algorithm.WeightedShortestPathEntity;
import org.apache.hugegraph.entity.algorithm.KoutEntity;
import org.apache.hugegraph.exception.ExternalException;
import org.apache.hugegraph.entity.query.GraphView;
import org.apache.hugegraph.options.HubbleOptions;
import org.apache.hugegraph.service.query.ExecuteHistoryService;
import org.apache.hugegraph.service.algorithm.OltpAlgoService;
import org.apache.hugegraph.structure.graph.Edge;
import org.apache.hugegraph.structure.graph.Path;
import org.apache.hugegraph.structure.graph.Vertex;
import org.apache.hugegraph.structure.constant.Direction;
import org.apache.hugegraph.structure.constant.Traverser;
import org.apache.hugegraph.structure.gremlin.ResultSet;
import org.apache.hugegraph.structure.traverser.Kout;
import org.apache.hugegraph.structure.traverser.KoutRequest;
import org.apache.hugegraph.structure.traverser.SameNeighborsBatch;
import org.apache.hugegraph.structure.traverser.SameNeighborsBatchRequest;
import org.apache.hugegraph.structure.traverser.WeightedPath;
import org.apache.hugegraph.testutil.Assert;
import com.fasterxml.jackson.databind.ObjectMapper;

public class OltpAlgoServiceTest {

    @Test
    public void testSupplementalEdgesAgainstRealServer() throws Exception {
        String endpoint = System.getProperty("hubble.oltp.test.disposableServer");
        Assume.assumeTrue("Set hubble.oltp.test.disposableServer to run this live test",
                          endpoint != null && !endpoint.isBlank());
        String prefix = "oltp_" + UUID.randomUUID().toString().substring(0, 8);
        String textLabel = prefix + "_text";
        String numericLabel = prefix + "_number";
        String textEdgeLabel = prefix + "_text_edge";
        String numericEdgeLabel = prefix + "_number_edge";
        String mixedEdgeLabel = prefix + "_mixed_edge";
        AtomicInteger gremlinRequests = new AtomicInteger();
        try (HugeClient client = HugeClient.builder(endpoint, "hugegraph").configHttpBuilder(builder ->
                builder.addInterceptor(chain -> {
                    if (chain.request().url().encodedPath().endsWith("/gremlin")) {
                        gremlinRequests.incrementAndGet();
                    }
                    return chain.proceed(chain.request());
                })).build()) {
            client.schema().vertexLabel(textLabel).useCustomizeStringId().create();
            client.schema().vertexLabel(numericLabel).useCustomizeNumberId().create();
            client.schema().edgeLabel(textEdgeLabel).sourceLabel(textLabel).targetLabel(textLabel).create();
            client.schema().edgeLabel(numericEdgeLabel).sourceLabel(numericLabel).targetLabel(numericLabel).create();
            client.schema().edgeLabel(mixedEdgeLabel).sourceLabel(textLabel).targetLabel(numericLabel).create();

            long number = ThreadLocalRandom.current().nextLong(1L << 33, 1L << 52);
            Vertex a = client.graph().addVertex(textLabel, prefix + "_a", Map.of());
            Vertex b = client.graph().addVertex(textLabel, prefix + "_b", Map.of());
            Vertex first = client.graph().addVertex(numericLabel, number, Map.of());
            Vertex second = client.graph().addVertex(numericLabel, number + 1, Map.of());
            Edge text = client.graph().addEdge(a, textEdgeLabel, b);
            Edge numeric = client.graph().addEdge(first, numericEdgeLabel, second);
            Edge mixed = client.graph().addEdge(b, mixedEdgeLabel, first);
            Edge textLoop = client.graph().addEdge(a, textEdgeLabel, a);
            client.graph().addEdge(second, numericEdgeLabel, second);

            OltpAlgoService oneSlot = this.serviceWithConfig(4, 10, 1);
            Assert.assertEquals(Set.of(text.id()), this.supplementalEdges(oneSlot, client, a, b).keySet());
            Assert.assertEquals(Set.of(numeric.id()), this.supplementalEdges(oneSlot, client, first, second).keySet());
            Assert.assertEquals(Set.of(mixed.id()), this.supplementalEdges(oneSlot, client, b, first).keySet());
            Assert.assertEquals(Set.of(textLoop.id()),
                                this.supplementalEdges(this.serviceWithConfig(4, 10, 2), client, a).keySet());

            int before = gremlinRequests.get();
            Assert.assertTrue(this.supplementalEdges(this.serviceWithConfig(4, 1, 1), client, a).isEmpty());
            Assert.assertEquals(1, gremlinRequests.get() - before);
        }
    }

    @Test
    public void testKoutRequestsPathsAndReturnsEdgesForBothForms()
           throws Exception {
        Vertex marko = new Vertex("person");
        marko.id("marko");
        Vertex vadas = new Vertex("person");
        vadas.id("vadas");
        Edge knows = new Edge("knows");
        knows.id("S1:marko>vadas");
        knows.source(marko);
        knows.target(vadas);

        Kout result = new Kout();
        this.setField(result, "paths", Collections.emptyList());
        this.setField(result, "edges", Collections.singleton(knows));

        TraverserManager traverser = Mockito.mock(TraverserManager.class);
        Mockito.when(traverser.kout(Mockito.any(KoutRequest.class)))
               .thenAnswer(invocation -> {
                   KoutRequest request = invocation.getArgument(0);
                   // Server returns edge records only when paths are requested.
                   Assert.assertTrue(request.withPath);
                   Assert.assertTrue(request.withEdge);
                   return result;
               });
        GremlinManager gremlin = Mockito.mock(GremlinManager.class);
        Mockito.when(gremlin.gremlin(Mockito.anyString()))
               .thenAnswer(invocation -> new GremlinRequest.Builder(
                       invocation.getArgument(0), gremlin));
        Mockito.when(gremlin.execute(Mockito.any()))
               .thenReturn(this.resultSet(marko, vadas));
        HugeClient client = Mockito.mock(HugeClient.class);
        Mockito.when(client.getGraphSpaceName()).thenReturn("DEFAULT");
        Mockito.when(client.getGraphName()).thenReturn("hugegraph");
        Mockito.when(client.traverser()).thenReturn(traverser);
        Mockito.when(client.gremlin()).thenReturn(gremlin);

        OltpAlgoService service = this.serviceWithConfig();
        this.setField(service, "historyService",
                      Mockito.mock(ExecuteHistoryService.class));
        KoutEntity basic = KoutEntity.builder().source("marko")
                                     .direction(Direction.BOTH).maxDepth(1)
                                     .maxDegree(100).capacity(100).limit(100)
                                     .algorithm("deep_first")
                                     .build();
        GraphView basicView = service.kout(client, basic).getGraphView();
        Assert.assertEquals(2, basicView.getVertices().size());
        Assert.assertTrue(basicView.getEdges().contains(knows));
        Mockito.verify(traverser).kout(Mockito.argThat(request ->
                Traverser.TRAVERSE_MODE_DFS.equals(request.traverseMode)));
        basic.setAlgorithm("breadth_first");
        service.kout(client, basic);
        Mockito.verify(traverser).kout(Mockito.argThat(request ->
                Traverser.TRAVERSE_MODE_BFS.equals(request.traverseMode)));
        basic.setAlgorithm(null);
        service.kout(client, basic);
        Mockito.verify(traverser, Mockito.times(2)).kout(Mockito.argThat(request ->
                Traverser.TRAVERSE_MODE_BFS.equals(request.traverseMode)));
        basic.setAlgorithm("unknown");
        Assert.assertThrows(ExternalException.class, () -> service.kout(client, basic));

        ObjectMapper mapper = new ObjectMapper();
        KoutRequest advanced = mapper.readValue(
                "{\"source\":\"marko\",\"algorithm\":\"deep_first\"}", KoutRequest.class);
        GraphView advancedView = service.koutPost(client, advanced).getGraphView();
        Assert.assertEquals(2, advancedView.getVertices().size());
        Assert.assertTrue(advancedView.getEdges().contains(knows));
        Assert.assertEquals(Traverser.TRAVERSE_MODE_DFS, advanced.traverseMode);
        Assert.assertEquals(Traverser.TRAVERSE_MODE_DFS,
                            mapper.readTree(mapper.writeValueAsString(advanced))
                                  .get("traverse_mode").asText());

        KoutRequest breadth = mapper.readValue(
                "{\"source\":\"marko\",\"algorithm\":\"breadth_first\"}", KoutRequest.class);
        service.koutPost(client, breadth);
        Assert.assertEquals(Traverser.TRAVERSE_MODE_BFS, breadth.traverseMode);
        KoutRequest canonical = mapper.readValue(
                "{\"source\":\"marko\",\"traverse_mode\":\"depth_first_search\"}", KoutRequest.class);
        service.koutPost(client, canonical);
        Assert.assertEquals(Traverser.TRAVERSE_MODE_DFS, canonical.traverseMode);
        KoutRequest defaultMode = mapper.readValue("{\"source\":\"marko\"}", KoutRequest.class);
        service.koutPost(client, defaultMode);
        Assert.assertEquals(Traverser.TRAVERSE_MODE_BFS, defaultMode.traverseMode);
        KoutRequest invalid = mapper.readValue(
                "{\"source\":\"marko\",\"algorithm\":\"unknown\"}", KoutRequest.class);
        Assert.assertThrows(ExternalException.class, () -> service.koutPost(client, invalid));
        Mockito.verify(traverser, Mockito.times(7)).kout(Mockito.any(KoutRequest.class));
    }

    @Test
    public void testBuildPathGraphViewKeepsPathEdges() throws Exception {
        Vertex marko = new Vertex("person");
        marko.id("marko");
        Vertex vadas = new Vertex("person");
        vadas.id("vadas");

        Edge knows = new Edge("knows");
        knows.id("S1:marko>vadas");
        knows.source(marko);
        knows.target(vadas);

        HugeClient client = Mockito.mock(HugeClient.class);
        Path path = new Path(Arrays.asList(marko, knows, vadas));

        GraphView graphView = this.buildPathGraphView(client, path);

        Assert.assertEquals(2, graphView.getVertices().size());
        Assert.assertEquals(1, graphView.getEdges().size());
        Assert.assertTrue(graphView.getEdges().contains(knows));
    }

    @Test
    public void testBuildPathGraphViewBackfillsEdgeEndpointVertices()
           throws Exception {
        Vertex marko = new Vertex("person");
        marko.id("marko");
        Vertex vadas = new Vertex("person");
        vadas.id("vadas");

        Edge knows = new Edge("knows");
        knows.id("S1:marko>vadas");
        knows.source(marko);
        knows.target(vadas);

        GremlinManager gremlin = Mockito.mock(GremlinManager.class);
        Mockito.when(gremlin.gremlin(Mockito.anyString()))
               .thenAnswer(invocation -> new GremlinRequest.Builder(
                       invocation.getArgument(0), gremlin));
        Mockito.when(gremlin.execute(Mockito.any()))
               .thenReturn(this.resultSet(marko, vadas));
        HugeClient client = Mockito.mock(HugeClient.class);
        Mockito.when(client.gremlin()).thenReturn(gremlin);
        Path path = new Path(Arrays.asList(knows));

        GraphView graphView = this.buildPathGraphView(client, path);

        Assert.assertEquals(2, graphView.getVertices().size());
        Assert.assertEquals(1, graphView.getEdges().size());
        Assert.assertTrue(graphView.getEdges().contains(knows));
        Mockito.verify(gremlin, Mockito.times(1))
               .gremlin("g.V('marko','vadas').limit(1000)");
        Mockito.verify(client, Mockito.never()).graph();
    }

    @Test
    public void testBuildPathGraphViewBackfillsEdgesForVertexIdPath()
           throws Exception {
        Vertex marko = new Vertex("person");
        marko.id("marko");
        Vertex vadas = new Vertex("person");
        vadas.id("vadas");

        Edge knows = new Edge("knows");
        knows.id("S1:marko>vadas");
        knows.source(marko);
        knows.target(vadas);

        GremlinManager gremlin = Mockito.mock(GremlinManager.class);
        Mockito.when(gremlin.gremlin(Mockito.anyString()))
               .thenAnswer(invocation -> new GremlinRequest.Builder(
                       invocation.getArgument(0), gremlin));
        Mockito.when(gremlin.execute(Mockito.any()))
               .thenReturn(this.resultSet(marko, vadas),
                           this.resultSet(knows));
        HugeClient client = Mockito.mock(HugeClient.class);
        Mockito.when(client.gremlin()).thenReturn(gremlin);
        OltpAlgoService service = this.serviceWithConfig();
        Path path = new Path(Arrays.asList("marko", "vadas"));

        GraphView graphView = this.buildPathGraphView(service, client, path);

        Assert.assertEquals(2, graphView.getVertices().size());
        Assert.assertEquals(1, graphView.getEdges().size());
        Assert.assertTrue(graphView.getEdges().contains(knows));
        Mockito.verify(gremlin).gremlin("g.V('marko','vadas').limit(1000)");
        Mockito.verify(gremlin).execute(Mockito.argThat(request ->
                request.gremlin.equals("g.V('marko','vadas').bothE()" +
                        ".or(where(outV().hasId(P.within(oltp_text_ids)))," +
                        "where(outV().hasId(P.within(oltp_numeric_ids))))" +
                        ".or(where(inV().hasId(P.within(oltp_text_ids)))," +
                        "where(inV().hasId(P.within(oltp_numeric_ids))))" +
                        ".range(0,1000)") &&
                List.of("marko", "vadas").equals(request.bindings.get("oltp_text_ids")) &&
                List.of().equals(request.bindings.get("oltp_numeric_ids"))));
    }

    @Test
    public void testBuildPathGraphViewIgnoresNullVertexIds()
           throws Exception {
        HugeClient client = Mockito.mock(HugeClient.class);
        OltpAlgoService service = this.serviceWithConfig();
        Path path = new Path(Arrays.asList((Object) null));

        GraphView graphView = this.buildPathGraphView(service, client, path);

        Assert.assertEquals(0, graphView.getVertices().size());
        Assert.assertEquals(0, graphView.getEdges().size());
        Mockito.verify(client, Mockito.never()).gremlin();
    }

    @Test
    public void testWeightedShortestPathUsesReturnedPathEdges()
           throws Exception {
        Vertex marko = new Vertex("person");
        marko.id("marko");
        Vertex vadas = new Vertex("person");
        vadas.id("vadas");

        Edge pathEdge = new Edge("knows");
        pathEdge.id("S1:marko>vadas");
        pathEdge.source(marko);
        pathEdge.target(vadas);

        Edge nonPathEdge = new Edge("created");
        nonPathEdge.id("S2:marko>vadas");
        nonPathEdge.source(marko);
        nonPathEdge.target(vadas);

        WeightedPath path = new WeightedPath();
        this.setField(path, "vertices", new LinkedHashSet<>(
                Arrays.asList(marko, vadas)));
        this.setField(path, "edges", new LinkedHashSet<>(
                Arrays.asList(pathEdge)));

        TraverserManager traverser = Mockito.mock(TraverserManager.class);
        Mockito.when(traverser.weightedShortestPath(
                Mockito.any(), Mockito.any(), Mockito.any(), Mockito.any(),
                Mockito.any(), Mockito.anyLong(), Mockito.anyLong(),
                Mockito.anyLong(), Mockito.eq(true), Mockito.eq(true)))
               .thenReturn(path);
        Mockito.when(traverser.weightedShortestPath(
                Mockito.any(), Mockito.any(), Mockito.any(), Mockito.any(),
                Mockito.any(), Mockito.anyLong(), Mockito.anyLong(),
                Mockito.anyLong(), Mockito.eq(true), Mockito.eq(false)))
               .thenReturn(path);

        GremlinManager gremlin = Mockito.mock(GremlinManager.class);
        Mockito.when(gremlin.gremlin(Mockito.anyString()))
               .thenAnswer(invocation -> new GremlinRequest.Builder(
                       invocation.getArgument(0), gremlin));
        Mockito.when(gremlin.execute(Mockito.any()))
               .thenReturn(this.resultSet(pathEdge, nonPathEdge));

        HugeClient client = Mockito.mock(HugeClient.class);
        Mockito.when(client.getGraphSpaceName()).thenReturn("DEFAULT");
        Mockito.when(client.getGraphName()).thenReturn("hugegraph");
        Mockito.when(client.traverser()).thenReturn(traverser);
        Mockito.when(client.gremlin()).thenReturn(gremlin);

        OltpAlgoService service = this.serviceWithConfig();
        this.setField(service, "historyService",
                      Mockito.mock(ExecuteHistoryService.class));

        WeightedShortestPathEntity body = WeightedShortestPathEntity.builder()
                                                                    .source("marko")
                                                                    .target("vadas")
                                                                    .weight("weight")
                                                                    .build();
        GraphView graphView = service.weightedShortestPath(client, body)
                                     .getGraphView();

        Assert.assertEquals(2, graphView.getVertices().size());
        Assert.assertEquals(1, graphView.getEdges().size());
        Assert.assertTrue(graphView.getEdges().contains(pathEdge));
        Assert.assertFalse(graphView.getEdges().contains(nonPathEdge));
        Mockito.verify(traverser).weightedShortestPath(
                Mockito.any(), Mockito.any(), Mockito.any(), Mockito.any(),
                Mockito.any(), Mockito.anyLong(), Mockito.anyLong(),
                Mockito.anyLong(), Mockito.eq(true), Mockito.eq(true));
        Mockito.verify(gremlin, Mockito.never()).gremlin(Mockito.contains("bothE"));
    }

    @Test
    public void testSupplementalEdgesStopAtGlobalLimit() throws Exception {
        OltpAlgoService service = this.serviceWithConfig(1, 2, 5);
        Vertex a = vertex("a");
        Vertex b = vertex("b");
        Vertex c = vertex("c");
        Vertex d = vertex("d");
        Edge ab = edge("ab", a, b);
        Edge bc = edge("bc", b, c);
        Edge cd = edge("cd", c, d);
        HugeClient client = this.clientWithResults(this.resultSet(ab),
                                                   this.resultSet(ab, bc),
                                                   this.resultSet(cd));

        Map<String, Edge> edges = this.supplementalEdges(service, client, a, b, c, d);

        Assert.assertEquals(Set.of("ab", "bc"), edges.keySet());
        Mockito.verify(client.gremlin(), Mockito.times(2)).execute(Mockito.any());
    }

    @Test
    public void testSupplementalEdgesKeepDegreesAcrossBatches() throws Exception {
        OltpAlgoService service = this.serviceWithConfig(3, 10, 2);
        Vertex a = vertex("a");
        Vertex b = vertex("b");
        Vertex c = vertex("c");
        Vertex d = vertex("d");
        Vertex e = vertex("e");
        Vertex f = vertex("f");
        Vertex outside = vertex("outside");
        Edge ab = edge("ab", a, b);
        // The second batch starts with saturated source and target candidates.
        HugeClient client = this.clientWithResults(
                this.resultSet(ab, edge("outside", a, outside), ab, edge("ac", a, c)),
                this.resultSet(edge("ad", a, d), edge("ea", e, a), edge("cd", c, d),
                               edge("de", d, e), edge("ff", f, f), edge("ef", e, f)));

        Map<String, Edge> edges = this.supplementalEdges(service, client, a, b, c, d, e, f);

        Assert.assertEquals(Set.of("ab", "ac", "cd", "de", "ff"), edges.keySet());
        Mockito.verify(client.gremlin(), Mockito.times(2)).execute(Mockito.any());
    }

    @Test
    public void testSupplementalEdgesReadLaterPagesAfterRejectedEdges() throws Exception {
        OltpAlgoService service = this.serviceWithConfig(6, 3, 3);
        Vertex a = vertex("a");
        Vertex b = vertex("b");
        Vertex c = vertex("c");
        Vertex d = vertex("d");
        Vertex e = vertex("e");
        Vertex f = vertex("f");
        Edge ab = edge("ab", a, b);
        Edge cd = edge("cd", c, d);
        HugeClient client = this.clientWithGremlin();
        GremlinManager gremlin = client.gremlin();
        Mockito.when(gremlin.execute(Mockito.any())).thenAnswer(invocation -> {
            GremlinRequest request = invocation.getArgument(0);
            if (request.gremlin.endsWith(".range(3,6)")) {
                return this.resultSet(ab, cd, edge("ef", e, f));
            }
            return this.resultSet(ab, cd, ab);
        });

        Map<String, Edge> edges = this.supplementalEdges(service, client, a, b, c, d, e, f);

        Assert.assertEquals(Set.of("ab", "cd", "ef"), edges.keySet());
        Mockito.verify(gremlin).gremlin(Mockito.endsWith(".range(0,3)"));
        Mockito.verify(gremlin).gremlin(Mockito.endsWith(".range(3,6)"));
    }

    @Test
    public void testSupplementalEdgesSkipPagesAndBatchesAfterAllVerticesSaturate()
            throws Exception {
        OltpAlgoService service = this.serviceWithConfig(2, 3, 1);
        Vertex a = vertex("a");
        Vertex b = vertex("b");
        Vertex c = vertex("c");
        Vertex d = vertex("d");
        Edge ac = edge("ac", a, c);
        Edge bd = edge("bd", b, d);
        HugeClient client = this.clientWithResults(this.resultSet(ac, bd, ac), this.resultSet());

        Map<String, Edge> edges = this.supplementalEdges(service, client, a, b, c, d);

        Assert.assertEquals(Set.of("ac", "bd"), edges.keySet());
        Mockito.verify(client.gremlin()).execute(Mockito.any());
    }

    @Test
    public void testSupplementalEdgesRestartWithOnlyUnsaturatedVertices() throws Exception {
        OltpAlgoService service = this.serviceWithConfig(3, 3, 1);
        Vertex a = vertex("a");
        Vertex b = vertex("b");
        Vertex c = vertex("c");
        Edge first = edge("ab-1", a, b);
        HugeClient client = this.clientWithGremlin();
        GremlinManager gremlin = client.gremlin();
        Mockito.when(gremlin.execute(Mockito.any())).thenAnswer(invocation -> {
            GremlinRequest request = invocation.getArgument(0);
            if (request.gremlin.startsWith("g.V('a','b','c')") &&
                request.gremlin.endsWith(".range(0,3)")) {
                return this.resultSet(first, edge("ab-2", a, b), edge("ab-3", a, b));
            }
            if (request.gremlin.endsWith(".range(3,6)")) {
                return this.resultSet(edge("ab-4", a, b), edge("ab-5", a, b), edge("ab-6", a, b));
            }
            return this.resultSet();
        });

        Map<String, Edge> edges = this.supplementalEdges(service, client, a, b, c);

        Assert.assertEquals(Set.of("ab-1"), edges.keySet());
        Mockito.verify(gremlin).execute(Mockito.argThat(request ->
                request.gremlin.startsWith("g.V('c')") &&
                request.gremlin.endsWith(".range(0,3)") &&
                List.of("c").equals(request.bindings.get("oltp_text_ids"))));
        Mockito.verify(gremlin, Mockito.times(2)).execute(Mockito.any());
    }

    @Test
    public void testSupplementalEdgesRestartWhenOnlySelfLoopsBecomeIneligible() throws Exception {
        OltpAlgoService service = this.serviceWithConfig(5, 4, 2);
        Vertex a = vertex("a");
        Vertex b = vertex("b");
        Vertex c = vertex("c");
        Vertex d = vertex(1L);
        Vertex e = vertex("e");
        Edge ab = edge("ab", a, b);
        Edge cd = edge("cd", c, d);
        Edge ee = edge("ee", e, e);
        Edge ac = edge("ac", a, c);
        HugeClient client = this.clientWithGremlin();
        GremlinManager gremlin = client.gremlin();
        Mockito.when(gremlin.execute(Mockito.any())).thenAnswer(invocation -> {
            GremlinRequest request = invocation.getArgument(0);
            if (!request.gremlin.endsWith(".range(0,4)")) {
                return this.resultSet();
            }
            if (request.gremlin.contains("bothV().dedup().count()")) {
                Assert.assertEquals(List.of("a", "b", "c"), request.bindings.get("oltp_one_text_ids"));
                Assert.assertEquals(List.of(1L), request.bindings.get("oltp_one_numeric_ids"));
                return this.resultSet(ab, cd, ee, ac);
            }
            return this.resultSet(ab, cd, edge("aa", a, a), edge("dd", d, d));
        });

        Map<String, Edge> edges = this.supplementalEdges(service, client, a, b, c, d, e);

        Assert.assertEquals(Set.of("ab", "cd", "ee", "ac"), edges.keySet());
        Mockito.verify(gremlin, Mockito.times(2)).execute(Mockito.any());
    }

    @Test
    public void testSameNeighborsBatchEnrichesOverlappingGroupsOnce() throws Exception {
        OltpAlgoService service = this.serviceWithConfig(10, 1, 5);
        this.setField(service, "historyService", Mockito.mock(ExecuteHistoryService.class));
        Vertex a = vertex("a");
        Vertex b = vertex("b");
        Vertex c = vertex("c");
        Edge ab = edge("ab", a, b);
        Edge bc = edge("bc", b, c);
        HugeClient client = this.clientWithGremlin();
        GremlinManager gremlin = client.gremlin();
        Mockito.when(gremlin.execute(Mockito.any())).thenAnswer(invocation -> {
            GremlinRequest request = invocation.getArgument(0);
            String script = request.gremlin;
            if (!script.contains("bothE")) {
                return script.contains("'c'") ? this.resultSet(b, c) : this.resultSet(a, b);
            }
            return script.contains("'c'") ? this.resultSet(bc, ab) : this.resultSet(ab);
        });
        TraverserManager traverser = Mockito.mock(TraverserManager.class);
        Mockito.when(client.traverser()).thenReturn(traverser);
        SameNeighborsBatch result = new SameNeighborsBatch();
        result.sameNeighbors = List.of(List.of("a", "b"), List.of("b", "c"));
        SameNeighborsBatchRequest body = SameNeighborsBatchRequest.builder()
                                                                  .vertex("a", "b")
                                                                  .vertex("b", "c")
                                                                  .build();
        Mockito.when(traverser.sameNeighbors(body)).thenReturn(result);

        GraphView graph = service.sameneighborsbatch(client, body).getGraphView();

        Assert.assertEquals(3, graph.getVertices().size());
        Assert.assertEquals(List.of(bc), List.copyOf(graph.getEdges()));
        Mockito.verify(gremlin).gremlin(Mockito.contains("bothE"));
    }

    @Test
    public void testPathListPreservesExplicitEdgesAtLimit() throws Exception {
        OltpAlgoService service = this.serviceWithConfig(10, 1, 5);
        Vertex a = vertex("a");
        Vertex b = vertex("b");
        Vertex c = vertex("c");
        Vertex d = vertex("d");
        Edge cd = edge("cd", c, d);
        HugeClient client = this.clientWithResults(this.resultSet(a, b),
                                                   this.resultSet(edge("ab", a, b)));
        List<Path> paths = List.of(new Path(List.of("a", "b")), new Path(List.of(c, cd, d)));
        Method method = OltpAlgoService.class.getDeclaredMethod("buildPathGraphView",
                                                               HugeClient.class, List.class);
        method.setAccessible(true);

        GraphView graph = (GraphView) method.invoke(service, client, paths);

        Assert.assertEquals(4, graph.getVertices().size());
        Assert.assertEquals(List.of(cd), List.copyOf(graph.getEdges()));
        Mockito.verify(client.gremlin(), Mockito.never()).gremlin(Mockito.contains("bothE"));
    }

    @Test
    public void testPathListInfersEdgesOnlyBetweenVerticesInIdPaths() throws Exception {
        OltpAlgoService service = this.serviceWithConfig(10, 5, 5);
        Vertex a = vertex("a");
        Vertex b = vertex(2L);
        Vertex c = vertex("c");
        Vertex d = vertex("d");
        Edge ab = edge("ab", a, b);
        Edge cd = edge("cd", c, d);
        HugeClient client = this.clientWithGremlin();
        GremlinManager gremlin = client.gremlin();
        Mockito.when(gremlin.execute(Mockito.any())).thenAnswer(invocation -> {
            GremlinRequest request = invocation.getArgument(0);
            if (!request.gremlin.contains("bothE")) {
                return this.resultSet(b);
            }
            if (request.gremlin.startsWith("g.V('a',2)") &&
                List.of("a").equals(request.bindings.get("oltp_text_ids")) &&
                List.of(2L).equals(request.bindings.get("oltp_numeric_ids"))) {
                return this.resultSet(ab);
            }
            return this.resultSet(ab, edge("bc", b, c));
        });
        List<Path> paths = List.of(new Path(List.of(a, c, cd, d)), new Path(List.of("a", 2L)));
        Method method = OltpAlgoService.class.getDeclaredMethod("buildPathGraphView",
                                                               HugeClient.class, List.class);
        method.setAccessible(true);

        GraphView graph = (GraphView) method.invoke(service, client, paths);

        Assert.assertEquals(4, graph.getVertices().size());
        Assert.assertEquals(Set.of(ab, cd), Set.copyOf(graph.getEdges()));
        Mockito.verify(gremlin).gremlin("g.V(2).limit(1000)");
    }

    @SuppressWarnings("unchecked")
    private Map<String, Edge> supplementalEdges(OltpAlgoService service, HugeClient client,
                                                Vertex... vertices) throws Exception {
        Map<Object, Vertex> byId = new LinkedHashMap<>();
        for (Vertex vertex : vertices) {
            byId.put(vertex.id(), vertex);
        }
        Method method = OltpAlgoService.class.getDeclaredMethod("edgesOfVertex", Map.class,
                                                               HugeClient.class);
        method.setAccessible(true);
        return (Map<String, Edge>) method.invoke(service, byId, client);
    }

    private HugeClient clientWithResults(ResultSet first, ResultSet... remaining) {
        HugeClient client = this.clientWithGremlin();
        Mockito.when(client.gremlin().execute(Mockito.any())).thenReturn(first, remaining);
        return client;
    }

    private HugeClient clientWithGremlin() {
        HugeClient client = Mockito.mock(HugeClient.class);
        GremlinManager gremlin = Mockito.mock(GremlinManager.class);
        Mockito.when(client.gremlin()).thenReturn(gremlin);
        Mockito.when(gremlin.gremlin(Mockito.anyString()))
               .thenAnswer(invocation -> new GremlinRequest.Builder(invocation.getArgument(0), gremlin));
        return client;
    }

    private static Vertex vertex(Object id) {
        Vertex vertex = new Vertex("person");
        vertex.id(id);
        return vertex;
    }

    private static Edge edge(String id, Vertex source, Vertex target) {
        Edge edge = new Edge("knows");
        edge.id(id);
        edge.source(source);
        edge.target(target);
        return edge;
    }

    private GraphView buildPathGraphView(HugeClient client, Path path)
                                  throws Exception {
        return this.buildPathGraphView(new OltpAlgoService(), client, path);
    }

    private GraphView buildPathGraphView(OltpAlgoService service,
                                         HugeClient client, Path path)
                                         throws Exception {
        Method method = OltpAlgoService.class.getDeclaredMethod("buildPathGraphView",
                                                               HugeClient.class,
                                                               Path.class);
        method.setAccessible(true);
        return (GraphView) method.invoke(service, client, path);
    }

    private OltpAlgoService serviceWithConfig() throws Exception {
        return this.serviceWithConfig(1000, 1000, 1000);
    }

    private OltpAlgoService serviceWithConfig(int batchSize, int edgeLimit, int degreeLimit)
                                             throws Exception {
        OltpAlgoService service = new OltpAlgoService();
        HugeConfig config = Mockito.mock(HugeConfig.class);
        Mockito.when(config.get(HubbleOptions.GREMLIN_BATCH_QUERY_IDS)).thenReturn(batchSize);
        Mockito.when(config.get(HubbleOptions.GREMLIN_EDGES_TOTAL_LIMIT)).thenReturn(edgeLimit);
        Mockito.when(config.get(HubbleOptions.GREMLIN_VERTEX_DEGREE_LIMIT)).thenReturn(degreeLimit);
        this.setField(service, "config", config);
        return service;
    }

    private ResultSet resultSet(Object... data) throws Exception {
        ResultSet resultSet = new ResultSet();
        this.setField(resultSet, "data", Arrays.asList(data));
        resultSet.graphManager(Mockito.mock(GraphManager.class));
        return resultSet;
    }

    private void setField(Object object, String name, Object value)
                          throws Exception {
        Field field = object.getClass().getDeclaredField(name);
        field.setAccessible(true);
        field.set(object, value);
    }
}
