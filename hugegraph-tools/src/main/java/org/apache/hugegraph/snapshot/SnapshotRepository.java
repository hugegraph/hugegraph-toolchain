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
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.nio.channels.FileChannel;
import java.nio.channels.FileLock;
import java.nio.channels.OverlappingFileLockException;
import java.nio.charset.StandardCharsets;
import java.nio.file.AtomicMoveNotSupportedException;
import java.nio.file.FileAlreadyExistsException;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.NoSuchFileException;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.nio.file.StandardOpenOption;
import java.nio.file.attribute.BasicFileAttributes;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.concurrent.TimeUnit;
import java.util.regex.Pattern;
import java.util.stream.Collectors;
import java.util.stream.Stream;

import org.apache.hugegraph.exception.ToolsException;

import com.fasterxml.jackson.databind.ObjectMapper;

/**
 * A content-addressed, lock-protected snapshot repository.
 *
 * <p>Every manifest is a complete file list for one restore point. The object
 * store only keeps one copy of identical file contents, so an incremental
 * backup writes new objects only for files whose content is not present yet.
 * A restore never needs to replay a chain of incremental manifests, which
 * keeps older restore points valid after retention removes their neighbours.
 */
public class SnapshotRepository implements AutoCloseable {

    public static final int FORMAT_VERSION = 2;

    private static final int BUFFER_SIZE = 128 * 1024;
    private static final int ROCKSDB_LOG_HEADER_SIZE = 7;
    private static final int ROCKSDB_FULL_RECORD = 1;
    private static final int ROCKSDB_DB_ID_TAG = (1 << 13) + 1;
    private static final int MAX_ROCKSDB_RECORD_SIZE = 64 * 1024;
    private static final boolean WINDOWS = File.separatorChar == '\\';
    private static final Pattern SHA256_PATTERN = Pattern.compile("[0-9a-f]{64}");
    private static final Pattern MANIFEST_NAME_PATTERN = Pattern.compile("\\d+\\.json");
    private static final Pattern SST_FILE_PATTERN =
            Pattern.compile("\\d+\\.sst");
    private static final Pattern CURRENT_MANIFEST_PATTERN =
            Pattern.compile("MANIFEST-\\d+");
    private static final Pattern DATABASE_ID_PATTERN =
            Pattern.compile("[A-Za-z0-9._-]{8,128}");
    private static final Pattern IMMUTABLE_IDENTITY_PATTERN =
            Pattern.compile("rocksdb-sst:v1:[A-Za-z0-9._-]{8,128}:\\d+");
    private static final DateTimeFormatter BACKUP_ID_TIME =
            DateTimeFormatter.ofPattern("yyyyMMdd'T'HHmmss'Z'", Locale.ROOT)
                             .withZone(ZoneOffset.UTC);

    private final String graph;
    private final Path base;
    private final Path root;
    private final Path manifests;
    private final Path objects;
    private final Path lockFile;
    private final ObjectMapper mapper;

    private FileChannel lockChannel;
    private FileLock lock;
    private final Map<Path, String> databaseIdentities = new HashMap<>();
    private long sourceReadBytes;
    private long repositoryReadBytes;
    private long objectWriteBytes;
    private int reusedFileCount;
    private long reusedBytes;

    public SnapshotRepository(Path backupDirectory, String graph)
                              throws IOException {
        this.graph = requireGraph(graph);
        Path base = Objects.requireNonNull(backupDirectory, "backup directory")
                            .toAbsolutePath().normalize();
        this.base = base;
        this.root = base.resolve(this.graph).normalize();
        if (!this.root.startsWith(base) || this.root.equals(base)) {
            throw new IllegalArgumentException(
                    "Graph name resolves outside the backup directory: " + graph);
        }
        this.manifests = this.root.resolve("manifests");
        this.objects = this.root.resolve("objects");
        this.lockFile = this.root.resolve("snapshot.lock");
        this.mapper = new ObjectMapper();
        this.validateExistingRepositoryDirectory(this.base);
        this.validateExistingRepositoryDirectory(this.root);
    }

    public Path root() {
        return this.root;
    }

    public SnapshotCaptureStatistics lastCaptureStatistics() {
        return new SnapshotCaptureStatistics(
                this.sourceReadBytes, this.repositoryReadBytes,
                this.objectWriteBytes, this.reusedFileCount,
                this.reusedBytes);
    }

    private static String requireGraph(String graph) {
        if (graph == null || graph.isEmpty()) {
            throw new IllegalArgumentException("Graph name must not be empty");
        }
        if (graph.equals(".") || graph.equals("..") ||
            graph.indexOf('/') >= 0 || graph.indexOf('\\') >= 0 ||
            graph.indexOf(':') >= 0) {
            throw new IllegalArgumentException(
                    "Graph name is not safe for a backup path: " + graph);
        }
        for (int i = 0; i < graph.length(); i++) {
            if (Character.isISOControl(graph.charAt(i))) {
                throw new IllegalArgumentException(
                        "Graph name contains a control character");
            }
        }
        return graph;
    }

    private void validateExistingRepositoryDirectory(Path directory)
                                                     throws IOException {
        if (Files.exists(directory, LinkOption.NOFOLLOW_LINKS) &&
            (Files.isSymbolicLink(directory) ||
             !Files.isDirectory(directory, LinkOption.NOFOLLOW_LINKS))) {
            throw new IOException(
                    "Snapshot repository directory must be a real directory: " +
                    directory);
        }
    }

