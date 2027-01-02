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
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.atomic.AtomicBoolean;

import org.apache.hugegraph.snapshot.SnapshotManifest;
import org.apache.hugegraph.snapshot.SnapshotMode;
import org.apache.hugegraph.snapshot.SnapshotRepository;
import org.apache.hugegraph.testutil.Assert;
import org.junit.Assume;
import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;

import com.fasterxml.jackson.databind.ObjectMapper;

public class HstoreColdSnapshotBackupTest {

    private static final Clock CLOCK = Clock.fixed(
            Instant.parse("2027-01-01T05:00:00Z"), ZoneOffset.UTC);

    @Rule
    public TemporaryFolder temporary = new TemporaryFolder();

    @Test
    public void testCompleteBackupPublishesMetadataAndRestarts()
                                                               throws Exception {
        Path backup = this.temporary.newFolder("backup").toPath();
        FakeHstoreCluster cluster = new FakeHstoreCluster(
                this.temporary.newFolder("cluster").toPath());
        HstoreColdSnapshot snapshot = new HstoreColdSnapshot(
                cluster, backup, CLOCK);

        SnapshotManifest manifest = snapshot.backup();

        Assert.assertEquals(1L, manifest.getVersion());
        Assert.assertEquals("full", manifest.getMode());
        Assert.assertEquals(5, manifest.getFileCount());
        Assert.assertEquals("hugegraph", manifest.getGraph());
        Assert.assertTrue(cluster.isRunning());
        Assert.assertEquals(1, cluster.stopCount());
        Assert.assertEquals(1, cluster.startCount());
        List<String> paths = new ArrayList<>();
        for (org.apache.hugegraph.snapshot.SnapshotFileEntry entry :
                manifest.getFiles()) {
            paths.add(entry.getPath());
        }
        Assert.assertTrue(paths.contains("cluster.json"));
        Assert.assertTrue(paths.contains("nodes/pd/node.dat"));
        Assert.assertTrue(paths.contains("nodes/store0/node.dat"));
        Assert.assertTrue(paths.contains("nodes/store1/node.dat"));
        Assert.assertTrue(paths.contains("nodes/store2/node.dat"));

        Path inspect = this.temporary.getRoot().toPath()
                                    .resolve("inspect");
        try (SnapshotRepository repository =
                     new SnapshotRepository(backup, "hugegraph")) {
            Assert.assertEquals(1, repository.listManifests().size());
            repository.materialize(manifest, inspect);
        }
        HstoreSnapshotMetadata metadata = new ObjectMapper().readValue(
                inspect.resolve("cluster.json").toFile(),
                HstoreSnapshotMetadata.class);
        Assert.assertEquals(1, metadata.getFormatVersion());
        Assert.assertEquals("hstore-cold-cluster", metadata.getKind());
        Assert.assertEquals("cold", metadata.getConsistency());
        Assert.assertEquals("2027-01-01T05:00:00Z",
                            metadata.getCapturedAt());
        Assert.assertEquals("pre-stop", metadata.getTopologyPhase());
        Assert.assertEquals("2027-01-01T05:00:00Z",
                            metadata.getTopologyCapturedAt());
        Assert.assertEquals(4, metadata.getNodes().size());
        Assert.assertEquals(3, metadata.getTopology().getPdStores()
                                                .get("storeCount").asInt());
        Assert.assertEquals(2, metadata.getTopology().getPdPartitions()
                                                .get("partitionCount")
                                                .asInt());
        Assert.assertEquals(3, metadata.getTopology().getImages().size());
    }

    @Test
    public void testCopyFailureAfterStopPublishesNothing() throws Exception {
        Path backup = this.temporary.newFolder("backup-failure").toPath();
        FakeHstoreCluster cluster = new FakeHstoreCluster(
                this.temporary.newFolder("cluster-failure").toPath());
        Path store2 = cluster.nodes().get(3).dataDirectory();
        cluster.afterStop(() -> FileTree.deleteRecursivelyQuietly(store2));
        HstoreColdSnapshot snapshot = new HstoreColdSnapshot(
                cluster, backup, CLOCK);

        Assert.assertThrows(IOException.class, snapshot::backup);

        Assert.assertTrue(cluster.isRunning());
        Assert.assertEquals(1, cluster.stopCount());
        Assert.assertEquals(1, cluster.startCount());
        try (SnapshotRepository repository =
                     new SnapshotRepository(backup, "hugegraph")) {
            Assert.assertTrue(repository.listManifests().isEmpty());
        }
    }

    @Test
    public void testTopologyFailureHappensBeforeStopping() throws Exception {
        Path backup = this.temporary.newFolder("backup-topology").toPath();
        FakeHstoreCluster cluster = new FakeHstoreCluster(
                this.temporary.newFolder("cluster-topology").toPath());
        cluster.failTopology();
        HstoreColdSnapshot snapshot = new HstoreColdSnapshot(
                cluster, backup, CLOCK);

        Assert.assertThrows(IOException.class, snapshot::backup);

        Assert.assertTrue(cluster.isRunning());
        Assert.assertEquals(0, cluster.stopCount());
        Assert.assertEquals(0, cluster.startCount());
        try (SnapshotRepository repository =
                     new SnapshotRepository(backup, "hugegraph")) {
            Assert.assertTrue(repository.listManifests().isEmpty());
        }
    }

