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

package org.apache.hugegraph.snapshot;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.BasicFileAttributes;
import java.nio.file.attribute.FileTime;
import java.security.MessageDigest;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.Arrays;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import java.util.stream.Collectors;
import java.util.stream.Stream;

import org.apache.hugegraph.exception.ToolsException;
import org.apache.hugegraph.testutil.Assert;
import org.junit.Assume;
import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;

import com.fasterxml.jackson.databind.ObjectMapper;

public class SnapshotRepositoryTest {

    private static final String GRAPH = "hugegraph";
    private static final Clock CLOCK = Clock.fixed(
            Instant.parse("2026-12-31T04:00:00Z"), ZoneOffset.UTC);

    @Rule
    public TemporaryFolder temporary = new TemporaryFolder();

    @Test
    public void testIncrementalCapturesChangesAndDeletes() throws Exception {
        Path backup = this.temporary.newFolder("backup").toPath();
        Path source = this.temporary.newFolder("checkpoint").toPath();
        this.write(source, "g/CURRENT", "MANIFEST-000001\n", 1);
        this.write(source, "g/MANIFEST-000001", "manifest-one", 1);
        this.write(source, "g/000001.sst", "sst-one", 1);
        this.write(source, "g/000002.sst", "sst-two", 1);

        try (SnapshotRepository repository =
                     new SnapshotRepository(backup, GRAPH)) {
            repository.lock();
            SnapshotManifest first = repository.backup(
                    source, SnapshotMode.INCREMENTAL, 0, CLOCK);
            Assert.assertEquals(1L, first.getVersion());
            Assert.assertEquals("full", first.getMode());
            Assert.assertEquals(4, first.getFileCount());
            Assert.assertEquals(4, first.getAddedFileCount());
            Assert.assertEquals(0, first.getDeletedFileCount());
            Assert.assertNull(first.getParentVersion());
            Assert.assertTrue(repository.verify(first));
            Assert.assertEquals(4L, this.objectCount(repository));

            this.write(source, "g/CURRENT", "MANIFEST-000002\n", 2);
            this.write(source, "g/000001.sst", "sst-one-updated", 2);
            Files.delete(source.resolve("g/000002.sst"));
            this.write(source, "g/000003.sst", "sst-three", 2);
            this.write(source, "e/000004.sst", "edge-sst", 2);

            SnapshotManifest second = repository.backup(
                    source, SnapshotMode.INCREMENTAL, 0, CLOCK);
            Assert.assertEquals(2L, second.getVersion());
            Assert.assertEquals("incremental", second.getMode());
            Assert.assertEquals(first.getVersion(),
                                second.getParentVersion().longValue());
            Assert.assertEquals(5, second.getFileCount());
            Assert.assertEquals(4, second.getAddedFileCount());
            Assert.assertEquals(1, second.getDeletedFileCount());
            Assert.assertTrue(repository.verify(second));
            Assert.assertEquals(8L, this.objectCount(repository));
            this.assertTreeEquals(this.tree(source),
                                  this.tree(this.restore(
                                          repository, second,
                                          "restore-newest")));

            Path restoredOld = this.temporary.newFolder("restore-v1").toPath();
            SnapshotManifest selected = repository.select(1L, null);
            Assert.assertEquals(first.getBackupId(), selected.getBackupId());
            long bytes = repository.materialize(selected, restoredOld);
            Assert.assertEquals(first.getTotalBytes(), bytes);
            this.assertTreeEquals(this.tree(this.firstState()),
                                  this.tree(restoredOld));
            Assert.assertTrue(Files.exists(
                    restoredOld.resolve("g/000002.sst")));

            SnapshotManifest byId = repository.select(
                    null, first.getBackupId());
            Assert.assertEquals(1L, byId.getVersion());
            Assert.assertThrows(IllegalArgumentException.class,
                                () -> repository.select(1L, first.getBackupId()));
        }
    }

