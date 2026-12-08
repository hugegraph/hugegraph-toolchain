/*
 *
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

package org.apache.hugegraph.service.load;

import java.io.File;
import java.io.IOException;
import java.nio.file.FileVisitResult;
import java.nio.file.Files;
import java.nio.file.NotDirectoryException;
import java.nio.file.Path;
import java.nio.file.SimpleFileVisitor;
import java.nio.file.attribute.BasicFileAttributes;
import java.util.function.Supplier;

import org.apache.commons.io.FileUtils;
import org.apache.hugegraph.common.Constant;
import org.apache.hugegraph.entity.load.LoadTask;

final class LoadTaskArtifacts {

    static final String ROOT_DIRECTORY = "load-task-mappings";

    private LoadTaskArtifacts() {
    }

    static Path create(String uploadLocation, int jobId, int fileId) throws IOException {
        Path root = root(uploadLocation);
        Files.createDirectories(root);
        if (!root.toRealPath().equals(root)) {
            throw new IOException("Unexpected load task artifact directory");
        }
        return Files.createTempDirectory(root, prefix(jobId, fileId));
    }

    static boolean isReservedSource(Path uploadRoot, Path path) {
        return path.startsWith(uploadRoot.resolve(ROOT_DIRECTORY));
    }

    static boolean isReservedMapping(String uploadLocation, String path) throws IOException {
        File root = new File(uploadLocation);
        File candidate = new File(path);
        return isReservedSource(root.toPath().toAbsolutePath().normalize(),
                                candidate.toPath().toAbsolutePath().normalize()) ||
               isReservedSource(root.getCanonicalFile().toPath(), candidate.getCanonicalFile().toPath());
    }

    static Path ownedDirectory(Supplier<String> uploadLocation, LoadTask task) throws IOException {
        if (task.getOptions() == null || task.getOptions().file == null ||
            task.getJobId() == null || task.getFileId() == null) {
            return null;
        }
        Path mapping = Path.of(task.getOptions().file).normalize();
        Path directory = mapping.getParent();
        if (directory == null || directory.getParent() == null ||
            !Constant.MAPPING_FILE_NAME.equals(mapping.getFileName().toString()) ||
            !directory.getFileName().toString().startsWith(prefix(task.getJobId(), task.getFileId())) ||
            !Path.of(ROOT_DIRECTORY).equals(directory.getParent().getFileName())) {
            return null;
        }
        Path root = root(uploadLocation.get());
        if (!directory.getParent().equals(root) || Files.isSymbolicLink(root) ||
            Files.isSymbolicLink(directory) || Files.isSymbolicLink(mapping)) {
            return null;
        }
        return directory;
    }

    static void delete(Path directory) throws IOException {
        FileUtils.deleteDirectory(directory.toFile());
    }

    static void deletePresentDirectory(Path directory) throws IOException {
        // Unlike idempotent deletion, a lost mount or missing root must not count as success.
        Files.walkFileTree(directory, new SimpleFileVisitor<Path>() {
            @Override
            public FileVisitResult visitFile(Path file, BasicFileAttributes attributes) throws IOException {
                if (file.equals(directory)) {
                    throw new NotDirectoryException(directory.toString());
                }
                Files.delete(file);
                return FileVisitResult.CONTINUE;
            }

            @Override
            public FileVisitResult postVisitDirectory(Path path, IOException failure) throws IOException {
                if (failure != null) {
                    throw failure;
                }
                Files.delete(path);
                return FileVisitResult.CONTINUE;
            }
        });
    }

    private static Path root(String uploadLocation) throws IOException {
        return new File(uploadLocation).getCanonicalFile().toPath().resolve(ROOT_DIRECTORY);
    }

    private static String prefix(int jobId, int fileId) {
        return jobId + "-" + fileId + "-";
    }
}