    @Test
    public void testRestartFailureReportsPublishedManifest()
                                                           throws Exception {
        Path backup = this.temporary.newFolder("backup-restart").toPath();
        FakeHstoreCluster cluster = new FakeHstoreCluster(
                this.temporary.newFolder("cluster-restart").toPath());
        cluster.failStartAt(1);
        HstoreColdSnapshot snapshot = new HstoreColdSnapshot(
                cluster, backup, CLOCK);

        Throwable failure = Assert.assertThrows(
                IOException.class, snapshot::backup);

        Assert.assertTrue(failure.getMessage().contains("version 1"));
        Assert.assertTrue(failure.getMessage().contains("restart"));
        Assert.assertEquals("full", SnapshotMode.FULL.value());
        try (SnapshotRepository repository =
                     new SnapshotRepository(backup, "hugegraph")) {
            Assert.assertEquals(1, repository.listManifests().size());
            Assert.assertTrue(repository.verify(
                    repository.readManifest(1)));
        }
    }

    @Test
    public void testRejectsBackupDirectoryInsideNodeBeforeStopping()
                                                                  throws Exception {
        FakeHstoreCluster cluster = new FakeHstoreCluster(
                this.temporary.newFolder("overlap-cluster").toPath());
        Path backup = cluster.nodes().get(3).dataDirectory()
                             .resolve("repository");
        HstoreColdSnapshot snapshot = new HstoreColdSnapshot(
                cluster, backup, CLOCK);

        Throwable failure = Assert.assertThrows(
                IOException.class, snapshot::backup);

        Assert.assertTrue(failure.getMessage().contains("overlap"));
        Assert.assertEquals(0, cluster.stopCount());
        Assert.assertEquals(0, cluster.startCount());
        Assert.assertTrue(cluster.isRunning());
        Assert.assertFalse(Files.exists(backup));
    }

    @Test
    public void testHoldsRepositoryLockThroughRestart() throws Exception {
        Path backup = this.temporary.newFolder("backup-lock").toPath();
        FakeHstoreCluster cluster = new FakeHstoreCluster(
                this.temporary.newFolder("cluster-lock").toPath());
        HstoreColdSnapshot snapshot = new HstoreColdSnapshot(
                cluster, backup, CLOCK);
        AtomicBoolean repositoryLockAvailable = new AtomicBoolean();
        cluster.beforeStart(() -> {
            try (SnapshotRepository concurrent =
                         new SnapshotRepository(backup, "hugegraph")) {
                concurrent.lock();
                repositoryLockAvailable.set(true);
            } catch (Exception ignored) {
                // Expected while the backup still owns the repository lock.
            }
        });

        snapshot.backup();

        Assert.assertFalse(repositoryLockAvailable.get());
    }

    @Test
    public void testRejectsConcurrentClusterMaintenance() throws Exception {
        Path backup = this.temporary.newFolder("backup-busy").toPath();
        FakeHstoreCluster cluster = new FakeHstoreCluster(
                this.temporary.newFolder("cluster-busy").toPath());
        HstoreColdSnapshot snapshot = new HstoreColdSnapshot(
                cluster, backup, CLOCK);

        try (HstoreClusterLock lock =
                     new HstoreClusterLock(cluster.nodes())) {
            Throwable failure = Assert.assertThrows(
                    IOException.class, snapshot::backup);
            Assert.assertTrue(failure.getMessage().contains("already used"));
            Assert.assertEquals(0, cluster.stopCount());
            Assert.assertTrue(cluster.isRunning());
        }
    }

    @Test
    public void testRejectsOverlapThroughSymlinkedAncestor() throws Exception {
        Assume.assumeTrue(
                "Symbolic links require a POSIX file system",
                FileSystems.getDefault().supportedFileAttributeViews()
                            .contains("posix"));
        FakeHstoreCluster cluster = new FakeHstoreCluster(
                this.temporary.newFolder("symlink-cluster").toPath());
        Path store2 = cluster.nodes().get(3).dataDirectory();
        Path alias = this.temporary.getRoot().toPath().resolve("store-alias");
        Files.createSymbolicLink(alias, store2);
        Path backup = alias.resolve("repository");
        HstoreColdSnapshot snapshot = new HstoreColdSnapshot(
                cluster, backup, CLOCK);

        Throwable failure = Assert.assertThrows(
                IOException.class, snapshot::backup);

        Assert.assertTrue(failure.getMessage().contains("overlap"));
        Assert.assertEquals(0, cluster.stopCount());
        Assert.assertFalse(Files.exists(alias.resolve("repository")));
    }
}