    private void validateCreatedRepositoryDirectory(Path directory)
                                                   throws IOException {
        if (Files.isSymbolicLink(directory) ||
            !Files.isDirectory(directory, LinkOption.NOFOLLOW_LINKS)) {
            throw new IOException(
                    "Snapshot repository directory must be a real directory: " +
                    directory);
        }
    }

    public void lock() throws IOException {
        if (this.lock != null) {
            return;
        }
        this.validateExistingRepositoryDirectory(this.root);
        this.validateExistingRepositoryDirectory(this.base);
        createDirectoriesDurably(this.base);
        createDirectoriesDurably(this.root);
        createDirectoriesDurably(this.manifests);
        createDirectoriesDurably(this.objects);
        this.validateCreatedRepositoryDirectory(this.base);
        this.validateCreatedRepositoryDirectory(this.root);
        this.validateCreatedRepositoryDirectory(this.manifests);
        this.validateCreatedRepositoryDirectory(this.objects);
        if (Files.exists(this.lockFile, LinkOption.NOFOLLOW_LINKS) &&
            (!Files.isRegularFile(this.lockFile,
                                  LinkOption.NOFOLLOW_LINKS) ||
             Files.isSymbolicLink(this.lockFile))) {
            throw new IOException(
                    "Snapshot repository lock path is not a regular file: " +
                    this.lockFile);
        }
        FileChannel channel = FileChannel.open(this.lockFile,
                                               StandardOpenOption.CREATE,
                                               StandardOpenOption.WRITE);
        FileLock acquired;
        try {
            acquired = channel.tryLock();
        } catch (OverlappingFileLockException e) {
            channel.close();
            throw new ToolsException(
                    "Snapshot repository is already in use: %s", this.root);
        } catch (IOException | RuntimeException e) {
            channel.close();
            throw e;
        }
        if (acquired == null) {
            channel.close();
            throw new ToolsException(
                    "Snapshot repository is already in use: %s", this.root);
        }
        this.lockChannel = channel;
        this.lock = acquired;
    }

    private static void createDirectoriesDurably(Path directory)
                                                   throws IOException {
        if (Files.isDirectory(directory)) {
            return;
        }
        Path parent = directory.toAbsolutePath().getParent();
        if (parent != null) {
            createDirectoriesDurably(parent);
        }
        try {
            Files.createDirectory(directory);
        } catch (FileAlreadyExistsException e) {
            if (!Files.isDirectory(directory)) {
                throw e;
            }
        }
        if (parent != null) {
            forceDirectory(parent);
        }
    }

    private void ensureLocked() {
        if (this.lock == null) {
            throw new IllegalStateException(
                    "Snapshot repository must be locked before this operation");
        }
    }

    @Override
    public void close() throws IOException {
        IOException failure = null;
        if (this.lock != null) {
            try {
                this.lock.release();
            } catch (IOException e) {
                failure = e;
            } finally {
                this.lock = null;
            }
        }
        if (this.lockChannel != null) {
            try {
                this.lockChannel.close();
            } catch (IOException e) {
                if (failure == null) {
                    failure = e;
                } else {
                    failure.addSuppressed(e);
                }
            } finally {
                this.lockChannel = null;
            }
        }
        if (failure != null) {
            throw failure;
        }
    }

    public List<SnapshotManifest> listManifests() throws IOException {
        List<SnapshotManifest> result = new ArrayList<>();
        for (long version : this.listManifestVersions()) {
            try {
                result.add(this.readManifestFile(
                        this.manifestPath(version), version));
            } catch (NoSuchFileException e) {
                // A concurrent prune may have removed it after listing.
            }
        }
        return result;
    }

    /**
     * Enumerate canonical manifest versions without parsing their contents.
     * This lets an integrity inspection report one damaged manifest and
     * continue checking the remaining versions.
     */
    public List<Long> listManifestVersions() throws IOException {
        List<Long> versions = new ArrayList<>();
        this.validateExistingRepositoryDirectory(this.root);
        if (Files.isSymbolicLink(this.manifests)) {
            throw new IOException(
                    "Snapshot manifests directory must not be a symlink: " +
                    this.manifests);
        }
        if (!Files.isDirectory(this.manifests, LinkOption.NOFOLLOW_LINKS)) {
            return versions;
        }
        List<Path> files;
        try (Stream<Path> stream = Files.list(this.manifests)) {
            files = stream.filter(path -> MANIFEST_NAME_PATTERN.matcher(
                                      path.getFileName().toString()).matches())
                          .collect(Collectors.toList());
        }
        for (Path file : files) {
            if (!Files.exists(file, LinkOption.NOFOLLOW_LINKS)) {
                // A concurrent prune may have removed it after listing.
                continue;
            }
            if (!Files.isRegularFile(file, LinkOption.NOFOLLOW_LINKS)) {
                throw new IOException(
                        "Snapshot manifest path is not a regular file: " + file);
            }
            String name = file.getFileName().toString();
            long version;
            try {
                version = Long.parseLong(name.substring(0,
                                                        name.length() - 5));
            } catch (NumberFormatException e) {
                throw new IOException("Invalid snapshot manifest name: " + file,
                                      e);
            }
            String canonical = this.manifestPath(version).getFileName()
                                   .toString();
            if (!name.equals(canonical)) {
                throw new IOException(String.format(
                        "Snapshot manifest name '%s' is not canonical " +
                        "(expected '%s')", name, canonical));
            }
            versions.add(version);
        }
        versions.sort(Comparator.naturalOrder());
        return versions;
    }

