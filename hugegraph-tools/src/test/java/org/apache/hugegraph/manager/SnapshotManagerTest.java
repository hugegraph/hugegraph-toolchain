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

package org.apache.hugegraph.manager;

import java.net.SocketTimeoutException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Clock;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;
import java.util.stream.Stream;

import org.apache.hugegraph.base.ToolClient;
import org.apache.hugegraph.cmd.HugeGraphCommand;
import org.apache.hugegraph.cmd.SubCommands;
import org.apache.hugegraph.driver.GraphsManager;
import org.apache.hugegraph.exception.ToolsException;
import org.apache.hugegraph.snapshot.SnapshotDirectoryLock;
import org.apache.hugegraph.snapshot.SnapshotFileEntry;
import org.apache.hugegraph.snapshot.SnapshotManifest;
import org.apache.hugegraph.snapshot.SnapshotMode;
import org.apache.hugegraph.snapshot.SnapshotRepository;
import org.apache.hugegraph.testutil.Assert;
import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;
import org.mockito.Mockito;

public class SnapshotManagerTest {

    private static final String GRAPH = "hugegraph";

    @Rule
    public TemporaryFolder temporary = new TemporaryFolder();

    @Test
    public void testBackupCreatesAndCleansServerCheckpoint() throws Exception {
        Path backupDir = this.temporary.newFolder("backup").toPath();
        Path serverDir = this.temporary.newFolder("server").toPath();
        Path snapshotDir = serverDir.resolve("snapshot_data");
        GraphsManager graphs = this.rocksDbGraphs();
        Mockito.doAnswer(invocation -> {
            this.writeCheckpointUnits(snapshotDir);
            return Map.of(GRAPH, "snapshot_created");
        }).when(graphs).createSnapshot(GRAPH);

        SnapshotBackupManager manager =
                new SnapshotBackupManager(this.client(graphs));
        SnapshotManifest manifest = manager.backup(
                GRAPH, this.backupCommand(backupDir, snapshotDir));

        Assert.assertEquals(1L, manifest.getVersion());
        Assert.assertEquals("full", manifest.getMode());
        Assert.assertFalse(Files.exists(snapshotDir));
        Mockito.verify(graphs).checkSnapshotSupport();
        Mockito.verify(graphs).createSnapshot(GRAPH);
    }

    @Test
    public void testBackupRefusesIncompleteServerCheckpoint()
                                                             throws Exception {
        Path backupDir = this.temporary.newFolder("backup-incomplete")
                                        .toPath();
        Path serverDir = this.temporary.newFolder("server-incomplete")
                                        .toPath();
        Path snapshotDir = serverDir.resolve("snapshot_data");
        GraphsManager graphs = this.rocksDbGraphs();
        Mockito.doAnswer(invocation -> {
            this.writeCheckpointUnit(snapshotDir, "g");
            return Map.of(GRAPH, "snapshot_created");
        }).when(graphs).createSnapshot(GRAPH);

        SnapshotBackupManager manager =
                new SnapshotBackupManager(this.client(graphs));
        ToolsException failure = (ToolsException) Assert.assertThrows(
                ToolsException.class,
                () -> manager.backup(
                        GRAPH, this.backupCommand(backupDir, snapshotDir)));
        Assert.assertContains("missing required units", failure.getMessage());
        Assert.assertContains("[m, s]", failure.getMessage());
        Assert.assertFalse(Files.exists(snapshotDir));
        try (SnapshotRepository repository =
                     new SnapshotRepository(backupDir, GRAPH)) {
            Assert.assertTrue(repository.listManifests().isEmpty());
        }
    }