    @Test
    public void testRetentionKeepsRestorableStandaloneVersions()
                                                          throws Exception {
        Path backup = this.temporary.newFolder("backup").toPath();
        Path source = this.temporary.newFolder("checkpoint").toPath();
        this.write(source, "g/a", "A1", 1);
        this.write(source, "g/b", "B1", 1);
        this.write(source, "g/c", "C1", 1);

        try (SnapshotRepository repository =
                     new SnapshotRepository(backup, GRAPH)) {
            repository.lock();
            SnapshotManifest v1 = repository.backup(
                    source, SnapshotMode.INCREMENTAL, 0, CLOCK);
            this.write(source, "g/a", "A2", 2);
            Files.delete(source.resolve("g/b"));
            this.write(source, "g/d", "D2", 2);
            SnapshotManifest v2 = repository.backup(
                    source, SnapshotMode.INCREMENTAL, 0, CLOCK);
            this.write(source, "g/a", "A3", 3);
            SnapshotManifest v3 = repository.backup(
                    source, SnapshotMode.INCREMENTAL, 2, CLOCK);

            List<SnapshotManifest> retained = repository.listManifests();
            Assert.assertEquals(Arrays.asList(2L, 3L),
                                retained.stream()
                                        .map(SnapshotManifest::getVersion)
                                        .collect(Collectors.toList()));
            Assert.assertEquals(v2.getBackupId(),
                                repository.select(2L, null).getBackupId());
            Assert.assertEquals(v3.getBackupId(),
                                repository.select(null, null).getBackupId());
            Assert.assertThrows(ToolsException.class,
                                () -> repository.select(1L, null));

            String a1 = sha256("A1");
            String b1 = sha256("B1");
            String a2 = sha256("A2");
            String c1 = sha256("C1");
            String d2 = sha256("D2");
            String a3 = sha256("A3");
            Assert.assertFalse(Files.exists(this.object(repository, a1)));
            Assert.assertFalse(Files.exists(this.object(repository, b1)));
            Assert.assertTrue(Files.exists(this.object(repository, a2)));
            Assert.assertTrue(Files.exists(this.object(repository, c1)));
            Assert.assertTrue(Files.exists(this.object(repository, d2)));
            Assert.assertTrue(Files.exists(this.object(repository, a3)));
            Assert.assertEquals(4L, this.objectCount(repository));

            Path restoredV2 = this.temporary.newFolder("restore-v2").toPath();
            repository.materialize(v2, restoredV2);
            Map<String, byte[]> expected = new TreeMap<>();
            expected.put("g/a", bytes("A2"));
            expected.put("g/c", bytes("C1"));
            expected.put("g/d", bytes("D2"));
            this.assertTreeEquals(expected, this.tree(restoredV2));
            Assert.assertFalse(Files.exists(restoredV2.resolve("g/b")));
        }
    }

    @Test
    public void testRenameDeduplicatesContentWithoutNewObject()
                                                          throws Exception {
        Path backup = this.temporary.newFolder("backup").toPath();
        Path source = this.temporary.newFolder("checkpoint").toPath();
        this.write(source, "g/a", "same-content", 1);

        try (SnapshotRepository repository =
                     new SnapshotRepository(backup, GRAPH)) {
            repository.lock();
            SnapshotManifest v1 = repository.backup(
                    source, SnapshotMode.INCREMENTAL, 0, CLOCK);
            Assert.assertEquals(1L, this.objectCount(repository));
            Path moved = Files.move(source.resolve("g/a"),
                                    source.resolve("g/b"));
            Files.setLastModifiedTime(moved, FileTime.fromMillis(2_000L));
            SnapshotManifest v2 = repository.backup(
                    source, SnapshotMode.INCREMENTAL, 0, CLOCK);

            Assert.assertEquals(1L, this.objectCount(repository));
            Assert.assertEquals(1, v2.getAddedFileCount());
            Assert.assertEquals(1, v2.getDeletedFileCount());
            Assert.assertEquals(v1.getFiles().get(0).getSha256(),
                                v2.getFiles().get(0).getSha256());
            Assert.assertTrue(repository.verify(v2));
            this.assertTreeEquals(this.tree(source),
                                  this.tree(this.restore(
                                          repository, v2,
                                          "restore-rename")));
        }
    }

    @Test
    public void testReuseRequiresCompleteTrustedSstIdentity() throws Exception {
        String identity = "rocksdb-sst:v1:database-identity:123";
        SnapshotFileEntry prior = new SnapshotFileEntry(
                "g/000123.sst", 100L, sha256("content"), 7L,
                "file-key", identity);
        Assert.assertTrue(SnapshotRepository.canReuseIdentity(
                prior, 100L, 7L, "file-key", identity));
        Assert.assertFalse(SnapshotRepository.canReuseIdentity(
                prior, 100L, 7L, null, identity));
        Assert.assertFalse(SnapshotRepository.canReuseIdentity(
                prior, 100L, 7L, "file-key", null));
        Assert.assertFalse(SnapshotRepository.canReuseIdentity(
                prior, 100L, 7L, "other-key", identity));
        Assert.assertFalse(SnapshotRepository.canReuseIdentity(
                prior, 100L, 8L, "file-key", identity));
        Assert.assertFalse(SnapshotRepository.canReuseIdentity(
                prior, 101L, 7L, "file-key", identity));

        SnapshotFileEntry mutable = new SnapshotFileEntry(
                "g/CURRENT", 16L, sha256("MANIFEST-000001\n"), 7L,
                "file-key");
        Assert.assertFalse(SnapshotRepository.canReuseIdentity(
                mutable, 16L, 7L, "file-key", null));
    }

