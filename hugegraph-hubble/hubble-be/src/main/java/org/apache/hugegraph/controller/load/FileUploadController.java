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

package org.apache.hugegraph.controller.load;

import static org.apache.hugegraph.service.load.FileMappingService.CONN_PREIFX;
import static org.apache.hugegraph.service.load.FileMappingService.JOB_PREIFX;

import java.io.File;
import java.io.IOException;
import java.nio.file.FileAlreadyExistsException;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.Collections;
import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.locks.ReadWriteLock;
import java.util.concurrent.locks.ReentrantReadWriteLock;

import org.apache.hugegraph.controller.BaseController;
import org.apache.commons.io.FileUtils;
import org.apache.commons.io.FilenameUtils;
import org.apache.commons.lang.StringUtils;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.multipart.MultipartFile;

import org.apache.hugegraph.common.Constant;
import org.apache.hugegraph.config.HugeConfig;
import org.apache.hugegraph.entity.enums.FileMappingStatus;
import org.apache.hugegraph.entity.enums.JobStatus;
import org.apache.hugegraph.entity.load.FileMapping;
import org.apache.hugegraph.entity.load.FileUploadResult;
import org.apache.hugegraph.entity.load.JobManager;
import org.apache.hugegraph.exception.ExternalException;
import org.apache.hugegraph.exception.InternalException;
import org.apache.hugegraph.options.HubbleOptions;
import org.apache.hugegraph.service.load.FileMappingService;
import org.apache.hugegraph.service.load.FileMappingService.MergedUpload;
import org.apache.hugegraph.service.load.JobManagerService;
import org.apache.hugegraph.util.CollectionUtil;
import org.apache.hugegraph.util.Ex;
import org.apache.hugegraph.util.FileUtil;
import org.apache.hugegraph.util.HubbleUtil;

import lombok.extern.log4j.Log4j2;

@Log4j2
@RestController
@RequestMapping(Constant.API_VERSION + "graphspaces/{graphspace}/graphs" +
        "/{graph}/job-manager/{jobId}/upload-file")
public class FileUploadController extends BaseController {

    @Autowired
    private HugeConfig config;
    @Autowired
    private FileMappingService service;
    @Autowired
    private JobManagerService jobService;

    @GetMapping("token")
    public Map<String, String> fileToken(
                                         @PathVariable("graphspace") String graphSpace,
                                         @PathVariable("graph") String graph,
                                         @PathVariable("jobId") int jobId,
                                         @RequestParam("names")
                                         List<String> fileNames) {
        this.requireGraphSpaceWrite(graphSpace);
        try (var reservation = this.jobService.reserveUpload(jobId)) {
            Ex.check(this.jobService.get(graphSpace, graph, jobId) != null,
                     "job-manager.not-exist.id", jobId);
            Ex.check(CollectionUtil.allUnique(fileNames),
                     "load.upload.file.duplicate-name");
            Map<String, String> tokens = new HashMap<>();
            Map<String, ReadWriteLock> reservations = new HashMap<>();
            try {
                for (String fileName : fileNames) {
                    this.checkFileNameValid(fileName);
                    synchronized (this.service) {
                        String token = this.service.generateFileToken(jobId, fileName);
                        // Aliases for one physical file share its existing native lock.
                        ReadWriteLock lock = this.uploadingTokenLocks().entrySet().stream()
                                .filter(entry -> this.service.matchesFileToken(jobId, fileName, entry.getKey()))
                                .map(Map.Entry::getValue).findFirst().orElseGet(ReentrantReadWriteLock::new);
                        ReadWriteLock previous = this.uploadingTokenLocks().putIfAbsent(token, lock);
                        Ex.check(previous == null, "load.upload.file.token.existed");
                        reservations.put(token, lock);
                        tokens.put(fileName, token);
                    }
                }
                return tokens;
            } catch (RuntimeException e) {
                reservations.forEach((token, lock) -> {
                    this.uploadingTokenLocks().remove(token, lock);
                });
                throw e;
            }
        }
    }

