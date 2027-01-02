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
import java.nio.channels.FileChannel;
import java.nio.channels.FileLock;
import java.nio.channels.OverlappingFileLockException;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.util.Objects;

import org.apache.hugegraph.exception.ToolsException;

/**
 * Cross-repository lock for one Server checkpoint directory.
 *
 * <p>The repository lock in {@link SnapshotRepository} only serializes one
 * tools backup directory. Two repositories (or a backup and a restore) can
 * still target the same {@code --snapshot-dir}. This lock is placed beside
 * that directory and is held for the entire Server capture or resume
 * operation, including staging and cleanup.
 */
public final class SnapshotDirectoryLock implements AutoCloseable {

    private final Path directory;
    private final Path lockFile;
    private FileChannel channel;
    private FileLock lock;

    public SnapshotDirectoryLock(Path checkpointDirectory)
                                 throws IOException {
        this.directory = Objects.requireNonNull(checkpointDirectory,
                                                "checkpoint directory")
                                 .toAbsolutePath().normalize();
        Path parent = this.directory.getParent();
        Path name = this.directory.getFileName();
        if (parent == null || name == null) {
            throw new IllegalArgumentException(
                    "Checkpoint directory must not be a filesystem root");
        }
        Files.createDirectories(parent);
        this.lockFile = parent.resolve("." + name + ".hg-snapshot.lock");
        if (Files.exists(this.lockFile, LinkOption.NOFOLLOW_LINKS) &&
            !Files.isRegularFile(this.lockFile,
                                 LinkOption.NOFOLLOW_LINKS)) {
            throw new IOException(
                    "Checkpoint lock path is not a regular file: " +
                    this.lockFile);
        }
        FileChannel channel = FileChannel.open(
                this.lockFile, StandardOpenOption.CREATE,
                StandardOpenOption.WRITE);
        FileLock acquired;
        try {
            acquired = channel.tryLock();
        } catch (OverlappingFileLockException e) {
            channel.close();
            throw busy();
        } catch (IOException | RuntimeException e) {
            channel.close();
            throw e;
        }
        if (acquired == null) {
            channel.close();
            throw busy();
        }
        this.channel = channel;
        this.lock = acquired;
    }

    private ToolsException busy() {
        return new ToolsException(
                "Server checkpoint directory is already in use by another " +
                "snapshot command: %s", this.directory);
    }

    @Override
    public void close() throws IOException {
        IOException failure = null;
        if (this.lock != null) {
            try {
                this.lock.release();
            } catch (IOException e) {
                failure = e;
            } finally {
                this.lock = null;
            }
        }
        if (this.channel != null) {
            try {
                this.channel.close();
            } catch (IOException e) {
                if (failure == null) {
                    failure = e;
                } else {
                    failure.addSuppressed(e);
                }
            } finally {
                this.channel = null;
            }
        }
        if (failure != null) {
            throw failure;
        }
    }
}