    @Test
    public void testSstWithoutDatabaseIdentityIsArchivedEveryTime()
                                                               throws Exception {
        Path backup = this.temporary.newFolder("backup").toPath();
        Path source = this.temporary.newFolder("checkpoint").toPath();
        this.write(source, "g/000001.sst", "sst-without-db-identity", 1);

        try (SnapshotRepository repository =
                     new SnapshotRepository(backup, GRAPH)) {
            repository.lock();
            SnapshotManifest first = repository.backup(
                    source, SnapshotMode.INCREMENTAL, 0, CLOCK);
            Assert.assertNull(
                    first.getFiles().get(0).getImmutableIdentity());
            SnapshotManifest second = repository.backup(
                    source, SnapshotMode.INCREMENTAL, 0, CLOCK);
            Assert.assertEquals(0,
                                repository.lastCaptureStatistics()
                                          .reusedFileCount());
            Assert.assertEquals(0L,
                                repository.lastCaptureStatistics()
                                          .repositoryReadBytes());
            SnapshotFileEntry sst = second.getFiles().get(0);
            Assert.assertEquals(sha256("sst-without-db-identity"),
                                sst.getSha256());
        }
    }

    @Test
    public void testBackupRequiresExpectedUnitsBeforePublishing()
                                                               throws Exception {
        Path backup = this.temporary.newFolder("backup-units").toPath();
        Path source = this.temporary.newFolder("checkpoint-units").toPath();
        for (String unit : new String[]{"g", "m", "s"}) {
            this.writeRocksDbUnit(source, unit, "database-" + unit);
            this.write(source, unit + "/000001.sst", "sst-" + unit, 1);
        }

        try (SnapshotRepository repository =
                     new SnapshotRepository(backup, GRAPH)) {
            repository.lock();
            SnapshotManifest first = repository.backup(
                    source, SnapshotMode.INCREMENTAL, 0, CLOCK,
                    Set.of("g", "m", "s"));
            Path unitS = source.resolve("s");
            Files.delete(unitS.resolve("000001.sst"));
            Files.delete(unitS.resolve("CURRENT"));
            Files.delete(unitS.resolve("MANIFEST-000001"));
            Files.delete(unitS);

            IOException failure = (IOException) Assert.assertThrows(
                    IOException.class,
                    () -> repository.backup(
                            source, SnapshotMode.INCREMENTAL, 1, CLOCK,
                            Set.of("g", "m", "s")));
            Assert.assertContains("missing required units", failure.getMessage());
            Assert.assertContains("[s]", failure.getMessage());
            Assert.assertEquals(1, repository.listManifests().size());
            Assert.assertTrue(repository.verify(first));
        }
    }

    @Test
    public void testSameSstNameInDifferentUnitsIsIndependent()
                                                              throws Exception {
        Path backup = this.temporary.newFolder("backup-duplicates").toPath();
        Path source = this.temporary.newFolder("checkpoint-duplicates")
                                      .toPath();
        this.writeRocksDbUnit(source, "g", "database-g");
        this.writeRocksDbUnit(source, "m", "database-m");
        this.write(source, "g/000123.sst", "graph-unit", 1);
        this.write(source, "m/000123.sst", "schema-unit", 2);

        try (SnapshotRepository repository =
                     new SnapshotRepository(backup, GRAPH)) {
            repository.lock();
            SnapshotManifest manifest = repository.backup(
                    source, SnapshotMode.FULL, 0, CLOCK,
                    Set.of("g", "m"));
            SnapshotFileEntry graph = manifest.getFiles().stream()
                    .filter(entry -> entry.getPath()
                                          .equals("g/000123.sst"))
                    .findFirst().orElseThrow();
            SnapshotFileEntry schema = manifest.getFiles().stream()
                    .filter(entry -> entry.getPath()
                                          .equals("m/000123.sst"))
                    .findFirst().orElseThrow();
            Assert.assertNotEquals(graph.getSha256(), schema.getSha256());
            if (graph.getImmutableIdentity() != null) {
                Assert.assertNotNull(schema.getImmutableIdentity());
                Assert.assertNotEquals(graph.getImmutableIdentity(),
                                       schema.getImmutableIdentity());
            }
            Path restored = this.temporary.newFolder("restore-duplicates")
                                         .toPath();
            repository.materialize(manifest, restored);
            Assert.assertEquals("graph-unit", new String(
                    Files.readAllBytes(restored.resolve("g/000123.sst")),
                    StandardCharsets.UTF_8));
            Assert.assertEquals("schema-unit", new String(
                    Files.readAllBytes(restored.resolve("m/000123.sst")),
                    StandardCharsets.UTF_8));
        }
    }

