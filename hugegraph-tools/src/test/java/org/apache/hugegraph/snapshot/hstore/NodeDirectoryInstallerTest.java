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
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.PosixFileAttributes;
import java.nio.file.attribute.PosixFilePermission;
import java.nio.file.attribute.PosixFilePermissions;
import java.nio.file.attribute.UserPrincipal;
import java.nio.file.attribute.UserPrincipalLookupService;
import java.util.List;
import java.util.Set;
import java.util.stream.Collectors;
import java.util.stream.Stream;

import org.apache.hugegraph.testutil.Assert;
import org.junit.Assume;
import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;

public class NodeDirectoryInstallerTest {

    @Rule
    public TemporaryFolder temporary = new TemporaryFolder();

    @Test
    public void testCommitThenRollbackRestoresOriginalNodes()
                                                           throws Exception {
        Path parent = this.temporary.newFolder("nodes").toPath();
        Path live0 = parent.resolve("node0");
        Path live1 = parent.resolve("node1");
        Path staged0 = this.temporary.newFolder("staged0").toPath();
        Path staged1 = this.temporary.newFolder("staged1").toPath();
        this.write(live0, "value.txt", "old-0");
        this.write(live1, "value.txt", "old-1");
        this.write(staged0, "value.txt", "new-0");
        this.write(staged1, "value.txt", "new-1");

        try (NodeDirectoryInstaller installer =
                     new NodeDirectoryInstaller()) {
            installer.prepare(staged0, live0);
            installer.prepare(staged1, live1);
            Assert.assertEquals("old-0",
                                Files.readString(live0.resolve("value.txt")));

            installer.commit();

            Assert.assertEquals("new-0",
                                Files.readString(live0.resolve("value.txt")));
            Assert.assertEquals("new-1",
                                Files.readString(live1.resolve("value.txt")));

            installer.rollback();

            Assert.assertEquals("old-0",
                                Files.readString(live0.resolve("value.txt")));
            Assert.assertEquals("old-1",
                                Files.readString(live1.resolve("value.txt")));
            Assert.assertEquals(2, this.hiddenChildren(parent).size());
        }
        Assert.assertTrue(this.hiddenChildren(parent).isEmpty());
    }

    @Test
    public void testFinishRemovesPreviousDirectories() throws Exception {
        Path parent = this.temporary.newFolder("finish-nodes").toPath();
        Path live = parent.resolve("node0");
        Path staged = this.temporary.newFolder("finish-staged").toPath();
        this.write(live, "value.txt", "old");
        this.write(staged, "value.txt", "new");

        try (NodeDirectoryInstaller installer =
                     new NodeDirectoryInstaller()) {
            installer.prepare(staged, live);
            installer.commit();
            installer.finish();

            Assert.assertTrue(this.hiddenChildren(parent).isEmpty());
            Assert.assertEquals("new",
                                Files.readString(live.resolve("value.txt")));
        }
    }

    @Test
    public void testRejectsMissingLiveAndEmptyStagedDirectories()
                                                               throws Exception {
        Path parent = this.temporary.newFolder("invalid-nodes").toPath();
        Path live = parent.resolve("node0");
        Path staged = this.temporary.newFolder("invalid-staged").toPath();
        this.write(live, "value.txt", "old");

        try (NodeDirectoryInstaller installer =
                     new NodeDirectoryInstaller()) {
            Assert.assertThrows(IOException.class,
                                () -> installer.prepare(staged, live));
            Assert.assertThrows(IOException.class,
                                () -> installer.prepare(
                                        staged, parent.resolve("missing")));
        }
    }

