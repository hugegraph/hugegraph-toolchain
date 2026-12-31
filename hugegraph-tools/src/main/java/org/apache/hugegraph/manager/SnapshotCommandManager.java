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
import java.io.InterruptedIOException;
import java.net.SocketTimeoutException;
import java.nio.file.AtomicMoveNotSupportedException;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.nio.file.StandardCopyOption;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.UUID;
import java.util.stream.Collectors;
import java.util.stream.Stream;

import org.apache.commons.io.FileUtils;
import org.apache.hugegraph.base.Printer;
import org.apache.hugegraph.base.ToolClient;
import org.apache.hugegraph.base.ToolManager;
import org.apache.hugegraph.exception.ToolsException;
import org.apache.hugegraph.snapshot.SnapshotDirectoryLock;

abstract class SnapshotCommandManager extends ToolManager {

    protected SnapshotCommandManager(ToolClient.ConnectionInfo info,
                                     String type) {
        super(info, type);
    }

    protected SnapshotCommandManager(ToolClient client, String type) {
        super(client, type);
    }

    protected static Path repositoryDirectory(String value) {
        if (value == null || value.trim().isEmpty()) {
            throw new ToolsException(
                    "The --directory option must not be blank");
        }
        return Paths.get(value).toAbsolutePath().normalize();
    }

    protected void ensureRocksDb(String graph) {
        Map<String, String> info = this.client.graphs().getGraph(graph);
        String backend = info == null ? null : info.get("backend");
        if (backend == null || !"rocksdb".equalsIgnoreCase(backend)) {
            throw new ToolsException(
                    "Snapshot commands only support RocksDB graphs, " +
                    "but graph '%s' uses backend '%s'", graph, backend);
        }
    }

    protected void ensureSnapshotSupport() {
        this.client.graphs().checkSnapshotSupport();
    }

    protected static boolean isSnapshotTimeout(Throwable failure) {
        for (Throwable cause = failure; cause != null;
             cause = cause.getCause()) {
            if (cause instanceof SocketTimeoutException) {
                return true;
            }
            if (cause instanceof InterruptedIOException &&
                cause.getMessage() != null &&
                cause.getMessage().toLowerCase(Locale.ROOT)
                     .contains("timeout")) {
                return true;
            }
        }
        return false;
    }

    /**
     * The REST transport may throw a checked timeout without declaring it, so
     * callers route snapshot API calls through this method. A timeout does not
     * cancel the Server's synchronous create/resume work.
     */
    protected static RuntimeException snapshotRequestFailure(String action,
                                                              Throwable failure) {
        if (isSnapshotTimeout(failure)) {
            return new ToolsException(
                    "Snapshot %s request timed out. The Server may still be " +
                    "processing it; inspect the Server state before " +
                    "retrying, and do not delete its checkpoint while the " +
                    "operation is pending. Cause: %s",
                    failure, action, failure.getMessage());
        }
        if (failure instanceof RuntimeException) {
            return (RuntimeException) failure;
        }
        return new ToolsException(
                "Snapshot %s request failed: %s", failure,
                action, failure.getMessage());
    }

    /**
     * The Server API does not return its checkpoint path yet. The caller must
     * supply the graph checkpoint directory, and we only accept the Server's
     * {@code snapshot_*} naming convention to avoid deleting live DB files by
     * an accidental path argument.
     */
    protected static Path checkpointDirectory(String value) {
        if (value == null || value.trim().isEmpty()) {
            throw new ToolsException(
                    "The --snapshot-dir option is required for snapshot " +
                    "backup and restore");
        }
        Path directory = Paths.get(value).toAbsolutePath().normalize();
        Path name = directory.getFileName();
        if (directory.getParent() == null || name == null ||
            !name.toString().startsWith("snapshot_")) {
            throw new ToolsException(
                    "Invalid --snapshot-dir '%s': expected the Server graph " +
                    "checkpoint directory whose name starts with 'snapshot_'",
                    value);
        }
        return directory;
    }

    protected static SnapshotDirectoryLock lockCheckpointDirectory(
            Path directory) {
        try {
            return new SnapshotDirectoryLock(directory);
        } catch (IOException e) {
            throw new ToolsException(
                    "Failed to lock Server checkpoint directory '%s': %s",
                    directory, e.getMessage());
        }
    }

    protected static void cleanupStaleRestoreStaging(Path snapshotDir) {
        Path parent = snapshotDir.getParent();
        if (parent == null) {
            return;
        }
        String prefix = snapshotDir.getFileName() + ".restore-";
        List<Path> stale;
        try (Stream<Path> stream = Files.list(parent)) {
            stale = stream.filter(path -> Files.isDirectory(
                                      path, LinkOption.NOFOLLOW_LINKS))
                          .filter(path -> isRestoreStaging(path, prefix))
                          .collect(Collectors.toList());
        } catch (IOException e) {
            Printer.print("Warning: failed to scan restore staging " +
                          "directories in '%s': %s", parent, e.getMessage());
            return;
        }
        for (Path path : stale) {
            cleanupQuietly(path, "stale restore staging directory");
        }
    }

    private static boolean isRestoreStaging(Path path, String prefix) {
        String name = path.getFileName().toString();
        if (!name.startsWith(prefix)) {
            return false;
        }
        String suffix = name.substring(prefix.length());
        try {
            return UUID.fromString(suffix).toString().equals(suffix);
        } catch (IllegalArgumentException e) {
            return false;
        }
    }

    protected static void ensureDisjoint(Path repositoryRoot,
                                         Path checkpointDirectory) {
        if (repositoryRoot.startsWith(checkpointDirectory) ||
            checkpointDirectory.startsWith(repositoryRoot)) {
            throw new ToolsException(
                    "Backup directory '%s' and Server checkpoint directory " +
                    "'%s' must not overlap",
                    repositoryRoot, checkpointDirectory);
        }
    }

    protected static void moveDirectory(Path source, Path target)
                                        throws IOException {
        try {
            Files.move(source, target, StandardCopyOption.ATOMIC_MOVE);
        } catch (AtomicMoveNotSupportedException e) {
            Files.move(source, target);
        }
    }

    protected static void cleanupQuietly(Path directory, String context) {
        if (directory == null ||
            !Files.exists(directory, LinkOption.NOFOLLOW_LINKS)) {
            return;
        }
        try {
            if (Files.isSymbolicLink(directory)) {
                Files.deleteIfExists(directory);
            } else {
                FileUtils.deleteDirectory(directory.toFile());
            }
        } catch (IOException e) {
            Printer.print("Warning: failed to clean %s at '%s': %s",
                          context, directory, e.getMessage());
        }
    }
}
