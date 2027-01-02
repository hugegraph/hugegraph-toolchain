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
import java.nio.file.StandardOpenOption;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.Arrays;
import java.util.List;
import java.util.concurrent.atomic.AtomicBoolean;

import org.apache.hugegraph.snapshot.SnapshotManifest;
import org.apache.hugegraph.snapshot.SnapshotRepository;
import org.apache.hugegraph.testutil.Assert;
import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;

public class HstoreColdSnapshotRestoreTest {

    private static final Clock CLOCK = Clock.fixed(
            Instant.parse("2027-01-01T06:00:00Z"), ZoneOffset.UTC);

    @Rule
    public TemporaryFolder temporary = new TemporaryFolder();

    @Test
    public void testRestoreReplacesModifiedDataAndKeepsRollback()
                                                               throws Exception {
        Path backup = this.temporary.newFolder("restore").toPath();
        FakeHstoreCluster cluster = new FakeHstoreCluster(
                this.temporary.newFolder("restore-cluster").toPath());
        HstoreColdSnapshot snapshot = new HstoreColdSnapshot(
                cluster, backup, CLOCK);
        snapshot.backup();
        Path pd = cluster.nodes().get(0).dataDirectory();
        Path store1 = cluster.nodes().get(2).dataDirectory();
        this.write(pd, "node.dat", "modified");
        Files.delete(store1.resolve("node.dat"));
        this.write(store1, "extra.dat", "created-after-backup");

        HstoreRestoreResult result = snapshot.restore(1L, null);

        Assert.assertEquals("initial-pd",
                            Files.readString(pd.resolve("node.dat")));
        Assert.assertEquals("initial-store1",
                            Files.readString(store1.resolve("node.dat")));
        Assert.assertFalse(Files.exists(store1.resolve("extra.dat")));
        Assert.assertTrue(cluster.isRunning());
        Assert.assertEquals(1L, result.getManifest().getVersion());
        Assert.assertTrue(Files.isDirectory(result.getRollbackDirectory()));
        Path rollbackPd = result.getRollbackDirectory()
                                   .resolve("nodes/pd/node.dat");
        Path rollbackStore1 = result.getRollbackDirectory()
                                       .resolve("nodes/store1/extra.dat");
        Assert.assertEquals("modified", Files.readString(rollbackPd));
        Assert.assertEquals("created-after-backup",
                            Files.readString(rollbackStore1));
    }

    @Test
    public void testCorruptObjectIsRejectedBeforeStopping()
                                                           throws Exception {
        Path backup = this.temporary.newFolder("corrupt").toPath();
        FakeHstoreCluster cluster = new FakeHstoreCluster(
                this.temporary.newFolder("corrupt-cluster").toPath());
        HstoreColdSnapshot snapshot = new HstoreColdSnapshot(
                cluster, backup, CLOCK);
        SnapshotManifest manifest = snapshot.backup();
        Path pd = cluster.nodes().get(0).dataDirectory();
        this.write(pd, "node.dat", "after-backup");
        Path object;
        try (SnapshotRepository repository =
                     new SnapshotRepository(backup, "hugegraph")) {
            object = repository.root().resolve("objects")
                              .resolve(manifest.getFiles().get(0)
                                               .getSha256());
        }
        Files.writeString(object, "corrupt", StandardCharsets.UTF_8,
                          StandardOpenOption.APPEND);
        int stopsBefore = cluster.stopCount();

        Throwable failure = Assert.assertThrows(
                IOException.class, () -> snapshot.restore(1L, null));

        Assert.assertTrue(failure.getMessage().contains("mismatch"));
        Assert.assertEquals(stopsBefore, cluster.stopCount());
        Assert.assertTrue(cluster.isRunning());
        Assert.assertEquals("after-backup",
                            Files.readString(pd.resolve("node.dat")));
    }

    @Test
    public void testMetadataNodeMismatchIsRejectedBeforeStopping()
                                                                 throws Exception {
        Path backup = this.temporary.newFolder("metadata").toPath();
        FakeHstoreCluster source = new FakeHstoreCluster(
                this.temporary.newFolder("metadata-source").toPath());
        new HstoreColdSnapshot(source, backup, CLOCK).backup();

        Path targetRoot = this.temporary.newFolder("metadata-target")
                                       .toPath();
        List<HstoreClusterNode> targetNodes = Arrays.asList(
                new HstoreClusterNode("pd", "pd",
                                      targetRoot.resolve("pd")),
                new HstoreClusterNode("store0", "store",
                                      targetRoot.resolve("store0")),
                new HstoreClusterNode("store1", "store",
                                      targetRoot.resolve("store1")),
                new HstoreClusterNode("storeX", "store",
                                      targetRoot.resolve("storeX")));
        FakeHstoreCluster target = new FakeHstoreCluster(
                "hugegraph", targetNodes);
        HstoreColdSnapshot restore = new HstoreColdSnapshot(
                target, backup, CLOCK);

        Assert.assertThrows(IOException.class, () -> restore.restore(1L, null));

        Assert.assertEquals(0, target.stopCount());
        Assert.assertEquals(0, target.startCount());
        Assert.assertTrue(target.isRunning());
        Assert.assertEquals("initial-pd",
                            Files.readString(targetNodes.get(0)
                                                        .dataDirectory()
                                                        .resolve("node.dat")));
    }

