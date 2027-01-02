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
import java.util.List;

import org.apache.hugegraph.base.Printer;
import org.apache.hugegraph.cmd.SubCommands;
import org.apache.hugegraph.exception.ToolsException;
import org.apache.hugegraph.snapshot.SnapshotManifest;
import org.apache.hugegraph.snapshot.SnapshotRepository;

public final class SnapshotListManager {

    private SnapshotListManager() {
    }

    public static List<SnapshotManifest> list(String graph,
                                              SubCommands.SnapshotList command) {
        Path repositoryDirectory =
                SnapshotCommandManager.repositoryDirectory(command.directory());
        try (SnapshotRepository repository = new SnapshotRepository(
                repositoryDirectory, graph)) {
            List<SnapshotManifest> manifests = repository.listManifests();
            if (manifests.isEmpty()) {
                Printer.print("No snapshots found for graph '%s'", graph);
                return manifests;
            }
            Printer.print("Snapshots for graph '%s' (newest last):", graph);
            for (SnapshotManifest manifest : manifests) {
                Printer.print("  version=%s id=%s mode=%s created=%s " +
                              "files=%s bytes=%s addedFiles=%s addedBytes=%s",
                              manifest.getVersion(), manifest.getBackupId(),
                              manifest.getMode(), manifest.getCreatedAt(),
                              manifest.getFileCount(),
                              manifest.getTotalBytes(),
                              manifest.getAddedFileCount(),
                              manifest.getAddedBytes());
            }
            return manifests;
        } catch (IOException e) {
            throw new ToolsException(
                    "Failed to list snapshots for graph '%s': %s",
                    graph, e.getMessage());
        }
    }
}
