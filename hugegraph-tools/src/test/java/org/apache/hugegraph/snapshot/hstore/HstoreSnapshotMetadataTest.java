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

import java.util.Arrays;
import java.util.List;

import org.apache.hugegraph.testutil.Assert;
import org.junit.Test;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;

public class HstoreSnapshotMetadataTest {

    @Test
    public void testRoundTrip() throws Exception {
        ObjectMapper mapper = new ObjectMapper();
        HstoreClusterTopology topology = new HstoreClusterTopology();
        ObjectNode stores = mapper.createObjectNode();
        stores.put("storeCount", 3);
        topology.setPdStores(stores);
        topology.setImages(Arrays.asList("pd:test", "store:test",
                                         "server:test"));
        HstoreSnapshotMetadata metadata = new HstoreSnapshotMetadata();
        metadata.setGraph("hugegraph");
        metadata.setCapturedAt("2027-01-01T00:00:00Z");
        metadata.setTopologyPhase("pre-stop");
        metadata.setTopologyCapturedAt("2027-01-01T00:00:00Z");
        metadata.setTopology(topology);
        HstoreSnapshotMetadata.Node node =
                new HstoreSnapshotMetadata.Node();
        node.setService("pd");
        node.setRole("pd");
        node.setDataDirectory("/data/pd");
        metadata.setNodes(Arrays.asList(node));

        String json = mapper.writeValueAsString(metadata);
        HstoreSnapshotMetadata restored = mapper.readValue(
                json, HstoreSnapshotMetadata.class);

        Assert.assertEquals(1, restored.getFormatVersion());
        Assert.assertEquals("hstore-cold-cluster", restored.getKind());
        Assert.assertEquals("cold", restored.getConsistency());
        Assert.assertEquals("hugegraph", restored.getGraph());
        Assert.assertEquals("2027-01-01T00:00:00Z",
                            restored.getCapturedAt());
        Assert.assertEquals("pre-stop", restored.getTopologyPhase());
        Assert.assertEquals("2027-01-01T00:00:00Z",
                            restored.getTopologyCapturedAt());
        Assert.assertEquals(1, restored.getNodes().size());
        Assert.assertEquals("/data/pd",
                            restored.getNodes().get(0).getDataDirectory());
        Assert.assertEquals(3, restored.getTopology().getPdStores()
                                                .get("storeCount").asInt());
        List<String> images = restored.getTopology().getImages();
        Assert.assertEquals(Arrays.asList("pd:test", "store:test",
                                          "server:test"), images);
    }

    @Test
    public void testNodeValueSemantics() {
        HstoreClusterNode left = new HstoreClusterNode(
                "pd", "pd", java.nio.file.Paths.get("/tmp/pd"));
        HstoreClusterNode right = new HstoreClusterNode(
                "pd", "pd", java.nio.file.Paths.get("/tmp/pd"));

        Assert.assertEquals(left, right);
        Assert.assertEquals(left.hashCode(), right.hashCode());
        Assert.assertEquals("pd", left.service());
        Assert.assertEquals("pd", left.role());
    }
}