    public SnapshotManifest readManifest(long version) throws IOException {
        if (version <= 0) {
            throw new IllegalArgumentException(
                    "Snapshot version must be positive: " + version);
        }
        Path file = this.manifestPath(version);
        if (!Files.isRegularFile(file, LinkOption.NOFOLLOW_LINKS)) {
            throw new ToolsException(
                    "Snapshot version %s does not exist for graph '%s'",
                    version, this.graph);
        }
        return this.readManifestFile(file, version);
    }

    private SnapshotManifest readManifestFile(Path file, long version)
                                              throws IOException {
        SnapshotManifest manifest;
        InputStream raw = Files.newInputStream(file);
        try (InputStream in = raw) {
            try {
                manifest = this.mapper.readValue(in, SnapshotManifest.class);
            } catch (IOException e) {
                throw new IOException("Invalid snapshot manifest: " + file, e);
            }
        }
        if (manifest == null) {
            throw new IOException("Empty snapshot manifest: " + file);
        }
        if (manifest.getVersion() != version) {
            throw new IOException(String.format(
                    "Snapshot manifest version %s does not match file " +
                    "version %s: %s", manifest.getVersion(), version, file));
        }
        this.validateMetadata(manifest);
        return manifest;
    }

    public SnapshotManifest select(Long version, String backupId)
                                   throws IOException {
        validateSelection(version, backupId);
        if (version != null) {
            return this.readManifest(version);
        }
        List<SnapshotManifest> all = this.listManifests();
        if (backupId != null) {
            for (SnapshotManifest manifest : all) {
                if (backupId.equals(manifest.getBackupId())) {
                    return manifest;
                }
            }
            throw new ToolsException(
                    "Snapshot backup id '%s' does not exist for graph '%s'",
                    backupId, this.graph);
        }
        if (all.isEmpty()) {
            throw new ToolsException(
                    "No snapshots found for graph '%s' in %s",
                    this.graph, this.root);
        }
        return all.get(all.size() - 1);
    }

    public static void validateSelection(Long version, String backupId) {
        if (version != null && backupId != null) {
            throw new IllegalArgumentException(
                    "Specify either --version or --backup-id, not both");
        }
        if (version != null && version <= 0) {
            throw new IllegalArgumentException(
                    "Snapshot version must be positive: " + version);
        }
        if (backupId != null && backupId.trim().isEmpty()) {
            throw new IllegalArgumentException("Backup id must not be blank");
        }
    }

    /**
     * Capture one checkpoint directory into the repository.
     *
     * @param source checkpoint directory produced by the server for this graph
     * @param mode requested mode; the first snapshot and a {@code full}
     *             request always produce a complete baseline manifest
     * @param keepNum number of newest versions to retain; zero keeps all
     * @param clock clock used for the version id and timestamp
     */
    public SnapshotManifest backup(Path source, SnapshotMode mode, int keepNum,
                                   Clock clock) throws IOException {
        return this.backup(source, mode, keepNum, clock, Set.of());
    }