    @Test
    public void testBackupKeepsCheckpointWhenServerCreateFails()
                                                             throws Exception {
        Path backupDir = this.temporary.newFolder("backup").toPath();
        Path serverDir = this.temporary.newFolder("server").toPath();
        Path snapshotDir = serverDir.resolve("snapshot_data");
        GraphsManager graphs = this.rocksDbGraphs();
        Mockito.doAnswer(invocation -> {
            Path store = snapshotDir.resolve("g");
            Files.createDirectories(store);
            Files.write(store.resolve("CURRENT"),
                        "partial".getBytes(StandardCharsets.UTF_8));
            throw new IllegalStateException("snapshot create failed");
        }).when(graphs).createSnapshot(GRAPH);

        SnapshotBackupManager manager =
                new SnapshotBackupManager(this.client(graphs));
        RuntimeException failure = (RuntimeException) Assert.assertThrows(
                RuntimeException.class,
                () -> manager.backup(
                        GRAPH, this.backupCommand(backupDir, snapshotDir)));
        Assert.assertContains("snapshot create failed",
                              failure.getMessage());
        Assert.assertTrue("An unconfirmed Server checkpoint must not be " +
                          "deleted by the tools",
                          Files.exists(snapshotDir.resolve("g/CURRENT")));
    }

    @Test
    public void testBackupTimeoutKeepsIndeterminateCheckpoint()
                                                              throws Exception {
        Path backupDir = this.temporary.newFolder("backup").toPath();
        Path serverDir = this.temporary.newFolder("server").toPath();
        Path snapshotDir = serverDir.resolve("snapshot_data");
        GraphsManager graphs = this.rocksDbGraphs();
        Mockito.doAnswer(invocation -> {
            Path store = snapshotDir.resolve("g");
            Files.createDirectories(store);
            Files.write(store.resolve("CURRENT"),
                        "possibly-complete".getBytes(StandardCharsets.UTF_8));
            throw new SocketTimeoutException("Read timed out");
        }).when(graphs).createSnapshot(GRAPH);

        SnapshotBackupManager manager =
                new SnapshotBackupManager(this.client(graphs));
        RuntimeException failure = (RuntimeException) Assert.assertThrows(
                RuntimeException.class,
                () -> manager.backup(
                        GRAPH, this.backupCommand(backupDir, snapshotDir)));
        Assert.assertContains("timed out", failure.getMessage());
        Assert.assertContains("may still be", failure.getMessage());
        Assert.assertTrue("A timed-out create may still own the checkpoint",
                          Files.exists(snapshotDir.resolve("g/CURRENT")));
    }

    @Test
    public void testBackupRefusesExistingCheckpointDirectory()
                                                              throws Exception {
        Path backupDir = this.temporary.newFolder("backup").toPath();
        Path serverDir = this.temporary.newFolder("server").toPath();
        Path snapshotDir = serverDir.resolve("snapshot_data");
        Files.createDirectories(snapshotDir.resolve("g"));
        Files.write(snapshotDir.resolve("g/CURRENT"),
                    "existing".getBytes(StandardCharsets.UTF_8));
        GraphsManager graphs = this.rocksDbGraphs();

        SnapshotBackupManager manager =
                new SnapshotBackupManager(this.client(graphs));
        ToolsException failure = (ToolsException) Assert.assertThrows(
                ToolsException.class,
                () -> manager.backup(
                        GRAPH, this.backupCommand(backupDir, snapshotDir)));
        Assert.assertContains("already exists", failure.getMessage());
        Assert.assertArrayEquals(
                "existing".getBytes(StandardCharsets.UTF_8),
                Files.readAllBytes(snapshotDir.resolve("g/CURRENT")));
        Mockito.verify(graphs, Mockito.never()).createSnapshot(GRAPH);
    }

    @Test
    public void testBackupRejectsOverlappingRepositoryAndCheckpoint()
                                                              throws Exception {
        Path backupDir = this.temporary.newFolder("backup").toPath();
        Path snapshotDir = backupDir.resolve(GRAPH).resolve("snapshot_data");
        GraphsManager graphs = this.rocksDbGraphs();

        SnapshotBackupManager manager =
                new SnapshotBackupManager(this.client(graphs));
        ToolsException failure = (ToolsException) Assert.assertThrows(
                ToolsException.class,
                () -> manager.backup(
                        GRAPH, this.backupCommand(backupDir, snapshotDir)));
        Assert.assertContains("must not overlap", failure.getMessage());
        Mockito.verify(graphs, Mockito.never()).createSnapshot(GRAPH);
    }

