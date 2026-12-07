/*
 *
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

package org.apache.hugegraph.service.load;

import java.io.File;
import java.io.IOException;
import java.io.OutputStream;
import java.nio.file.DirectoryStream;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.nio.file.StandardCopyOption;
import java.nio.file.attribute.BasicFileAttributes;
import java.security.SecureRandom;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.Date;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.locks.ReadWriteLock;
import java.util.function.LongConsumer;
import java.util.stream.Collectors;

import org.apache.commons.io.FileUtils;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Isolation;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.multipart.MultipartFile;

import org.apache.hugegraph.config.HugeConfig;
import org.apache.hugegraph.entity.enums.FileMappingStatus;
import org.apache.hugegraph.entity.load.FileMapping;
import org.apache.hugegraph.entity.load.FileSetting;
import org.apache.hugegraph.entity.load.FileUploadResult;
import org.apache.hugegraph.entity.load.JobManager;
import org.apache.hugegraph.exception.InternalException;
import org.apache.hugegraph.mapper.load.FileMappingMapper;
import org.apache.hugegraph.mapper.load.JobManagerMapper;
import org.apache.hugegraph.options.HubbleOptions;
import org.apache.hugegraph.util.HubbleUtil;
import org.apache.hugegraph.util.PageUtil;
import com.baomidou.mybatisplus.core.conditions.query.QueryWrapper;
import com.baomidou.mybatisplus.core.metadata.IPage;
import com.baomidou.mybatisplus.core.toolkit.Wrappers;
import com.baomidou.mybatisplus.extension.plugins.pagination.Page;

import lombok.extern.log4j.Log4j2;

@Log4j2
@Service
public class FileMappingService {

    public static final String CONN_PREIFX = "graph-connection-";
    public static final String JOB_PREIFX = "job-";
    public static final String FILE_PREIFX = "file-mapping-";

    private static final String TOKEN_SUFFIX_CHARS =
            "0123456789abcdefghijklmnopqrstuvwxyz";
    private static final int TOKEN_SUFFIX_LENGTH = 4;
    private static final SecureRandom TOKEN_RANDOM = new SecureRandom();

    @Autowired
    private HugeConfig config;
    @Autowired
    private FileMappingMapper mapper;
    @Autowired
    private JobManagerMapper jobManagerMapper;
    @Autowired
    private LoadTaskService taskService;

    private final Map<String, ReadWriteLock> uploadingTokenLocks;

    public FileMappingService() {
        this.uploadingTokenLocks = new ConcurrentHashMap<>();
    }

    public Map<String, ReadWriteLock> getUploadingTokenLocks() {
        return this.uploadingTokenLocks;
    }

    public FileMapping get(int id) {
        return this.mapper.selectById(id);
    }

    public FileMapping get(String graphSpace, String graph, int jobId, int id) {
        QueryWrapper<FileMapping> query = Wrappers.query();
        query.eq("id", id)
             .eq("graphspace", graphSpace)
             .eq("graph", graph)
             .eq("job_id", jobId);
        return this.mapper.selectOne(query);
    }

    public FileMapping get(String graphSpace, String graph, int jobId,
                           String fileName) {
        QueryWrapper<FileMapping> query = Wrappers.query();
        query.eq("graphspace", graphSpace)
             .eq("graph", graph)
             .eq("job_id", jobId)
             .eq("name", fileName);
        return this.mapper.selectOne(query);
    }

    public List<FileMapping> listAll() {
        return this.mapper.selectList(null);
    }

    public List<FileMapping> listByJob(int jobId) {
        QueryWrapper<FileMapping> query = Wrappers.query();
        query.eq("job_id", jobId);
        return this.mapper.selectList(query);
    }

    public List<FileMapping> listByJob(String graphSpace, String graph,
                                       int jobId) {
        QueryWrapper<FileMapping> query = Wrappers.query();
        query.eq("graphspace", graphSpace)
             .eq("graph", graph)
             .eq("job_id", jobId);
        return this.mapper.selectList(query);
    }

    public IPage<FileMapping> list(String graphSpace, String graph, int jobId,
                                   int pageNo, int pageSize) {
        QueryWrapper<FileMapping> query = Wrappers.query();
        query.eq("graphspace", graphSpace);
        query.eq("graph", graph);
        query.eq("job_id", jobId);
        query.eq("file_status", FileMappingStatus.COMPLETED.getValue());
        query.orderByDesc("create_time");
        Page<FileMapping> page = new Page<>(pageNo,
                                            PageUtil.boundedSize(pageSize));
        return this.mapper.selectPage(page, query);
    }

    @Transactional(isolation = Isolation.READ_COMMITTED)
    public void save(FileMapping mapping) {
        if (this.mapper.insert(mapping) != 1) {
            throw new InternalException("entity.insert.failed", mapping);
        }
    }

    @Transactional(isolation = Isolation.READ_COMMITTED)
    public void update(FileMapping mapping) {
        if (this.mapper.updateById(mapping) != 1) {
            throw new InternalException("entity.update.failed", mapping);
        }
    }

    @Transactional(isolation = Isolation.READ_COMMITTED)
    public void remove(int id) {
        if (this.mapper.deleteById(id) != 1) {
            throw new InternalException("entity.delete.failed", id);
        }
    }

    @Transactional(isolation = Isolation.READ_COMMITTED)
    public void detachFromJob(int mappingId, int jobId) {
        if (this.mapper.detachFromJob(mappingId, jobId) != 1) {
            throw new InternalException("entity.update.failed", mappingId);
        }
    }

    public String generateFileToken(int jobId, String fileName) {
        // Tokens are opaque to clients and bound to this job and filename.
        return this.fileTokenPrefix(jobId, fileName) +
               HubbleUtil.nowTime().getEpochSecond() + "-" +
               randomTokenSuffix();
    }

    public boolean matchesFileToken(int jobId, String fileName, String token) {
        return token != null && token.startsWith(this.fileTokenPrefix(jobId, fileName));
    }

    private static String randomTokenSuffix() {
        StringBuilder suffix = new StringBuilder(TOKEN_SUFFIX_LENGTH);
        for (int i = 0; i < TOKEN_SUFFIX_LENGTH; i++) {
            int index = TOKEN_RANDOM.nextInt(TOKEN_SUFFIX_CHARS.length());
            suffix.append(TOKEN_SUFFIX_CHARS.charAt(index));
        }
        return suffix.toString();
    }

    public long projectedPartSize(Path directory, String fileName,
                                  int index, long chunkSize) {
        if (Files.notExists(directory) || Files.isRegularFile(directory)) {
            return chunkSize;
        }
        try {
            long projected = chunkSize;
            for (UploadPart part : this.readParts(directory, fileName)) {
                if (part.index() != index) {
                    projected = Math.addExact(projected, part.size());
                }
            }
            return projected;
        } catch (IOException | ArithmeticException e) {
            throw new InternalException("load.upload.merge-file.failed", e);
        }
    }

    public FileUploadResult uploadFile(MultipartFile srcFile, String fileName,
                                       int index, String dirPath) {
        FileUploadResult result = new FileUploadResult();
        result.setName(fileName);
        result.setSize(srcFile.getSize());

        Path directory = Path.of(dirPath);
        Path destFile = directory.resolve(fileName + "-" + index);
        Path pendingPart = null;
        try {
            this.checkUsableSpace(directory, srcFile.getSize());
            pendingPart = Files.createTempFile(directory, ".part-", ".tmp");
            srcFile.transferTo(pendingPart.toFile().getAbsoluteFile());
            if (Files.size(pendingPart) != srcFile.getSize()) {
                throw new IOException("The uploaded part size changed during transfer");
            }
            Files.move(pendingPart, destFile, StandardCopyOption.ATOMIC_MOVE,
                       StandardCopyOption.REPLACE_EXISTING);
            result.setStatus(FileUploadResult.Status.SUCCESS);
        } catch (Exception e) {
            log.error("Failed to save upload file part {}-{}", fileName, index, e);
            result.setStatus(FileUploadResult.Status.FAILURE);
            result.setCause(e.getMessage());
        } finally {
            this.deleteTemporaryUpload(pendingPart);
        }
        return result;
    }

    // The caller holds the upload file lock. A negative size means the upload is incomplete.
    public long tryMergePartFiles(String dirPath, String fileName, int total,
                                  LongConsumer validateSize) {
        Path directory = Path.of(dirPath);
        Path temporary = null;
        boolean cleanup = true;
        try {
            List<UploadPart> parts = this.readParts(directory, fileName);
            if (parts.size() != total) {
                return -1L;
            }
            parts.sort(Comparator.comparingInt(UploadPart::index));
            long size = 0L;
            for (int i = 0; i < total; i++) {
                UploadPart part = parts.get(i);
                if (part.index() != i) {
                    throw new InternalException("load.upload.merge-file.failed");
                }
                size = Math.addExact(size, part.size());
            }
            validateSize.accept(size);

            if (total > 1) {
                this.checkUsableSpace(directory, size);
            }
            temporary = Files.createTempDirectory(directory.getParent(), "..upload-");
            Path merged = temporary.resolve("merged");
            if (total > 1) {
                try (OutputStream output = Files.newOutputStream(merged)) {
                    for (UploadPart part : parts) {
                        long written = Files.copy(part.path(), output);
                        if (written != part.size()) {
                            throw new IOException("An upload part changed during merge");
                        }
                    }
                }
            }
            Path savedParts = temporary.resolve("parts");
            // Keep the original files until the merged result is in place.
            Files.move(directory, savedParts, StandardCopyOption.ATOMIC_MOVE);
            try {
                Path source = total == 1 ?
                              savedParts.resolve(parts.get(0).path().getFileName()) : merged;
                Files.move(source, directory, StandardCopyOption.ATOMIC_MOVE);
            } catch (IOException failure) {
                try {
                    Files.move(savedParts, directory, StandardCopyOption.ATOMIC_MOVE);
                } catch (IOException restoreFailure) {
                    cleanup = false;
                    this.deleteTemporaryUpload(merged);
                    log.error("Failed to restore upload parts from {}", savedParts, restoreFailure);
                    failure.addSuppressed(restoreFailure);
                }
                throw failure;
            }
            return size;
        } catch (IOException | ArithmeticException e) {
            log.error("Failed to merge upload parts in {}", directory, e);
            throw new InternalException("load.upload.merge-file.failed", e);
        } finally {
            if (cleanup) {
                this.deleteTemporaryUpload(temporary);
            }
        }
    }

    private List<UploadPart> readParts(Path directory, String fileName)
            throws IOException {
        String prefix = fileName + "-";
        List<UploadPart> parts = new ArrayList<>();
        try (DirectoryStream<Path> files = Files.newDirectoryStream(directory)) {
            for (Path file : files) {
                String name = file.getFileName().toString();
                if (!name.startsWith(prefix)) {
                    continue;
                }
                String suffix = name.substring(prefix.length());
                int index;
                try {
                    index = Integer.parseInt(suffix);
                } catch (NumberFormatException e) {
                    continue;
                }
                if (index < 0 || !suffix.equals(Integer.toString(index))) {
                    continue;
                }
                BasicFileAttributes attrs = Files.readAttributes(file, BasicFileAttributes.class,
                                                                  LinkOption.NOFOLLOW_LINKS);
                if (!attrs.isRegularFile()) {
                    throw new IOException("An upload part is not a regular file");
                }
                parts.add(new UploadPart(file, index, attrs.size()));
            }
        }
        return parts;
    }

    private void checkUsableSpace(Path directory, long needed) throws IOException {
        // Advisory only. Concurrent disk writers and servlet multipart spooling are outside this check.
        if (Files.getFileStore(directory).getUsableSpace() < needed) {
            throw new IOException("Not enough disk space to stage the upload");
        }
    }

    private void deleteTemporaryUpload(Path path) {
        if (path == null) {
            return;
        }
        try {
            if (Files.isDirectory(path, LinkOption.NOFOLLOW_LINKS)) {
                FileUtils.deleteDirectory(path.toFile());
            } else {
                Files.deleteIfExists(path);
            }
        } catch (IOException e) {
            log.warn("Failed to remove temporary upload {}", path, e);
        }
    }

    private record UploadPart(Path path, int index, long size) {
    }

    public void extractColumns(FileMapping mapping) {
        File file = this.requirePathUnderUploadRoot(mapping.getPath());
        FileSetting setting = mapping.getFileSetting();
        FilePreviewReader.Columns columns = FilePreviewReader.read(file.toPath(), setting);
        setting.setColumnNames(columns.names());
        setting.setColumnValues(columns.values());
    }

    public String moveToNextLevelDir(FileMapping mapping) {
        File currFile = this.requirePathUnderUploadRoot(mapping.getPath());
        String destPath = Paths.get(currFile.getParentFile().getPath(),
                                    FILE_PREIFX + mapping.getId())
                               .toString();
        File destDir = new File(destPath);
        try {
            FileUtils.moveFileToDirectory(currFile, destDir, true);
        } catch (IOException e) {
            this.remove(mapping.getId());
            throw new InternalException(
                      "Failed to move file to next level directory");
        }
        return Paths.get(destPath, currFile.getName()).toString();
    }

    public void restoreMovedUpload(String movedPath, String originalPath) {
        File movedFile = this.requirePathUnderUploadRoot(movedPath);
        File originalFile = this.requirePathUnderUploadRoot(originalPath);
        if (!movedFile.exists()) {
            if (originalFile.exists()) {
                return;
            }
            throw new InternalException(
                      "Failed to restore upload file after database rollback");
        }
        try {
            originalFile = this.requirePathUnderUploadRoot(originalPath);
            FileUtils.moveFile(movedFile, originalFile);
        } catch (IOException e) {
            throw new InternalException(
                      "Failed to restore upload file after database rollback",
                      e);
        }

        File movedDirectory = movedFile.getParentFile();
        String[] children = movedDirectory == null ? null :
                            movedDirectory.list();
        if (children != null && children.length == 0 &&
            !movedDirectory.delete()) {
            log.warn("Failed to remove empty upload directory {}",
                     movedDirectory);
        }
    }

    public void deleteDiskFile(FileMapping mapping) {
        File file = this.requirePathUnderUploadRoot(mapping.getPath());
        if (file.isDirectory()) {
            this.deletePathIfExists(file, mapping.getId());
        } else {
            File parentDir = file.getParentFile();
            if (parentDir == null) {
                log.info("Skip deleting file mapping {} because {} has no " +
                         "parent directory", mapping.getId(), mapping.getPath());
                return;
            }
            this.deletePathIfExists(parentDir, mapping.getId());
        }
    }

    public void cleanupMappings(List<FileMapping> mappings) {
        for (FileMapping mapping : mappings) {
            this.tryCleanupMapping(mapping);
        }
    }

    @Scheduled(fixedRate = 10 * 60 * 1000, scheduler = "maintenanceScheduler")
    public void deleteOrphanedJobFiles() {
        this.cleanupMappings(this.listOrphanedJobFiles());
    }

    @Scheduled(fixedRate = 10 * 60 * 1000, scheduler = "maintenanceScheduler")
    public void deleteUnfinishedFile() {
        QueryWrapper<FileMapping> query = Wrappers.query();
        query.in("file_status", FileMappingStatus.UPLOADING.getValue(),
                 FileMappingStatus.FAILURE.getValue());
        List<FileMapping> mappings = this.mapper.selectList(query);
        long threshold = this.config.get(
                         HubbleOptions.UPLOAD_FILE_MAX_TIME_CONSUMING) * 1000;
        Date now = HubbleUtil.nowDate();
        for (FileMapping mapping : mappings) {
            Date updateTime = mapping.getUpdateTime();
            long duration = now.getTime() - updateTime.getTime();
            if (duration > threshold) {
                this.tryDeleteUnfinishedMapping(mapping);
            }
        }
    }

    public File requirePathUnderUploadRoot(String filePath) {
        return this.requirePathUnderUploadRoot(new File(filePath));
    }

    private void deletePathIfExists(File path, int mappingId) {
        File safePath = this.requirePathUnderUploadRoot(path);
        if (!safePath.exists()) {
            log.info("Skip deleting path {} for mapping {} because it no " +
                     "longer exists", safePath, mappingId);
            return;
        }

        log.info("Prepare to delete directory {}", safePath);
        try {
            FileUtils.forceDelete(safePath);
        } catch (IOException e) {
            throw new InternalException("Failed to delete directory " +
                                        "corresponded to the file id %s, " +
                                        "please delete it manually",
                                        e, mappingId);
        }
    }

    private List<FileMapping> listOrphanedJobFiles() {
        List<FileMapping> mappings = this.mapper.selectList(null);
        if (mappings.isEmpty()) {
            return Collections.emptyList();
        }

        Set<Integer> jobIds = mappings.stream()
                                      .map(FileMapping::getJobId)
                                      .filter(jobId -> jobId != null)
                                      .collect(Collectors.toSet());
        if (jobIds.isEmpty()) {
            return new ArrayList<>(mappings);
        }

        List<JobManager> jobs = this.jobManagerMapper.selectBatchIds(jobIds);
        Set<Integer> existingJobIds = jobs.stream()
                                          .map(JobManager::getId)
                                          .collect(Collectors.toCollection(
                                                  HashSet::new));
        return mappings.stream()
                       .filter(mapping -> mapping.getJobId() == null ||
                                          !existingJobIds.contains(
                                                  mapping.getJobId()))
                       .collect(Collectors.toList());
    }

    private void tryCleanupMapping(FileMapping mapping) {
        if (mapping.getJobId() != null) {
            this.removeUploadingTokens(mapping.getJobId(), mapping.getName());
        }
        try {
            this.deleteDiskFile(mapping);
            this.removeCleanupRecord(mapping.getId());
        } catch (RuntimeException e) {
            log.warn("Failed to cleanup disk file for mapping {} at {}",
                     mapping.getId(), mapping.getPath(), e);
        }
    }

    private void removeCleanupRecord(int mappingId) {
        int deleted = this.mapper.deleteById(mappingId);
        if (deleted == 1) {
            return;
        }
        if (deleted == 0) {
            log.info("Skip removing file mapping {} because it no longer " +
                     "exists", mappingId);
            return;
        }
        throw new InternalException("entity.delete.failed", mappingId);
    }

    private File requirePathUnderUploadRoot(File file) {
        Path uploadRootPath = this.normalizePath(new File(
                this.config.get(HubbleOptions.UPLOAD_FILE_LOCATION)));
        Path targetPath = this.normalizePath(file);
        if (!targetPath.startsWith(uploadRootPath)) {
            throw new InternalException("load.upload.file.path.outside-root",
                                        targetPath, uploadRootPath);
        }
        return targetPath.toFile();
    }

    private Path normalizePath(File file) {
        Path path = file.toPath().toAbsolutePath().normalize();
        try {
            if (file.exists()) {
                return path.toRealPath();
            }
            Path existing = path.getParent();
            while (existing != null && !Files.exists(existing)) {
                existing = existing.getParent();
            }
            if (existing != null) {
                Path resolvedParent = existing.toRealPath();
                return resolvedParent.resolve(existing.relativize(path))
                                     .normalize();
            }
        } catch (IOException e) {
            throw new InternalException("Failed to resolve upload path '%s'",
                                        e, file);
        }
        return path;
    }

    private void tryDeleteUnfinishedMapping(FileMapping mapping) {
        if (mapping.getJobId() == null) {
            this.tryCleanupMapping(mapping);
            return;
        }
        try (LoadTaskService.TaskReservation reservation = this.taskService.reserveJob(mapping.getJobId())) {
            FileMapping current = this.get(mapping.getId());
            if (current == null || (current.getFileStatus() != FileMappingStatus.UPLOADING &&
                                    current.getFileStatus() != FileMappingStatus.FAILURE)) {
                return;
            }
            long threshold = this.config.get(HubbleOptions.UPLOAD_FILE_MAX_TIME_CONSUMING) * 1000;
            if (HubbleUtil.nowDate().getTime() - current.getUpdateTime().getTime() <= threshold) {
                return;
            }
            this.removeUploadingTokens(mapping.getJobId(), mapping.getName());
            this.deleteUnfinishedMapping(current);
        }
    }

    private void deleteUnfinishedMapping(FileMapping mapping) {
        String filePath = mapping.getPath();
        try {
            File file = this.requirePathUnderUploadRoot(filePath);
            if (file.exists()) {
                FileUtils.forceDelete(file);
            }
        } catch (IOException e) {
            log.warn("Failed to delete expired uploading file {}",
                     filePath, e);
            return;
        } catch (RuntimeException e) {
            log.warn("Skip deleting expired uploading file {} because the " +
                     "path is invalid", filePath, e);
            return;
        }
        this.remove(mapping.getId());
    }

    public void removeUploadingTokens(int jobId, String fileName) {
        String prefix = this.fileTokenPrefix(jobId, fileName);
        this.uploadingTokenLocks.keySet().removeIf(token -> token.startsWith(prefix));
    }

    public void removeJobUploadingTokens(int jobId) {
        String prefix = jobId + "-";
        this.uploadingTokenLocks.keySet().removeIf(token -> token.startsWith(prefix));
    }

    private String fileTokenPrefix(int jobId, String fileName) {
        return jobId + "-" + HubbleUtil.md5(fileName) + "-";
    }
}