    @Test
    public void testPreservesPosixDirectoryPermissionsAndOwnership()
                                                                  throws Exception {
        Assume.assumeTrue(
                "POSIX file attributes are required",
                java.nio.file.FileSystems.getDefault()
                              .supportedFileAttributeViews().contains("posix"));
        Path parent = this.temporary.newFolder("posix-nodes").toPath();
        Path live = parent.resolve("node0");
        Path nested = live.resolve("nested");
        Path staged = this.temporary.newFolder("posix-staged").toPath();
        this.write(live, "value.txt", "old");
        this.write(live.resolve("nested"), "data.txt", "old-nested");
        this.write(staged, "value.txt", "new");
        this.write(staged.resolve("nested"), "data.txt", "new-nested");
        this.write(staged, "new.txt", "new-only");
        this.write(staged.resolve("new-dir"), "data.txt", "new-only-dir");
        Set<PosixFilePermission> rootPermissions =
                PosixFilePermissions.fromString("rwxrwxrwx");
        Set<PosixFilePermission> nestedPermissions =
                PosixFilePermissions.fromString("rwx--x---");
        Set<PosixFilePermission> filePermissions =
                PosixFilePermissions.fromString("rw-------");
        Files.setPosixFilePermissions(live, rootPermissions);
        Files.setPosixFilePermissions(nested, nestedPermissions);
        Files.setPosixFilePermissions(live.resolve("value.txt"),
                                      filePermissions);
        UserPrincipal owner = Files.getOwner(live);
        PosixFileAttributes liveAttrs = Files.readAttributes(
                live, PosixFileAttributes.class);
        UserPrincipal group = liveAttrs.group();

        try (NodeDirectoryInstaller installer =
                     new NodeDirectoryInstaller()) {
            installer.prepare(staged, live);
            installer.commit();

            Assert.assertEquals(rootPermissions,
                                Files.getPosixFilePermissions(live));
            Assert.assertEquals(nestedPermissions,
                                Files.getPosixFilePermissions(nested));
            Assert.assertEquals(filePermissions,
                                Files.getPosixFilePermissions(
                                        live.resolve("value.txt")));
            Assert.assertEquals(
                    PosixFilePermissions.fromString("rw-r--r--"),
                    Files.getPosixFilePermissions(live.resolve("new.txt")));
            Assert.assertEquals(
                    PosixFilePermissions.fromString("rwxr-xr-x"),
                    Files.getPosixFilePermissions(live.resolve("new-dir")));
            Assert.assertEquals(
                    PosixFilePermissions.fromString("rw-r--r--"),
                    Files.getPosixFilePermissions(
                            live.resolve("new-dir/data.txt")));
            Assert.assertEquals(owner, Files.getOwner(live));
            Assert.assertEquals(group, Files.readAttributes(
                    live, PosixFileAttributes.class).group());
            Assert.assertEquals(owner, Files.getOwner(nested));
            Assert.assertEquals(group, Files.readAttributes(
                    nested, PosixFileAttributes.class).group());
        }
    }

    @Test
    public void testPreservesDifferentPosixOwnerWhenPermitted()
                                                              throws Exception {
        Assume.assumeTrue(
                "POSIX file attributes are required",
                java.nio.file.FileSystems.getDefault()
                              .supportedFileAttributeViews().contains("posix"));
        Path parent = this.temporary.newFolder("posix-owner-nodes").toPath();
        Path live = parent.resolve("node0");
        Path staged = this.temporary.newFolder("posix-owner-staged").toPath();
        this.write(live, "value.txt", "old");
        this.write(staged, "value.txt", "new");
        UserPrincipalLookupService lookup = live.getFileSystem()
                                                .getUserPrincipalLookupService();
        UserPrincipal other;
        try {
            other = lookup.lookupPrincipalByName("nobody");
            Files.setOwner(live, other);
            Files.setOwner(live.resolve("value.txt"), other);
        } catch (Exception e) {
            Assume.assumeTrue(
                    "Changing file ownership requires a privileged POSIX " +
                    "user and a 'nobody' principal", false);
            return;
        }

        try (NodeDirectoryInstaller installer =
                     new NodeDirectoryInstaller()) {
            installer.prepare(staged, live);
            installer.commit();

            Assert.assertEquals(other, Files.getOwner(live));
            Assert.assertEquals(other,
                                Files.getOwner(live.resolve("value.txt")));
        }
    }

    private void write(Path directory, String name, String value)
                                                throws IOException {
        Files.createDirectories(directory);
        Files.writeString(directory.resolve(name), value,
                          StandardCharsets.UTF_8);
    }

    private List<Path> hiddenChildren(Path parent) throws IOException {
        try (Stream<Path> stream = Files.list(parent)) {
            return stream.filter(path -> path.getFileName().toString()
                                             .startsWith("."))
                         .collect(Collectors.toList());
        }
    }
}