    @Test
    public void testBackupRejectsNonRocksDbGraph() throws Exception {
        Path backupDir = this.temporary.newFolder("backup").toPath();
        Path serverDir = this.temporary.newFolder("server").toPath();
        Path snapshotDir = serverDir.resolve("snapshot_data");
        GraphsManager graphs = this.rocksDbGraphs();
        Mockito.when(graphs.getGraph(GRAPH))
               .thenReturn(Map.of("backend", "hbase"));

        SnapshotBackupManager manager =
                new SnapshotBackupManager(this.client(graphs));
        ToolsException failure = (ToolsException) Assert.assertThrows(
                ToolsException.class,
                () -> manager.backup(
                        GRAPH, this.backupCommand(backupDir, snapshotDir)));
        Assert.assertContains("only support RocksDB", failure.getMessage());
        Mockito.verify(graphs, Mockito.never()).createSnapshot(GRAPH);
    }

    @Test
    public void testBackupRefusesCheckpointLockedByAnotherOperation()
                                                             throws Exception {
        Path backupDir = this.temporary.newFolder("backup").toPath();
        Path serverDir = this.temporary.newFolder("server").toPath();
        Path snapshotDir = serverDir.resolve("snapshot_data");
        GraphsManager graphs = this.rocksDbGraphs();
        SnapshotBackupManager manager =
                new SnapshotBackupManager(this.client(graphs));
        try (SnapshotDirectoryLock ignored =
                     new SnapshotDirectoryLock(snapshotDir)) {
            Assert.assertThrows(ToolsException.class,
                                () -> manager.backup(
                                        GRAPH, this.backupCommand(
                                                backupDir, snapshotDir)));
        }
        Mockito.verify(graphs, Mockito.never()).createSnapshot(GRAPH);
    }

    @Test
    public void testDifferentRepositoriesSerializeSharedCheckpoint()
                                                              throws Exception {
        Path firstBackup = this.temporary.newFolder("backup-first").toPath();
        Path secondBackup = this.temporary.newFolder("backup-second").toPath();
        Path serverDir = this.temporary.newFolder("server").toPath();
        Path snapshotDir = serverDir.resolve("snapshot_data");
        GraphsManager graphs = this.rocksDbGraphs();
        CountDownLatch entered = new CountDownLatch(1);
        CountDownLatch release = new CountDownLatch(1);
        Mockito.doAnswer(invocation -> {
            entered.countDown();
            if (!release.await(10, TimeUnit.SECONDS)) {
                throw new IllegalStateException("test did not release create");
            }
            this.writeCheckpointUnits(snapshotDir);
            return Map.of(GRAPH, "snapshot_created");
        }).when(graphs).createSnapshot(GRAPH);

        SnapshotBackupManager first =
                new SnapshotBackupManager(this.client(graphs));
        SnapshotBackupManager second =
                new SnapshotBackupManager(this.client(graphs));
        AtomicReference<Throwable> firstFailure = new AtomicReference<>();
        Thread thread = new Thread(() -> {
            try {
                first.backup(GRAPH,
                             this.backupCommand(firstBackup, snapshotDir));
            } catch (Throwable e) {
                firstFailure.set(e);
            }
        }, "snapshot-backup-first");
        thread.start();
        try {
            Assert.assertTrue("First backup did not reach snapshot_create",
                              entered.await(10, TimeUnit.SECONDS));
            ToolsException failure = (ToolsException) Assert.assertThrows(
                    ToolsException.class,
                    () -> second.backup(
                            GRAPH,
                            this.backupCommand(secondBackup, snapshotDir)));
            Assert.assertContains("already in use", failure.getMessage());
        } finally {
            release.countDown();
            thread.join(10_000L);
        }
        Assert.assertFalse("First backup thread must finish", thread.isAlive());
        Assert.assertNull(firstFailure.get());
        Assert.assertFalse(Files.exists(snapshotDir));
        try (SnapshotRepository repository =
                     new SnapshotRepository(firstBackup, GRAPH)) {
            Assert.assertEquals(1, repository.listManifests().size());
        }
        try (SnapshotRepository repository =
                     new SnapshotRepository(secondBackup, GRAPH)) {
            Assert.assertTrue(repository.listManifests().isEmpty());
        }
        Mockito.verify(graphs, Mockito.times(1)).createSnapshot(GRAPH);
    }