    @Test
    public void testSameSizeMetadataRewriteIsNotReused() throws Exception {
        Path backup = this.temporary.newFolder("backup").toPath();
        Path source = this.temporary.newFolder("checkpoint").toPath();
        Path unit = this.writeRocksDbUnit(source, "g", "database-one");
        this.write(source, "g/000001.sst", "sst-one", 1);
        Path current = unit.resolve("CURRENT");
        Path manifest = unit.resolve("MANIFEST-000001");

        try (SnapshotRepository repository =
                     new SnapshotRepository(backup, GRAPH)) {
            repository.lock();
            SnapshotManifest first = repository.backup(
                    source, SnapshotMode.INCREMENTAL, 0, CLOCK);
            FileTime originalTime = Files.getLastModifiedTime(current);
            FileTime originalManifestTime =
                    Files.getLastModifiedTime(manifest);
            byte[] manifestBytes = Files.readAllBytes(manifest);
            Path secondManifest = unit.resolve("MANIFEST-000002");
            Files.write(secondManifest, manifestBytes);
            Files.setLastModifiedTime(secondManifest,
                                      originalManifestTime);
            Files.write(current,
                        bytes("MANIFEST-000002\n"));
            Files.setLastModifiedTime(current, originalTime);

            SnapshotManifest second = repository.backup(
                    source, SnapshotMode.INCREMENTAL, 0, CLOCK);
            SnapshotFileEntry currentEntry = second.getFiles().stream()
                    .filter(entry -> entry.getPath().equals("g/CURRENT"))
                    .findFirst().orElseThrow();
            SnapshotFileEntry firstCurrent = first.getFiles().stream()
                    .filter(entry -> entry.getPath().equals("g/CURRENT"))
                    .findFirst().orElseThrow();
            Assert.assertNotEquals(firstCurrent.getSha256(),
                                   currentEntry.getSha256());
            Assert.assertEquals(sha256("MANIFEST-000002\n"),
                                currentEntry.getSha256());
            Assert.assertNull(currentEntry.getImmutableIdentity());
            Assert.assertEquals(2, second.getAddedFileCount());

            Path restored = this.temporary.newFolder("restore-metadata")
                                         .toPath();
            repository.materialize(second, restored);
            Assert.assertArrayEquals(
                    bytes("MANIFEST-000002\n"),
            Files.readAllBytes(restored.resolve("g/CURRENT")));
            Assert.assertArrayEquals(
                    manifestBytes,
                    Files.readAllBytes(
                            restored.resolve("g/MANIFEST-000002")));
        }
    }

    @Test
    public void testTrustedSstSkipsRepositoryReadsButVerifyStillDetects()
                                                               throws Exception {
        Path backup = this.temporary.newFolder("backup").toPath();
        Path source = this.temporary.newFolder("checkpoint").toPath();
        this.writeRocksDbUnit(source, "g", "database-one");
        Path sst = this.write(source, "g/000001.sst",
                              "sst-content-".repeat(400), 1);
        String fileKey = Files.readAttributes(
                sst, BasicFileAttributes.class).fileKey() == null ? null :
                         Files.readAttributes(sst, BasicFileAttributes.class)
                              .fileKey().toString();
        Assume.assumeTrue(
                "The fast path requires a filesystem file key (POSIX)",
                fileKey != null);

        try (SnapshotRepository repository =
                     new SnapshotRepository(backup, GRAPH)) {
            repository.lock();
            SnapshotManifest first = repository.backup(
                    source, SnapshotMode.INCREMENTAL, 0, CLOCK);
            SnapshotFileEntry sstEntry = first.getFiles().stream()
                    .filter(entry -> entry.getPath().equals("g/000001.sst"))
                    .findFirst().orElseThrow();
            Assert.assertTrue(sstEntry.getImmutableIdentity()
                                      .startsWith("rocksdb-sst:v1:"));
            Path object = this.object(repository, sstEntry.getSha256());
            long size = Files.size(object);
            Files.write(object, new byte[(int) size]);

            SnapshotManifest second = repository.backup(
                    source, SnapshotMode.INCREMENTAL, 0, CLOCK);
            Assert.assertEquals(1,
                                repository.lastCaptureStatistics()
                                          .reusedFileCount());
            Assert.assertEquals(0L,
                                repository.lastCaptureStatistics()
                                          .repositoryReadBytes());
            Assert.assertEquals(sstEntry.getSha256(),
                                second.getFiles().stream()
                                      .filter(entry -> entry.getPath()
                                                            .equals("g/000001.sst"))
                                      .findFirst().orElseThrow().getSha256());
            Assert.assertThrows(IOException.class,
                                () -> repository.verify(second));

            SnapshotManifest repaired = repository.backup(
                    source, SnapshotMode.FULL, 0, CLOCK);
            Assert.assertTrue(repository.verify(repaired));
            Assert.assertArrayEquals(
                    bytes("sst-content-".repeat(400)),
                    Files.readAllBytes(object));
        }
    }

