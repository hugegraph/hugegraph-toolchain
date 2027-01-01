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

import org.apache.hugegraph.testutil.Assert;
import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;

public class FileTreeTest {

    @Rule
    public TemporaryFolder temporary = new TemporaryFolder();

    @Test
    public void testCopiesNestedTreeAndRejectsExistingTarget()
                                                            throws Exception {
        Path source = this.temporary.newFolder("source").toPath();
        Files.createDirectories(source.resolve("nested"));
        Files.writeString(source.resolve("nested/file.txt"), "payload",
                          StandardCharsets.UTF_8);
        Path target = this.temporary.getRoot().toPath()
                                   .resolve("copied");

        long bytes = FileTree.copyDirectory(source, target);

        Assert.assertEquals(7L, bytes);
        Assert.assertEquals("payload",
                            Files.readString(target.resolve(
                                    "nested/file.txt")));
        Assert.assertThrows(IOException.class,
                            () -> FileTree.copyDirectory(source, target));
    }

    @Test
    public void testRegistryChecksAndDeleteTree() throws Exception {
        Path source = this.temporary.newFolder("tree").toPath();
        Assert.assertFalse(FileTree.hasRegularFiles(source));
        Files.writeString(source.resolve("file.txt"), "x",
                          StandardCharsets.UTF_8);
        Assert.assertTrue(FileTree.hasRegularFiles(source));

        FileTree.deleteRecursively(source);

        Assert.assertFalse(Files.exists(source));
        FileTree.deleteRecursivelyQuietly(source);
    }
}
