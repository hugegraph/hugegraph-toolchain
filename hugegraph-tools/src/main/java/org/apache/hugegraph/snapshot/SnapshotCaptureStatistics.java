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

/**
 * Logical I/O counters for the most recent backup. They count bytes read or
 * written by this repository implementation, not operating-system cache
 * effects or physical disk traffic.
 */
public final class SnapshotCaptureStatistics {

    private final long sourceReadBytes;
    private final long repositoryReadBytes;
    private final long objectWriteBytes;
    private final int reusedFileCount;
    private final long reusedBytes;

    SnapshotCaptureStatistics(long sourceReadBytes,
                              long repositoryReadBytes,
                              long objectWriteBytes,
                              int reusedFileCount,
                              long reusedBytes) {
        this.sourceReadBytes = sourceReadBytes;
        this.repositoryReadBytes = repositoryReadBytes;
        this.objectWriteBytes = objectWriteBytes;
        this.reusedFileCount = reusedFileCount;
        this.reusedBytes = reusedBytes;
    }

    public long sourceReadBytes() {
        return this.sourceReadBytes;
    }

    public long repositoryReadBytes() {
        return this.repositoryReadBytes;
    }

    public long objectWriteBytes() {
        return this.objectWriteBytes;
    }

    public int reusedFileCount() {
        return this.reusedFileCount;
    }

    public long reusedBytes() {
        return this.reusedBytes;
    }
}
