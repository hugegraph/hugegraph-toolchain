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

import java.util.ArrayList;
import java.util.List;

public class HstoreSnapshotMetadata {

    public static final int FORMAT_VERSION = 1;
    public static final String KIND = "hstore-cold-cluster";
    public static final String CONSISTENCY = "cold";
    public static final String TOPOLOGY_PHASE_PRE_STOP = "pre-stop";

    private int formatVersion = FORMAT_VERSION;
    private String kind = KIND;
    private String consistency = CONSISTENCY;
    private String graph;
    private String capturedAt;
    private String topologyPhase = TOPOLOGY_PHASE_PRE_STOP;
    private String topologyCapturedAt;
    private List<Node> nodes = new ArrayList<>();
    private HstoreClusterTopology topology;

    public int getFormatVersion() {
        return this.formatVersion;
    }

    public void setFormatVersion(int formatVersion) {
        this.formatVersion = formatVersion;
    }

    public String getKind() {
        return this.kind;
    }

    public void setKind(String kind) {
        this.kind = kind;
    }

    public String getConsistency() {
        return this.consistency;
    }

    public void setConsistency(String consistency) {
        this.consistency = consistency;
    }

    public String getGraph() {
        return this.graph;
    }

    public void setGraph(String graph) {
        this.graph = graph;
    }

    public String getCapturedAt() {
        return this.capturedAt;
    }

    public void setCapturedAt(String capturedAt) {
        this.capturedAt = capturedAt;
    }

    public String getTopologyPhase() {
        return this.topologyPhase;
    }

    public void setTopologyPhase(String topologyPhase) {
        this.topologyPhase = topologyPhase;
    }

    public String getTopologyCapturedAt() {
        return this.topologyCapturedAt;
    }

    public void setTopologyCapturedAt(String topologyCapturedAt) {
        this.topologyCapturedAt = topologyCapturedAt;
    }

    public List<Node> getNodes() {
        return this.nodes;
    }

    public void setNodes(List<Node> nodes) {
        this.nodes = nodes == null ? new ArrayList<>() : nodes;
    }

    public HstoreClusterTopology getTopology() {
        return this.topology;
    }

    public void setTopology(HstoreClusterTopology topology) {
        this.topology = topology;
    }

    public static class Node {

        private String service;
        private String role;
        private String dataDirectory;

        public String getService() {
            return this.service;
        }

        public void setService(String service) {
            this.service = service;
        }

        public String getRole() {
            return this.role;
        }

        public void setRole(String role) {
            this.role = role;
        }

        public String getDataDirectory() {
            return this.dataDirectory;
        }

        public void setDataDirectory(String dataDirectory) {
            this.dataDirectory = dataDirectory;
        }
    }
}
