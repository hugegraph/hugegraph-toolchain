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
import java.nio.file.FileSystems;
import java.nio.file.Files;
import java.nio.file.Path;

import org.apache.hugegraph.testutil.Assert;
import org.junit.Assume;
import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;

public class HstoreClusterLockTest {

    @Rule
    public TemporaryFolder temporary = new TemporaryFolder();

    @Test
    public void testRejectsConcurrentLockAndAllowsReacquire()
                                                            throws Exception {
        FakeHstoreCluster cluster = new FakeHstoreCluster(
                this.temporary.newFolder("lock-cluster").toPath());
        try (HstoreClusterLock lock =
                     new HstoreClusterLock(cluster.nodes())) {
            Throwable failure = Assert.assertThrows(
                    IOException.class,
                    () -> new HstoreClusterLock(cluster.nodes()));
            Assert.assertTrue(failure.getMessage().contains("already used"));
        }
        try (HstoreClusterLock reacquired =
                     new HstoreClusterLock(cluster.nodes())) {
            Assert.assertNotNull(reacquired);
        }
    }

    @Test
    public void testSameDirectoriesThroughSymlinkShareOneLock()
                                                              throws Exception {
        Assume.assumeTrue(
                "Symbolic links require a POSIX file system",
                FileSystems.getDefault().supportedFileAttributeViews()
                            .contains("posix"));
        Path root = this.temporary.newFolder("real-cluster").toPath();
        FakeHstoreCluster cluster = new FakeHstoreCluster(root);
        Path alias = this.temporary.getRoot().toPath().resolve("alias");
        Files.createSymbolicLink(alias, root);
        java.util.List<HstoreClusterNode> aliasNodes =
                new java.util.ArrayList<>();
        for (HstoreClusterNode node : cluster.nodes()) {
            aliasNodes.add(new HstoreClusterNode(
                    node.service(), node.role(),
                    alias.resolve(node.dataDirectory().getFileName())));
        }

        try (HstoreClusterLock actual =
                     new HstoreClusterLock(cluster.nodes())) {
            Assert.assertThrows(
                    IOException.class,
                    () -> new HstoreClusterLock(aliasNodes));
        }
    }
}