    @Test
    public void testFullModeStartsNewBaselineButKeepsHistory()
                                                          throws Exception {
        Path backup = this.temporary.newFolder("backup").toPath();
        Path source = this.temporary.newFolder("checkpoint").toPath();
        this.write(source, "g/a", "A", 1);
        this.write(source, "g/b", "B", 1);

        try (SnapshotRepository repository =
                     new SnapshotRepository(backup, GRAPH)) {
            repository.lock();
            SnapshotManifest v1 = repository.backup(
                    source, SnapshotMode.INCREMENTAL, 0, CLOCK);
            Files.delete(source.resolve("g/b"));
            this.write(source, "g/c", "C", 2);
            SnapshotManifest v2 = repository.backup(
                    source, SnapshotMode.FULL, 0, CLOCK);

            Assert.assertEquals("full", v2.getMode());
            Assert.assertEquals(2, v2.getFileCount());
            Assert.assertEquals(2, v2.getAddedFileCount());
            Assert.assertEquals(1, v2.getDeletedFileCount());
            Assert.assertEquals(v1.getVersion(), v2.getParentVersion());
            Assert.assertEquals(2, repository.listManifests().size());
            Assert.assertTrue(repository.verify(v1));
            Assert.assertTrue(repository.verify(v2));
            Assert.assertFalse(Files.exists(source.resolve("g/b")));
            Assert.assertFalse(v2.getFiles().stream()
                                 .anyMatch(e -> e.getPath().equals("g/b")));
        }
    }

    @Test
    public void testCorruptionIsRejectedBeforePublishingRestore()
                                                          throws Exception {
        Path backup = this.temporary.newFolder("backup").toPath();
        Path source = this.temporary.newFolder("checkpoint").toPath();
        this.write(source, "g/CURRENT", "good-data", 1);

        try (SnapshotRepository repository =
                     new SnapshotRepository(backup, GRAPH)) {
            repository.lock();
            SnapshotManifest manifest = repository.backup(
                    source, SnapshotMode.FULL, 0, CLOCK);
            Assert.assertTrue(repository.verify(manifest));
            Path object = this.object(
                    repository, manifest.getFiles().get(0).getSha256());
            Files.write(object, "bad-data!".getBytes(StandardCharsets.UTF_8));
            Assert.assertThrows(IOException.class,
                                () -> repository.verify(manifest));
            Path target = this.temporary.newFolder("restore-corrupt").toPath();
            Files.delete(target);
            Assert.assertThrows(IOException.class,
                                () -> repository.materialize(manifest, target));
            Assert.assertFalse(Files.exists(target));

            Path existing = this.temporary.newFolder("restore-existing")
                                       .toPath();
            Assert.assertThrows(IOException.class,
                                () -> repository.materialize(manifest,
                                                             existing));
            Assert.assertTrue("A caller-owned empty directory must survive " +
                              "a failed materialization",
                              Files.isDirectory(existing));
            try (Stream<Path> stream = Files.list(existing)) {
                Assert.assertFalse(stream.findAny().isPresent());
            }
        }
    }

    @Test
    public void testManifestPathTraversalIsRejected() throws Exception {
        Path backup = this.temporary.newFolder("backup").toPath();
        SnapshotRepository repository = new SnapshotRepository(backup, GRAPH);
        SnapshotManifest manifest = new SnapshotManifest();
        manifest.setFormatVersion(SnapshotRepository.FORMAT_VERSION);
        manifest.setGraph(GRAPH);
        manifest.setVersion(1L);
        manifest.setBackupId("00000001-test");
        manifest.setMode("full");
        manifest.setCreatedAt("2026-12-31T04:00:00Z");
        manifest.setFileCount(1);
        manifest.setTotalBytes(1);
        manifest.setAddedFileCount(1);
        manifest.setAddedBytes(1);
        manifest.setFiles(List.of(new SnapshotFileEntry(
                "../escape", 1L, sha256("x"), 1L, null)));
        Assert.assertThrows(IOException.class,
                            () -> repository.verify(manifest));
        repository.close();
    }