    @PostMapping
    public FileUploadResult upload(@PathVariable("graphspace") String graphSpace,
                                   @PathVariable("graph") String graph,
                                   @PathVariable("jobId") int jobId,
                                   @RequestParam("file") MultipartFile file,
                                   @RequestParam("name") String fileName,
                                   @RequestParam(value = "size",
                                                 required = false)
                                   Long fileSize,
                                   @RequestParam("token") String token,
                                   @RequestParam("total") int total,
                                   @RequestParam("index") int index) {
        this.requireGraphSpaceWrite(graphSpace);
        try (var reservation = this.jobService.reserveUpload(jobId)) {
            this.checkTotalAndIndexValid(total, index);
            this.checkFileNameValid(fileName);
            this.checkFileNameMatchToken(jobId, fileName, token);
            JobManager jobEntity = this.jobService.get(graphSpace, graph, jobId);
            Long sourceFileSize = this.resolveSourceFileSize(file, fileSize,
                                                             total, index);
            this.checkFileValid(graphSpace, graph, jobId, jobEntity, file, fileName);
            // Check this file deleted before
            ReadWriteLock lock = this.uploadingTokenLocks().get(token);
            FileUploadResult result;
            if (lock == null) {
                return this.deletedUploadResult(file);
            }

            if (jobEntity.getJobStatus() == JobStatus.DEFAULT) {
                jobEntity.setJobStatus(JobStatus.UPLOADING);
                this.jobService.update(jobEntity);
            }
            lock.writeLock().lock();
            try {
                if (this.uploadingTokenLocks().get(token) != lock) {
                    return this.deletedUploadResult(file);
                }
                // Do not recreate directories for a revoked token waiting on its lock.
                String legacyPath = this.generateFilePath(graphSpace, graph, jobId, fileName);
                UploadReservation reserved;
                synchronized (this.service) {
                    reserved = this.reserveUploadQuota(graphSpace, graph, jobId,
                                                       fileName, legacyPath, sourceFileSize,
                                                       index, file.getSize());
                }
                String filePath = reserved.mapping().getPath();
                result = this.service.uploadFile(file, fileName, index, filePath);
                if (result.getStatus() == FileUploadResult.Status.FAILURE) {
                    synchronized (this.service) {
                        this.restoreUploadQuota(reserved);
                    }
                    return result;
                }
                synchronized (this.service) {
                    // Verify the existence of fragmented files
                    FileMapping mapping = this.service.get(graphSpace, graph, jobId,
                                                           fileName);
                    if (mapping == null) {
                        mapping = reserved.mapping();
                    }
                    Ex.check(mapping != null, "load.file-mapping.not-exist.name",
                             fileName);
                    if (mapping.getFileStatus() == FileMappingStatus.COMPLETED) {
                        result.setId(mapping.getId());
                        this.service.removeUploadingTokens(jobId, fileName);
                        return result;
                    }
                    mapping.setUpdateTime(HubbleUtil.nowDate());
                    int mappingId = mapping.getId();
                    MergedUpload merged = this.service.tryMergePartFiles(filePath, fileName, total, size -> {
                        JobManager currentJob = this.jobService.get(graphSpace, graph, jobId);
                        Ex.check(currentJob != null, "job-manager.not-exist.id", jobId);
                        long reservedUploadingSize = this.sumReservedUploadingSize(jobId, mappingId);
                        this.checkFileSizeLimit(size, currentJob.getJobSize(), reservedUploadingSize);
                    });
                    if (merged == null) {
                        this.service.update(mapping);
                        return result;
                    }
                    this.finalizeUpload(mapping, merged);
                    result.setId(mapping.getId());
                    // Remove uploading file token
                    this.service.removeUploadingTokens(jobId, fileName);
                }
                return result;
            } finally {
                lock.writeLock().unlock();
            }
        }
    }

    private FileUploadResult deletedUploadResult(MultipartFile file) {
        FileUploadResult result = new FileUploadResult();
        result.setName(file.getOriginalFilename());
        result.setSize(file.getSize());
        result.setStatus(FileUploadResult.Status.FAILURE);
        result.setCause("File has been deleted");
        return result;
    }

