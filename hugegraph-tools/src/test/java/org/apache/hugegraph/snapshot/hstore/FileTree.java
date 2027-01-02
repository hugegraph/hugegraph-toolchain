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
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.NoSuchFileException;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.nio.file.attribute.BasicFileAttributes;
import java.nio.file.attribute.PosixFileAttributeView;
import java.nio.file.attribute.PosixFileAttributes;
import java.nio.file.attribute.PosixFilePermission;
import java.util.Comparator;
import java.util.EnumSet;
import java.util.List;
import java.util.Set;
import java.util.stream.Collectors;
import java.util.stream.Stream;

import org.apache.hugegraph.util.E;

final class FileTree {

    private FileTree() {
    }

    static long copyDirectory(Path source, Path target) throws IOException {
        E.checkNotNull(source, "source");
        E.checkNotNull(target, "target");
        Path sourceDir = source.toAbsolutePath().normalize();
        Path targetDir = target.toAbsolutePath().normalize();
        requireDirectory(sourceDir);
        if (Files.exists(targetDir, LinkOption.NOFOLLOW_LINKS)) {
            throw new IOException(
                    "Copy target already exists: " + targetDir);
        }
        Files.createDirectories(targetDir);
        Stats stats = new Stats();
        try {
            List<Path> paths;
            try (Stream<Path> stream = Files.walk(sourceDir)) {
                paths = stream.sorted().collect(Collectors.toList());
            }
            for (Path path : paths) {
                if (path.equals(sourceDir)) {
                    continue;
                }
                BasicFileAttributes attrs = Files.readAttributes(
                        path, BasicFileAttributes.class,
                        LinkOption.NOFOLLOW_LINKS);
                Path destination = targetDir.resolve(
                        sourceDir.relativize(path).toString());
                if (attrs.isSymbolicLink()) {
                    throw new IOException(
                            "Copy source contains a symbolic link: " + path);
                } else if (attrs.isDirectory()) {
                    Files.createDirectories(destination);
                } else if (attrs.isRegularFile()) {
                    Files.copy(path, destination,
                               StandardCopyOption.COPY_ATTRIBUTES);
                    stats.files++;
                    stats.bytes += attrs.size();
                } else {
                    throw new IOException(
                            "Copy source contains a non-regular file: " +
                            path);
                }
            }
            Stats copied = stats(targetDir);
            if (stats.files != copied.files ||
                stats.bytes != copied.bytes) {
                throw new IOException(
                        "Copied directory does not match its source: " +
                        sourceDir);
            }
            return stats.bytes;
        } catch (IOException | RuntimeException e) {
            deleteRecursivelyQuietly(targetDir);
            throw e;
        }
    }

    static boolean hasRegularFiles(Path directory) throws IOException {
        E.checkNotNull(directory, "directory");
        Path dir = directory.toAbsolutePath().normalize();
        requireDirectory(dir);
        try (Stream<Path> stream = Files.walk(dir)) {
            return stream.anyMatch(path -> {
                try {
                    BasicFileAttributes attrs = Files.readAttributes(
                            path, BasicFileAttributes.class,
                            LinkOption.NOFOLLOW_LINKS);
                    if (attrs.isSymbolicLink()) {
                        throw new IOException(
                                "Directory contains a symbolic link: " + path);
                    }
                    return attrs.isRegularFile();
                } catch (IOException e) {
                    throw new DirectoryScanException(e);
                }
            });
        } catch (DirectoryScanException e) {
            throw e.cause;
        }
    }

