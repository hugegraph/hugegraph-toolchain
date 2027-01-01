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

import java.net.URI;
import java.nio.file.Path;
import java.util.Arrays;
import java.util.List;

import org.apache.hugegraph.testutil.Assert;
import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;

public class DockerComposeHstoreClusterTest {

    @Rule
    public TemporaryFolder temporary = new TemporaryFolder();

    @Test
    public void testInventoryAndLifecycleOrder() throws Exception {
        Path composeFile = this.temporary.newFile("docker-compose.yml")
                                         .toPath();
        DockerComposeHstoreCluster cluster = this.cluster(composeFile);

        Assert.assertEquals(Arrays.asList(
                "server", "store0", "store1", "store2", "pd"),
                cluster.stopOrder());
        Assert.assertEquals(Arrays.asList(
                "pd", "store0", "store1", "store2", "server"),
                cluster.startOrder());
        Assert.assertEquals(4, cluster.nodes().size());
        Assert.assertEquals("pd", cluster.nodes().get(0).service());
        Assert.assertEquals("store", cluster.nodes().get(1).role());
        Path data = composeFile.getParent().resolve("data");
        Assert.assertEquals(data.resolve("pd"),
                            cluster.nodes().get(0).dataDirectory());
        Assert.assertEquals(data.resolve("store2"),
                            cluster.nodes().get(3).dataDirectory());
        Assert.assertEquals("hugegraph", cluster.graph());
    }

    @Test
    public void testComposeCommandDoesNotContainSecret() throws Exception {
        Path composeFile = this.temporary.newFile("compose.yml").toPath();
        DockerComposeHstoreCluster cluster = this.cluster(composeFile);

        List<String> command = cluster.composeCommand(
                "ps", "--status", "running", "--services");

        Assert.assertEquals("docker", command.get(0));
        Assert.assertEquals("compose", command.get(1));
        Assert.assertEquals("-f", command.get(2));
        Assert.assertEquals(composeFile.toAbsolutePath().normalize()
                                     .toString(), command.get(3));
        Assert.assertEquals(
                Arrays.asList("ps", "--status", "running", "--services"),
                command.subList(4, command.size()));
        Assert.assertFalse(command.contains("very-secret"));
    }

    private DockerComposeHstoreCluster cluster(Path composeFile) {
        return new DockerComposeHstoreCluster(
                composeFile, "hugegraph",
                URI.create("http://127.0.0.1:8080"),
                URI.create("http://127.0.0.1:8620"),
                "very-secret");
    }
}