    @Test
    public void testRestoreResumesSelectedVersionAndCleansStaging()
                                                             throws Exception {
        Path backupDir = this.temporary.newFolder("backup").toPath();
        Path serverDir = this.temporary.newFolder("server").toPath();
        Path snapshotDir = serverDir.resolve("snapshot_data");
        Path staleStaging = serverDir.resolve(
                "snapshot_data.restore-" + UUID.randomUUID());
        Path foreignDirectory = serverDir.resolve(
                "snapshot_data.restore-not-ours");
        Files.createDirectories(staleStaging);
        Files.write(staleStaging.resolve("partial"),
                    "stale".getBytes(StandardCharsets.UTF_8));
        Files.createDirectories(foreignDirectory);
        Files.write(foreignDirectory.resolve("keep"),
                    "foreign".getBytes(StandardCharsets.UTF_8));
        this.writeBackup(backupDir);

        GraphsManager graphs = this.rocksDbGraphs();
        this.bindRestoreCheckpoint(graphs, snapshotDir);
        Mockito.when(graphs.resumeSnapshot(GRAPH))
               .thenReturn(Map.of(GRAPH, "snapshot_resumed"));
        SnapshotRestoreManager manager =
                new SnapshotRestoreManager(this.client(graphs));
        SnapshotManifest restored = manager.restore(
                GRAPH, this.restoreCommand(backupDir, snapshotDir));

        Assert.assertEquals(1L, restored.getVersion());
        Assert.assertFalse(Files.exists(snapshotDir));
        Assert.assertFalse(Files.exists(staleStaging));
        Assert.assertTrue("A similarly named foreign directory must survive",
                          Files.exists(foreignDirectory.resolve("keep")));
        Mockito.verify(graphs).resumeSnapshot(GRAPH);
    }

    @Test
    public void testRestoreFailureBeforePublicationRemovesStaging()
                                                              throws Exception {
        Path backupDir = this.temporary.newFolder("backup").toPath();
        Path serverDir = this.temporary.newFolder("server").toPath();
        Path snapshotDir = serverDir.resolve("snapshot_data");
        this.writeBackup(backupDir);
        Path objects = backupDir.resolve(GRAPH).resolve("objects");
        try (Stream<Path> stream = Files.list(objects)) {
            Path object = stream.findFirst().orElseThrow();
            Files.delete(object);
        }
        GraphsManager graphs = this.rocksDbGraphs();
        this.bindRestoreCheckpoint(graphs, snapshotDir);

        SnapshotRestoreManager manager =
                new SnapshotRestoreManager(this.client(graphs));
        RuntimeException failure = (RuntimeException) Assert.assertThrows(
                RuntimeException.class,
                () -> manager.restore(
                        GRAPH, this.restoreCommand(backupDir, snapshotDir)));
        Assert.assertContains("Failed to prepare", failure.getMessage());
        Assert.assertFalse(Files.exists(snapshotDir));
        try (Stream<Path> stream = Files.list(serverDir)) {
            Assert.assertFalse(
                    "No restore staging directory may survive a failed " +
                    "materialization",
                    stream.anyMatch(path -> path.getFileName().toString()
                                                .startsWith(
                                                    "snapshot_data.restore-")));
        }
        Mockito.verify(graphs, Mockito.never()).resumeSnapshot(GRAPH);
    }

    @Test
    public void testRestoreTimeoutRetainsPublishedCheckpoint()
                                                              throws Exception {
        Path backupDir = this.temporary.newFolder("backup").toPath();
        Path serverDir = this.temporary.newFolder("server").toPath();
        Path snapshotDir = serverDir.resolve("snapshot_data");
        this.writeBackup(backupDir);
        GraphsManager graphs = this.rocksDbGraphs();
        this.bindRestoreCheckpoint(graphs, snapshotDir);
        Mockito.doAnswer(invocation -> {
            throw new SocketTimeoutException("Read timed out");
        }).when(graphs).resumeSnapshot(GRAPH);

        SnapshotRestoreManager manager =
                new SnapshotRestoreManager(this.client(graphs));
        RuntimeException failure = (RuntimeException) Assert.assertThrows(
                RuntimeException.class,
                () -> manager.restore(
                        GRAPH, this.restoreCommand(backupDir, snapshotDir)));
        Assert.assertContains("outcome is unknown", failure.getMessage());
        Assert.assertContains("timed out", failure.getMessage());
        Assert.assertContains("kept for inspection", failure.getMessage());
        Assert.assertArrayEquals(
                "MANIFEST-000001\n".getBytes(StandardCharsets.UTF_8),
                Files.readAllBytes(snapshotDir.resolve("g/CURRENT")));
    }

