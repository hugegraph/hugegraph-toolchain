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

import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.concurrent.TimeUnit;

public final class SnapshotDirectoryLockHolder {

    private SnapshotDirectoryLockHolder() {
    }

    public static void main(String[] args) throws Exception {
        Path checkpoint = Paths.get(args[0]);
        Path ready = Paths.get(args[1]);
        Path release = Paths.get(args[2]);
        try (SnapshotDirectoryLock ignored =
                     new SnapshotDirectoryLock(checkpoint)) {
            Files.write(ready, new byte[]{1});
            long deadline = System.nanoTime() +
                            TimeUnit.SECONDS.toNanos(30);
            while (!Files.exists(release)) {
                if (System.nanoTime() > deadline) {
                    throw new IllegalStateException(
                            "Timed out waiting for the release signal");
                }
                Thread.sleep(25);
            }
        }
    }
}
