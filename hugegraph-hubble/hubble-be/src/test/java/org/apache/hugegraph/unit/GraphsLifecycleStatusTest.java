/*
 * Licensed to the Apache Software Foundation (ASF) under one or more
 * contributor license agreements.  See the NOTICE file distributed with
 * this work for additional information regarding copyright ownership.
 * The ASF licenses this file to You under the Apache License, Version 2.0
 * (the "License"); you may not use this file except in compliance with
 * the License. You may obtain a copy of the License at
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

import java.io.IOException;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.util.Map;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;

import org.apache.hugegraph.client.RestClient;
import org.apache.hugegraph.config.HugeConfig;
import org.apache.hugegraph.controller.BaseController;
import org.apache.hugegraph.controller.graphs.GraphsController;
import org.apache.hugegraph.driver.AuthManager;
import org.apache.hugegraph.driver.GraphSpaceManager;
import org.apache.hugegraph.driver.GraphsManager;
import org.apache.hugegraph.driver.HugeClient;
import org.apache.hugegraph.handler.ExceptionAdvisor;
import org.apache.hugegraph.handler.MessageSourceHandler;
import org.apache.hugegraph.handler.ResponseAdvisor;
import org.apache.hugegraph.options.HubbleOptions;
import org.apache.hugegraph.rest.ClientException;
import org.apache.hugegraph.service.auth.AuthContextService;
import org.apache.hugegraph.service.auth.AuthModeService;
import org.apache.hugegraph.service.graphs.GraphsService;
import org.apache.hugegraph.service.load.JobManagerService;
import org.apache.hugegraph.service.query.ExecuteHistoryService;
import org.apache.hugegraph.service.query.GremlinCollectionService;
import org.apache.hugegraph.service.space.GraphSpaceService;
import org.apache.hugegraph.service.space.VermeerService;
import org.apache.hugegraph.structure.space.GraphSpace;
import org.apache.hugegraph.testutil.Assert;
import org.junit.After;
import org.junit.Before;
import org.junit.Test;
import org.mockito.Mockito;
import org.springframework.http.MediaType;
import org.springframework.test.util.ReflectionTestUtils;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.ResultActions;
import org.springframework.test.web.servlet.request.MockHttpServletRequestBuilder;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;

import com.sun.net.httpserver.HttpServer;

import static org.hamcrest.Matchers.containsString;
import static org.hamcrest.Matchers.not;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.delete;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.content;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

public class GraphsLifecycleStatusTest {

    private static final String SDK_PATH = "/graphspaces/DEFAULT/graphs/graph_a";
    private static final String HUBBLE_PATH = "/api/v1.3" + SDK_PATH;
    private static final String PRIVATE_DETAIL = "internal error detail";
    private static final String ABSENT_GRAPH = """
            {"exception":"class org.apache.hugegraph.exception.NotFoundException",
             "message":"Graph 'graph_a' does not exist","cause":""}
            """;
    private final AtomicReference<String> lastRequest = new AtomicReference<>();
    private final AtomicReference<Reply> upstream = new AtomicReference<>();
    private HttpServer server;
    private RestClient rest;
    private MockMvc mvc;
    private HugeClient client;
    private HugeConfig config;
    private ExecuteHistoryService history;
    private GremlinCollectionService collection;
    private JobManagerService jobs;

    @Before
    public void setup() throws Exception {
        this.server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        this.server.createContext("/", exchange -> {
            try (exchange) {
                this.lastRequest.set(exchange.getRequestMethod() + " " +
                                     exchange.getRequestURI().getPath());
                Reply reply = this.upstream.get();
                if (reply.status() == 0) {
                    return;
                }
                byte[] body = reply.body().getBytes(StandardCharsets.UTF_8);
                exchange.getResponseHeaders().set("Content-Type", "application/json");
                exchange.sendResponseHeaders(reply.status(), body.length == 0 ? -1 : body.length);
                if (body.length > 0) {
                    exchange.getResponseBody().write(body);
                }
            }
        });
        this.server.start();
        this.rest = new RestClient("http://127.0.0.1:" +
                                   this.server.getAddress().getPort(), null, 2);
        this.rest.setSupportGs(true);
        this.client = Mockito.mock(HugeClient.class);
        Mockito.when(this.client.graphs())
               .thenReturn(new GraphsManager(this.rest, "DEFAULT"));
        this.history = Mockito.mock(ExecuteHistoryService.class);
        this.collection = Mockito.mock(GremlinCollectionService.class);
        this.jobs = Mockito.mock(JobManagerService.class);
        this.config = Mockito.mock(HugeConfig.class);
        Mockito.when(this.config.get(HubbleOptions.PD_ENABLED)).thenReturn(false);
        GraphsController controller = new GraphsController();
        ReflectionTestUtils.setField(controller, "config", this.config);
        ReflectionTestUtils.setField(controller, BaseController.class, "config", this.config, HugeConfig.class);
        ReflectionTestUtils.setField(controller, "graphSpaceAccessService", new GraphSpaceService());
        ReflectionTestUtils.setField(controller, "authContextService", Mockito.mock(AuthContextService.class));
        GraphsService graphsService = new GraphsService();
        ReflectionTestUtils.setField(graphsService, "config", this.config);
        ReflectionTestUtils.setField(graphsService, "authModeService", Mockito.mock(AuthModeService.class));
        ReflectionTestUtils.setField(controller, "graphsService", graphsService);
        ReflectionTestUtils.setField(controller, "vermeerService", Mockito.mock(VermeerService.class));
        ReflectionTestUtils.setField(controller, "executeHistoryService", this.history);
        ReflectionTestUtils.setField(controller, "gremlinCollectionService", this.collection);
        ReflectionTestUtils.setField(controller, "jobManagerService", this.jobs);
        MessageSourceHandler messages = Mockito.mock(MessageSourceHandler.class);
        Mockito.when(messages.getMessage(Mockito.anyString(), Mockito.nullable(Object[].class)))
               .thenAnswer(invocation -> invocation.getArgument(0));
        ExceptionAdvisor advisor = new ExceptionAdvisor();
        ReflectionTestUtils.setField(advisor, "messageSourceHandler", messages);
        this.mvc = MockMvcBuilders.standaloneSetup(controller)
                                  .setControllerAdvice(advisor, new ResponseAdvisor())
                                  .build();
    }

    @After
    public void tearDown() {
        if (this.rest != null) {
            this.rest.close();
        }
        if (this.server != null) {
            this.server.stop(0);
        }
    }

    @Test
    public void testOnlyTypedLookupAbsenceBecomesNotFound() throws Exception {
        this.upstream.set(new Reply(404, ABSENT_GRAPH));
        this.expectStatus(get(HUBBLE_PATH + "/get"), 404)
            .andExpect(jsonPath("$.data.graph_absent").value(true))
            .andExpect(jsonPath("$.message").value("Graph not found"));
        Assert.assertEquals("GET " + SDK_PATH, this.lastRequest.get());

        this.upstream.set(new Reply(404, "{\"message\":\"route unavailable\"}"));
        this.expectStatus(get(HUBBLE_PATH + "/get"), 400)
            .andExpect(jsonPath("$.data.graph_absent").doesNotExist());

        this.upstream.set(new Reply(404, ABSENT_GRAPH.replace(
                "org.apache.hugegraph.exception.NotFoundException", "jakarta.ws.rs.NotFoundException")));
        this.expectStatus(get(HUBBLE_PATH + "/get"), 400)
            .andExpect(jsonPath("$.data.graph_absent").doesNotExist());

        this.upstream.set(new Reply(503, "{\"message\":\"upstream unavailable\"}"));
        this.expectStatus(get(HUBBLE_PATH + "/get"), 400)
            .andExpect(jsonPath("$.data.graph_absent").doesNotExist());

        this.upstream.set(new Reply(200, "{\"name\":\"graph_a\"}"));
        this.expectStatus(get(HUBBLE_PATH + "/get"), 200)
            .andExpect(jsonPath("$.data.name").value("graph_a"))
            .andExpect(jsonPath("$.data.graph_absent").doesNotExist());
    }

    @Test
    public void testBaiduServerNamespaceLookupAbsence() throws Exception {
        this.upstream.set(new Reply(404, ABSENT_GRAPH.replace(
                "org.apache.hugegraph.exception.NotFoundException", "com.baidu.hugegraph.exception.NotFoundException")));

        this.expectStatus(get(HUBBLE_PATH + "/get"), 404)
            .andExpect(jsonPath("$.data.graph_absent").value(true))
            .andExpect(jsonPath("$.message").value("Graph not found"));
        Assert.assertEquals("GET " + SDK_PATH, this.lastRequest.get());
    }

    @Test
    public void testLookupAbsenceThroughDefaultGraphSpaceCompatibilityPath() throws Exception {
        this.rest.setSupportGs(false);
        this.upstream.set(new Reply(404, ABSENT_GRAPH));
        this.expectStatus(get(HUBBLE_PATH + "/get"), 404)
            .andExpect(jsonPath("$.data.graph_absent").value(true))
            .andExpect(jsonPath("$.message").value("Graph not found"));
        Assert.assertEquals("GET /graphs/graph_a", this.lastRequest.get());

        this.upstream.set(new Reply(404, ABSENT_GRAPH.replace(
                "org.apache.hugegraph.exception.NotFoundException", "jakarta.ws.rs.NotFoundException")));
        this.expectStatus(get(HUBBLE_PATH + "/get"), 400)
            .andExpect(jsonPath("$.data.graph_absent").doesNotExist());
    }

    @Test
    public void testUnavailableOrUnauthorizedGraphSpaceDoesNotConfirmGraphAbsence() throws Exception {
        Mockito.when(this.config.get(HubbleOptions.PD_ENABLED)).thenReturn(true);
        GraphSpace privateSpace = new GraphSpace("DEFAULT");
        privateSpace.setAuth(true);
        GraphSpaceManager spaces = Mockito.mock(GraphSpaceManager.class);
        Mockito.when(this.client.graphSpace()).thenReturn(spaces);
        Mockito.when(spaces.getGraphSpace("DEFAULT")).thenReturn(null, privateSpace);
        AuthManager auth = Mockito.mock(AuthManager.class);
        Mockito.when(this.client.auth()).thenReturn(auth);

        for (int request = 0; request < 2; request++) {
            this.expectStatus(get(HUBBLE_PATH + "/get"), 404)
                .andExpect(jsonPath("$.message").value("GraphSpace is unavailable"))
                .andExpect(jsonPath("$.data.graph_absent").doesNotExist());
        }
        Mockito.verify(spaces, Mockito.times(2)).getGraphSpace("DEFAULT");
        Mockito.verify(auth).isSpaceMember("DEFAULT");
        Assert.assertNull(this.lastRequest.get());
    }

    @Test
    public void testDeletePreservesUpstreamServerFailuresAndTransportUncertainty() throws Exception {
        for (int upstreamStatus : new int[]{500, 503, 504, 0}) {
            this.upstream.set(new Reply(upstreamStatus,
                                        "{\"message\":\"" + PRIVATE_DETAIL + "\"}"));
            this.expectStatus(delete(HUBBLE_PATH), upstreamStatus == 0 ? 502 : upstreamStatus)
                .andExpect(content().string(not(containsString(PRIVATE_DETAIL))));
            Assert.assertEquals("DELETE " + SDK_PATH, this.lastRequest.get());
        }
        Mockito.verifyNoInteractions(this.history, this.collection, this.jobs);
    }

    @Test
    public void testDeletePreservesWrappedTransportUncertainty() throws Exception {
        GraphsManager graphs = Mockito.mock(GraphsManager.class);
        Mockito.when(this.client.graphs()).thenReturn(graphs);
        Mockito.doThrow(new ClientException(PRIVATE_DETAIL, new IOException(PRIVATE_DETAIL)),
                        new ClientException("invalid graph request"))
               .when(graphs).dropGraph("graph_a", "I'm sure to drop the graph");

        this.expectStatus(delete(HUBBLE_PATH), 502)
            .andExpect(content().string(not(containsString(PRIVATE_DETAIL))));
        this.expectStatus(delete(HUBBLE_PATH), 400);
        Mockito.verifyNoInteractions(this.history, this.collection, this.jobs);
    }

    @Test
    public void testClientErrorsAndAuthorizationAreUnchanged() throws Exception {
        this.expectStatus(delete(HUBBLE_PATH).param("message", "invalid"), 400);
        Assert.assertNull(this.lastRequest.get());

        for (int rejected : new int[]{400, 401, 403}) {
            this.upstream.set(new Reply(rejected, "{\"message\":\"request rejected\"}"));
            this.expectStatus(get(HUBBLE_PATH + "/get"), rejected);
            this.expectStatus(delete(HUBBLE_PATH), rejected);
        }
        Mockito.verifyNoInteractions(this.history, this.collection, this.jobs);
    }

    @Test
    public void testPostDeleteCleanupFailureReportsInternalError() throws Exception {
        this.upstream.set(new Reply(204, ""));
        Mockito.doThrow(new IllegalStateException(PRIVATE_DETAIL))
               .when(this.collection).deleteByGraph("DEFAULT", "graph_a");

        this.expectStatus(delete(HUBBLE_PATH), 500)
            .andExpect(content().string(not(containsString(PRIVATE_DETAIL))));
        Assert.assertEquals("DELETE " + SDK_PATH, this.lastRequest.get());
        Mockito.verify(this.history).deleteByGraph("DEFAULT", "graph_a");
        Mockito.verify(this.collection).deleteByGraph("DEFAULT", "graph_a");
        Mockito.verifyNoInteractions(this.jobs);

        this.upstream.set(new Reply(200, "{\"name\":\"graph_a\"}"));
        this.expectStatus(post(HUBBLE_PATH), 200);
        Assert.assertEquals("POST " + SDK_PATH, this.lastRequest.get());
    }

    @Test
    public void testGraphNameCannotBeReusedUntilLocalDeletionCleanupFinishes() throws Exception {
        CountDownLatch cleanupStarted = new CountDownLatch(1);
        CountDownLatch releaseCleanup = new CountDownLatch(1);
        Mockito.doAnswer(invocation -> {
            cleanupStarted.countDown();
            Assert.assertTrue(releaseCleanup.await(10, TimeUnit.SECONDS));
            return null;
        }).when(this.history).deleteByGraph("DEFAULT", "graph_a");

        this.upstream.set(new Reply(204, ""));
        ExecutorService requests = Executors.newSingleThreadExecutor();
        try {
            Future<?> deletion = requests.submit(() -> {
                this.mvc.perform(this.withClient(delete(HUBBLE_PATH)))
                        .andExpect(status().isOk());
                return null;
            });
            Assert.assertTrue(cleanupStarted.await(5, TimeUnit.SECONDS));
            Assert.assertEquals("DELETE " + SDK_PATH, this.lastRequest.get());

            this.upstream.set(new Reply(404, ABSENT_GRAPH));
            this.expectStatus(get(HUBBLE_PATH + "/get"), 404);
            Assert.assertEquals("GET " + SDK_PATH, this.lastRequest.get());

            this.upstream.set(new Reply(200, "{\"name\":\"graph_a\"}"));
            this.expectStatus(post(HUBBLE_PATH), 409);
            this.expectStatus(post(HUBBLE_PATH + "/clear"), 409);
            this.expectStatus(cloneAs("graph_a"), 409);
            Assert.assertEquals("GET " + SDK_PATH, this.lastRequest.get());

            String other = "/graphspaces/DEFAULT/graphs/graph_b";
            this.expectStatus(post("/api/v1.3" + other), 200);
            Assert.assertEquals("POST " + other, this.lastRequest.get());
            this.expectStatus(cloneAs("graph_c"), 200);
            Assert.assertEquals("POST /graphspaces/DEFAULT/graphs/graph_c/schema-clone", this.lastRequest.get());

            releaseCleanup.countDown();
            deletion.get(5, TimeUnit.SECONDS);
            this.expectStatus(post(HUBBLE_PATH), 200);
            Assert.assertEquals("POST " + SDK_PATH, this.lastRequest.get());
        } finally {
            releaseCleanup.countDown();
            requests.shutdownNow();
        }
    }

    @Test
    public void testCloneKeepsSourceGraphFromBeingDeletedUntilItFinishes() throws Exception {
        CountDownLatch cloneStarted = new CountDownLatch(1);
        CountDownLatch releaseClone = new CountDownLatch(1);
        GraphsManager graphs = Mockito.spy(this.client.graphs());
        Mockito.when(this.client.graphs()).thenReturn(graphs);
        Mockito.doAnswer(invocation -> {
            cloneStarted.countDown();
            Assert.assertTrue(releaseClone.await(10, TimeUnit.SECONDS));
            return Map.of("name", "graph_b");
        }).when(graphs).cloneSchema(Mockito.eq("graph_b"), Mockito.eq("graph_a"), Mockito.isNull());
        this.upstream.set(new Reply(204, ""));

        ExecutorService requests = Executors.newSingleThreadExecutor();
        try {
            Future<?> clone = requests.submit(() -> {
                this.expectStatus(cloneAs("graph_a", "graph_b"), 200);
                return null;
            });
            Assert.assertTrue(cloneStarted.await(5, TimeUnit.SECONDS));
            this.expectStatus(delete(HUBBLE_PATH), 409);
            Assert.assertNull(this.lastRequest.get());

            releaseClone.countDown();
            clone.get(5, TimeUnit.SECONDS);
            this.expectStatus(delete(HUBBLE_PATH), 200);
            Assert.assertEquals("DELETE " + SDK_PATH, this.lastRequest.get());
        } finally {
            releaseClone.countDown();
            requests.shutdownNow();
        }
    }

    private static MockHttpServletRequestBuilder cloneAs(String target) {
        return cloneAs("source", target);
    }

    private static MockHttpServletRequestBuilder cloneAs(String source, String target) {
        return post("/api/v1.3/graphspaces/DEFAULT/graphs/" + source + "/clone")
               .contentType(MediaType.APPLICATION_JSON)
               .content("{\"name\":\"" + target + "\"}");
    }

    private ResultActions expectStatus(MockHttpServletRequestBuilder request, int code) throws Exception {
        return this.mvc.perform(this.withClient(request))
                   .andExpect(status().is(code))
                   .andExpect(jsonPath("$.status").value(code));
    }

    private MockHttpServletRequestBuilder withClient(MockHttpServletRequestBuilder request) {
        return request.with(servletRequest -> {
                       servletRequest.setAttribute("hugeClient", this.client);
                       return servletRequest;
                   });
    }

    private record Reply(int status, String body) {
    }
}