    /**
     * Capture a source while requiring the listed physical units to be
     * present. A higher-level coordinator such as HStore can supply its
     * expected partition groups here; the single-node Server path supplies
     * the RocksDB {@code g}, {@code m} and {@code s} units. No manifest is
     * published and no prior version is pruned unless every required unit
     * contributed at least one file.
     */
    public SnapshotManifest backup(Path source, SnapshotMode mode, int keepNum,
                                   Clock clock, Set<String> requiredUnits)
                                   throws IOException {
        this.ensureLocked();
        if (mode == null) {
            throw new IllegalArgumentException("Snapshot mode must not be null");
        }
        if (keepNum < 0) {
            throw new IllegalArgumentException(
                    "Snapshot keep-num must be non-negative: " + keepNum);
        }
        Objects.requireNonNull(requiredUnits,
                               "required snapshot units");
        for (String unit : requiredUnits) {
            validateRelativePath(unit);
        }
        Objects.requireNonNull(clock, "clock");
        Path sourceDir = Objects.requireNonNull(source, "snapshot source")
                                 .toAbsolutePath().normalize();
        if (!Files.isDirectory(sourceDir, LinkOption.NOFOLLOW_LINKS)) {
            throw new IOException(
                    "Snapshot source directory does not exist: " + sourceDir);
        }
        this.databaseIdentities.clear();
        this.sourceReadBytes = 0;
        this.repositoryReadBytes = 0;
        this.objectWriteBytes = 0;
        this.reusedFileCount = 0;
        this.reusedBytes = 0;

        List<SnapshotManifest> existing = this.listManifests();
        SnapshotManifest previous = existing.isEmpty() ?
                                     null : existing.get(existing.size() - 1);
        Map<String, SnapshotFileEntry> previousFiles = new HashMap<>();
        if (previous != null) {
            for (SnapshotFileEntry entry : previous.getFiles()) {
                previousFiles.put(entry.getPath(), entry);
            }
        }
        SnapshotMode effective =
                mode == SnapshotMode.INCREMENTAL && previous != null ?
                SnapshotMode.INCREMENTAL : SnapshotMode.FULL;

        List<Path> paths;
        try (Stream<Path> stream = Files.walk(sourceDir)) {
            paths = stream.collect(Collectors.toList());
        }
        List<SnapshotFileEntry> entries = new ArrayList<>();
        for (Path path : paths) {
            BasicFileAttributes attrs = Files.readAttributes(
                    path, BasicFileAttributes.class,
                    LinkOption.NOFOLLOW_LINKS);
            if (attrs.isSymbolicLink()) {
                throw new IOException(
                        "Snapshot source must not contain symbolic links: " +
                        path);
            }
            if (attrs.isDirectory()) {
                continue;
            }
            if (!attrs.isRegularFile()) {
                throw new IOException(
                        "Snapshot source contains a non-regular file: " + path);
            }
            String relative = relativePath(sourceDir, path);
            validateRelativePath(relative);
            String fileKey = attrs.fileKey() == null ?
                             null : attrs.fileKey().toString();
            String immutableIdentity =
                    this.immutableIdentity(sourceDir, path, attrs);
            SnapshotFileEntry prior = previousFiles.get(relative);
            String sha256;
            if (effective == SnapshotMode.INCREMENTAL &&
                this.canReuse(prior, attrs, fileKey, immutableIdentity)) {
                sha256 = prior.getSha256();
                this.reusedFileCount++;
                this.reusedBytes += attrs.size();
            } else {
                sha256 = this.storeObject(path, attrs.size());
            }
            entries.add(new SnapshotFileEntry(
                    relative, attrs.size(), sha256,
                    attrs.lastModifiedTime().to(TimeUnit.NANOSECONDS),
                    fileKey, immutableIdentity));
        }
        if (entries.isEmpty()) {
            throw new IOException(
                    "Snapshot source contains no regular files: " + sourceDir);
        }
        entries.sort(Comparator.comparing(SnapshotFileEntry::getPath));
        this.requireUnits(entries, requiredUnits);

        Map<String, SnapshotFileEntry> currentFiles = new HashMap<>();
        long totalBytes = 0;
        long addedBytes = 0;
        int addedFiles = 0;
        for (SnapshotFileEntry entry : entries) {
            currentFiles.put(entry.getPath(), entry);
            totalBytes += entry.getSize();
            SnapshotFileEntry prior = previousFiles.get(entry.getPath());
            boolean added = effective == SnapshotMode.FULL || prior == null ||
                            prior.getSize() != entry.getSize() ||
                            !Objects.equals(prior.getSha256(), entry.getSha256());
            if (added) {
                addedFiles++;
                addedBytes += entry.getSize();
            }
        }
        int deletedFiles = 0;
        if (previous != null) {
            for (String path : previousFiles.keySet()) {
                if (!currentFiles.containsKey(path)) {
                    deletedFiles++;
                }
            }
        }

        Instant now = clock.instant();
        long version = previous == null ? 1 : previous.getVersion() + 1;
        SnapshotManifest manifest = new SnapshotManifest();
        manifest.setFormatVersion(FORMAT_VERSION);
        manifest.setGraph(this.graph);
        manifest.setVersion(version);
        manifest.setBackupId(String.format(Locale.ROOT, "%08d-%s",
                                           version,
                                           BACKUP_ID_TIME.format(now)));
        manifest.setMode(effective.value());
        manifest.setParentVersion(previous == null ?
                                  null : previous.getVersion());
        manifest.setCreatedAt(now.toString());
        manifest.setFileCount(entries.size());
        manifest.setTotalBytes(totalBytes);
        manifest.setAddedFileCount(addedFiles);
        manifest.setAddedBytes(addedBytes);
        manifest.setDeletedFileCount(deletedFiles);
        manifest.setFiles(entries);
        // Make every object directory entry durable before publishing a
        // manifest that references it.
        forceDirectory(this.objects);
        this.writeManifest(manifest);
        this.prune(keepNum);
        return manifest;
    }

    private void requireUnits(List<SnapshotFileEntry> entries,
                              Set<String> requiredUnits) throws IOException {
        List<String> missing = new ArrayList<>();
        for (String unit : requiredUnits) {
            String prefix = unit + "/";
            if (entries.stream().noneMatch(
                    entry -> entry.getPath().startsWith(prefix))) {
                missing.add(unit);
            }
        }
        if (!missing.isEmpty()) {
            missing.sort(Comparator.naturalOrder());
            throw new IOException(
                    "Snapshot source is missing required units: " + missing);
        }
    }

    private boolean canReuse(SnapshotFileEntry prior, BasicFileAttributes attrs,
                             String fileKey, String immutableIdentity)
                             throws IOException {
        if (!canReuseIdentity(
                prior, attrs.size(),
                attrs.lastModifiedTime().to(TimeUnit.NANOSECONDS),
                fileKey, immutableIdentity)) {
            return false;
        }
        // Trusted RocksDB SST identity: the database identity, SST number,
        // filesystem key, size and mtime all match. Do not read the old
        // object here. Full verification is a separate operation, and
        // restore always hashes every object it consumes.
        return this.objectAvailable(prior.getSha256(), prior.getSize());
    }