    @Test
    public void testInvalidRestoreSelectorHasNoSideEffects() throws Exception {
        Path backupDir = this.temporary.newFolder("backup").toPath();
        Path serverDir = this.temporary.newFolder("server").toPath();
        Path snapshotDir = serverDir.resolve("snapshot_data");
        GraphsManager graphs = this.rocksDbGraphs();
        SnapshotRestoreManager manager =
                new SnapshotRestoreManager(this.client(graphs));
        HugeGraphCommand command = new HugeGraphCommand();
        command.jcommander().parse(
                "snapshot-restore",
                "--directory", backupDir.toString(),
                "--snapshot-dir", snapshotDir.toString(),
                "--version", "0", "--confirm");
        IllegalArgumentException failure =
                (IllegalArgumentException) Assert.assertThrows(
                        IllegalArgumentException.class,
                        () -> manager.restore(
                                GRAPH,
                                command.subCommand("snapshot-restore")));
        Assert.assertContains("must be positive", failure.getMessage());
        Assert.assertFalse(Files.exists(backupDir.resolve(GRAPH)));
        Mockito.verify(graphs, Mockito.never()).getGraph(Mockito.anyString());
        Mockito.verify(graphs, Mockito.never()).checkSnapshotSupport();
    }

    @Test
    public void testRestoreRejectsServerCheckpointAtAnotherDirectory()
                                                               throws Exception {
        Path backupDir = this.temporary.newFolder("backup").toPath();
        Path serverDir = this.temporary.newFolder("server").toPath();
        Path requested = serverDir.resolve("snapshot_data");
        Path actual = serverDir.resolve("actual_snapshot_data");
        Files.createDirectories(actual.resolve("g"));
        Files.write(actual.resolve("g/CURRENT"),
                    "old-server-checkpoint".getBytes(StandardCharsets.UTF_8));
        this.writeBackup(backupDir);
        GraphsManager graphs = this.rocksDbGraphs();
        Mockito.doAnswer(invocation -> {
            throw new IllegalStateException("snapshot path already exists");
        }).when(graphs).createSnapshot(GRAPH);

        SnapshotRestoreManager manager =
                new SnapshotRestoreManager(this.client(graphs));
        ToolsException failure = (ToolsException) Assert.assertThrows(
                ToolsException.class,
                () -> manager.restore(
                        GRAPH, this.restoreCommand(backupDir, requested)));
        Assert.assertContains("Restore aborted before snapshot_resume",
                              failure.getMessage());
        Assert.assertContains("No graph data was replaced",
                              failure.getMessage());
        Assert.assertContains("--snapshot-dir '" + requested + "'",
                              failure.getMessage());
        Assert.assertContains("Cause: snapshot path already exists",
                              failure.getMessage());
        Assert.assertFalse(Files.exists(requested));
        Assert.assertArrayEquals(
                "old-server-checkpoint".getBytes(StandardCharsets.UTF_8),
                Files.readAllBytes(actual.resolve("g/CURRENT")));
        Mockito.verify(graphs, Mockito.never()).resumeSnapshot(GRAPH);
    }

