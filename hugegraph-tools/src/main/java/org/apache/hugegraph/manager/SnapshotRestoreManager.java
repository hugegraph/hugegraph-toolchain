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
import java.util.UUID;

import org.apache.hugegraph.base.Printer;
import org.apache.hugegraph.base.ToolClient;
import org.apache.hugegraph.cmd.SubCommands;
import org.apache.hugegraph.exception.ToolsException;
import org.apache.hugegraph.snapshot.SnapshotDirectoryLock;
import org.apache.hugegraph.snapshot.SnapshotManifest;
import org.apache.hugegraph.snapshot.SnapshotRepository;

public class SnapshotRestoreManager extends SnapshotCommandManager {

    public SnapshotRestoreManager(ToolClient.ConnectionInfo info) {
        super(info, "snapshot-restore");
    }

    SnapshotRestoreManager(ToolClient client) {
        super(client, "snapshot-restore");
    }

    public SnapshotManifest restore(String graph,
                                    SubCommands.SnapshotRestore command) {
        if (!command.confirm()) {
            throw new ToolsException(
                    "Snapshot restore replaces the graph's physical data. " +
                    "Pass --confirm after you have verified the target graph " +
                    "and stopped writes.");
        }
        SnapshotRepository.validateSelection(command.version(),
                                             command.backupId());
        Path backupDirectory = repositoryDirectory(command.directory());
        Path snapshotDir = checkpointDirectory(command.snapshotDir());

        try (SnapshotRepository repository =
                     new SnapshotRepository(backupDirectory, graph)) {
            repository.lock();
            ensureDisjoint(repository.root(), snapshotDir);
            this.ensureSnapshotSupport();
            this.ensureRocksDb(graph);
            SnapshotManifest selected = repository.select(
                    command.version(), command.backupId());

            try (SnapshotDirectoryLock ignored =
                         lockCheckpointDirectory(snapshotDir)) {
                cleanupStaleRestoreStaging(snapshotDir);
                if (Files.exists(snapshotDir, LinkOption.NOFOLLOW_LINKS)) {
                    throw new ToolsException(
                            "Server checkpoint directory already exists: %s. " +
                            "Remove the stale checkpoint before restoring.",
                            snapshotDir);
                }
                this.confirmServerSnapshotDirectory(graph, snapshotDir);

                Path staging = snapshotDir.resolveSibling(
                        snapshotDir.getFileName() + ".restore-" +
                        UUID.randomUUID());
                boolean published = false;
                boolean restored = false;
                try {
                    repository.materialize(selected, staging);
                    moveDirectory(staging, snapshotDir);
                    published = true;
                    SnapshotRepository.forceDirectory(
                            snapshotDir.getParent());
                    this.resumeSnapshot(graph);
                    restored = true;
                    this.print(selected);
                    Printer.printKV("Restore status",
                                    "resumed; Server restart required before " +
                                    "schema or data reads");
                    Printer.print("IMPORTANT: snapshot_resume refreshes the " +
                                  "graph stores but HugeGraph 1.8 does not " +
                                  "clear the Server's in-memory schema, " +
                                  "vertex or edge caches. Restart the Server after " +
                                  "this restore, before relying on schema " +
                                  "or data reads; cached reads can otherwise " +
                                  "return pre-restore values. A whole-server " +
                                  "graph reload also clears caches where " +
                                  "supported, but it drops and reopens every " +
                                  "graph.");
                    return selected;
                } catch (IOException e) {
                    if (published) {
                        throw new ToolsException(
                                "Snapshot restore could not be completed " +
                                "after staging '%s'. The staged checkpoint " +
                                "was kept for inspection; check the Server " +
                                "before retrying. Cause: %s",
                                e, snapshotDir, e.getMessage());
                    }
                    throw new ToolsException(
                            "Failed to prepare snapshot restore for graph '" +
                            graph + "': " + e.getMessage(), e);
                } catch (RuntimeException e) {
                    if (published && !restored) {
                        throw new ToolsException(
                                "Snapshot restore failed or its outcome is " +
                                "unknown after staging '%s'. The staged " +
                                "checkpoint was kept for inspection; check " +
                                "the Server before retrying. Cause: %s",
                                e, snapshotDir, e.getMessage());
                    }
                    throw e;
                } finally {
                    if (!published) {
                        cleanupQuietly(staging,
                                       "restore staging directory");
                    } else if (restored) {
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

    private void resumeSnapshot(String graph) {
        try {
            this.client.graphs().resumeSnapshot(graph);
        } catch (Exception e) {
            throw snapshotRequestFailure("resume", e);
        }
    }

    /**
     * The Server currently ignores a restore-time directory argument and
     * derives its own checkpoint path from the graph data path. Ask it to
     * create a checkpoint and require that checkpoint to appear at the path
     * we are about to publish. The path can be a mount alias, so this checks
     * observable behavior instead of comparing path strings.
     *
     * <p>This probe runs before staging or resume. A stale checkpoint at the
     * Server's real directory makes create fail; a different empty directory
     * makes the checkpoint appear somewhere other than the supplied path.
     * Both cases abort before any store is replaced.
     */
    private void confirmServerSnapshotDirectory(String graph,
                                                Path snapshotDir) {
        try {
            this.client.graphs().createSnapshot(graph);
        } catch (Exception e) {
            RuntimeException failure =
                    snapshotRequestFailure("create", e);
            String message = String.format(
                    "Restore aborted before snapshot_resume: could not " +
                    "confirm that --snapshot-dir '%s' is the Server's " +
                    "actual checkpoint directory. The Server refused to " +
                    "create the verification checkpoint, possibly because " +
                    "its real directory already contains a stale snapshot. " +
                    "No graph data was replaced. Cause: %s",
                    snapshotDir, failure.getMessage());
            throw new ToolsException(message, failure);
        }
        if (!Files.isDirectory(snapshotDir, LinkOption.NOFOLLOW_LINKS)) {
            throw new ToolsException(
                    "Restore aborted before snapshot_resume: the Server " +
                    "accepted a verification snapshot_create, but the " +
                    "checkpoint did not appear at --snapshot-dir '%s'. " +
                    "No graph data was replaced. The probe may have " +
                    "created or replaced a checkpoint in the Server's " +
                    "real snapshot directory; remove it before retrying " +
                    "with the correct path.",
                    snapshotDir);
        }
        cleanupQuietly(snapshotDir, "verification checkpoint");
        if (Files.exists(snapshotDir, LinkOption.NOFOLLOW_LINKS)) {
            throw new ToolsException(
                    "Restore aborted before snapshot_resume: the " +
                    "verification checkpoint at '%s' could not be removed. " +
                    "No graph data was replaced; remove that directory and " +
                    "retry.", snapshotDir);
        }
    }

    private void print(SnapshotManifest manifest) {
        Printer.printKV("Graph", manifest.getGraph());
        Printer.printKV("Backup id", manifest.getBackupId());
        Printer.printKV("Version", manifest.getVersion());
        Printer.printKV("Restored files", manifest.getFileCount());
        Printer.printKV("Restored bytes", manifest.getTotalBytes());
    }
}