    static boolean canReuseIdentity(SnapshotFileEntry prior, long size,
                                    long lastModifiedNanos, String fileKey,
                                    String immutableIdentity) {
        return prior != null && prior.getSha256() != null &&
               SHA256_PATTERN.matcher(prior.getSha256()).matches() &&
               immutableIdentity != null && fileKey != null &&
               immutableIdentity.equals(prior.getImmutableIdentity()) &&
               prior.getSize() == size &&
               prior.getLastModifiedNanos() == lastModifiedNanos &&
               Objects.equals(prior.getFileKey(), fileKey);
    }

    private String immutableIdentity(Path sourceRoot, Path file,
                                     BasicFileAttributes attrs)
                                     throws IOException {
        if (attrs.fileKey() == null) {
            return null;
        }
        String name = file.getFileName().toString();
        if (!SST_FILE_PATTERN.matcher(name).matches()) {
            return null;
        }
        Path unit = file.getParent();
        if (unit == null || !unit.startsWith(sourceRoot)) {
            return null;
        }
        String databaseIdentity = this.databaseIdentity(unit);
        if (databaseIdentity == null) {
            return null;
        }
        return "rocksdb-sst:v1:" + databaseIdentity + ":" +
               name.substring(0, name.length() - 4);
    }

    private String databaseIdentity(Path unit) throws IOException {
        if (this.databaseIdentities.containsKey(unit)) {
            return this.databaseIdentities.get(unit);
        }
        String identity = null;
        Path current = unit.resolve("CURRENT");
        if (Files.isRegularFile(current, LinkOption.NOFOLLOW_LINKS) &&
            !Files.isSymbolicLink(current)) {
            byte[] currentBytes = Files.readAllBytes(current);
            this.sourceReadBytes += currentBytes.length;
            String currentName = new String(currentBytes,
                                            StandardCharsets.US_ASCII)
                                       .trim();
            if (CURRENT_MANIFEST_PATTERN.matcher(currentName).matches()) {
                Path manifest = unit.resolve(currentName);
                if (Files.isRegularFile(manifest, LinkOption.NOFOLLOW_LINKS) &&
                    !Files.isSymbolicLink(manifest)) {
                    identity = this.databaseIdentityFromManifest(manifest);
                }
            }
        }
        this.databaseIdentities.put(unit, identity);
        return identity;
    }

    /**
     * RocksDB writes its persistent database id into the first VersionEdit
     * record of a MANIFEST (tag kDbId, the forward-compatible
     * {@code (1 << 13) + 1} tag). Checkpoints do not copy the standalone
     * IDENTITY file, so the MANIFEST is the durable source available in the
     * checkpoint directory.
     */
    private String databaseIdentityFromManifest(Path manifest)
                                               throws IOException {
        try (InputStream in = Files.newInputStream(manifest)) {
            byte[] header = in.readNBytes(ROCKSDB_LOG_HEADER_SIZE);
            if (header.length != ROCKSDB_LOG_HEADER_SIZE ||
                header[6] != ROCKSDB_FULL_RECORD) {
                return null;
            }
            int length = (header[4] & 0xFF) |
                         ((header[5] & 0xFF) << 8);
            if (length <= 0 || length > MAX_ROCKSDB_RECORD_SIZE) {
                return null;
            }
            byte[] payload = in.readNBytes(length);
            this.sourceReadBytes += ROCKSDB_LOG_HEADER_SIZE + payload.length;
            if (payload.length != length) {
                return null;
            }
            int[] position = {0};
            long tag = readVarint(payload, position);
            if (tag != ROCKSDB_DB_ID_TAG) {
                return null;
            }
            long size = readVarint(payload, position);
            if (size <= 0 || size > 128 ||
                position[0] + size > payload.length) {
                return null;
            }
            String identity = new String(
                    payload, position[0], (int) size,
                    StandardCharsets.US_ASCII);
            return DATABASE_ID_PATTERN.matcher(identity).matches() ?
                   identity : null;
        }
    }

    private static long readVarint(byte[] bytes, int[] position) {
        long value = 0;
        for (int shift = 0; shift < 64 && position[0] < bytes.length;
             shift += 7) {
            int next = bytes[position[0]++] & 0xFF;
            value |= (long) (next & 0x7F) << shift;
            if ((next & 0x80) == 0) {
                return value;
            }
        }
        return -1;
    }

    private String storeObject(Path source, long expectedSize) throws IOException {
        Path temp = Files.createTempFile(this.objects, ".object-", ".tmp");
        try {
            MessageDigest digest = sha256Digest();
            long copied = 0;
            try (InputStream in = Files.newInputStream(source);
                 OutputStream out = Files.newOutputStream(
                         temp, StandardOpenOption.TRUNCATE_EXISTING,
                         StandardOpenOption.WRITE)) {
                byte[] buffer = new byte[BUFFER_SIZE];
                int length;
                while ((length = in.read(buffer)) >= 0) {
                    if (length == 0) {
                        continue;
                    }
                    out.write(buffer, 0, length);
                    digest.update(buffer, 0, length);
                    copied += length;
                }
            }
            if (copied != expectedSize) {
                throw new IOException(
                        "Snapshot source file changed while being read: " +
                        source);
            }
            this.sourceReadBytes += copied;
            String sha256 = toHex(digest.digest());
            Path target = this.objectPath(sha256);
            if (Files.exists(target, LinkOption.NOFOLLOW_LINKS)) {
                if (!Files.isRegularFile(target,
                                         LinkOption.NOFOLLOW_LINKS)) {
                    throw new IOException(
                            "Snapshot object path is not a regular file: " +
                            target);
                }
            }
            forceFile(temp);
            moveReplacing(temp, target);
            this.objectWriteBytes += copied;
            return sha256;
        } finally {
            Files.deleteIfExists(temp);
        }
    }