    private void finalizeUpload(FileMapping mapping, MergedUpload merged) {
        try {
            mapping.setPath(merged.path().toString());
            this.service.extractColumns(mapping);
            mapping.setFileStatus(FileMappingStatus.COMPLETED);
            mapping.setTotalLines(FileUtil.countLines(mapping.getPath()));
            mapping.setTotalSize(merged.size());
        } catch (RuntimeException failure) {
            this.service.finishMergedUpload(merged, false);
            throw failure;
        }

        try {
            this.jobService.completeUpload(mapping);
        } catch (RuntimeException failure) {
            try {
                // An unconfirmed commit must keep both the upload and its source parts.
                FileMapping persisted = this.service.get(mapping.getId());
                if (persisted != null && persisted.getFileStatus() == FileMappingStatus.UPLOADING) {
                    this.service.finishMergedUpload(merged, false);
                }
            } catch (RuntimeException readFailure) {
                failure.addSuppressed(readFailure);
            }
            throw failure;
        }
        this.service.finishMergedUpload(merged, true);
    }

    @DeleteMapping
    public Boolean delete(@PathVariable("graphspace") String graphSpace,
                          @PathVariable("graph") String graph,
                          @PathVariable("jobId") int jobId,
                          @RequestParam("name") String fileName,
                          @RequestParam("token") String token) {
        this.requireGraphSpaceWrite(graphSpace);
        try (var reservation = this.jobService.reserveJob(jobId)) {
            this.checkFileNameValid(fileName);
            this.checkFileNameMatchToken(jobId, fileName, token);
            JobManager jobEntity = this.jobService.get(graphSpace, graph, jobId);
            Ex.check(jobEntity != null, "job-manager.not-exist.id", jobId);
            Ex.check(jobEntity.getJobStatus() == JobStatus.UPLOADING ||
                     jobEntity.getJobStatus() == JobStatus.MAPPING ||
                     jobEntity.getJobStatus() == JobStatus.SETTING,
                     "deleted.file.no-permission");
            FileMapping mapping = this.service.get(graphSpace, graph, jobId,
                                                   fileName);
            Ex.check(mapping != null, "load.file-mapping.not-exist.name", fileName);

            ReadWriteLock lock = this.uploadingTokenLocks().get(token);
            if (lock != null) {
                lock.writeLock().lock();
            }
            try {
                this.jobService.deleteMappings(jobId,
                                               Collections.singletonList(mapping));
                return true;
            } finally {
                if (lock != null) {
                    lock.writeLock().unlock();
                }
            }
        }
    }

    @PutMapping("next-step")
    public JobManager nextStep(@PathVariable("graphspace") String graphSpace,
                               @PathVariable("graph") String graph,
                               @PathVariable("jobId") int jobId) {
        this.requireGraphSpaceWrite(graphSpace);
        JobManager jobEntity = this.jobService.get(graphSpace, graph, jobId);
        Ex.check(jobEntity != null, "job-manager.not-exist.id", jobId);
        Ex.check(jobEntity.getJobStatus() == JobStatus.UPLOADING,
                 "job.manager.status.unexpected",
                 JobStatus.UPLOADING, jobEntity.getJobStatus());
        jobEntity.setJobStatus(JobStatus.MAPPING);
        this.jobService.update(jobEntity);
        return jobEntity;
    }

    private Map<String, ReadWriteLock> uploadingTokenLocks() {
        return this.service.getUploadingTokenLocks();
    }

    private void checkTotalAndIndexValid(int total, int index) {
        if (total <= 0) {
            throw new InternalException("The request params 'total' must > 0");
        }
        if (index < 0) {
            throw new InternalException("The request params 'index' must >= 0");
        }
        if (index >= total) {
            throw new InternalException("The request params 'index' must < " +
                                        "'total'");
        }
    }

