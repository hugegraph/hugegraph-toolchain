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
import java.nio.file.AtomicMoveNotSupportedException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;

final class NodeDirectoryInstaller implements AutoCloseable {

    private final List<Replacement> replacements = new ArrayList<>();

    void prepare(Path stagedDirectory, Path liveDirectory) throws IOException {
        Path staged = stagedDirectory.toAbsolutePath().normalize();
        Path live = liveDirectory.toAbsolutePath().normalize();
        if (!FileTree.hasRegularFiles(staged)) {
            throw new IOException(
                    "Staged node directory is empty: " + staged);
        }
        if (!FileTree.hasRegularFiles(live)) {
            throw new IOException(
                    "Live node directory is missing or empty: " + live);
        }
        Path parent = live.getParent();
        if (parent == null) {
            throw new IOException(
                    "Live node directory has no parent: " + live);
        }
        String id = UUID.randomUUID().toString();
        Path name = live.getFileName();
        Path replacement = parent.resolve(
                "." + name + ".poc-restore-new-" + id);
        Path previous = parent.resolve(
                "." + name + ".poc-restore-previous-" + id);
        try {
            FileTree.copyDirectory(staged, replacement);
            FileTree.applyPosixMetadata(live, replacement);
        } catch (IOException | RuntimeException e) {
            FileTree.deleteRecursivelyQuietly(replacement);
            throw e;
        }
        this.replacements.add(
                new Replacement(live, previous, replacement));
    }

    void commit() throws IOException {
        if (this.replacements.isEmpty()) {
            throw new IOException("No node directories were prepared");
        }
        for (Replacement replacement : this.replacements) {
            move(replacement.live, replacement.previous);
            replacement.liveMoved = true;
            move(replacement.replacement, replacement.live);
            replacement.installed = true;
        }
    }

    void rollback() throws IOException {
        IOException failure = null;
        for (int i = this.replacements.size() - 1; i >= 0; i--) {
            Replacement replacement = this.replacements.get(i);
            if (replacement.installed) {
                try {
                    move(replacement.live, replacement.replacement);
                    replacement.installed = false;
                } catch (IOException | RuntimeException e) {
                    failure = addFailure(failure, e);
                    continue;
                }
            }
            if (replacement.liveMoved) {
                try {
                    move(replacement.previous, replacement.live);
                    replacement.liveMoved = false;
                } catch (IOException | RuntimeException e) {
                    failure = addFailure(failure, e);
                }
            }
        }
        if (failure != null) {
            throw failure;
        }
    }

    void finish() {
        for (Replacement replacement : this.replacements) {
            FileTree.deleteRecursivelyQuietly(replacement.previous);
            FileTree.deleteRecursivelyQuietly(replacement.replacement);
        }
    }

    @Override
    public void close() {
        for (Replacement replacement : this.replacements) {
            FileTree.deleteRecursivelyQuietly(replacement.replacement);
        }
    }

    private static void move(Path source, Path target) throws IOException {
        try {
            Files.move(source, target, StandardCopyOption.ATOMIC_MOVE);
        } catch (AtomicMoveNotSupportedException e) {
            Files.move(source, target);
        }
    }

    private static IOException addFailure(IOException accumulated,
                                          Exception next) {
        IOException converted = next instanceof IOException ?
                                (IOException) next :
                                new IOException(next);
        if (accumulated == null) {
            return converted;
        }
        accumulated.addSuppressed(converted);
        return accumulated;
    }

    private static final class Replacement {

        private final Path live;
        private final Path previous;
        private final Path replacement;
        private boolean liveMoved;
        private boolean installed;

        private Replacement(Path live, Path previous, Path replacement) {
            this.live = live;
            this.previous = previous;
            this.replacement = replacement;
        }
    }
}
