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
import java.nio.channels.FileChannel;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.time.Clock;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.regex.Pattern;

import org.apache.hugegraph.snapshot.SnapshotManifest;
import org.apache.hugegraph.snapshot.SnapshotMode;
import org.apache.hugegraph.snapshot.SnapshotRepository;

import com.fasterxml.jackson.databind.ObjectMapper;

public class HstoreColdSnapshot {

    static final String METADATA_FILE = "cluster.json";
    static final String NODES_DIRECTORY = "nodes";
    static final String WORK_DIRECTORY = "hstore-poc-work";
    static final String ROLLBACK_DIRECTORY = "hstore-poc-rollbacks";

    private static final Pattern SERVICE_PATTERN =
            Pattern.compile("[A-Za-z0-9][A-Za-z0-9._-]*");

    private final HstoreCluster cluster;
    private final Path backupDirectory;
    private final Clock clock;
    private final ObjectMapper mapper = new ObjectMapper();

    public HstoreColdSnapshot(HstoreCluster cluster, Path backupDirectory) {
        this(cluster, backupDirectory, Clock.systemUTC());
    }

    HstoreColdSnapshot(HstoreCluster cluster, Path backupDirectory,
                       Clock clock) {
        this.cluster = cluster;
        this.backupDirectory = backupDirectory.toAbsolutePath().normalize();
        this.clock = clock;
    }

    public SnapshotManifest backup() throws Exception {
        String graph = this.cluster.graph();
        List<HstoreClusterNode> nodes = this.validatedNodes();
        HstoreClusterTopology topology = this.cluster.captureTopology();
        if (topology == null) {
            throw new IOException("Cluster topology capture is empty");
        }
        this.requireDataDirectories(nodes);
        Files.createDirectories(this.backupDirectory);
        Path work = this.backupDirectory.resolve(WORK_DIRECTORY);
        Files.createDirectories(work);
        Path staging = Files.createTempDirectory(
                work, "backup-");
        SnapshotManifest manifest = null;
        Exception failure = null;
        boolean maintenanceAttempted = false;
        try (SnapshotRepository repository =
                     new SnapshotRepository(this.backupDirectory, graph)) {
            repository.lock();
            maintenanceAttempted = true;
            this.cluster.stopAll();
            for (HstoreClusterNode node : nodes) {
                FileTree.copyDirectory(
                        node.dataDirectory(),
                        staging.resolve(NODES_DIRECTORY)
                               .resolve(node.service()));
            }
            this.writeMetadata(staging, graph, nodes, topology);
            manifest = repository.backup(
                    staging, SnapshotMode.FULL, 0, this.clock);
            if (!repository.verify(manifest)) {
                throw new IOException(
                        "Published snapshot could not be verified");
            }
        } catch (Exception e) {
            failure = e;
        }

        Exception restartFailure = null;
        if (maintenanceAttempted) {
            try {
                this.cluster.startAll();
            } catch (Exception e) {
                restartFailure = e;
            }
        }
        FileTree.deleteRecursivelyQuietly(staging);

        if (failure != null) {
            if (restartFailure != null) {
                failure.addSuppressed(restartFailure);
            }
            throw failure;
        }
        if (restartFailure != null) {
            if (manifest != null) {
                throw new IOException(
                        "Snapshot version " + manifest.getVersion() +
                        " was published, but the cluster restart failed",
                        restartFailure);
            }
            throw restartFailure;
        }
        if (manifest == null) {
            throw new IOException("Snapshot backup produced no manifest");
        }
        return manifest;
    }

    private List<HstoreClusterNode> validatedNodes() throws IOException {
        List<HstoreClusterNode> nodes = this.cluster.nodes();
        if (nodes == null) {
            throw new IOException("Cluster has no node inventory");
        }
        Set<String> services = new HashSet<>();
        Set<Path> directories = new HashSet<>();
        int pdCount = 0;
        int storeCount = 0;
        for (HstoreClusterNode node : nodes) {
            if (node == null) {
                throw new IOException("Cluster node inventory contains null");
            }
            if (!SERVICE_PATTERN.matcher(node.service()).matches() ||
                node.service().equals(".") ||
                node.service().equals("..")) {
                throw new IOException(
                        "Unsafe cluster service name: " + node.service());
            }
            if (!services.add(node.service())) {
                throw new IOException(
                        "Duplicate cluster service: " + node.service());
            }
            if (!directories.add(node.dataDirectory())) {
                throw new IOException(
                        "Duplicate data directory for service: " +
                        node.service());
            }
            if ("pd".equals(node.role())) {
                pdCount++;
            } else if ("store".equals(node.role())) {
                storeCount++;
            } else {
                throw new IOException(
                        "Unsupported data node role: " + node.role());
            }
        }
        if (pdCount != 1 || storeCount != 3) {
            throw new IOException(String.format(
                    "HStore cold snapshot requires one PD and three Stores, " +
                    "found %d PD and %d Store nodes", pdCount, storeCount));
        }
        return new ArrayList<>(nodes);
    }

    private void requireDataDirectories(List<HstoreClusterNode> nodes)
                                                               throws IOException {
        for (HstoreClusterNode node : nodes) {
            if (!FileTree.hasRegularFiles(node.dataDirectory())) {
                throw new IOException(
                        "Data directory is missing or empty for " +
                        node.service() + ": " + node.dataDirectory());
            }
        }
    }

    private void writeMetadata(Path staging, String graph,
                               List<HstoreClusterNode> nodes,
                               HstoreClusterTopology topology)
                                                           throws IOException {
        HstoreSnapshotMetadata metadata = new HstoreSnapshotMetadata();
        metadata.setGraph(graph);
        metadata.setCapturedAt(this.clock.instant().toString());
        metadata.setTopology(topology);
        List<HstoreSnapshotMetadata.Node> metadataNodes = new ArrayList<>();
        for (HstoreClusterNode node : nodes) {
            HstoreSnapshotMetadata.Node metadataNode =
                    new HstoreSnapshotMetadata.Node();
            metadataNode.setService(node.service());
            metadataNode.setRole(node.role());
            metadataNode.setDataDirectory(node.dataDirectory().toString());
            metadataNodes.add(metadataNode);
        }
        metadata.setNodes(metadataNodes);
        Path file = staging.resolve(METADATA_FILE);
        this.mapper.writerWithDefaultPrettyPrinter()
                   .writeValue(file.toFile(), metadata);
        try (FileChannel channel = FileChannel.open(
                file, StandardOpenOption.WRITE)) {
            channel.force(true);
        }
        SnapshotRepository.forceDirectory(staging);
    }
}