    @Test
    public void testRepositoryLockAndUnlockedBackupAreRejected()
                                                          throws Exception {
        Path backup = this.temporary.newFolder("backup").toPath();
        Path source = this.temporary.newFolder("checkpoint").toPath();
        this.write(source, "g/a", "A", 1);

        SnapshotRepository first = new SnapshotRepository(backup, GRAPH);
        Assert.assertThrows(IllegalStateException.class,
                            () -> first.backup(source,
                                               SnapshotMode.FULL, 0, CLOCK));
        first.lock();
        SnapshotRepository second = new SnapshotRepository(backup, GRAPH);
        Assert.assertThrows(ToolsException.class, second::lock);
        second.close();
        first.close();

        try (SnapshotRepository third = new SnapshotRepository(backup, GRAPH)) {
            third.lock();
            Assert.assertTrue(third.listManifests().isEmpty());
        }
    }

    @Test
    public void testBackupRepairsCorruptedExistingObject() throws Exception {
        Path backup = this.temporary.newFolder("backup").toPath();
        Path source = this.temporary.newFolder("checkpoint").toPath();
        this.write(source, "g/CURRENT", "good-data", 1);

        try (SnapshotRepository repository =
                     new SnapshotRepository(backup, GRAPH)) {
            repository.lock();
            SnapshotManifest first = repository.backup(
                    source, SnapshotMode.INCREMENTAL, 0, CLOCK);
            String sha256 = first.getFiles().get(0).getSha256();
            Path object = this.object(repository, sha256);
            Files.write(object, bytes("bad-data!"));
            Assert.assertThrows(IOException.class,
                                () -> repository.verify(first));

            SnapshotManifest second = repository.backup(
                    source, SnapshotMode.INCREMENTAL, 0, CLOCK);
            Assert.assertEquals(sha256,
                                second.getFiles().get(0).getSha256());
            Assert.assertTrue(repository.verify(second));
            Assert.assertArrayEquals(bytes("good-data"),
                                     Files.readAllBytes(object));
            Path restored = this.temporary.newFolder("restore-repaired")
                                         .toPath();
            repository.materialize(second, restored);
            Assert.assertArrayEquals(
                    bytes("good-data"),
                    Files.readAllBytes(restored.resolve("g/CURRENT")));
        }
    }

    @Test
    public void testPruneZeroKeepsVersionsAndRemovesOrphans()
                                                          throws Exception {
        Path backup = this.temporary.newFolder("backup").toPath();
        Path source = this.temporary.newFolder("checkpoint").toPath();
        this.write(source, "g/a", "A", 1);

        try (SnapshotRepository repository =
                     new SnapshotRepository(backup, GRAPH)) {
            repository.lock();
            SnapshotManifest manifest = repository.backup(
                    source, SnapshotMode.INCREMENTAL, 0, CLOCK);
            Path objects = repository.root().resolve("objects");
            Path orphan = objects.resolve(sha256("orphan"));
            Files.write(orphan, bytes("orphan"));
            Path leftover = objects.resolve(".object-leftover.tmp");
            Files.write(leftover, bytes("leftover"));
            Path manifestLeftover = repository.root().resolve("manifests")
                                                  .resolve(".manifest-x.tmp");
            Files.write(manifestLeftover, bytes("leftover"));

            repository.prune(0);
            Assert.assertFalse(Files.exists(orphan));
            Assert.assertFalse(Files.exists(leftover));
            Assert.assertFalse(Files.exists(manifestLeftover));
            Assert.assertEquals(1, repository.listManifests().size());
            Assert.assertTrue(repository.verify(manifest));
        }
    }

