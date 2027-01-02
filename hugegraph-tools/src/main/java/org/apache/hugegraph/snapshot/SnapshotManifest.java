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

import java.util.ArrayList;
import java.util.List;

/**
 * A self-contained description of the checkpoint state at one backup point.
 * Every manifest lists all files needed to restore that point; incremental
 * backups only avoid storing object contents that already exist in the
 * content-addressed object store.
 */
public class SnapshotManifest {

    private int formatVersion;
    private String graph;
    private long version;
    private String backupId;
    private String mode;
    private Long parentVersion;
    private String createdAt;
    private int fileCount;
    private long totalBytes;
    private int addedFileCount;
    private long addedBytes;
    private int deletedFileCount;
    private List<SnapshotFileEntry> files = new ArrayList<>();

    public int getFormatVersion() {
        return this.formatVersion;
    }

    public void setFormatVersion(int formatVersion) {
        this.formatVersion = formatVersion;
    }

    public String getGraph() {
        return this.graph;
    }

    public void setGraph(String graph) {
        this.graph = graph;
    }

    public long getVersion() {
        return this.version;
    }

    public void setVersion(long version) {
        this.version = version;
    }

    public String getBackupId() {
        return this.backupId;
    }

    public void setBackupId(String backupId) {
        this.backupId = backupId;
    }

    public String getMode() {
        return this.mode;
    }

    public void setMode(String mode) {
        this.mode = mode;
    }

    public Long getParentVersion() {
        return this.parentVersion;
    }

    public void setParentVersion(Long parentVersion) {
        this.parentVersion = parentVersion;
    }

    public String getCreatedAt() {
        return this.createdAt;
    }

    public void setCreatedAt(String createdAt) {
        this.createdAt = createdAt;
    }

    public int getFileCount() {
        return this.fileCount;
    }

    public void setFileCount(int fileCount) {
        this.fileCount = fileCount;
    }

    public long getTotalBytes() {
        return this.totalBytes;
    }

    public void setTotalBytes(long totalBytes) {
        this.totalBytes = totalBytes;
    }

    public int getAddedFileCount() {
        return this.addedFileCount;
    }

    public void setAddedFileCount(int addedFileCount) {
        this.addedFileCount = addedFileCount;
    }

    public long getAddedBytes() {
        return this.addedBytes;
    }

    public void setAddedBytes(long addedBytes) {
        this.addedBytes = addedBytes;
    }

    public int getDeletedFileCount() {
        return this.deletedFileCount;
    }

    public void setDeletedFileCount(int deletedFileCount) {
        this.deletedFileCount = deletedFileCount;
    }

    public List<SnapshotFileEntry> getFiles() {
        return this.files;
    }

    public void setFiles(List<SnapshotFileEntry> files) {
        this.files = files;
    }
}
