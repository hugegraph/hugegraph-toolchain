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

import java.io.File;
import java.net.URISyntaxException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.Locale;
import java.util.concurrent.TimeUnit;

import org.apache.hugegraph.exception.ToolsException;
import org.apache.hugegraph.testutil.Assert;
import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;

public class SnapshotDirectoryLockTest {

    @Rule
    public TemporaryFolder temporary = new TemporaryFolder();

    @Test
    public void testSecondLockInSameJvmIsRejected() throws Exception {
        Path checkpoint = this.temporary.getRoot().toPath()
                                        .resolve("snapshot_data");
        try (SnapshotDirectoryLock first =
                     new SnapshotDirectoryLock(checkpoint)) {
            Assert.assertThrows(ToolsException.class, () -> {
                try (SnapshotDirectoryLock ignored =
                             new SnapshotDirectoryLock(checkpoint)) {
                    Assert.fail("The checkpoint directory should be locked");
                }
            });
        }
        try (SnapshotDirectoryLock ignored =
                     new SnapshotDirectoryLock(checkpoint)) {
            Assert.assertTrue(Files.isDirectory(checkpoint.getParent()));
        }
    }

    @Test
    public void testSecondLockFromAnotherProcessIsRejected()
                                                           throws Exception {
        Path checkpoint = this.temporary.getRoot().toPath()
                                        .resolve("snapshot_data");
        Path ready = this.temporary.getRoot().toPath().resolve("lock-ready");
        Path release = this.temporary.getRoot().toPath()
                                      .resolve("lock-release");
        Path log = this.temporary.newFile("lock-holder.log").toPath();
        Path java = this.javaExecutable();
        String classpath = this.codeLocation(SnapshotDirectoryLock.class) +
                           File.pathSeparator +
                           this.codeLocation(
                                   SnapshotDirectoryLockHolder.class);
        Process process = new ProcessBuilder(
                java.toString(), "-cp", classpath,
                SnapshotDirectoryLockHolder.class.getName(),
                checkpoint.toString(), ready.toString(),
                release.toString())
                .redirectErrorStream(true)
                .redirectOutput(log.toFile())
                .start();
        try {
            long deadline = System.nanoTime() +
                            TimeUnit.SECONDS.toNanos(30);
            while (!Files.exists(ready) && process.isAlive() &&
                   System.nanoTime() < deadline) {
                Thread.sleep(25);
            }
            if (!Files.exists(ready)) {
                Assert.fail("Lock holder failed to start: " +
                            Files.readString(log));
            }
            Assert.assertThrows(ToolsException.class, () -> {
                try (SnapshotDirectoryLock ignored =
                             new SnapshotDirectoryLock(checkpoint)) {
                    Assert.fail("The checkpoint directory should be locked");
                }
            });

            Files.write(release, new byte[]{1});
            Assert.assertTrue("Lock holder did not exit",
                              process.waitFor(20, TimeUnit.SECONDS));
            Assert.assertEquals(0, process.exitValue());
            try (SnapshotDirectoryLock ignored =
                         new SnapshotDirectoryLock(checkpoint)) {
                Assert.assertTrue(Files.isDirectory(checkpoint.getParent()));
            }
        } finally {
            if (process.isAlive()) {
                process.destroyForcibly();
            }
        }
    }

    private Path javaExecutable() {
        String executable = System.getProperty("os.name")
                                  .toLowerCase(Locale.ROOT)
                                  .contains("win") ? "java.exe" : "java";
        return Paths.get(System.getProperty("java.home"), "bin", executable);
    }

    private String codeLocation(Class<?> type) throws URISyntaxException {
        return Paths.get(type.getProtectionDomain().getCodeSource()
                             .getLocation().toURI()).toString();
    }
}