    private static void moveReplacing(Path source, Path target)
                                      throws IOException {
        try {
            Files.move(source, target, StandardCopyOption.ATOMIC_MOVE,
                       StandardCopyOption.REPLACE_EXISTING);
        } catch (AtomicMoveNotSupportedException e) {
            Files.move(source, target, StandardCopyOption.REPLACE_EXISTING);
        }
    }

    private void writeManifest(SnapshotManifest manifest) throws IOException {
        Path temp = Files.createTempFile(this.manifests, ".manifest-", ".tmp");
        Path target = this.manifestPath(manifest.getVersion());
        try {
            this.mapper.writerWithDefaultPrettyPrinter()
                       .writeValue(temp.toFile(), manifest);
            forceFile(temp);
            try {
                Files.move(temp, target, StandardCopyOption.ATOMIC_MOVE);
            } catch (AtomicMoveNotSupportedException e) {
                Files.move(temp, target);
            }
            forceDirectory(this.manifests);
        } finally {
            Files.deleteIfExists(temp);
        }
    }

    /**
     * Remove old manifests and every object that is no longer referenced by
     * any retained manifest. Caller must hold the repository lock.
     */
    public void prune(int keepNum) throws IOException {
        this.ensureLocked();
        if (keepNum < 0) {
            throw new IllegalArgumentException(
                    "Snapshot keep-num must be non-negative: " + keepNum);
        }
        List<SnapshotManifest> all = this.listManifests();
        boolean manifestEntriesChanged = false;
        List<Path> manifestEntries;
        try (Stream<Path> stream = Files.list(this.manifests)) {
            manifestEntries = stream.collect(Collectors.toList());
        }
        for (Path path : manifestEntries) {
            String name = path.getFileName().toString();
            if (Files.isRegularFile(path, LinkOption.NOFOLLOW_LINKS) &&
                name.startsWith(".manifest-") && name.endsWith(".tmp")) {
                manifestEntriesChanged |= Files.deleteIfExists(path);
            }
        }
        if (keepNum > 0 && all.size() > keepNum) {
            int removeCount = all.size() - keepNum;
            for (SnapshotManifest manifest : all.subList(0, removeCount)) {
                Files.deleteIfExists(
                        this.manifestPath(manifest.getVersion()));
                manifestEntriesChanged = true;
            }
        }
        if (manifestEntriesChanged) {
            // A deleted manifest must not reappear after a crash while its
            // unreferenced objects have already been removed.
            forceDirectory(this.manifests);
        }

        Set<String> referenced = new HashSet<>();
        for (SnapshotManifest retained : this.listManifests()) {
            for (SnapshotFileEntry entry : retained.getFiles()) {
                referenced.add(entry.getSha256());
            }
        }
        List<Path> stored;
        try (Stream<Path> stream = Files.list(this.objects)) {
            stored = stream.collect(Collectors.toList());
        }
        for (Path path : stored) {
            String name = path.getFileName().toString();
            boolean shaName = SHA256_PATTERN.matcher(name).matches();
            if (Files.isRegularFile(path, LinkOption.NOFOLLOW_LINKS) &&
                !referenced.contains(name) && (shaName || name.startsWith("."))) {
                Files.deleteIfExists(path);
            }
        }
    }

    public boolean verify(SnapshotManifest manifest) throws IOException {
        this.validateMetadata(manifest);
        for (SnapshotFileEntry entry : manifest.getFiles()) {
            this.verifyObject(entry);
        }
        return true;
    }

    public void verifyObject(SnapshotFileEntry entry) throws IOException {
        Path object = this.objectPath(entry.getSha256());
        if (!Files.isRegularFile(object, LinkOption.NOFOLLOW_LINKS)) {
            throw new IOException(String.format(
                    "Snapshot object is missing for '%s': %s",
                    entry.getPath(), entry.getSha256()));
        }
        if (Files.size(object) != entry.getSize()) {
            throw new IOException(String.format(
                    "Snapshot object size mismatch for '%s': %s",
                    entry.getPath(), entry.getSha256()));
        }
        String actual = hashFile(object);
        if (!entry.getSha256().equals(actual)) {
            throw new IOException(String.format(
                    "Snapshot object checksum mismatch for '%s': %s",
                    entry.getPath(), entry.getSha256()));
        }
    }

    /**
     * Verify and restore every file of a manifest into a new or empty
     * directory. Objects are hashed while they are copied, so a corrupt
     * object never reaches the server staging directory silently.
     */
    public long materialize(SnapshotManifest manifest, Path target)
                            throws IOException {
        this.validateMetadata(manifest);
        Path targetDir = Objects.requireNonNull(target, "restore target")
                                 .toAbsolutePath().normalize();
        boolean createdTarget = false;
        if (Files.exists(targetDir, LinkOption.NOFOLLOW_LINKS)) {
            if (!Files.isDirectory(targetDir, LinkOption.NOFOLLOW_LINKS)) {
                throw new IOException(
                        "Restore target is not a directory: " + targetDir);
            }
            if (!isDirectoryEmpty(targetDir)) {
                throw new IOException(
                        "Restore target directory is not empty: " + targetDir);
            }
        } else {
            Files.createDirectories(targetDir);
            createdTarget = true;
        }

        long totalBytes = 0;
        try {
            for (SnapshotFileEntry entry : manifest.getFiles()) {
                Path destination = resolveEntry(targetDir, entry.getPath());
                Path parent = destination.getParent();
                if (parent != null) {
                    Files.createDirectories(parent);
                }
                totalBytes += this.copyAndVerifyObject(entry, destination);
            }
            // The staging tree is renamed as one directory. Make every entry
            // inside it durable before publishing that rename.
            forceDirectoryTree(targetDir);
            return totalBytes;
        } catch (IOException | RuntimeException e) {
            if (createdTarget) {
                deleteRecursivelyQuietly(targetDir);
            } else {
                deleteContentsQuietly(targetDir);
            }
            throw e;
        }
    }