    @Test
    public void testManifestFormatAndFilenameVersionAreValidated()
                                                          throws Exception {
        Path backup = this.temporary.newFolder("backup").toPath();
        try (SnapshotRepository repository =
                     new SnapshotRepository(backup, GRAPH)) {
            repository.lock();
            SnapshotManifest missingFormat = new SnapshotManifest();
            missingFormat.setGraph(GRAPH);
            missingFormat.setVersion(1L);
            missingFormat.setBackupId("00000001-test");
            missingFormat.setMode("full");
            missingFormat.setCreatedAt("2026-12-31T04:00:00Z");
            IOException failure = (IOException) Assert.assertThrows(
                    IOException.class,
                    () -> repository.verify(missingFormat));
            Assert.assertContains("format version", failure.getMessage());

            SnapshotManifest wrongVersion = new SnapshotManifest();
            wrongVersion.setFormatVersion(SnapshotRepository.FORMAT_VERSION);
            wrongVersion.setGraph(GRAPH);
            wrongVersion.setVersion(2L);
            wrongVersion.setBackupId("00000002-test");
            wrongVersion.setMode("full");
            wrongVersion.setCreatedAt("2026-12-31T04:00:00Z");
            Path manifestFile = repository.root().resolve("manifests")
                                            .resolve("00000001.json");
            new ObjectMapper().writeValue(manifestFile.toFile(),
                                          wrongVersion);
            Assert.assertThrows(IOException.class,
                                () -> repository.readManifest(1L));
        }
    }

    @Test
    public void testEmptyManifestIsRejectedByReadAndList() throws Exception {
        Path backup = this.temporary.newFolder("backup").toPath();
        try (SnapshotRepository repository =
                     new SnapshotRepository(backup, GRAPH)) {
            repository.lock();
            SnapshotManifest empty = new SnapshotManifest();
            empty.setFormatVersion(SnapshotRepository.FORMAT_VERSION);
            empty.setGraph(GRAPH);
            empty.setVersion(1L);
            empty.setBackupId("00000001-test");
            empty.setMode("full");
            empty.setCreatedAt("2026-12-31T04:00:00Z");
            Path manifest = repository.root().resolve("manifests")
                                       .resolve("00000001.json");
            new ObjectMapper().writeValue(manifest.toFile(), empty);

            IOException failure = (IOException) Assert.assertThrows(
                    IOException.class, () -> repository.readManifest(1L));
            Assert.assertContains("no files", failure.getMessage());
            Assert.assertThrows(IOException.class,
                                repository::listManifests);
        }
    }

    @Test
    public void testNonRegularManifestIsRejectedByListing()
                                                          throws Exception {
        Path backup = this.temporary.newFolder("backup").toPath();
        try (SnapshotRepository repository =
                     new SnapshotRepository(backup, GRAPH)) {
            repository.lock();
            Files.createDirectories(repository.root().resolve("manifests")
                                               .resolve("00000001.json"));
            IOException failure = (IOException) Assert.assertThrows(
                    IOException.class, repository::listManifests);
            Assert.assertContains("not a regular file", failure.getMessage());
        }
    }

    @Test
    public void testNonCanonicalManifestNameIsRejected() throws Exception {
        Path backup = this.temporary.newFolder("backup").toPath();
        try (SnapshotRepository repository =
                     new SnapshotRepository(backup, GRAPH)) {
            repository.lock();
            Path manifest = repository.root().resolve("manifests")
                                       .resolve("1.json");
            Files.write(manifest, bytes("{}"));
            IOException failure = (IOException) Assert.assertThrows(
                    IOException.class, repository::listManifests);
            Assert.assertContains("not canonical", failure.getMessage());
        }
    }

    @Test
    public void testExplicitVersionSelectionSkipsInvalidSibling()
                                                              throws Exception {
        Path backup = this.temporary.newFolder("backup").toPath();
        Path source = this.temporary.newFolder("checkpoint").toPath();
        this.write(source, "g/a", "A", 1);
        try (SnapshotRepository repository =
                     new SnapshotRepository(backup, GRAPH)) {
            repository.lock();
            SnapshotManifest first = repository.backup(
                    source, SnapshotMode.FULL, 0, CLOCK);
            Files.write(repository.root().resolve("manifests")
                                  .resolve("00000002.json"),
                        bytes("{broken"));
            SnapshotManifest selected = repository.select(1L, null);
            Assert.assertEquals(first.getVersion(), selected.getVersion());
            Assert.assertThrows(IOException.class,
                                repository::listManifests);
        }
    }

    @Test
    public void testPruneDoesNotSweepThroughManifestSymlink()
                                                              throws Exception {
        Path backup = this.temporary.newFolder("backup").toPath();
        Path target = this.temporary.newFolder("manifest-target").toPath();
        Path victim = target.resolve(".manifest-victim.tmp");
        Files.write(victim, bytes("keep"));
        try (SnapshotRepository repository =
                     new SnapshotRepository(backup, GRAPH)) {
            repository.lock();
            Path manifests = repository.root().resolve("manifests");
            Files.delete(manifests);
            try {
                Files.createSymbolicLink(manifests, target);
            } catch (UnsupportedOperationException | IOException |
                     SecurityException e) {
                Assume.assumeNoException(
                        "Symbolic links are unavailable for this test", e);
            }
            IOException failure = (IOException) Assert.assertThrows(
                    IOException.class, () -> repository.prune(0));
            Assert.assertContains("must not be a symlink",
                                  failure.getMessage());
            Assert.assertTrue(Files.exists(victim));
            Files.delete(manifests);
            Files.createDirectories(manifests);
        }
    }

