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
 * One physical file in the complete state represented by a snapshot manifest.
 * The object store stores the file content under its SHA-256 digest.
 */
public class SnapshotFileEntry {

    private String path;
    private long size;
    private String sha256;
    private long lastModifiedNanos;
    private String fileKey;
    private String immutableIdentity;

    public SnapshotFileEntry() {
    }

    public SnapshotFileEntry(String path, long size, String sha256,
                             long lastModifiedNanos, String fileKey) {
        this(path, size, sha256, lastModifiedNanos, fileKey, null);
    }

    public SnapshotFileEntry(String path, long size, String sha256,
                             long lastModifiedNanos, String fileKey,
                             String immutableIdentity) {
        this.path = path;
        this.size = size;
        this.sha256 = sha256;
        this.lastModifiedNanos = lastModifiedNanos;
        this.fileKey = fileKey;
        this.immutableIdentity = immutableIdentity;
    }

    public String getPath() {
        return this.path;
    }

    public void setPath(String path) {
        this.path = path;
    }

    public long getSize() {
        return this.size;
    }

    public void setSize(long size) {
        this.size = size;
    }

    public String getSha256() {
        return this.sha256;
    }

    public void setSha256(String sha256) {
        this.sha256 = sha256;
    }

    public long getLastModifiedNanos() {
        return this.lastModifiedNanos;
    }

    public void setLastModifiedNanos(long lastModifiedNanos) {
        this.lastModifiedNanos = lastModifiedNanos;
    }

    public String getFileKey() {
        return this.fileKey;
    }

    public void setFileKey(String fileKey) {
        this.fileKey = fileKey;
    }

    /**
     * A source-provided identity for files that are immutable for the
     * lifetime of their producer, or {@code null} when this file must be
     * read again. Only SST files with a resolvable RocksDB identity and a
     * stable filesystem key currently receive this value.
     */
    public String getImmutableIdentity() {
        return this.immutableIdentity;
    }

    public void setImmutableIdentity(String immutableIdentity) {
        this.immutableIdentity = immutableIdentity;
    }
}
