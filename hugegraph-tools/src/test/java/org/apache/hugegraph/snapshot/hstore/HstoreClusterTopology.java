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

import com.fasterxml.jackson.databind.JsonNode;

public class HstoreClusterTopology {

    private JsonNode pdHealth;
    private JsonNode pdMembers;
    private JsonNode pdStores;
    private JsonNode pdPartitions;
    private JsonNode pdGraphs;
    private JsonNode serverVersions;
    private List<String> images = new ArrayList<>();

    public JsonNode getPdHealth() {
        return this.pdHealth;
    }

    public void setPdHealth(JsonNode pdHealth) {
        this.pdHealth = pdHealth;
    }

    public JsonNode getPdMembers() {
        return this.pdMembers;
    }

    public void setPdMembers(JsonNode pdMembers) {
        this.pdMembers = pdMembers;
    }

    public JsonNode getPdStores() {
        return this.pdStores;
    }

    public void setPdStores(JsonNode pdStores) {
        this.pdStores = pdStores;
    }

    public JsonNode getPdPartitions() {
        return this.pdPartitions;
    }

    public void setPdPartitions(JsonNode pdPartitions) {
        this.pdPartitions = pdPartitions;
    }

    public JsonNode getPdGraphs() {
        return this.pdGraphs;
    }

    public void setPdGraphs(JsonNode pdGraphs) {
        this.pdGraphs = pdGraphs;
    }

    public JsonNode getServerVersions() {
        return this.serverVersions;
    }

    public void setServerVersions(JsonNode serverVersions) {
        this.serverVersions = serverVersions;
    }

    public List<String> getImages() {
        return this.images;
    }

    public void setImages(List<String> images) {
        this.images = images == null ? new ArrayList<>() : images;
    }
}
