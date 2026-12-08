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

public final class IncrementalRunGuard {

    private static final String MARKER_NAME = ".incremental-import-incomplete";

    private final Path marker;

    private IncrementalRunGuard(Path marker) {
        this.marker = marker;
    }

    public static FileLock acquireOwnership(Path directory) throws IOException {
        directory = ensureDirectory(directory);
        Path staging = directory.resolve(LoadProgress.STAGING_DIRECTORY);
        Files.createDirectories(staging);
        if (!LoadProgress.isStagingDirectory(staging)) {
            throw new IOException("Loader checkpoint staging path is not a directory: " + staging);
        }
        Path lockPath = staging.resolve(".loader-progress.lock");
        FileChannel channel = FileChannel.open(lockPath, StandardOpenOption.CREATE, StandardOpenOption.WRITE);
        try {
            // The persistent lock file must keep its inode across runs.
            FileLock lock = channel.tryLock();
            if (lock != null) {
                return lock;
            }
            throw new IOException("Another Loader run is using progress directory " + directory);
        } catch (OverlappingFileLockException e) {
            IOException failure = new IOException("Another Loader run is using progress directory " + directory, e);
            closeFailedOwnership(channel, failure);
            throw failure;
        } catch (IOException | RuntimeException e) {
            closeFailedOwnership(channel, e);
            throw e;
        }
    }

    private static void closeFailedOwnership(FileChannel channel, Exception failure) {
        try {
            channel.close();
        } catch (IOException e) {
            failure.addSuppressed(e);
        }
    }

    public static boolean isMarker(Path path) {
        return MARKER_NAME.equals(path.getFileName().toString());
    }

    public static void requireClear(Path directory) throws IOException {
        Path marker = directory.resolve(MARKER_NAME);
        try {
            Files.readAttributes(marker, BasicFileAttributes.class, LinkOption.NOFOLLOW_LINKS);
        } catch (NoSuchFileException absent) {
            return;
        }
        throw incompleteRun(marker, null);
    }

    public static IncrementalRunGuard begin(Path directory) throws IOException {
        directory = ensureDirectory(directory);
        // Persist a newly created progress directory and verify directory sync before admission.
        forceDirectory(directory.getParent());
        forceDirectory(directory);
        Path marker = directory.resolve(MARKER_NAME);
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