    @Test
    public void testStartupFailureRollsBackAndRestartsOriginalData()
                                                                   throws Exception {
        Path backup = this.temporary.newFolder("rollback").toPath();
        FakeHstoreCluster cluster = new FakeHstoreCluster(
                this.temporary.newFolder("rollback-cluster").toPath());
        HstoreColdSnapshot snapshot = new HstoreColdSnapshot(
                cluster, backup, CLOCK);
        snapshot.backup();
        Path pd = cluster.nodes().get(0).dataDirectory();
        this.write(pd, "node.dat", "current-before-restore");
        cluster.failStartAt(2);

        Throwable failure = Assert.assertThrows(
                IOException.class, () -> snapshot.restore(1L, null));

        Assert.assertTrue(failure.getMessage().contains("rollback"));
        Assert.assertTrue(cluster.isRunning());
        Assert.assertEquals("current-before-restore",
                            Files.readString(pd.resolve("node.dat")));
    }

    @Test
    public void testRestoreRejectsRepositoryInsideNodeDirectory()
                                                               throws Exception {
        Path backup = this.temporary.newFolder("overlap-restore").toPath();
        FakeHstoreCluster cluster = new FakeHstoreCluster(
                this.temporary.newFolder("overlap-restore-cluster").toPath());
        new HstoreColdSnapshot(cluster, backup, CLOCK).backup();
        Path unsafeBackup = cluster.nodes().get(3).dataDirectory()
                                   .resolve("repository");
        HstoreColdSnapshot unsafe = new HstoreColdSnapshot(
                cluster, unsafeBackup, CLOCK);

        Throwable failure = Assert.assertThrows(
                IOException.class, () -> unsafe.restore(1L, null));

        Assert.assertTrue(failure.getMessage().contains("overlap"));
        Assert.assertEquals(1, cluster.stopCount());
        Assert.assertTrue(cluster.isRunning());
        Assert.assertFalse(Files.exists(unsafeBackup));
    }

    @Test
    public void testStopFailureDoesNotClaimCompleteRollbackCopy()
                                                                 throws Exception {
        Path backup = this.temporary.newFolder("stop-failure").toPath();
        FakeHstoreCluster cluster = new FakeHstoreCluster(
                this.temporary.newFolder("stop-failure-cluster").toPath());
        HstoreColdSnapshot snapshot = new HstoreColdSnapshot(
                cluster, backup, CLOCK);
        snapshot.backup();
        cluster.failStopAt(2);

        Throwable failure = Assert.assertThrows(
                IOException.class, () -> snapshot.restore(1L, null));

        Assert.assertTrue(failure.getMessage()
                                 .contains("No complete rollback copy"));
        Assert.assertFalse(failure.getMessage()
                                  .contains("Rollback copy: "));
        Assert.assertTrue(cluster.isRunning());
    }

    @Test
    public void testHoldsRepositoryLockThroughMaintenance() throws Exception {
        Path backup = this.temporary.newFolder("restore-lock").toPath();
        FakeHstoreCluster cluster = new FakeHstoreCluster(
                this.temporary.newFolder("restore-lock-cluster").toPath());
        HstoreColdSnapshot snapshot = new HstoreColdSnapshot(
                cluster, backup, CLOCK);
        snapshot.backup();
        AtomicBoolean repositoryLockAvailable = new AtomicBoolean();
        cluster.beforeStop(() -> {
            try (SnapshotRepository concurrent =
                         new SnapshotRepository(backup, "hugegraph")) {
                concurrent.lock();
                repositoryLockAvailable.set(true);
            } catch (Exception ignored) {
                // Expected while restore still owns the repository lock.
            }
        });

        snapshot.restore(1L, null);

        Assert.assertFalse(repositoryLockAvailable.get());
    }

    @Test
    public void testRestoreRejectsConcurrentClusterMaintenance()
                                                                throws Exception {
        Path backup = this.temporary.newFolder("restore-busy").toPath();
        FakeHstoreCluster cluster = new FakeHstoreCluster(
                this.temporary.newFolder("restore-busy-cluster").toPath());
        HstoreColdSnapshot snapshot = new HstoreColdSnapshot(
                cluster, backup, CLOCK);
        snapshot.backup();

        try (HstoreClusterLock lock =
                     new HstoreClusterLock(cluster.nodes())) {
            Throwable failure = Assert.assertThrows(
                    IOException.class, () -> snapshot.restore(1L, null));
            Assert.assertTrue(failure.getMessage().contains("already used"));
            Assert.assertEquals(1, cluster.stopCount());
            Assert.assertTrue(cluster.isRunning());
        }
    }

    private void write(Path directory, String name, String value)
                                                throws IOException {
        Files.createDirectories(directory);
        Files.writeString(directory.resolve(name), value,
                          StandardCharsets.UTF_8);
    }
}
