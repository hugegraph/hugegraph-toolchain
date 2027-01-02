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

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.time.Clock;
import java.util.Set;

import org.apache.hugegraph.base.Printer;
import org.apache.hugegraph.base.ToolClient;
import org.apache.hugegraph.cmd.SubCommands;
import org.apache.hugegraph.exception.ToolsException;
import org.apache.hugegraph.snapshot.SnapshotCaptureStatistics;
import org.apache.hugegraph.snapshot.SnapshotDirectoryLock;
import org.apache.hugegraph.snapshot.SnapshotManifest;
import org.apache.hugegraph.snapshot.SnapshotMode;
import org.apache.hugegraph.snapshot.SnapshotRepository;

public class SnapshotBackupManager extends SnapshotCommandManager {

    private static final Set<String> ROCKSDB_UNITS =
            Set.of("g", "m", "s");

    public SnapshotBackupManager(ToolClient.ConnectionInfo info) {
        super(info, "snapshot-backup");
    }

    SnapshotBackupManager(ToolClient client) {
        super(client, "snapshot-backup");
    }

    public SnapshotManifest backup(String graph,
                                   SubCommands.SnapshotBackup command) {
        SnapshotMode mode = SnapshotMode.parse(command.mode());
        if (command.keepNum() < 0) {
            throw new ToolsException(
                    "Snapshot keep-num must be non-negative: %s",
                    command.keepNum());
        }
        Path backupDirectory = repositoryDirectory(command.directory());
        Path snapshotDir = checkpointDirectory(command.snapshotDir());

        try (SnapshotRepository repository =
                     new SnapshotRepository(backupDirectory, graph)) {
            repository.lock();
            ensureDisjoint(repository.root(), snapshotDir);
            this.ensureSnapshotSupport();
            this.ensureRocksDb(graph);

            try (SnapshotDirectoryLock ignored =
                         lockCheckpointDirectory(snapshotDir)) {
                cleanupStaleRestoreStaging(snapshotDir);
                if (Files.exists(snapshotDir, LinkOption.NOFOLLOW_LINKS)) {
                    throw new ToolsException(
                            "Server checkpoint directory already exists: " +
                            "%s. Remove the stale checkpoint before creating " +
                            "a new backup (and check --snapshot-dir).",
                            snapshotDir);
                }

                boolean snapshotCreated = false;
                try {
                    this.createSnapshot(graph);
                    if (!Files.isDirectory(snapshotDir,
                                           LinkOption.NOFOLLOW_LINKS)) {
                        throw new ToolsException(
                                "The Server reported a created snapshot, but " +
                                "directory '%s' does not exist. Check " +
                                "--snapshot-dir and verify that this tools " +
                                "host can see the Server's RocksDB data " +
                                "directory.", snapshotDir);
                    }
                    snapshotCreated = true;
                    SnapshotManifest manifest = repository.backup(
                            snapshotDir, mode, command.keepNum(),
                            Clock.systemUTC(), ROCKSDB_UNITS);
                    this.print(manifest,
                               repository.lastCaptureStatistics());
                    return manifest;
                } catch (IOException e) {
                    throw new ToolsException(
                            "Failed to back up graph '" + graph + "': " +
                            e.getMessage(), e);
                } finally {
                    if (snapshotCreated && command.cleanSnapshot()) {
                        cleanupQuietly(snapshotDir,
                                       "Server checkpoint directory");
                    }
                }
            }
        } catch (IOException e) {
            throw new ToolsException(
                    "Failed to access snapshot repository '" +
                    backupDirectory + "': " + e.getMessage(), e);
        }
    }

    private void createSnapshot(String graph) {
        try {
            this.client.graphs().createSnapshot(graph);
        } catch (Exception e) {
            throw snapshotRequestFailure("create", e);
        }
    }

    private void print(SnapshotManifest manifest,
                       SnapshotCaptureStatistics statistics) {
        Printer.printKV("Graph", manifest.getGraph());
        Printer.printKV("Backup id", manifest.getBackupId());
        Printer.printKV("Version", manifest.getVersion());
        Printer.printKV("Mode", manifest.getMode());
        Printer.printKV("Files", manifest.getFileCount());
        Printer.printKV("Snapshot bytes", manifest.getTotalBytes());
        Printer.printKV("Added files", manifest.getAddedFileCount());
        Printer.printKV("Added bytes", manifest.getAddedBytes());
        Printer.printKV("Reused files", statistics.reusedFileCount());
        Printer.printKV("Reused bytes", statistics.reusedBytes());
        Printer.printKV("Source read bytes",
                        statistics.sourceReadBytes());
        Printer.printKV("Repository read bytes",
                        statistics.repositoryReadBytes());
        Printer.printKV("Object write bytes",
                        statistics.objectWriteBytes());
        if (manifest.getDeletedFileCount() > 0) {
            Printer.printKV("Deleted files",
                            manifest.getDeletedFileCount());
        }
    }
}
