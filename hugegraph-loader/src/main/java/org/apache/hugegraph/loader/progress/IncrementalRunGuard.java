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

package org.apache.hugegraph.loader.progress;

import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.channels.FileChannel;
import java.nio.channels.FileLock;
import java.nio.channels.OverlappingFileLockException;
import java.nio.file.FileAlreadyExistsException;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.NoSuchFileException;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.nio.file.StandardOpenOption;
import java.nio.file.attribute.BasicFileAttributes;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;

public final class IncrementalRunGuard {

    private static final String MARKER_NAME = ".incremental-import-incomplete";
    private static final String ORDINARY_MARKER = ".incremental-csv-reconciliation";

    private static final Set<Object> OWNED_FILES = ConcurrentHashMap.newKeySet();

    private final Path marker;

    private IncrementalRunGuard(Path marker) {
        this.marker = marker;
    }

    public static Ownership acquireOwnership(Path directory) throws IOException {
        directory = ensureDirectory(directory).toRealPath();
        Path staging = directory.resolve(LoadProgress.STAGING_DIRECTORY);
        Files.createDirectories(staging);
        if (!LoadProgress.isStagingDirectory(staging)) {
            throw new IOException("Loader checkpoint staging path is not a directory: " + staging);
        }
        Path lockPath = staging.resolve(".loader-progress.lock");
        try {
            Files.createFile(lockPath);
        } catch (FileAlreadyExistsException ignored) {
            // Retain the existing file so all contenders lock the same inode.
        }
        BasicFileAttributes attrs = Files.readAttributes(lockPath, BasicFileAttributes.class,
                                                         LinkOption.NOFOLLOW_LINKS);
        if (!attrs.isRegularFile()) {
            throw new IOException("Invalid Loader progress lock file " + lockPath);
        }
        if (attrs.size() != 0) {
            throw new IOException("Loader progress lock file already contains data: " + lockPath);
        }
        Object identity = attrs.fileKey() != null ? attrs.fileKey() : lockPath;
        // On some systems even closing a losing descriptor releases the process's existing OS locks.
        if (!OWNED_FILES.add(identity)) {
            throw busy(directory, null);
        }
        FileChannel channel = null;
        try {
            channel = FileChannel.open(lockPath, StandardOpenOption.WRITE);
            FileLock lock = channel.tryLock();
            if (lock == null) {
                throw busy(directory, null);
            }
            return new Ownership(lock, identity, directory);
        } catch (OverlappingFileLockException e) {
            IOException failure = busy(directory, e);
            closeFailedOwnership(channel, identity, failure);
            throw failure;
        } catch (IOException | RuntimeException | Error e) {
            closeFailedOwnership(channel, identity, e);
            throw e;
        }
    }

    private static IOException busy(Path directory, Throwable failure) {
        return new IOException("Another Loader run is using progress directory " + directory, failure);
    }

    private static void closeFailedOwnership(FileChannel channel, Object identity, Throwable failure) {
        try {
            if (channel != null) {
                channel.close();
            }
        } catch (IOException e) {
            failure.addSuppressed(e);
        } finally {
            OWNED_FILES.remove(identity);
        }
    }

    public static final class Ownership implements AutoCloseable {

        private final FileLock lock;
        private final Object identity;
        private final Path directory;
        private boolean closed;

        private Ownership(FileLock lock, Object identity, Path directory) {
            this.lock = lock;
            this.identity = identity;
            this.directory = directory;
        }

        public Path directory() {
            return this.directory;
        }

        @Override
        public synchronized void close() throws IOException {
            if (this.closed) {
                return;
            }
            try {
                this.lock.channel().close();
            } finally {
                if (!this.lock.channel().isOpen()) {
                    this.closed = true;
                    OWNED_FILES.remove(this.identity);
                }
            }
        }
    }

    public static boolean isMarker(Path path) {
        String name = path.getFileName().toString();
        return MARKER_NAME.equals(name) || ORDINARY_MARKER.equals(name);
    }

    public static void requireClear(Path directory) throws IOException {
        requireClearForCli(directory, false);
    }

    public static boolean requireClearForCli(Path directory, boolean failureMode) throws IOException {
        Path guarded = directory.resolve(MARKER_NAME);
        if (markerExists(guarded)) {
            throw incompleteRun(guarded, null);
        }
        Path ordinary = directory.resolve(ORDINARY_MARKER);
        boolean reconciling = markerExists(ordinary);
        if (reconciling && !failureMode) {
            throw incompleteRun(ordinary, null);
        }
        return reconciling;
    }

    private static boolean markerExists(Path marker) throws IOException {
        try {
            Files.readAttributes(marker, BasicFileAttributes.class, LinkOption.NOFOLLOW_LINKS);
        } catch (NoSuchFileException absent) {
            return false;
        }
        return true;
    }

    public static IncrementalRunGuard begin(Path directory) throws IOException {
        return begin(directory, MARKER_NAME);
    }

    public static IncrementalRunGuard beginOrdinaryCsv(Path directory) throws IOException {
        return begin(directory, ORDINARY_MARKER);
    }

    private static IncrementalRunGuard begin(Path directory, String markerName) throws IOException {
        directory = ensureDirectory(directory);
        // Persist a newly created progress directory and verify directory sync before admission.
        forceDirectory(directory.getParent());
        forceDirectory(directory);
        Path marker = directory.resolve(markerName);
        try {
            Files.createFile(marker);
        } catch (FileAlreadyExistsException conflict) {
            throw incompleteRun(marker, conflict);
        }
        forceDirectory(directory);
        return new IncrementalRunGuard(marker);
    }

    public void complete() throws IOException {
        Files.delete(this.marker);
        forceDirectory(this.marker.getParent());
    }

    static void publish(Path checkpoint, byte[] contents) throws IOException {
        Path directory = checkpoint.toAbsolutePath().getParent();
        Path temporary = LoadProgress.stageCheckpoint(checkpoint, ".checkpoint-");
        try {
            try (FileChannel channel = FileChannel.open(temporary, StandardOpenOption.WRITE)) {
                ByteBuffer buffer = ByteBuffer.wrap(contents);
                while (buffer.hasRemaining()) {
                    channel.write(buffer);
                }
                channel.force(true);
            }
            Files.move(temporary, checkpoint, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING);
            forceDirectory(directory);
        } finally {
            Files.deleteIfExists(temporary);
        }
    }

    private static Path ensureDirectory(Path directory) throws IOException {
        Path absolute = directory.toAbsolutePath();
        return Files.isDirectory(absolute) ? absolute : Files.createDirectories(absolute);
    }

    private static void forceDirectory(Path directory) throws IOException {
        try (FileChannel channel = FileChannel.open(directory, StandardOpenOption.READ)) {
            channel.force(true);
        }
    }

    private static IOException incompleteRun(Path marker, IOException cause) {
        return new IOException(String.format(
                "An incremental import may still be active or may have written records without " +
                "a confirmed checkpoint. " +
                "Stop related imports and reconcile the target before removing '%s'.", marker), cause);
    }
}
