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
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import org.apache.hugegraph.base.Printer;
import org.apache.hugegraph.cmd.SubCommands;
import org.apache.hugegraph.exception.ToolsException;
import org.apache.hugegraph.snapshot.SnapshotFileEntry;
import org.apache.hugegraph.snapshot.SnapshotManifest;
import org.apache.hugegraph.snapshot.SnapshotRepository;

/**
 * Independent integrity inspection of retained snapshot versions. Normal
 * incremental backups trust the immutable identity of unchanged SSTs and do
 * not read their old objects, so this explicit operation is the place where
 * every referenced object is hashed and every affected version is reported.
 */
public final class SnapshotVerifyManager {

    private SnapshotVerifyManager() {
    }

    public static List<SnapshotManifest> verify(
            String graph, SubCommands.SnapshotVerify command) {
        SnapshotRepository.validateSelection(command.version(),
                                             command.backupId());
        Path repositoryDirectory =
                SnapshotCommandManager.repositoryDirectory(command.directory());
        try (SnapshotRepository repository = new SnapshotRepository(
                repositoryDirectory, graph)) {
            repository.lock();
            List<Long> versions;
            if (command.backupId() != null) {
                Long matched = null;
                int unreadable = 0;
                for (long candidate : repository.listManifestVersions()) {
                    try {
                        SnapshotManifest manifest =
                                repository.readManifest(candidate);
                        if (command.backupId().equals(
                                manifest.getBackupId())) {
                            matched = candidate;
                            break;
                        }
                    } catch (IOException e) {
                        unreadable++;
                    }
                }
                if (matched == null) {
                    throw new ToolsException(
                            "Snapshot backup id '%s' does not exist for " +
                            "graph '%s' or its manifest is unreadable " +
                            "(%s unreadable manifest(s))",
                            command.backupId(), graph, unreadable);
                }
                versions = List.of(matched);
            } else if (command.version() != null) {
                versions = List.of(command.version());
            } else {
                versions = repository.listManifestVersions();
                if (versions.isEmpty()) {
                    throw new ToolsException(
                            "No snapshots found for graph '%s' in %s",
                            graph, repositoryDirectory);
                }
            }

            Map<String, SnapshotFileEntry> objects = new LinkedHashMap<>();
            Map<Long, SnapshotManifest> readable = new LinkedHashMap<>();
            Map<Long, String> metadataFailures = new LinkedHashMap<>();
            for (long version : versions) {
                try {
                    SnapshotManifest manifest =
                            repository.readManifest(version);
                    readable.put(version, manifest);
                } catch (IOException e) {
                    metadataFailures.put(version, e.getMessage());
                    continue;
                }
                SnapshotManifest manifest = readable.get(version);
                for (SnapshotFileEntry entry : manifest.getFiles()) {
                    String key = entry.getSha256() + ":" + entry.getSize();
                    objects.putIfAbsent(key, entry);
                }
            }

            Map<String, String> objectFailures = new LinkedHashMap<>();
            for (Map.Entry<String, SnapshotFileEntry> object :
                    objects.entrySet()) {
                try {
                    repository.verifyObject(object.getValue());
                } catch (IOException e) {
                    objectFailures.put(object.getKey(), e.getMessage());
                }
            }

            int failedVersions = 0;
            for (long version : versions) {
                SnapshotManifest manifest = readable.get(version);
                String metadataFailure = metadataFailures.get(version);
                if (manifest == null) {
                    Printer.print(
                            "  version=%s id=unreadable files=? status=FAILED",
                            version);
                    Printer.print("    metadata: %s", metadataFailure);
                    failedVersions++;
                    continue;
                }
                boolean failed = false;
                for (SnapshotFileEntry entry : manifest.getFiles()) {
                    String key = entry.getSha256() + ":" + entry.getSize();
                    if (objectFailures.containsKey(key)) {
                        failed = true;
                        break;
                    }
                }
                Printer.print("  version=%s id=%s files=%s status=%s",
                              manifest.getVersion(),
                              manifest.getBackupId(),
                              manifest.getFileCount(),
                              failed ? "FAILED" : "ok");
                if (failed) {
                    failedVersions++;
                }
            }
            for (Map.Entry<String, String> failure :
                    objectFailures.entrySet()) {
                String sha256 = failure.getKey().split(":", 2)[0];
                Printer.print("  FAILED object sha256=%s: %s",
                              sha256, failure.getValue());
            }
            if (failedVersions > 0) {
                throw new ToolsException(
                        "Snapshot verification failed for %s version(s) and " +
                        "%s unique object(s); restore refuses corrupt " +
                        "objects. Keep a known-good copy before pruning or " +
                        "retrying a snapshot command.",
                        failedVersions, objectFailures.size());
            }
            Printer.print("Verified %s snapshot version(s) and %s unique " +
                          "object(s) for graph '%s'",
                          versions.size(), objects.size(), graph);
            return new ArrayList<>(readable.values());
        } catch (IOException e) {
            throw new ToolsException(
                    "Failed to verify snapshots for graph '%s': %s",
                    graph, e.getMessage());
        }
    }
}