    @Test
    public void testBackupRootMustBeARealDirectory() throws Exception {
        Path backup = this.temporary.newFile("backup-file").toPath();
        Assert.assertThrows(IOException.class,
                            () -> new SnapshotRepository(backup, GRAPH));
    }

    private Path write(Path source, String relative, String content,
                       long seconds) throws IOException {
        Path path = source.resolve(relative);
        Files.createDirectories(path.getParent());
        Files.write(path, content.getBytes(StandardCharsets.UTF_8));
        Files.setLastModifiedTime(
                path, FileTime.from(Instant.parse("2026-12-31T00:00:00Z")
                                           .plusSeconds(seconds)));
        return path;
    }

    private Path writeRocksDbUnit(Path source, String unitName,
                                  String databaseId) throws IOException {
        Path unit = source.resolve(unitName);
        Files.createDirectories(unit);
        Files.write(unit.resolve("CURRENT"),
                    bytes("MANIFEST-000001\n"));
        byte[] identity = databaseId.getBytes(StandardCharsets.US_ASCII);
        byte[] payload = new byte[3 + identity.length];
        // kDbId = (kTagSafeIgnoreMask | 1), encoded as a varint.
        payload[0] = (byte) 0x81;
        payload[1] = 0x40;
        payload[2] = (byte) identity.length;
        System.arraycopy(identity, 0, payload, 3, identity.length);
        byte[] record = new byte[7 + payload.length];
        record[4] = (byte) (payload.length & 0xFF);
        record[5] = (byte) ((payload.length >> 8) & 0xFF);
        record[6] = 1;
        System.arraycopy(payload, 0, record, 7, payload.length);
        Files.write(unit.resolve("MANIFEST-000001"), record);
        return unit;
    }

    private void assertTreeEquals(Map<String, byte[]> expected,
                                  Map<String, byte[]> actual) {
        Assert.assertEquals(expected.keySet(), actual.keySet());
        for (Map.Entry<String, byte[]> entry : expected.entrySet()) {
            Assert.assertArrayEquals(entry.getValue(),
                                     actual.get(entry.getKey()));
        }
    }

    private Path firstState() throws IOException {
        Path state = this.temporary.newFolder("first-state").toPath();
        this.write(state, "g/CURRENT", "MANIFEST-000001\n", 1);
        this.write(state, "g/MANIFEST-000001", "manifest-one", 1);
        this.write(state, "g/000001.sst", "sst-one", 1);
        this.write(state, "g/000002.sst", "sst-two", 1);
        return state;
    }

    private Path restore(SnapshotRepository repository,
                         SnapshotManifest manifest, String name)
                         throws IOException {
        Path target = this.temporary.newFolder(name).toPath();
        repository.materialize(manifest, target);
        return target;
    }

    private Map<String, byte[]> tree(Path root) throws IOException {
        Map<String, byte[]> files = new TreeMap<>();
        try (Stream<Path> stream = Files.walk(root)) {
            for (Path path : stream.filter(Files::isRegularFile)
                                   .collect(Collectors.toList())) {
                String relative = root.relativize(path).toString()
                                      .replace('\\', '/');
                files.put(relative, Files.readAllBytes(path));
            }
        }
        return files;
    }

    private long objectCount(SnapshotRepository repository)
                             throws IOException {
        Path objects = repository.root().resolve("objects");
        try (Stream<Path> stream = Files.list(objects)) {
            return stream.filter(Files::isRegularFile).count();
        }
    }

    private Path object(SnapshotRepository repository, String sha256) {
        return repository.root().resolve("objects").resolve(sha256);
    }

    private static byte[] bytes(String value) {
        return value.getBytes(StandardCharsets.UTF_8);
    }

    private static String sha256(String value) throws Exception {
        MessageDigest digest = MessageDigest.getInstance("SHA-256");
        byte[] hash = digest.digest(bytes(value));
        StringBuilder builder = new StringBuilder();
        for (byte b : hash) {
            builder.append(String.format("%02x", b));
        }
        return builder.toString();
    }
}
