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
import java.io.InputStream;
import java.nio.channels.FileChannel;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.time.Clock;
import java.time.Instant;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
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
        this.validateStoragePaths(nodes, graph);

        try (HstoreClusterLock clusterLock =
                     new HstoreClusterLock(nodes)) {
            this.requireDataDirectories(nodes);
            HstoreClusterTopology topology = this.cluster.captureTopology();
            if (topology == null) {
                throw new IOException("Cluster topology capture is empty");
            }
            Instant topologyCapturedAt = this.clock.instant();

            SnapshotManifest manifest = null;
            Exception failure = null;
            Exception restartFailure = null;
            boolean maintenanceAttempted = false;
            Path staging = null;
            try (SnapshotRepository repository =
                         new SnapshotRepository(this.backupDirectory, graph)) {
                repository.lock();
                Files.createDirectories(this.backupDirectory);
                Path work = this.backupDirectory.resolve(WORK_DIRECTORY);
                Files.createDirectories(work);
                staging = Files.createTempDirectory(work, "backup-");
                try {
                    maintenanceAttempted = true;
                    this.cluster.stopAll();
                    for (HstoreClusterNode node : nodes) {
                        FileTree.copyDirectory(
                                node.dataDirectory(),
                                staging.resolve(NODES_DIRECTORY)
                                       .resolve(node.service()));
                    }
                    this.writeMetadata(staging, graph, nodes, topology,
                                       topologyCapturedAt);
                    // The repository hashes every object while writing it.
                    // Restore performs another full verification before it
                    // changes any live data.
                    manifest = repository.backup(
                            staging, SnapshotMode.FULL, 0, this.clock);
                } catch (Exception e) {
                    failure = e;
                }
                if (maintenanceAttempted) {
                    try {
                        this.cluster.startAll();
                    } catch (Exception e) {
                        restartFailure = e;
                    }
                }
            } catch (Exception e) {
                if (failure == null) {
                    failure = e;
                } else {
                    failure.addSuppressed(e);
                }
            } finally {
                FileTree.deleteRecursivelyQuietly(staging);
            }

            if (failure != null) {
                if (restartFailure != null) {
                    failure.addSuppressed(restartFailure);
                }
                if (manifest != null) {
                    throw new IOException(
                            "Snapshot version " + manifest.getVersion() +
                            " was published, but the backup did not complete " +
                            "cleanly", failure);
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
    }

    public HstoreRestoreResult restore(Long version, String backupId)
                                                               throws Exception {
        String graph = this.cluster.graph();
        List<HstoreClusterNode> targetNodes = this.validatedNodes();
        this.validateStoragePaths(targetNodes, graph);

        try (HstoreClusterLock clusterLock =
                     new HstoreClusterLock(targetNodes)) {
            NodeDirectoryInstaller installer = new NodeDirectoryInstaller();
            Path staging = null;
            try {
                try (SnapshotRepository repository =
                             new SnapshotRepository(this.backupDirectory,
                                                    graph)) {
                    repository.lock();
                    Files.createDirectories(this.backupDirectory);
                    Path work = this.backupDirectory.resolve(WORK_DIRECTORY);
                    Files.createDirectories(work);
                    staging = Files.createTempDirectory(work, "restore-");
                    SnapshotManifest manifest = repository.select(
                            version, backupId);
                    if (!repository.verify(manifest)) {
                        throw new IOException(
                                "Snapshot verification failed for version " +
                                manifest.getVersion());
                    }
                    repository.materialize(manifest, staging);
                    this.validateMaterializedMetadata(
                            staging, graph, targetNodes);
                    // Prepare replacements before stopping the cluster so
                    // validation and POSIX metadata failures cost no downtime.
                    for (HstoreClusterNode node : targetNodes) {
                        installer.prepare(
                                staging.resolve(NODES_DIRECTORY)
                                       .resolve(node.service()),
                                node.dataDirectory());
                    }

                    String safeBackupId = manifest.getBackupId().replaceAll(
                            "[^A-Za-z0-9._-]", "_");
                    Path rollbackDirectory = this.backupDirectory.resolve(
                            ROLLBACK_DIRECTORY).resolve(
                            "rollback-" + safeBackupId + "-" +
                            UUID.randomUUID().toString().substring(0, 8));
                    boolean rollbackComplete = false;
                    try {
                        this.cluster.stopAll();
                        Path rollbackNodes = rollbackDirectory.resolve(
                                NODES_DIRECTORY);
                        Files.createDirectories(rollbackNodes);
                        for (HstoreClusterNode node : targetNodes) {
                            FileTree.copyDirectory(
                                    node.dataDirectory(),
                                    rollbackNodes.resolve(node.service()));
                        }
                        rollbackComplete = true;
                        installer.commit();
                        this.cluster.startAll();
                        installer.finish();
                        return new HstoreRestoreResult(
                                manifest, rollbackDirectory);
                    } catch (Exception failure) {
                        String recovery;
                        try {
                            this.cluster.stopAll();
                            installer.rollback();
                            this.cluster.startAll();
                            recovery = "original data was restored and the " +
                                       "cluster restarted";
                        } catch (Exception recoveryFailure) {
                            failure.addSuppressed(recoveryFailure);
                            recovery = "automatic recovery failed and the " +
                                       "cluster may need manual recovery";
                        }
                        String rollback = rollbackComplete ?
                                "Rollback copy: " + rollbackDirectory :
                                "No complete rollback copy was created";
                        throw new IOException(
                                "HStore restore failed; " + recovery + ". " +
                                rollback, failure);
                    }
                }
            } finally {
                installer.close();
                FileTree.deleteRecursivelyQuietly(staging);
            }
        }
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

    private void validateStoragePaths(List<HstoreClusterNode> nodes,
                                      String graph) throws IOException {
        List<Path> storagePaths = List.of(
                this.backupDirectory.resolve(graph),
                this.backupDirectory.resolve(WORK_DIRECTORY),
                this.backupDirectory.resolve(ROLLBACK_DIRECTORY));
        for (Path storagePath : storagePaths) {
            Path canonicalStorage;
            try {
                canonicalStorage = HstorePaths.canonicalize(storagePath);
            } catch (IOException e) {
                throw new IOException(
                        "Unable to resolve backup storage path: " +
                        storagePath, e);
            }
            for (HstoreClusterNode node : nodes) {
                Path canonicalNode;
                try {
                    canonicalNode = HstorePaths.canonicalize(
                            node.dataDirectory());
                } catch (IOException e) {
                    throw new IOException(
                            "Unable to resolve data directory for " +
                            node.service() + ": " + node.dataDirectory(), e);
                }
                if (HstorePaths.overlaps(canonicalStorage, canonicalNode)) {
                    throw new IOException(
                            "Backup storage path overlaps cluster data " +
                            "directory: " + storagePath + " <-> " +
                            node.dataDirectory());
                }
            }
        }
    }

    private void writeMetadata(Path staging, String graph,
                               List<HstoreClusterNode> nodes,
                               HstoreClusterTopology topology,
                               Instant topologyCapturedAt)
                                                           throws IOException {
        HstoreSnapshotMetadata metadata = new HstoreSnapshotMetadata();
        metadata.setGraph(graph);
        metadata.setCapturedAt(this.clock.instant().toString());
        metadata.setTopologyPhase(
                HstoreSnapshotMetadata.TOPOLOGY_PHASE_PRE_STOP);
        metadata.setTopologyCapturedAt(topologyCapturedAt.toString());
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

    private void validateMaterializedMetadata(
            Path staging, String graph,
            List<HstoreClusterNode> targetNodes) throws IOException {
        Path file = staging.resolve(METADATA_FILE);
        if (Files.isSymbolicLink(file) ||
            !Files.isRegularFile(file, LinkOption.NOFOLLOW_LINKS)) {
            throw new IOException(
                    "Snapshot metadata file is missing: " + file);
        }
        HstoreSnapshotMetadata metadata;
        try (InputStream input = Files.newInputStream(file)) {
            metadata = this.mapper.readValue(
                    input, HstoreSnapshotMetadata.class);
        } catch (IOException e) {
            throw new IOException(
                    "Invalid HStore snapshot metadata: " + file, e);
        }
        if (metadata == null) {
            throw new IOException("HStore snapshot metadata is empty");
        }
        if (metadata.getFormatVersion() !=
            HstoreSnapshotMetadata.FORMAT_VERSION) {
            throw new IOException(
                    "Unsupported HStore snapshot metadata version: " +
                    metadata.getFormatVersion());
        }
        if (!HstoreSnapshotMetadata.KIND.equals(metadata.getKind()) ||
            !HstoreSnapshotMetadata.CONSISTENCY.equals(
                    metadata.getConsistency())) {
            throw new IOException(
                    "Snapshot is not a cold HStore cluster snapshot");
        }
        if (!graph.equals(metadata.getGraph())) {
            throw new IOException(String.format(
                    "Snapshot graph '%s' does not match target graph '%s'",
                    metadata.getGraph(), graph));
        }
        if (metadata.getCapturedAt() == null ||
            metadata.getCapturedAt().trim().isEmpty() ||
            metadata.getTopology() == null) {
            throw new IOException(
                    "Snapshot metadata is missing capture metadata");
        }
        if (!HstoreSnapshotMetadata.TOPOLOGY_PHASE_PRE_STOP.equals(
                metadata.getTopologyPhase()) ||
            metadata.getTopologyCapturedAt() == null ||
            metadata.getTopologyCapturedAt().trim().isEmpty()) {
            throw new IOException(
                    "Snapshot metadata is missing pre-stop topology metadata");
        }
        List<HstoreSnapshotMetadata.Node> metadataNodes =
                metadata.getNodes();
        if (metadataNodes == null ||
            metadataNodes.size() != targetNodes.size()) {
            throw new IOException(
                    "Snapshot data-node inventory does not match cluster");
        }
        Map<String, HstoreClusterNode> targets = new HashMap<>();
        for (HstoreClusterNode node : targetNodes) {
            targets.put(node.service(), node);
        }
        Set<String> seen = new HashSet<>();
        for (HstoreSnapshotMetadata.Node node : metadataNodes) {
            if (node == null || node.getService() == null ||
                !SERVICE_PATTERN.matcher(node.getService()).matches() ||
                !seen.add(node.getService())) {
                throw new IOException(
                        "Snapshot metadata has invalid or duplicate nodes");
            }
            HstoreClusterNode target = targets.get(node.getService());
            if (target == null ||
                !target.role().equals(node.getRole())) {
                throw new IOException(String.format(
                        "Snapshot node '%s' role '%s' does not match the " +
                        "target cluster", node.getService(), node.getRole()));
            }
            if (!FileTree.hasRegularFiles(
                    staging.resolve(NODES_DIRECTORY)
                            .resolve(node.getService()))) {
                throw new IOException(
                        "Snapshot is missing data for node: " +
                        node.getService());
            }
        }
        if (!seen.equals(targets.keySet())) {
            throw new IOException(
                    "Snapshot data-node inventory does not match cluster");
        }
    }
}