    @Test
    public void testRestoreRejectsCreateCheckpointOutsideSuppliedPath()
                                                               throws Exception {
        Path backupDir = this.temporary.newFolder("backup").toPath();
        Path serverDir = this.temporary.newFolder("server").toPath();
        Path requested = serverDir.resolve("snapshot_data");
        Path actual = serverDir.resolve("actual_snapshot_data");
        this.writeBackup(backupDir);
        GraphsManager graphs = this.rocksDbGraphs();
        Mockito.doAnswer(invocation -> {
            Files.createDirectories(actual.resolve("g"));
            Files.write(actual.resolve("g/CURRENT"),
                        "probe".getBytes(StandardCharsets.UTF_8));
            return Map.of(GRAPH, "snapshot_created");
        }).when(graphs).createSnapshot(GRAPH);

        SnapshotRestoreManager manager =
                new SnapshotRestoreManager(this.client(graphs));
        ToolsException failure = (ToolsException) Assert.assertThrows(
                ToolsException.class,
                () -> manager.restore(
                        GRAPH, this.restoreCommand(backupDir, requested)));
        Assert.assertContains("did not appear at --snapshot-dir",
                              failure.getMessage());
        Assert.assertContains("No graph data was replaced",
                              failure.getMessage());
        Assert.assertFalse(Files.exists(requested));
        Assert.assertEquals("probe", new String(
                Files.readAllBytes(actual.resolve("g/CURRENT")),
                StandardCharsets.UTF_8));
        Mockito.verify(graphs, Mockito.never()).resumeSnapshot(GRAPH);
    }

    @Test
    public void testVerifyReportsEveryVersionSharingCorruptObject()
                                                               throws Exception {
        Path backupDir = this.temporary.newFolder("backup-verify").toPath();
        Path source = this.temporary.newFolder("source-verify").toPath();
        Files.createDirectories(source.resolve("g"));
        Files.write(source.resolve("g/IDENTITY"),
                    "db".getBytes(StandardCharsets.UTF_8));
        Files.write(source.resolve("g/CURRENT"),
                    "MANIFEST-000001\n".getBytes(StandardCharsets.UTF_8));
        SnapshotFileEntry current;
        try (SnapshotRepository repository =
                     new SnapshotRepository(backupDir, GRAPH)) {
            repository.lock();
            repository.backup(source, SnapshotMode.INCREMENTAL, 0,
                              Clock.systemUTC());
            SnapshotManifest second = repository.backup(
                    source, SnapshotMode.INCREMENTAL, 0,
                    Clock.systemUTC());
            current = second.getFiles().stream()
                    .filter(entry -> entry.getPath().equals("g/CURRENT"))
                    .findFirst().orElseThrow();
        }
        Path object = backupDir.resolve(GRAPH).resolve("objects")
                               .resolve(current.getSha256());
        Files.write(object, "x".repeat((int) Files.size(object))
                                .getBytes(StandardCharsets.UTF_8));

        HugeGraphCommand command = new HugeGraphCommand();
        command.jcommander().parse(
                "snapshot-verify", "--directory", backupDir.toString());
        ToolsException failure = (ToolsException) Assert.assertThrows(
                ToolsException.class,
                () -> SnapshotVerifyManager.verify(
                        GRAPH, command.subCommand("snapshot-verify")));
        Assert.assertContains("Snapshot verification failed for 2 version",
                              failure.getMessage());

        HugeGraphCommand one = new HugeGraphCommand();
        one.jcommander().parse(
                "snapshot-verify", "--directory", backupDir.toString(),
                "--version", "1");
        ToolsException oneFailure = (ToolsException) Assert.assertThrows(
                ToolsException.class,
                () -> SnapshotVerifyManager.verify(
                        GRAPH, one.subCommand("snapshot-verify")));
        Assert.assertContains("failed for 1 version",
                              oneFailure.getMessage());
    }

