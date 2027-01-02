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
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;

final class FakeHstoreCluster implements HstoreCluster {

    private final String graph;
    private final List<HstoreClusterNode> nodes;
    private final HstoreClusterTopology topology;
    private boolean running;
    private int stopCount;
    private int startCount;
    private int stopFailureAt = -1;
    private int startFailureAt = -1;
    private boolean failTopology;
    private Runnable afterStop;
    private Runnable beforeStop;
    private Runnable beforeStart;

    FakeHstoreCluster(Path root) throws IOException {
        this("hugegraph", defaultNodes(root));
    }

    FakeHstoreCluster(String graph, List<HstoreClusterNode> nodes)
                                                           throws IOException {
        this.graph = graph;
        this.nodes = new ArrayList<>(nodes);
        for (HstoreClusterNode node : this.nodes) {
            Path data = node.dataDirectory();
            Files.createDirectories(data);
            Files.writeString(data.resolve("node.dat"),
                              "initial-" + node.service(),
                              StandardCharsets.UTF_8);
        }
        ObjectMapper mapper = new ObjectMapper();
        this.topology = new HstoreClusterTopology();
        ObjectNode stores = mapper.createObjectNode();
        stores.put("storeCount", 3);
        this.topology.setPdStores(stores);
        ObjectNode partitions = mapper.createObjectNode();
        partitions.put("partitionCount", 2);
        this.topology.setPdPartitions(partitions);
        this.topology.setImages(Arrays.asList("pd:test", "store:test",
                                              "server:test"));
        this.topology.setServerVersions(
                mapper.createObjectNode().put("version", "1.8.0"));
        this.running = true;
    }

    private static List<HstoreClusterNode> defaultNodes(Path root) {
        return Arrays.asList(
                new HstoreClusterNode("pd", "pd", root.resolve("pd")),
                new HstoreClusterNode("store0", "store",
                                      root.resolve("store0")),
                new HstoreClusterNode("store1", "store",
                                      root.resolve("store1")),
                new HstoreClusterNode("store2", "store",
                                      root.resolve("store2")));
    }

    @Override
    public String graph() {
        return this.graph;
    }

    @Override
    public List<HstoreClusterNode> nodes() {
        return new ArrayList<>(this.nodes);
    }

    @Override
    public HstoreClusterTopology captureTopology() throws Exception {
        if (this.failTopology) {
            throw new IOException("simulated topology failure");
        }
        return this.topology;
    }

    @Override
    public void stopAll() throws IOException {
        this.stopCount++;
        if (this.beforeStop != null) {
            this.beforeStop.run();
        }
        if (this.stopCount == this.stopFailureAt) {
            throw new IOException("simulated stop failure");
        }
        this.running = false;
        if (this.afterStop != null) {
            this.afterStop.run();
        }
    }

    @Override
    public void startAll() throws Exception {
        this.startCount++;
        if (this.beforeStart != null) {
            this.beforeStart.run();
        }
        if (this.startCount == this.startFailureAt) {
            throw new IOException("simulated start failure");
        }
        this.running = true;
    }

    boolean isRunning() {
        return this.running;
    }

    int stopCount() {
        return this.stopCount;
    }

    int startCount() {
        return this.startCount;
    }

    void failTopology() {
        this.failTopology = true;
    }

    void afterStop(Runnable action) {
        this.afterStop = action;
    }

    void beforeStop(Runnable action) {
        this.beforeStop = action;
    }

    void beforeStart(Runnable action) {
        this.beforeStart = action;
    }

    void failStopAt(int invocation) {
        this.stopFailureAt = invocation;
    }

    void failStartAt(int invocation) {
        this.startFailureAt = invocation;
    }
}