    /**
     * Apply the live node tree's POSIX ownership and permission policy to a
     * replacement tree before it is swapped into place. Existing paths keep
     * their live owner/group/mode; new paths inherit the live node root's
     * owner/group and a writable equivalent. Non-POSIX file systems are left
     * untouched.
     */
    static void applyPosixMetadata(Path liveDirectory, Path replacement)
                                                               throws IOException {
        Path live = liveDirectory.toAbsolutePath().normalize();
        Path target = replacement.toAbsolutePath().normalize();
        PosixFileAttributeView liveView = Files.getFileAttributeView(
                live, PosixFileAttributeView.class,
                LinkOption.NOFOLLOW_LINKS);
        if (liveView == null) {
            return;
        }
        PosixFileAttributes root = liveView.readAttributes();
        List<Path> targetPaths;
        try (Stream<Path> stream = Files.walk(target)) {
            targetPaths = stream.sorted().collect(Collectors.toList());
        }
        for (Path path : targetPaths) {
            BasicFileAttributes targetAttrs = Files.readAttributes(
                    path, BasicFileAttributes.class,
                    LinkOption.NOFOLLOW_LINKS);
            if (targetAttrs.isSymbolicLink()) {
                throw new IOException(
                        "Restore target contains a symbolic link: " + path);
            }
            Path relative = target.relativize(path);
            Path livePath = relative.toString().isEmpty() ?
                            live : live.resolve(relative.toString());
            PosixFileAttributes desired = root;
            boolean matchedLive = relative.toString().isEmpty();
            if (!relative.toString().isEmpty()) {
                try {
                    PosixFileAttributes liveAttrs = Files.readAttributes(
                            livePath, PosixFileAttributes.class,
                            LinkOption.NOFOLLOW_LINKS);
                    if (!liveAttrs.isSymbolicLink() &&
                        liveAttrs.isDirectory() ==
                        targetAttrs.isDirectory() &&
                        liveAttrs.isRegularFile() ==
                        targetAttrs.isRegularFile()) {
                        desired = liveAttrs;
                        matchedLive = true;
                    }
                } catch (NoSuchFileException e) {
                    // RocksDB background cleanup can remove a file while the
                    // cluster is still running. Treat it as a path that is
                    // absent from the current live tree.
                }
            }
            PosixFileAttributeView targetView = Files.getFileAttributeView(
                    path, PosixFileAttributeView.class,
                    LinkOption.NOFOLLOW_LINKS);
            if (targetView == null) {
                throw new IOException(
                        "POSIX attributes are not available for " + path);
            }
            targetView.setOwner(desired.owner());
            targetView.setGroup(desired.group());
            Set<PosixFilePermission> permissions =
                    EnumSet.noneOf(PosixFilePermission.class);
            if (matchedLive) {
                permissions.addAll(desired.permissions());
            } else {
                permissions.addAll(permissionsForNewPath(
                        desired.permissions(), targetAttrs.isDirectory()));
            }
            targetView.setPermissions(permissions);
        }
    }

    private static Set<PosixFilePermission> permissionsForNewPath(
            Set<PosixFilePermission> directoryPermissions,
            boolean directory) {
        Set<PosixFilePermission> permissions =
                EnumSet.noneOf(PosixFilePermission.class);
        permissions.addAll(directoryPermissions);
        permissions.remove(PosixFilePermission.GROUP_WRITE);
        permissions.remove(PosixFilePermission.OTHERS_WRITE);
        if (directory) {
            permissions.add(PosixFilePermission.OWNER_READ);
            permissions.add(PosixFilePermission.OWNER_WRITE);
            permissions.add(PosixFilePermission.OWNER_EXECUTE);
        } else {
            permissions.remove(PosixFilePermission.OWNER_EXECUTE);
            permissions.remove(PosixFilePermission.GROUP_EXECUTE);
            permissions.remove(PosixFilePermission.OTHERS_EXECUTE);
            permissions.add(PosixFilePermission.OWNER_READ);
            permissions.add(PosixFilePermission.OWNER_WRITE);
        }
        return permissions;
    }

    static void deleteRecursively(Path root) throws IOException {
        E.checkNotNull(root, "root");
        if (!Files.exists(root, LinkOption.NOFOLLOW_LINKS)) {
            return;
        }
        List<Path> paths;
        try (Stream<Path> stream = Files.walk(root)) {
            paths = stream.sorted(Comparator.reverseOrder())
                          .collect(Collectors.toList());
        }
        for (Path path : paths) {
            Files.deleteIfExists(path);
        }
    }

    static void deleteRecursivelyQuietly(Path root) {
        if (root == null) {
            return;
        }
        try {
            deleteRecursively(root);
        } catch (IOException | RuntimeException ignored) {
            // Cleanup must not hide the original operation result.
        }
    }

    private static void requireDirectory(Path directory) throws IOException {
        if (!Files.isDirectory(directory, LinkOption.NOFOLLOW_LINKS) ||
            Files.isSymbolicLink(directory)) {
            throw new IOException(
                    "Directory does not exist or is not a real directory: " +
                    directory);
        }
    }

    private static Stats stats(Path directory) throws IOException {
        Stats stats = new Stats();
        try (Stream<Path> stream = Files.walk(directory)) {
            List<Path> paths = stream.collect(Collectors.toList());
            for (Path path : paths) {
                BasicFileAttributes attrs = Files.readAttributes(
                        path, BasicFileAttributes.class,
                        LinkOption.NOFOLLOW_LINKS);
                if (attrs.isSymbolicLink()) {
                    throw new IOException(
                            "Directory contains a symbolic link: " + path);
                } else if (attrs.isRegularFile()) {
                    stats.files++;
                    stats.bytes += attrs.size();
                } else if (!attrs.isDirectory()) {
                    throw new IOException(
                            "Directory contains a non-regular file: " + path);
                }
            }
        }
        return stats;
    }

    private static final class Stats {

        private long files;
        private long bytes;
    }

    private static final class DirectoryScanException
            extends RuntimeException {

        private final IOException cause;

        private DirectoryScanException(IOException cause) {
            super(cause);
            this.cause = cause;
        }
    }
}