    @Test
    public void testVerifyContinuesAfterUnreadableManifest()
                                                             throws Exception {
        Path backupDir = this.temporary.newFolder("backup-manifest")
                                        .toPath();
        Path source = this.temporary.newFolder("source-manifest").toPath();
        Files.createDirectories(source.resolve("g"));
        Files.write(source.resolve("g/CURRENT"),
                    "MANIFEST-000001\n".getBytes(StandardCharsets.UTF_8));
        SnapshotFileEntry oldSst;
        try (SnapshotRepository repository =
                     new SnapshotRepository(backupDir, GRAPH)) {
            repository.lock();
            Files.write(source.resolve("g/000001.sst"),
                        "old".getBytes(StandardCharsets.UTF_8));
            SnapshotManifest first = repository.backup(
                    source, SnapshotMode.INCREMENTAL, 0,
                    Clock.systemUTC());
            oldSst = first.getFiles().stream()
                    .filter(entry -> entry.getPath()
                                          .equals("g/000001.sst"))
                    .findFirst().orElseThrow();
            Files.write(source.resolve("g/000001.sst"),
                        "new".getBytes(StandardCharsets.UTF_8));
            repository.backup(
                    source, SnapshotMode.INCREMENTAL, 0,
                    Clock.systemUTC());
        }

        String firstSha = oldSst.getSha256();
        Path object = backupDir.resolve(GRAPH).resolve("objects")
                               .resolve(firstSha);
        Files.write(object, new byte[(int) Files.size(object)]);
        Files.write(backupDir.resolve(GRAPH).resolve("manifests")
                             .resolve("00000002.json"),
                    "{broken".getBytes(StandardCharsets.UTF_8));

        HugeGraphCommand command = new HugeGraphCommand();
        command.jcommander().parse(
                "snapshot-verify", "--directory", backupDir.toString());
        ToolsException failure = (ToolsException) Assert.assertThrows(
                ToolsException.class,
                () -> SnapshotVerifyManager.verify(
                        GRAPH, command.subCommand("snapshot-verify")));
        Assert.assertContains("failed for 2 version(s) and 1 unique object",
                              failure.getMessage());
    }

    private void writeBackup(Path backupDir) throws Exception {
        Path source = this.temporary.newFolder("source").toPath();
        Files.createDirectories(source.resolve("g"));
        Files.write(source.resolve("g/CURRENT"),
                    "MANIFEST-000001\n".getBytes(StandardCharsets.UTF_8));
        try (SnapshotRepository repository =
                     new SnapshotRepository(backupDir, GRAPH)) {
            repository.lock();
            repository.backup(source, SnapshotMode.FULL, 0,
                              Clock.systemUTC());
        }
    }

    private void bindRestoreCheckpoint(GraphsManager graphs,
                                       Path snapshotDir) {
        Mockito.doAnswer(invocation -> {
            Path store = snapshotDir.resolve("g");
            Files.createDirectories(store);
            Files.write(store.resolve("CURRENT"),
                        "verification-checkpoint".getBytes(
                                StandardCharsets.UTF_8));
            return Map.of(GRAPH, "snapshot_created");
        }).when(graphs).createSnapshot(GRAPH);
    }

    private void writeCheckpointUnits(Path snapshotDir) throws Exception {
        for (String unit : new String[]{"g", "m", "s"}) {
            this.writeCheckpointUnit(snapshotDir, unit);
        }
    }

    private void writeCheckpointUnit(Path snapshotDir, String unit)
                                     throws Exception {
        Path store = snapshotDir.resolve(unit);
        Files.createDirectories(store);
        Files.write(store.resolve("CURRENT"),
                    "MANIFEST-000001\n".getBytes(StandardCharsets.UTF_8));
    }

    private GraphsManager rocksDbGraphs() {
        GraphsManager graphs = Mockito.mock(GraphsManager.class);
        Mockito.when(graphs.getGraph(GRAPH))
               .thenReturn(Map.of("backend", "rocksdb"));
        return graphs;
    }

    private ToolClient client(GraphsManager graphs) {
        ToolClient client = Mockito.mock(ToolClient.class);
        Mockito.when(client.graphs()).thenReturn(graphs);
        return client;
    }

    private SubCommands.SnapshotBackup backupCommand(Path backupDir,
                                                      Path snapshotDir) {
        HugeGraphCommand command = new HugeGraphCommand();
        command.jcommander().parse(
                "snapshot-backup",
                "--directory", backupDir.toString(),
                "--snapshot-dir", snapshotDir.toString(),
                "--mode", "incremental");
        return command.subCommand("snapshot-backup");
    }

    private SubCommands.SnapshotRestore restoreCommand(Path backupDir,
                                                       Path snapshotDir) {
        HugeGraphCommand command = new HugeGraphCommand();
        command.jcommander().parse(
                "snapshot-restore",
                "--directory", backupDir.toString(),
                "--snapshot-dir", snapshotDir.toString(),
                "--version", "1", "--confirm");
        return command.subCommand("snapshot-restore");
    }
}