    private long copyAndVerifyObject(SnapshotFileEntry entry, Path destination)
                                     throws IOException {
        Path object = this.objectPath(entry.getSha256());
        if (!Files.isRegularFile(object, LinkOption.NOFOLLOW_LINKS)) {
            throw new IOException(String.format(
                    "Snapshot object is missing for '%s': %s",
                    entry.getPath(), entry.getSha256()));
        }
        if (Files.exists(destination, LinkOption.NOFOLLOW_LINKS)) {
            throw new IOException(
                    "Restore target already contains file: " + destination);
        }
        MessageDigest digest = sha256Digest();
        long copied = 0;
        try (InputStream in = Files.newInputStream(object);
             OutputStream out = Files.newOutputStream(
                     destination, StandardOpenOption.CREATE_NEW,
                     StandardOpenOption.WRITE)) {
            byte[] buffer = new byte[BUFFER_SIZE];
            int length;
            while ((length = in.read(buffer)) >= 0) {
                if (length == 0) {
                    continue;
                }
                out.write(buffer, 0, length);
                digest.update(buffer, 0, length);
                copied += length;
            }
        }
        String actual = toHex(digest.digest());
        if (copied != entry.getSize() ||
            !entry.getSha256().equals(actual)) {
            throw new IOException(String.format(
                    "Snapshot object checksum mismatch for '%s': %s",
                    entry.getPath(), entry.getSha256()));
        }
        forceFile(destination);
        return copied;
    }

    private void validateMetadata(SnapshotManifest manifest) throws IOException {
        if (manifest == null) {
            throw new IOException("Snapshot manifest is missing");
        }
        if (manifest.getFormatVersion() != FORMAT_VERSION) {
            throw new IOException(String.format(
                    "Unsupported snapshot format version: %s (expected %s)",
                    manifest.getFormatVersion(), FORMAT_VERSION));
        }
        if (!this.graph.equals(manifest.getGraph())) {
            throw new IOException(String.format(
                    "Snapshot manifest belongs to graph '%s', expected '%s'",
                    manifest.getGraph(), this.graph));
        }
        if (manifest.getVersion() <= 0) {
            throw new IOException("Snapshot manifest has an invalid version");
        }
        if (manifest.getBackupId() == null ||
            manifest.getBackupId().trim().isEmpty()) {
            throw new IOException("Snapshot manifest has no backup id");
        }
        try {
            SnapshotMode.parse(manifest.getMode());
        } catch (IllegalArgumentException e) {
            throw new IOException("Snapshot manifest has an invalid mode", e);
        }
        Long parent = manifest.getParentVersion();
        if (parent != null &&
            (parent <= 0 || parent >= manifest.getVersion())) {
            throw new IOException(
                    "Snapshot manifest has an invalid parent version");
        }
        if (manifest.getFiles() == null || manifest.getFiles().isEmpty()) {
            throw new IOException("Snapshot manifest has no files");
        }
        if (manifest.getFileCount() != manifest.getFiles().size()) {
            throw new IOException(String.format(
                    "Snapshot file count mismatch: manifest=%s, entries=%s",
                    manifest.getFileCount(), manifest.getFiles().size()));
        }
        Set<String> paths = new HashSet<>();
        long totalBytes = 0;
        for (SnapshotFileEntry entry : manifest.getFiles()) {
            if (entry == null) {
                throw new IOException("Snapshot manifest contains a null file");
            }
            validateRelativePath(entry.getPath());
            if (!paths.add(entry.getPath())) {
                throw new IOException(
                        "Snapshot manifest contains duplicate file: " +
                        entry.getPath());
            }
            if (entry.getSize() < 0) {
                throw new IOException(
                        "Snapshot file has a negative size: " + entry.getPath());
            }
            if (entry.getSha256() == null ||
                !SHA256_PATTERN.matcher(entry.getSha256()).matches()) {
                throw new IOException(
                        "Snapshot file has an invalid checksum: " +
                    entry.getPath());
            }
            String identity = entry.getImmutableIdentity();
            if (identity != null &&
                !IMMUTABLE_IDENTITY_PATTERN.matcher(identity).matches()) {
                throw new IOException(
                        "Snapshot file has an invalid immutable identity: " +
                        entry.getPath());
            }
            totalBytes += entry.getSize();
        }
        if (manifest.getTotalBytes() != totalBytes) {
            throw new IOException(String.format(
                    "Snapshot byte count mismatch: manifest=%s, entries=%s",
                    manifest.getTotalBytes(), totalBytes));
        }
        if (manifest.getAddedFileCount() < 0 ||
            manifest.getAddedFileCount() > manifest.getFileCount() ||
            manifest.getAddedBytes() < 0 ||
            manifest.getAddedBytes() > manifest.getTotalBytes() ||
            manifest.getDeletedFileCount() < 0) {
            throw new IOException("Snapshot manifest has invalid statistics");
        }
    }