    private void checkFileNameMatchToken(int jobId, String fileName, String token) {
        Ex.check(this.service.matchesFileToken(jobId, fileName, token),
                 "load.upload.file.name-token.unmatch");
    }

    private void checkFileNameValid(String fileName) {
        Ex.check(StringUtils.isNotBlank(fileName) &&
                 fileName.equals(FilenameUtils.getName(fileName)) &&
                 !fileName.contains("/") &&
                 !fileName.contains("\\") &&
                 !fileName.contains(".."),
                 "load.upload.file.name.invalid");
    }

    private void checkFileValid(String graphSpace, String graph, int jobId,
                                JobManager jobEntity, MultipartFile file,
                                String fileName) {
        Ex.check(jobEntity != null, "job-manager.not-exist.id", jobId);
        Ex.check(jobEntity.getJobStatus() == JobStatus.DEFAULT ||
                 jobEntity.getJobStatus() == JobStatus.UPLOADING ||
                 jobEntity.getJobStatus() == JobStatus.MAPPING ||
                 jobEntity.getJobStatus() == JobStatus.SETTING,
                 "load.upload.file.no-permission");
        // Now allowed to upload empty file
        Ex.check(!file.isEmpty(), "load.upload.file.cannot-be-empty");
        // Difficult: how to determine whether the file is csv or text
        log.debug("File content type: {}", file.getContentType());

        String format = FilenameUtils.getExtension(fileName);
        Ex.check(StringUtils.isNotBlank(format),
                 "load.upload.file.format.unsupported");
        List<String> formatWhiteList = this.config.get(
                                       HubbleOptions.UPLOAD_FILE_FORMAT_LIST);
        String normalizedFormat = format.toLowerCase(Locale.ROOT);
        boolean supported = formatWhiteList != null &&
                            formatWhiteList.stream()
                                           .filter(StringUtils::isNotBlank)
                                           .map(String::trim)
                                           .map(item -> item.toLowerCase(Locale.ROOT))
                                           .anyMatch(normalizedFormat::equals);
        Ex.check(supported, "load.upload.file.format.unsupported");
    }

    private UploadReservation reserveUploadQuota(String graphSpace, String graph,
                                           int jobId,
                                           String fileName, String filePath,
                                           Long sourceFileSize, int index,
                                           long chunkSize) {
        JobManager currentJob = this.jobService.get(graphSpace, graph, jobId);
        Ex.check(currentJob != null, "job-manager.not-exist.id", jobId);

        FileMapping mapping = this.service.get(graphSpace, graph, jobId,
                                               fileName);
        Ex.check(mapping == null ||
                 mapping.getFileStatus() == FileMappingStatus.UPLOADING,
                 "load.upload.file.existed", fileName);

        Path uploadPath = Path.of(mapping == null ? filePath : mapping.getPath());
        Ex.check(!Files.isSymbolicLink(uploadPath), "load.upload.file.existed", fileName);
        Path directory = this.service.requirePathUnderUploadRoot(uploadPath.toString()).toPath();
        long projected = mapping == null ? chunkSize :
                         this.service.projectedPartSize(directory, fileName, index, chunkSize);
        long reservedFileSize = Math.max(projected,
                                         this.resolveReservedFileSize(mapping, sourceFileSize));
        Integer mappingId = mapping == null ? null : mapping.getId();
        long previousSize = mapping == null ? 0L : mapping.getTotalSize();
        long reservedUploadingSize = this.sumReservedUploadingSize(jobId,
                                                                   mappingId);
        this.checkFileSizeLimit(reservedFileSize, currentJob.getJobSize(),
                                reservedUploadingSize);

        // Later chunks use the persisted directory, including a previous fresh attempt.
        Path createdDirectory = null;
        if (mapping == null || !Files.isDirectory(directory, LinkOption.NOFOLLOW_LINKS)) {
            createdDirectory = this.reservePhysicalUploadDirectory(jobId, fileName, uploadPath,
                                                                   directory, mapping == null);
        }
        try {
            if (mapping == null) {
                mapping = new FileMapping(graphSpace, graph, fileName, uploadPath.toString());
                mapping.setJobId(jobId);
                this.fillUploadingReservation(mapping, reservedFileSize);
                if (createdDirectory == null) {
                    this.service.saveFreshUpload(mapping);
                } else {
                    this.service.save(mapping);
                }
                return new UploadReservation(mapping, previousSize);
            }

            this.fillUploadingReservation(mapping, reservedFileSize);
            this.service.update(mapping);
            return new UploadReservation(mapping, previousSize);
        } catch (RuntimeException | Error failure) {
            if (createdDirectory != null) {
                this.removeUnusedUploadDirectory(createdDirectory, failure);
            }
            throw failure;
        }
    }

