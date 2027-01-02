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

package org.apache.hugegraph.snapshot.hstore;

import java.io.IOException;
import java.nio.channels.FileChannel;
import java.nio.channels.FileLock;
import java.nio.channels.OverlappingFileLockException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.nio.file.StandardOpenOption;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;

/**
 * Serializes maintenance operations for one set of HStore data directories.
 *
 * <p>This lock is independent of the snapshot repository, so backup and
 * restore runs using different repositories still cannot stop, copy or swap
 * the same cluster concurrently.
 */
final class HstoreClusterLock implements AutoCloseable {

    private final Path lockFile;
    private final String cluster;
    private FileChannel channel;
    private FileLock lock;

    HstoreClusterLock(List<HstoreClusterNode> nodes) throws IOException {
        List<Path> directories = new ArrayList<>();
        for (HstoreClusterNode node : nodes) {
            directories.add(HstorePaths.canonicalize(
                    node.dataDirectory()));
        }
        Collections.sort(directories);
        this.cluster = directories.toString();
        Path commonParent = commonParent(directories);
        String hash = hash(directories);
        Path lockDirectory;
        if (commonParent != null &&
            commonParent.getParent() != null &&
            !directories.contains(commonParent)) {
            lockDirectory = commonParent;
        } else {
            lockDirectory = Paths.get(
                    System.getProperty("java.io.tmpdir"),
                    "hugegraph-hstore-poc-locks");
        }
        Files.createDirectories(lockDirectory);
        this.lockFile = lockDirectory.resolve(
                ".hstore-poc-" + hash + ".lock");
        if (Files.exists(this.lockFile, LinkOption.NOFOLLOW_LINKS) &&
            !Files.isRegularFile(this.lockFile,
                                 LinkOption.NOFOLLOW_LINKS)) {
            throw new IOException(
                    "HStore cluster lock path is not a regular file: " +
                    this.lockFile);
        }
        FileChannel opened = FileChannel.open(
                this.lockFile, StandardOpenOption.CREATE,
                StandardOpenOption.WRITE);
        FileLock acquired;
        try {
            acquired = opened.tryLock();
        } catch (OverlappingFileLockException e) {
            opened.close();
            throw busy();
        } catch (IOException | RuntimeException e) {
            opened.close();
            throw e;
        }
        if (acquired == null) {
            opened.close();
            throw busy();
        }
        this.channel = opened;
        this.lock = acquired;
    }

    private IOException busy() {
        return new IOException(
                "HStore cluster is already used by another cold-snapshot " +
                "operation: " + this.cluster);
    }

    private static Path commonParent(List<Path> directories) {
        Path common = directories.get(0);
        for (Path directory : directories) {
            while (common != null && !directory.startsWith(common)) {
                common = common.getParent();
            }
            if (common == null) {
                return null;
            }
        }
        return common;
    }

    private static String hash(List<Path> directories) {
        MessageDigest digest;
        try {
            digest = MessageDigest.getInstance("SHA-256");
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException("SHA-256 is not available", e);
        }
        for (Path directory : directories) {
            digest.update(directory.toString().getBytes(
                    StandardCharsets.UTF_8));
            digest.update((byte) 0);
        }
        StringBuilder builder = new StringBuilder();
        for (byte value : digest.digest()) {
            builder.append(String.format("%02x", value & 0xff));
        }
        return builder.toString();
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