    private static String relativePath(Path root, Path file) throws IOException {
        Path relative = root.relativize(file);
        String path = relative.toString().replace('\\', '/');
        validateRelativePath(path);
        return path;
    }

    private static void validateRelativePath(String path) throws IOException {
        if (path == null || path.isEmpty() || path.startsWith("/") ||
            path.indexOf('\\') >= 0 || path.indexOf(':') >= 0) {
            throw new IOException("Invalid snapshot file path: " + path);
        }
        String[] segments = path.split("/", -1);
        for (String segment : segments) {
            if (segment.isEmpty() || segment.equals(".") ||
                segment.equals("..")) {
                throw new IOException("Invalid snapshot file path: " + path);
            }
        }
    }

    private static Path resolveEntry(Path root, String relative)
                                     throws IOException {
        validateRelativePath(relative);
        Path resolved = root.resolve(relative).normalize();
        if (!resolved.startsWith(root) || resolved.equals(root)) {
            throw new IOException(
                    "Snapshot file path escapes restore target: " + relative);
        }
        return resolved;
    }

    private Path objectPath(String sha256) throws IOException {
        if (sha256 == null || !SHA256_PATTERN.matcher(sha256).matches()) {
            throw new IOException("Invalid snapshot object checksum: " + sha256);
        }
        return this.objects.resolve(sha256);
    }

    private Path manifestPath(long version) {
        return this.manifests.resolve(
                String.format(Locale.ROOT, "%08d.json", version));
    }

    private static boolean isDirectoryEmpty(Path directory) throws IOException {
        try (Stream<Path> stream = Files.list(directory)) {
            return !stream.findAny().isPresent();
        }
    }

    private static void deleteRecursivelyQuietly(Path directory) {
        try {
            if (!Files.exists(directory, LinkOption.NOFOLLOW_LINKS)) {
                return;
            }
            List<Path> paths;
            try (Stream<Path> stream = Files.walk(directory)) {
                paths = stream.sorted(Comparator.reverseOrder())
                              .collect(Collectors.toList());
            }
            for (Path path : paths) {
                Files.deleteIfExists(path);
            }
        } catch (IOException ignored) {
            // The original failure is more useful than cleanup noise.
        }
    }

    private static void deleteContentsQuietly(Path directory) {
        try (Stream<Path> stream = Files.list(directory)) {
            List<Path> children = stream.collect(Collectors.toList());
            for (Path child : children) {
                if (Files.isDirectory(child, LinkOption.NOFOLLOW_LINKS)) {
                    deleteRecursivelyQuietly(child);
                } else {
                    Files.deleteIfExists(child);
                }
            }
        } catch (IOException ignored) {
            // The original failure is more useful than cleanup noise.
        }
    }

    private static void forceDirectoryTree(Path root) throws IOException {
        List<Path> directories;
        try (Stream<Path> stream = Files.walk(root)) {
            directories = stream.filter(path -> Files.isDirectory(
                                          path, LinkOption.NOFOLLOW_LINKS))
                                .sorted(Comparator.reverseOrder())
                                .collect(Collectors.toList());
        }
        for (Path directory : directories) {
            forceDirectory(directory);
        }
    }

    /**
     * Flush a directory's entry changes where the filesystem supports opening
     * directories as channels. Windows does not expose that operation, so its
     * protection remains the file-content fsync and atomic rename.
     */
    public static void forceDirectory(Path directory) throws IOException {
        if (WINDOWS) {
            return;
        }
        try (FileChannel channel = FileChannel.open(
                directory, StandardOpenOption.READ)) {
            channel.force(true);
        } catch (UnsupportedOperationException e) {
            // Some providers do not expose directory channels.
        }
    }

    private boolean objectAvailable(String sha256, long size)
                                    throws IOException {
        Path object = this.objectPath(sha256);
        if (!Files.isRegularFile(object, LinkOption.NOFOLLOW_LINKS) ||
            Files.size(object) != size) {
            return false;
        }
        return true;
    }

    private static String hashFile(Path file) throws IOException {
        MessageDigest digest = sha256Digest();
        try (InputStream in = Files.newInputStream(file)) {
            byte[] buffer = new byte[BUFFER_SIZE];
            int length;
            while ((length = in.read(buffer)) >= 0) {
                if (length > 0) {
                    digest.update(buffer, 0, length);
                }
            }
        }
        return toHex(digest.digest());
    }

    private static void forceFile(Path file) throws IOException {
        try (FileChannel channel = FileChannel.open(
                file, StandardOpenOption.WRITE)) {
            channel.force(true);
        }
    }

    private static MessageDigest sha256Digest() {
        try {
            return MessageDigest.getInstance("SHA-256");
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException("SHA-256 is not available", e);
        }
    }

    private static String toHex(byte[] bytes) {
        StringBuilder builder = new StringBuilder(bytes.length * 2);
        for (byte value : bytes) {
            builder.append(Character.forDigit((value >>> 4) & 0xF, 16));
            builder.append(Character.forDigit(value & 0xF, 16));
        }
        return builder.toString();
    }
}