    private void restoreUploadQuota(UploadReservation reservation) {
        FileMapping mapping = reservation.mapping();
        Path directory = this.service.requirePathUnderUploadRoot(mapping.getPath()).toPath();
        long actualSize = this.service.projectedPartSize(directory, mapping.getName(), -1, 0L);
        long size = Math.max(reservation.previousSize(), actualSize);
        if (size != mapping.getTotalSize()) {
            mapping.setTotalSize(size);
            this.service.update(mapping);
        }
    }

    private record UploadReservation(FileMapping mapping, long previousSize) {
    }

    private Path reservePhysicalUploadDirectory(int jobId, String fileName, Path uploadPath,
                                                Path directory, boolean newMapping) {
        Path created = null;
        try {
            try {
                Files.createDirectory(directory);
                created = uploadPath;
            } catch (FileAlreadyExistsException existing) {
                Ex.check(Files.isDirectory(directory, LinkOption.NOFOLLOW_LINKS) ||
                         newMapping && Files.isRegularFile(directory, LinkOption.NOFOLLOW_LINKS),
                         "load.upload.file.existed", fileName);
            }
            // Compare native filesystem identity before adopting a spelling alias.
            for (FileMapping current : this.service.listByJob(jobId)) {
                if (fileName.equals(current.getName()) || current.getPath() == null) {
                    continue;
                }
                Path existing = this.service.requirePathUnderUploadRoot(current.getPath()).toPath();
                if (current.getFileStatus() == FileMappingStatus.COMPLETED &&
                    Files.isDirectory(directory, LinkOption.NOFOLLOW_LINKS)) {
                    existing = existing.getParent();
                }
                Ex.check(existing == null || !Files.exists(existing) || !Files.isSameFile(directory, existing),
                         "load.upload.file.existed", fileName);
            }
            return created;
        } catch (IOException error) {
            InternalException failure = new InternalException("Failed to reserve upload directory '%s'", error,
                                                               uploadPath);
            if (created != null) {
                this.removeUnusedUploadDirectory(created, failure);
            }
            throw failure;
        } catch (RuntimeException | Error failure) {
            if (created != null) {
                this.removeUnusedUploadDirectory(created, failure);
            }
            throw failure;
        }
    }

    private void removeUnusedUploadDirectory(Path directory, Throwable failure) {
        try {
            // Only a directory created by this request is eligible, and only if it remains empty.
            Files.deleteIfExists(directory);
        } catch (IOException cleanupFailure) {
            failure.addSuppressed(cleanupFailure);
        }
    }

    private Long resolveSourceFileSize(MultipartFile file, Long fileSize,
                                       int total, int index) {
        if (total == 1) {
            return file.getSize();
        }
        if (fileSize != null) {
            return fileSize;
        }
        if (index == 0) {
            return this.estimateChunkedFileSizeUpperBound(file.getSize(),
                                                          total);
        }
        return null;
    }

    private void checkFileSizeLimit(long fileSize, long currentJobSize,
                                    long reservedUploadingSize) {
        Ex.check(fileSize > 0L, "load.upload.file.cannot-be-empty");

        long singleFileSizeLimit = this.config.get(
                                   HubbleOptions.UPLOAD_SINGLE_FILE_SIZE_LIMIT);
        Ex.check(fileSize <= singleFileSizeLimit,
                 "load.upload.file.exceed-single-size",
                 FileUtils.byteCountToDisplaySize(singleFileSizeLimit));

        long totalFileSizeLimit = this.config.get(
                                  HubbleOptions.UPLOAD_TOTAL_FILE_SIZE_LIMIT);
        Ex.check(currentJobSize >= 0L && currentJobSize <= totalFileSizeLimit &&
                 fileSize <= totalFileSizeLimit - currentJobSize &&
                 reservedUploadingSize <= totalFileSizeLimit - currentJobSize - fileSize,
                 "load.upload.file.exceed-total-size",
                 FileUtils.byteCountToDisplaySize(totalFileSizeLimit));
    }

    private long resolveReservedFileSize(FileMapping mapping,
                                         Long sourceFileSize) {
        long reservedFileSize = mapping == null ? 0L : mapping.getTotalSize();
        if (sourceFileSize != null) {
            long requested = Math.max(reservedFileSize, sourceFileSize);
            Ex.check(requested > 0L, "load.upload.file.cannot-be-empty");
            return requested;
        }
        Ex.check(mapping != null, "load.upload.file.size.missing-before-reserve");
        return reservedFileSize;
    }

    private void fillUploadingReservation(FileMapping mapping,
                                          long reservedFileSize) {
        mapping.setFileStatus(FileMappingStatus.UPLOADING);
        mapping.setTotalSize(reservedFileSize);
        mapping.setUpdateTime(HubbleUtil.nowDate());
    }

    private long sumReservedUploadingSize(int jobId, Integer excludedMappingId) {
        List<FileMapping> mappings = this.service.listByJob(jobId);
        if (mappings == null || mappings.isEmpty()) {
            return 0L;
        }

        long reservedUploadingSize = 0L;
        for (FileMapping mapping : mappings) {
            if (mapping == null ||
                mapping.getFileStatus() != FileMappingStatus.UPLOADING) {
                continue;
            }
            if (excludedMappingId != null &&
                excludedMappingId.equals(mapping.getId())) {
                continue;
            }
            if (mapping.getTotalSize() <= 0L) {
                continue;
            }
            reservedUploadingSize = this.safeAdd(reservedUploadingSize,
                                                 mapping.getTotalSize());
        }
        return reservedUploadingSize;
    }

    private long estimateChunkedFileSizeUpperBound(long chunkSize, int total) {
        try {
            return Math.multiplyExact(chunkSize, (long) total);
        } catch (ArithmeticException ignored) {
            return Long.MAX_VALUE;
        }
    }

    private long safeAdd(long left, long right) {
        try {
            return Math.addExact(left, right);
        } catch (ArithmeticException ignored) {
            return Long.MAX_VALUE;
        }
    }

    private String generateFilePath(String graphSpace, String graph, int jobId,
                                    String fileName) {
        String location = this.config.get(HubbleOptions.UPLOAD_FILE_LOCATION);
        String path = Paths.get(CONN_PREIFX + graphSpace + "-" + graph,
                                JOB_PREIFX + jobId).toString();
        // Before merge: upload-files/conn-1/verson_person.csv/part-1
        // After merge: upload-files/conn-1/job-1/verson_person.csv/verson_person.csv
        Path root = Paths.get(location, path).normalize();
        Ex.check(!Files.isSymbolicLink(root) && !Files.isSymbolicLink(root.getParent()),
                 "load.upload.file.name.invalid");
        this.ensureLocationExist(location, path);
        Path filePathObj = root.resolve(fileName).normalize();
        if (!filePathObj.startsWith(root)) {
            throw new ExternalException("load.upload.file.name.invalid");
        }
        return filePathObj.toString();
    }

    private void ensureLocationExist(String location, String connPath) {
        String path = Paths.get(location, connPath).toString();
        File locationDir = new File(path);
        if (!locationDir.exists()) {
            try {
                FileUtils.forceMkdir(locationDir);
            } catch (IOException e) {
                throw new InternalException("failed to create location dir", e);
            }
        }
    }
}
