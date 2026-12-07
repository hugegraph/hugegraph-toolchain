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

import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.SQLException;
import java.sql.Statement;

import javax.sql.DataSource;

import jakarta.annotation.PreDestroy;

import com.zaxxer.hikari.HikariDataSource;

import com.baomidou.mybatisplus.core.conditions.query.QueryWrapper;
import com.baomidou.mybatisplus.core.conditions.update.UpdateWrapper;
import com.baomidou.mybatisplus.core.metadata.IPage;
import com.baomidou.mybatisplus.core.toolkit.Wrappers;
import com.baomidou.mybatisplus.extension.plugins.pagination.Page;
import com.google.common.collect.ImmutableList;
import lombok.extern.log4j.Log4j2;
import org.apache.commons.io.FileUtils;
import org.apache.hugegraph.common.Constant;
import org.apache.hugegraph.config.HugeConfig;
import org.apache.hugegraph.driver.HugeClient;
import org.apache.hugegraph.entity.GraphConnection;
import org.apache.hugegraph.entity.enums.JobStatus;
import org.apache.hugegraph.entity.enums.LoadStatus;
import org.apache.hugegraph.entity.load.EdgeMapping;
import org.apache.hugegraph.entity.load.FileMapping;
import org.apache.hugegraph.entity.load.FileSetting;
import org.apache.hugegraph.entity.load.JobManager;
import org.apache.hugegraph.entity.load.ListFormat;
import org.apache.hugegraph.entity.load.LoadParameter;
import org.apache.hugegraph.entity.load.LoadTask;
import org.apache.hugegraph.entity.load.VertexMapping;
import org.apache.hugegraph.entity.schema.EdgeLabelEntity;
import org.apache.hugegraph.entity.schema.VertexLabelEntity;
import org.apache.hugegraph.exception.ExternalException;
import org.apache.hugegraph.exception.InternalException;
import org.apache.hugegraph.handler.LoadTaskExecutor;
import org.apache.hugegraph.loader.HugeGraphLoader;
import org.apache.hugegraph.loader.executor.LoadContext;
import org.apache.hugegraph.loader.executor.LoadOptions;
import org.apache.hugegraph.loader.mapping.InputStruct;
import org.apache.hugegraph.loader.mapping.LoadMapping;
import org.apache.hugegraph.loader.source.file.FileFormat;
import org.apache.hugegraph.loader.source.file.FileSource;
import org.apache.hugegraph.loader.util.MappingUtil;
import org.apache.hugegraph.loader.util.Printer;
import org.apache.hugegraph.mapper.load.JobManagerMapper;
import org.apache.hugegraph.mapper.load.FileMappingMapper;
import org.apache.hugegraph.mapper.load.LoadTaskMapper;
import org.apache.hugegraph.options.HubbleOptions;
import org.apache.hugegraph.service.schema.EdgeLabelService;
import org.apache.hugegraph.service.schema.VertexLabelService;
import org.apache.hugegraph.util.Ex;
import org.apache.hugegraph.util.HubbleUtil;
import org.apache.hugegraph.util.PageUtil;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.annotation.Isolation;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.support.TransactionSynchronization;
import org.springframework.transaction.support.TransactionSynchronizationManager;
import org.springframework.transaction.support.TransactionTemplate;

import java.io.File;
import java.io.IOException;
import java.nio.charset.Charset;
import java.nio.file.Files;
import java.nio.file.InvalidPathException;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Comparator;
import java.util.Collections;
import java.util.Objects;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CancellationException;
import java.util.concurrent.CompletionException;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.locks.Lock;
import java.util.concurrent.locks.ReadWriteLock;
import java.util.concurrent.locks.ReentrantReadWriteLock;

import com.google.common.util.concurrent.Striped;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.atomic.AtomicBoolean;

import org.apache.commons.lang3.StringUtils;

@Log4j2
@Service
public class LoadTaskService {

    public static final String NO_ERROR_FILE_REASON =
            "For some reason, the error file was not generated. " +
            "Please check the log for details";

    @Autowired
    private LoadTaskMapper mapper;
    @Autowired
    private FileMappingMapper fileMappingMapper;
    @Autowired
    private JobManagerMapper jobManagerMapper;
    @Autowired
    private VertexLabelService vlService;
    @Autowired
    private EdgeLabelService elService;
    @Autowired
    private LoadTaskExecutor taskExecutor;
    @Autowired
    private HugeConfig config;
    @Autowired
    private PlatformTransactionManager transactionManager;


    private static final String SYNC_DISPATCH_PREFIX = "h2-";
    private static final String DISPATCH_OWNER_PREFIX =
            SYNC_DISPATCH_PREFIX + UUID.randomUUID().toString().replace("-", "") + ":";
    private static final int H2_ADMIN_RIGHTS_REQUIRED = 90040;
    private static final String CLEANUP_CONFIRMED_SUFFIX = ":closed";
    private static final String PAUSED_AFTER_CLEANUP_SUFFIX = ":paused";

    @Autowired
    private DataSource dataSource;
    private volatile boolean previousDispatchesReconciled;
    private Connection dispatchMetadataConnection;
    private final ExecutorService dispatchCheckpointExecutor = Executors.newSingleThreadExecutor(
            task -> new Thread(task, "hubble-import-checkpoint"));
    private boolean dispatchMetadataClosed;
    private boolean dispatchCheckpointUnavailable;

    private Map<Integer, LoadTask> runningTaskContainer;
    private final Object admissionLock = new Object();
    private final Set<AcceptedRun> acceptedRuns = new HashSet<>();
    // A process-local view while a legacy dispatch failure is awaiting publication.
    private final Map<Integer, AcceptedRun> pendingDispatchFailures =
            Collections.synchronizedMap(new LinkedHashMap<>());
    private final Map<Integer, RetryRestoration> pendingRetryRestorations =
            Collections.synchronizedMap(new LinkedHashMap<>());
    private boolean closing;
    private final Striped<Lock> taskControls = Striped.lock(Runtime.getRuntime().availableProcessors() << 2);

    private final Map<Integer, JobControl> jobControls = new ConcurrentHashMap<>();

    TaskReservation reserveJob(int id) {
        return this.reserveJobControl(id, true, true);
    }

    TaskReservation tryReserveJob(int id) {
        return this.reserveJobControl(id, true, false);
    }

    TaskReservation reserveUpload(int id) {
        return this.reserveJobControl(id, false, true);
    }

    private TaskReservation reserveJobControl(int id, boolean exclusive, boolean wait) {
        JobControl control = this.jobControls.compute(id, (key, existing) -> {
            JobControl current = existing == null ? new JobControl() : existing;
            // Count waiters too, so the lock cannot be replaced while they queue.
            current.references++;
            return current;
        });
        Lock lock = exclusive ? control.lock.writeLock() : control.lock.readLock();
        Runnable release = () -> this.releaseJobControl(id);
        TaskReservation reservation;
        boolean acquired;
        try {
            reservation = new TaskReservation(Collections.singletonList(lock), release);
            if (wait) {
                lock.lock();
                acquired = true;
            } else {
                acquired = lock.tryLock();
            }
        } catch (RuntimeException | Error failure) {
            release.run();
            throw failure;
        }
        if (!acquired) {
            release.run();
            return null;
        }
        return reservation;
    }

    private void releaseJobControl(int id) {
        this.jobControls.computeIfPresent(id, (key, control) -> --control.references == 0 ? null : control);
    }

    private static final class JobControl {

        private final ReadWriteLock lock = new ReentrantReadWriteLock();
        private int references;
    }

    TaskReservation reserveTasks(List<Integer> ids) {
        return this.reserve(this.taskControls, ids);
    }

    private TaskReservation reserve(Striped<Lock> controls, List<Integer> ids) {
        List<Lock> locks = new ArrayList<>();
        // Guava orders by stripe identity, including colliding task IDs.
        controls.bulkGet(ids).forEach(locks::add);
        return this.reserve(locks);
    }

    private TaskReservation reserve(List<Lock> locks) {
        int acquired = 0;
        try {
            for (Lock lock : locks) {
                lock.lock();
                acquired++;
            }
            return new TaskReservation(locks, null);
        } catch (RuntimeException | Error failure) {
            for (int i = acquired - 1; i >= 0; i--) {
                locks.get(i).unlock();
            }
            throw failure;
        }
    }

    public final class TaskReservation implements AutoCloseable {

        private final List<Lock> locks;
        private final Runnable release;
        private boolean closed;

        private TaskReservation(List<Lock> locks, Runnable release) {
            this.locks = locks;
            this.release = release;
        }

        private void unlock() {
            for (int i = this.locks.size() - 1; i >= 0; i--) {
                this.locks.get(i).unlock();
            }
            if (this.release != null) {
                this.release.run();
            }
        }

        @Override
        public void close() {
            if (this.closed) {
                return;
            }
            this.closed = true;
            if (TransactionSynchronizationManager.isActualTransactionActive() &&
                TransactionSynchronizationManager.isSynchronizationActive()) {
                try {
                    TransactionSynchronizationManager.registerSynchronization(new TransactionSynchronization() {
                        @Override
                        public void afterCompletion(int status) {
                            unlock();
                        }
                    });
                    return;
                } catch (RuntimeException | Error failure) {
                    this.unlock();
                    throw failure;
                }
            }
            this.unlock();
        }
    }

    private void forgetRuntimeAfterCommit(int taskId, LoadTask retained) {
        Runnable forget = () -> {
            if (retained != null) {
                this.forgetRuntime(taskId, retained);
            }
        };
        if (TransactionSynchronizationManager.isActualTransactionActive() &&
            TransactionSynchronizationManager.isSynchronizationActive()) {
            TransactionSynchronizationManager.registerSynchronization(new TransactionSynchronization() {
                @Override
                public void afterCommit() {
                    forget.run();
                }

                @Override
                public void afterCompletion(int status) {
                    if (status == STATUS_COMMITTED) {
                        pendingRetryRestorations.remove(taskId);
                    }
                }
            });
        } else {
            forget.run();
            this.pendingRetryRestorations.remove(taskId);
        }
    }

    void ensureJobCleanupComplete(int jobId) {
        List<AcceptedRun> runs;
        synchronized (this.admissionLock) {
            runs = this.acceptedRuns.stream().filter(run -> Objects.equals(run.task.getJobId(), jobId)).toList();
        }
        for (AcceptedRun run : runs) {
            ensureJobTaskCleanupComplete(jobId, run.task);
        }
        for (LoadTask task : this.runningTaskContainer.values()) {
            ensureJobTaskCleanupComplete(jobId, task);
        }
        for (AcceptedRun run : runs) {
            if (run.completed.isCompletedExceptionally()) {
                try {
                    run.completed.join();
                } catch (CompletionException e) {
                    throwFailure(e.getCause() == null ? e : e.getCause());
                }
            }
        }
    }

    private static void ensureJobTaskCleanupComplete(int jobId, LoadTask task) {
        Ex.check(!Objects.equals(task.getJobId(), jobId) || !task.isCleanupFailed(),
                 "Task cleanup is incomplete; inspect graph mode and recover before deleting the job");
    }

    void ensureRuntimeCleanupComplete(int taskId) {
        LoadTask retained = this.runningTaskContainer.get(taskId);
        if (retained == null) {
            return;
        }
        retained.lock();
        try {
            Ex.check(retained.isFinished() && !retained.isCleanupFailed(),
                     "Task cleanup is incomplete; stop imports, inspect graph mode and recover before retrying");
        } finally {
            retained.unlock();
        }
    }

    public LoadTaskService() {
        this.runningTaskContainer = new ConcurrentHashMap<>();
    }

    public LoadTask get(int id) {
        return this.mapper.selectById(id);
    }

    public LoadTask get(String graphSpace, String graph, int jobId, int id) {
        QueryWrapper<LoadTask> query = Wrappers.query();
        query.eq("id", id)
             .eq("graphspace", graphSpace)
             .eq("graph", graph)
             .eq("job_id", jobId);
        return this.mapper.selectOne(query);
    }

    public void presentDispatchStatus(LoadTask task) {
        // Only presentation callers use the overlay, after reading an authorized row.
        AcceptedRun pending = this.pendingDispatchFailures.get(task.getId());
        if (task.getStatus().inRunning() && pending != null) {
            task.setStatus(pending.task.getStatus());
        }
    }

    public List<LoadTask> listAll() {
        return this.mapper.selectList(null);
    }

    public IPage<LoadTask> list(String graphSpace, String graph, int jobId,
                                int pageNo, int pageSize) {
        QueryWrapper<LoadTask> query = metadataQuery();
        query.eq("graphspace", graphSpace);
        query.eq("graph", graph);
        query.eq("job_id", jobId);
        query.orderByDesc("create_time");
        Page<LoadTask> page = new Page<>(pageNo,
                                         PageUtil.boundedSize(pageSize));
        return this.mapper.selectPage(page, query);
    }

    public List<LoadTask> list(String graphSpace, String graph, int jobId,
                               List<Integer> taskIds) {
        QueryWrapper<LoadTask> query = metadataQuery();
        query.eq("graphspace", graphSpace)
             .eq("graph", graph)
             .eq("job_id", jobId)
             .in("id", taskIds);
        return this.mapper.selectList(query);
    }

    private static QueryWrapper<LoadTask> metadataQuery() {
        // Options are write-only on the API and may contain malformed legacy data.
        return Wrappers.<LoadTask>query().select(LoadTask.class, field -> !"options".equals(field.getProperty()));
    }

    public int count() {
        return Math.toIntExact(this.mapper.selectCount(null));
    }

    public int taskCountByJob(int jobId) {
        QueryWrapper<LoadTask> query = Wrappers.query();
        query.eq("job_id", jobId);
        return Math.toIntExact(this.mapper.selectCount(query));
    }

    public List<LoadTask> taskListByJob(int jobId) {
        QueryWrapper<LoadTask> query = Wrappers.query();
        query.eq("job_id", jobId);
        return this.mapper.selectList(query);
    }

    public List<LoadTask> taskMetadataByJob(int jobId) {
        return this.mapper.selectList(metadataQuery().eq("job_id", jobId));
    }

    @Transactional(isolation = Isolation.READ_COMMITTED)
    public void save(LoadTask entity) {
        Integer jobId = entity.getJobId();
        Ex.check(jobId != null, "Load task has no job id");
        if (entity.getOptions() != null && entity.getOptions().file != null) {
            try {
                Ex.check(!LoadTaskArtifacts.isReservedMapping(this.uploadLocation(), entity.getOptions().file),
                         "Load task mapping location is reserved");
            } catch (IOException failure) {
                throw new InternalException("Failed to validate load task mapping location", failure);
            }
        }
        try (TaskReservation reservation = this.reserveJob(jobId)) {
            this.ensureParentExists(jobId, entity.getGraphSpace(), entity.getGraph());
            this.insertTask(entity);
        }
    }

    private void ensureParentExists(int jobId, String graphSpace, String graph) {
        JobManager parent = this.jobManagerMapper.selectById(jobId);
        Ex.check(parent != null && Objects.equals(parent.getGraphSpace(), graphSpace) &&
                 Objects.equals(parent.getGraph(), graph), "job-manager.not-exist.id", jobId);
    }

    private void insertTask(LoadTask entity) {
        LoadOptions runtimeOptions = entity.getOptions();
        entity.setOptions(withoutCredentials(runtimeOptions));
        try {
            if (this.mapper.insert(entity) != 1) {
                throw new InternalException("entity.insert.failed");
            }
        } finally {
            entity.setOptions(runtimeOptions);
        }
    }

    @Transactional(isolation = Isolation.READ_COMMITTED)
    public void update(LoadTask entity) {
        this.update(entity, null);
    }

    private void update(LoadTask entity, UpdateWrapper<LoadTask> condition) {
        UpdateWrapper<LoadTask> write = condition;
        boolean retireQueue = entity.getQueuedDispatchOwner() != null && !entity.getStatus().inRunning();
        if (entity.isCleanupFailed() || retireQueue) {
            if (write == null) {
                write = Wrappers.<LoadTask>update().eq("id", entity.getId());
            }
            write.set(entity.isCleanupFailed(), "dispatch_cleanup_unconfirmed", true)
                 .set(retireQueue, "queued_dispatch_owner", null);
        }
        LoadOptions runtimeOptions = entity.getOptions();
        entity.setOptions(withoutCredentials(runtimeOptions));
        try {
            int updated = write == null ? this.mapper.updateById(entity) : this.mapper.update(entity, write);
            if (updated != 1) {
                throw new InternalException("entity.update.failed");
            }
        } finally {
            entity.setOptions(runtimeOptions);
        }
    }

    private static LoadOptions withoutCredentials(LoadOptions options) {
        if (options == null) {
            return null;
        }
        try {
            LoadOptions persisted = (LoadOptions) options.clone();
            persisted.password = null;
            persisted.token = null;
            persisted.pdToken = null;
            persisted.trustStoreToken = null;
            return persisted;
        } catch (CloneNotSupportedException e) {
            throw new InternalException("Failed to prepare load task options",
                                        e);
        }
    }

    public void remove(int id) {
        try (TaskReservation reservation = this.reserveTasks(Collections.singletonList(id))) {
            this.checkCallbackWaitAllowed(id);
            LoadTask retained = this.runningTaskContainer.get(id);
            if (retained != null) {
                this.requestStopForDelete(retained);
            }
            this.awaitCallbacksForDelete(id);
            this.ensureRuntimeCleanupComplete(id);
            this.inDeleteTransaction(() -> {
                LoadTask task = this.get(id);
                ensureDispatchCleanupConfirmed(task);
                if (task != null && (task.getStatus().inRunning() || task.getStatus() == LoadStatus.PAUSED)) {
                    this.stopForDelete(id);
                }
                if (this.mapper.deleteById(id) != 1) {
                    throw new InternalException("entity.delete.failed", id);
                }
                this.deleteTaskArtifactsAfterCommit(task);
                this.forgetRuntimeAfterCommit(id, retained);
            });
        }
    }

    void cleanupDetachedTaskArtifacts() {
        if (TransactionSynchronizationManager.isActualTransactionActive()) {
            return;
        }
        Set<LoadStatus> terminal = Set.of(LoadStatus.SUCCEED, LoadStatus.FAILED, LoadStatus.STOPPED);
        List<LoadTask> candidates = this.mapper.selectList(Wrappers.<LoadTask>query()
                .select("id", "job_id", "load_status")
                .isNotNull("job_id")
                .in("load_status", LoadStatus.SUCCEED.getValue(),
                    LoadStatus.FAILED.getValue(), LoadStatus.STOPPED.getValue())
                .like("options", LoadTaskArtifacts.ROOT_DIRECTORY)
                .notExists("SELECT 1 FROM job_manager WHERE job_manager.id = load_task.job_id")
                .orderByAsc("id"));
        for (LoadTask candidate : candidates) {
            try {
                if (this.canCleanDetachedArtifacts(candidate)) {
                    this.cleanDetachedTaskArtifacts(candidate, terminal);
                }
            } catch (RuntimeException failure) {
                // A malformed options payload must not prevent cleaning later tasks.
                log.warn("Could not sweep detached load task {} ({})",
                         candidate.getId(), failure.getClass().getSimpleName());
            }
        }
    }

    private void cleanDetachedTaskArtifacts(LoadTask candidate, Set<LoadStatus> terminal) {
        try (TaskReservation job = this.tryReserveJob(candidate.getJobId())) {
            if (job == null) {
                return;
            }
            Lock task = this.taskControls.get(candidate.getId());
            if (!task.tryLock()) {
                return;
            }
            try {
                LoadTask current = this.get(candidate.getId());
                if (current == null || !Objects.equals(current.getJobId(), candidate.getJobId()) ||
                    !terminal.contains(current.getStatus()) ||
                    this.jobManagerMapper.selectById(current.getJobId()) != null ||
                    !this.canCleanDetachedArtifacts(current)) {
                    return;
                }
                Path directory = this.ownedMappingDirectory(current);
                if (directory == null || !Files.isDirectory(directory, LinkOption.NOFOLLOW_LINKS)) {
                    return;
                }
                try {
                    LoadTaskArtifacts.deletePresentDirectory(directory);
                } catch (IOException failure) {
                    log.warn("Could not remove detached artifacts for load task {}", current.getId(), failure);
                    return;
                }
                if (Files.notExists(directory, LinkOption.NOFOLLOW_LINKS)) {
                    // Keep the row for job ID allocation, but stop retrying the removed path.
                    current.getOptions().file = null;
                    this.update(current);
                }
            } finally {
                task.unlock();
            }
        }
    }

    private boolean canCleanDetachedArtifacts(LoadTask task) {
        if (Boolean.TRUE.equals(task.getDispatchCleanupUnconfirmed())) {
            return false;
        }
        synchronized (this.admissionLock) {
            if (this.closing || this.acceptedRuns.stream().anyMatch(run ->
                    Objects.equals(run.task.getId(), task.getId()))) {
                return false;
            }
            LoadTask retained = this.runningTaskContainer.get(task.getId());
            if (retained != null) {
                return retained.isFinished() && !retained.isCleanupFailed();
            }
            // A failed or stopped row alone does not certify native cleanup after a restart.
            return task.getStatus() == LoadStatus.SUCCEED;
        }
    }

    private void inDeleteTransaction(Runnable action) {
        TransactionTemplate transaction = new TransactionTemplate(this.transactionManager);
        transaction.setIsolationLevel(TransactionDefinition.ISOLATION_READ_COMMITTED);
        transaction.executeWithoutResult(status -> action.run());
    }

    boolean hasTasksForJob(int jobId) {
        return this.mapper.exists(Wrappers.<LoadTask>query().eq("job_id", jobId));
    }

    public List<LoadTask> batchTasks(int jobId) {
        QueryWrapper<LoadTask> query = Wrappers.query();
        query.eq("job_id", jobId);
        return this.mapper.selectList(query);
    }

    public LoadTask start(GraphConnection connection, FileMapping fileMapping,
                          HugeClient client) {
        return this.start(connection, fileMapping, client, null);
    }

    LoadTask start(GraphConnection connection, FileMapping fileMapping,
                   HugeClient client, List<Runnable> committedDispatches) {
        synchronized (this.admissionLock) {
            this.checkAcceptingLoads();
        }
        Integer jobId = fileMapping.getJobId();
        Ex.check(jobId != null, "File mapping has no job id");
        try (TaskReservation reservation = this.reserveJob(jobId)) {
            this.ensureParentExists(jobId, connection.getGraphSpace(), connection.getGraph());
            Ex.check(Objects.equals(fileMapping.getGraphSpace(), connection.getGraphSpace()) &&
                     Objects.equals(fileMapping.getGraph(), connection.getGraph()),
                     "File mapping does not belong to the load task graph");
            FileMapping current = this.fileMappingMapper.selectById(fileMapping.getId());
            Ex.check(current != null && Objects.equals(current.getJobId(), jobId) &&
                     Objects.equals(current.getGraphSpace(), connection.getGraphSpace()) &&
                     Objects.equals(current.getGraph(), connection.getGraph()),
                     "File mapping does not belong to the load task job");
            synchronized (this.admissionLock) {
                this.checkAcceptingLoads();
                boolean ownMapping = committedDispatches != null;
                LoadTask task = this.buildLoadTask(connection, current, client, ownMapping);
                try {
                    this.insertTask(task);
                    this.executeAfterCommit(task, committedDispatches);
                    return task;
                } catch (RuntimeException | Error failure) {
                    this.closeUnscheduled(task, failure);
                    if (ownMapping && !task.isCleanupFailed()) {
                        this.deleteTaskArtifacts(task, failure);
                    }
                    throw failure;
                }
            }
        }
    }

    protected void executeAfterCommit(LoadTask task) {
        this.executeAfterCommit(task, null);
    }

    protected void executeAfterCommit(LoadTask task, List<Runnable> committedDispatches) {
        if (!TransactionSynchronizationManager.isSynchronizationActive()) {
            Ex.check(committedDispatches == null, "Legacy batch admission requires a transaction");
            this.executeSafely(task);
            return;
        }
        synchronized (this.admissionLock) {
            AcceptedRun run = this.accept(task);
            try {
                if (committedDispatches != null) {
                    if (this.retainExclusiveFileMetadata()) {
                        this.recordQueuedDispatch(task);
                    }
                    committedDispatches.add(() -> this.dispatchCommitted(run, true));
                }
                TransactionSynchronizationManager.registerSynchronization(
                        new TransactionSynchronization() {
                            @Override
                            public void afterCommit() {
                                if (committedDispatches == null) {
                                    dispatchCommitted(run, false);
                                }
                            }

                            @Override
                            public void afterCompletion(int status) {
                                if (status != STATUS_COMMITTED) {
                                    discardRolledBack(run, committedDispatches != null && status == STATUS_ROLLED_BACK);
                                }
                            }
                        });
            } catch (RuntimeException | Error failure) {
                this.release(run);
                this.forgetRuntime(task.getId(), task);
                throw failure;
            }
        }
    }

    private synchronized boolean retainExclusiveFileMetadata() {
        if (this.dispatchMetadataClosed || this.dispatchCheckpointUnavailable) {
            return false;
        }
        if (this.dispatchMetadataConnection != null) {
            return true;
        }
        if (!(this.dataSource instanceof HikariDataSource pool)) {
            return false;
        }
        String url = pool.getJdbcUrl();
        // Reject server/lock overrides. Native H2 file locking must exclude other JVMs.
        if (url == null || !url.matches("(?i)jdbc:h2:(?:file:|(?=(?:[./~]|[a-z]:)))" +
                                       "(?:[a-z]:)?[^:;]+" +
                                       "(?:;DB_CLOSE_ON_EXIT=(?:TRUE|FALSE)|;WRITE_DELAY=[0-9]+|;CIPHER=[a-z0-9]+)*")) {
            return false;
        }
        try {
            // A pool configured with minimumIdle=0 can release the database lock while this JVM is alive.
            // Hold a native connection outside the pool until task shutdown has finished.
            Connection connection = DriverManager.getConnection(url, pool.getUsername(), pool.getPassword());
            try {
                checkpointDispatchMetadata(connection);
                this.dispatchMetadataConnection = connection;
                return true;
            } catch (SQLException failure) {
                try {
                    connection.close();
                } catch (SQLException closeFailure) {
                    failure.addSuppressed(closeFailure);
                    throw failure;
                }
                if (failure.getErrorCode() == H2_ADMIN_RIGHTS_REQUIRED) {
                    this.dispatchCheckpointUnavailable = true;
                    log.warn("H2 administrator rights are required for automatic import recovery");
                    return false;
                }
                throw failure;
            }
        } catch (SQLException e) {
            throw new InternalException("Could not retain the embedded metadata connection (H2 error %s)",
                                        e.getErrorCode());
        }
    }

    private boolean requiresFileDispatchCheckpoint() {
        if (!(this.dataSource instanceof HikariDataSource pool)) {
            return false;
        }
        String url = pool.getJdbcUrl();
        if (url == null || !url.startsWith("jdbc:h2:") || url.startsWith("jdbc:h2:mem:")) {
            return false;
        }
        Ex.check(this.retainExclusiveFileMetadata(),
                 "H2 import recovery cannot checkpoint retry eligibility; check the metadata configuration");
        return true;
    }

    private static void checkpointDispatchMetadata(Connection connection) throws SQLException {
        try (Statement statement = connection.createStatement()) {
            statement.execute("CHECKPOINT SYNC");
        }
    }

    private synchronized void syncDispatchMetadata() {
        Connection connection = this.dispatchMetadataConnection;
        Ex.check(connection != null, "H2 dispatch metadata checkpoint is unavailable");
        // H2's internal writer can consume an interrupt without reporting failure.
        // Run the checkpoint separately and wait for its outcome without interrupting it.
        CompletableFuture.runAsync(() -> {
            try {
                checkpointDispatchMetadata(connection);
            } catch (SQLException e) {
                throw new InternalException("Could not checkpoint import metadata (H2 error %s)", e.getErrorCode());
            }
        }, this.dispatchCheckpointExecutor).join();
    }

    @PreDestroy
    synchronized void closeDispatchMetadataConnection() throws SQLException {
        this.dispatchMetadataClosed = true;
        try {
            if (this.dispatchMetadataConnection != null) {
                this.dispatchMetadataConnection.close();
            }
        } finally {
            this.dispatchMetadataConnection = null;
            this.dispatchCheckpointExecutor.shutdown();
        }
    }

    private void recordQueuedDispatch(LoadTask task) {
        String attempt = DISPATCH_OWNER_PREFIX + UUID.randomUUID();
        int updated = this.mapper.update(null, Wrappers.<LoadTask>update()
                                 .eq("id", task.getId())
                                 .isNull("queued_dispatch_owner")
                                 .set("queued_dispatch_owner", attempt));
        Ex.check(updated == 1, "Could not record queued load task %s", task.getId());
        this.attachQueuedDispatch(task, attempt);
    }

    private void attachQueuedDispatch(LoadTask task, String attempt) {
        task.setQueuedDispatchOwner(attempt);
        task.setClaimQueuedDispatch(() -> {
            int claimed = this.mapper.update(null, Wrappers.<LoadTask>update()
                                     .eq("id", task.getId())
                                     .eq("queued_dispatch_owner", attempt)
                                     .eq("load_status", LoadStatus.RUNNING.getValue())
                                     .set("queued_dispatch_owner", null));
            Ex.check(claimed == 1, "Could not claim queued load task %s", task.getId());
            this.syncDispatchMetadata();
            task.setQueuedDispatchOwner(null);
        });
    }

    private void reconcilePreviousDispatches() {
        if (this.previousDispatchesReconciled || !this.retainExclusiveFileMetadata()) {
            return;
        }
        List<LoadTask> queued = this.mapper.selectList(metadataQuery()
                                     .eq("load_status", LoadStatus.RUNNING.getValue())
                                     .notLikeRight("queued_dispatch_owner", DISPATCH_OWNER_PREFIX));
        boolean finished = true;
        for (LoadTask task : queued) {
            try (TaskReservation job = this.tryReserveJob(task.getJobId())) {
                if (job == null) {
                    finished = false;
                    continue;
                }
                Lock taskControl = this.taskControls.get(task.getId());
                if (!taskControl.tryLock()) {
                    finished = false;
                    continue;
                }
                try {
                    finished &= this.reconcileQueuedDispatch(task);
                } finally {
                    taskControl.unlock();
                }
            }
        }
        this.previousDispatchesReconciled = finished;
    }

    private boolean reconcileQueuedDispatch(LoadTask task) {
        TransactionTemplate transaction = new TransactionTemplate(this.transactionManager);
        return Boolean.TRUE.equals(transaction.execute(status -> {
            JobManager job = this.jobManagerMapper.selectById(task.getJobId());
            String attempt = task.getQueuedDispatchOwner();
            boolean synchronous = attempt.startsWith(SYNC_DISPATCH_PREFIX);
            boolean paused = synchronous && attempt.endsWith(PAUSED_AFTER_CLEANUP_SUFFIX);
            boolean closed = paused || (synchronous && attempt.endsWith(CLEANUP_CONFIRMED_SUFFIX));
            boolean permitted = Boolean.TRUE.equals(task.getDispatchRetryable());
            boolean retry = closed && permitted && job != null && job.getJobStatus() == JobStatus.LOADING;
            LoadStatus recovered = retry && paused ? LoadStatus.PAUSED : LoadStatus.FAILED;
            int updated = this.mapper.update(null, Wrappers.<LoadTask>update()
                                     .eq("id", task.getId())
                                     .eq("job_id", task.getJobId())
                                     .eq("queued_dispatch_owner", attempt)
                                     .eq("load_status", LoadStatus.RUNNING.getValue())
                                     .eq("dispatch_retryable", permitted)
                                     .set("queued_dispatch_owner", null)
                                     .set("dispatch_retryable", retry && !paused)
                                     .set("dispatch_cleanup_unconfirmed", !closed)
                                     .set("load_status", recovered.getValue()));
            if (updated == 1) {
                this.refreshJobAfterDispatchFailure(job, true);
            }
            return updated == 1;
        }));
    }

    private void executeSafely(LoadTask task) {
        try {
            this.execute(task);
        } catch (RuntimeException e) {
            // execute() already completed native cleanup and its failure marker.
            log.error("Failed to dispatch load task {}", task.getId(), e);
        }
    }

    private void markDispatchFailed(LoadTask task, Throwable cause) {
        log.error("Failed to dispatch load task {}", task.getId(), cause);
        try {
            this.cleanupUnstarted(task);
        } catch (RuntimeException | Error cleanupFailure) {
            if (cause != cleanupFailure) {
                cause.addSuppressed(cleanupFailure);
            }
            log.warn("Failed to close undispatched load task {}", task.getId(), cleanupFailure);
        }
        task.setFinished(true);
        task.setStatus(LoadStatus.FAILED);
        if (task.isCleanupFailed()) {
            this.runningTaskContainer.putIfAbsent(task.getId(), task);
        } else {
            this.forgetRuntime(task.getId(), task);
        }
    }

    private void persistDispatchFailure(AcceptedRun run, boolean onlyRunning) {
        LoadTask task = run.task;
        TransactionTemplate transaction = new TransactionTemplate(this.transactionManager);
        transaction.setPropagationBehavior(TransactionDefinition.PROPAGATION_REQUIRES_NEW);
        transaction.executeWithoutResult(status -> {
            JobManager job = task.getJobId() == null ? null : this.jobManagerMapper.selectById(task.getJobId());
            boolean retryable = task.getStatus() == LoadStatus.FAILED &&
                                !run.dispatchRetryRevoked && !task.isCleanupFailed() &&
                                (run.retryUndispatched || (onlyRunning && job != null &&
                                 job.getJobStatus() == JobStatus.LOADING));
            int updated = this.mapper.update(null, Wrappers.<LoadTask>update()
                                     .eq("id", task.getId())
                                     .eq(onlyRunning, "load_status", LoadStatus.RUNNING.getValue())
                                     .eq(task.getQueuedDispatchOwner() != null, "queued_dispatch_owner",
                                         task.getQueuedDispatchOwner())
                                     .set("dispatch_retryable", retryable)
                                     .set(task.getQueuedDispatchOwner() != null, "queued_dispatch_owner", null)
                                     .set(task.isCleanupFailed(), "dispatch_cleanup_unconfirmed", true)
                                     .set("load_status", task.getStatus().getValue()));
            if (updated != 1) {
                if (onlyRunning) {
                    LoadTask current = this.mapper.selectById(task.getId());
                    if (current == null || !current.getStatus().inRunning()) {
                        return;
                    }
                }
                throw new InternalException("entity.update.failed", task);
            }
            this.refreshJobAfterDispatchFailure(job, onlyRunning);
        });
    }

    private void refreshJobAfterDispatchFailure(JobManager job, boolean onlyRunning) {
        if (job == null || (onlyRunning && job.getJobStatus() != JobStatus.LOADING)) {
            return;
        }
        JobStatus jobStatus = JobManagerService.statusFromChildren(this.taskMetadataByJob(job.getId()));
        if (job.getJobStatus() == jobStatus) {
            return;
        }
        int jobUpdated = this.jobManagerMapper.update(null, Wrappers.<JobManager>update()
                             .eq("id", job.getId())
                             .eq(onlyRunning, "job_status", job.getJobStatus().getValue())
                             .set("job_status", jobStatus.getValue())
                             .set("update_time", HubbleUtil.nowDate()));
        // Let the child marker commit if another transition changed the parent first.
        if (jobUpdated != 1 && !(onlyRunning && jobUpdated == 0)) {
            throw new InternalException("entity.update.failed", job);
        }
    }

    private void execute(LoadTask task) {
        this.execute(task, false, RetryMode.STANDARD);
    }

    private void execute(LoadTask task, boolean retryUndispatched, RetryMode mode) {
        synchronized (this.admissionLock) {
            AcceptedRun run = this.accept(task);
            this.runningTaskContainer.put(task.getId(), task);
            try {
                this.taskExecutor.execute(task, () -> this.complete(run));
            } catch (RuntimeException | Error failure) {
                boolean rejected = failure instanceof RejectedExecutionException;
                this.failDispatch(run, failure, rejected && mode == RetryMode.LEGACY,
                                  retryUndispatched, rejected && mode == RetryMode.RESUME_PAUSED);
                throw failure;
            }
        }
    }

    private AcceptedRun accept(LoadTask task) {
        this.checkAcceptingLoads();
        AcceptedRun run = new AcceptedRun(task);
        this.acceptedRuns.add(run);
        return run;
    }

    private void cleanupUnstarted(LoadTask task) {
        task.lock();
        try {
            if (task.getLoader() != null) {
                try {
                    task.getLoader().shutdown();
                } catch (RuntimeException | Error failure) {
                    task.setCleanupFailed(true);
                    if (task.getCleanupFailure() == null) {
                        task.setCleanupFailure(failure);
                    }
                    throw failure;
                }
                // A repeated shutdown can return after context.close even when
                // an earlier owner release failed. Keep that recovery handle.
                if (!task.isCleanupFailed()) {
                    task.setLoader(null);
                }
            }
        } finally {
            task.unlock();
        }
    }

    private void updateAndExecute(LoadTask task, boolean retryUndispatched, RetryMode mode) {
        try {
            boolean legacy = retryUndispatched || mode == RetryMode.LEGACY || mode == RetryMode.RESUME_PAUSED;
            String attempt = legacy && this.retainExclusiveFileMetadata() ?
                             DISPATCH_OWNER_PREFIX + UUID.randomUUID() : null;
            if (mode == RetryMode.FAILED_BATCH) {
                this.persistFailedBatchRetry(task, attempt);
            } else if (retryUndispatched) {
                this.writeRetryAdmission(task, attempt);
            } else if (attempt != null) {
                this.update(task, Wrappers.<LoadTask>update().eq("id", task.getId())
                            .set("queued_dispatch_owner", attempt));
            } else {
                this.update(task);
            }
            if (attempt != null) {
                this.attachQueuedDispatch(task, attempt);
            }
        } catch (RuntimeException | Error failure) {
            this.closeUnscheduled(task, failure);
            if (retryUndispatched && !task.isCleanupFailed() && task.getLoader() == null) {
                this.restoreDispatchRetry(task, failure);
            }
            throw failure;
        }
        // Frontend resume/retry must preserve a synchronous dispatch failure.
        this.execute(task, retryUndispatched, mode);
    }

    private void persistFailedBatchRetry(LoadTask task, String attempt) {
        TransactionTemplate transaction = new TransactionTemplate(this.transactionManager);
        transaction.setPropagationBehavior(TransactionDefinition.PROPAGATION_REQUIRES_NEW);
        transaction.executeWithoutResult(status -> {
            int updated = this.jobManagerMapper.update(null, Wrappers.<JobManager>update()
                              .eq("id", task.getJobId())
                              .eq("job_status", JobStatus.FAILED.getValue())
                              .set("job_status", JobStatus.LOADING.getValue())
                              .set("update_time", HubbleUtil.nowDate()));
            Ex.check(updated == 1, "load.task.retry.no-permission");
            this.writeRetryAdmission(task, attempt);
        });
    }

    private void writeRetryAdmission(LoadTask task, String attempt) {
        this.update(task, Wrappers.<LoadTask>update()
                    .eq("id", task.getId())
                    .eq("load_status", LoadStatus.FAILED.getValue())
                    .eq("dispatch_cleanup_unconfirmed", true)
                    .set("dispatch_cleanup_unconfirmed", false)
                    .set(attempt != null, "queued_dispatch_owner", attempt));
        task.setDispatchCleanupUnconfirmed(false);
    }

    private void restoreDispatchRetry(LoadTask task, Throwable originalFailure) {
        try {
            this.writeRetryEligibility(task.getId(), task.getJobId());
        } catch (RuntimeException | Error restoreFailure) {
            if (restoreFailure instanceof RuntimeException && task.getJobId() != null) {
                this.pendingRetryRestorations.put(task.getId(),
                                                  new RetryRestoration(task.getId(), task.getJobId()));
            }
            if (originalFailure != restoreFailure) {
                originalFailure.addSuppressed(restoreFailure);
            }
        }
    }

    private void writeRetryEligibility(int taskId, Integer jobId) {
        // Do not alter a row whose RUNNING write may already have committed.
        this.mapper.update(null, Wrappers.<LoadTask>update()
                        .eq("id", taskId)
                        .eq(jobId != null, "job_id", jobId)
                        .eq("load_status", LoadStatus.FAILED.getValue())
                        .eq("dispatch_retryable", false)
                        .eq("dispatch_cleanup_unconfirmed", true)
                        .set("dispatch_retryable", true)
                        .set("dispatch_cleanup_unconfirmed", false));
    }

    void retryPendingRestoration() {
        RetryRestoration pending;
        synchronized (this.pendingRetryRestorations) {
            if (this.pendingRetryRestorations.isEmpty()) {
                return;
            }
            pending = this.pendingRetryRestorations.values().iterator().next();
            this.pendingRetryRestorations.remove(pending.taskId());
            this.pendingRetryRestorations.put(pending.taskId(), pending);
        }
        try (TaskReservation job = this.tryReserveJob(pending.jobId())) {
            if (job == null) {
                return;
            }
            Lock task = this.taskControls.get(pending.taskId());
            if (!task.tryLock()) {
                return;
            }
            try {
                synchronized (this.admissionLock) {
                    if (this.closing || this.pendingRetryRestorations.get(pending.taskId()) != pending) {
                        return;
                    }
                }
                JobManager current = this.jobManagerMapper.selectById(pending.jobId());
                if (current != null && (current.getJobStatus() == JobStatus.LOADING ||
                                        current.getJobStatus() == JobStatus.FAILED)) {
                    this.writeRetryEligibility(pending.taskId(), pending.jobId());
                }
                this.pendingRetryRestorations.remove(pending.taskId(), pending);
            } finally {
                task.unlock();
            }
        } catch (RuntimeException failure) {
            log.debug("Could not restore eligibility for load task {}", pending.taskId(), failure);
        }
    }

    private record RetryRestoration(int taskId, int jobId) {
    }

    private void closeUnscheduled(LoadTask task, Throwable failure) {
        try {
            this.cleanupUnstarted(task);
        } catch (RuntimeException | Error cleanupFailure) {
            if (failure != cleanupFailure) {
                failure.addSuppressed(cleanupFailure);
            }
        } finally {
            task.setFinished(true);
        }
        if (!task.isCleanupFailed()) {
            // The persistence operation never admitted this run. Once its
            // native resources are closed, no shutdown responsibility remains.
            return;
        }
        this.retainUnconfirmedCleanup(task, failure);
    }

    private void retainUnconfirmedCleanup(LoadTask task, Throwable failure) {
        task.setStatus(LoadStatus.FAILED);
        if (task.getId() != null) {
            this.runningTaskContainer.compute(task.getId(), (id, current) ->
                    current == null || (current.isFinished() && !current.isCleanupFailed()) ? task : current);
        }
        // A failed insert can have no id. Keep its unresolved native cleanup
        // in the same private ticket set without publishing a null map key.
        for (AcceptedRun accepted : this.acceptedRuns) {
            if (accepted.task == task) {
                return;
            }
        }
        AcceptedRun run = new AcceptedRun(task);
        run.completed.completeExceptionally(failure);
        this.acceptedRuns.add(run);
    }

    private void forgetRuntime(Integer taskId, LoadTask expected) {
        if (taskId != null) {
            this.runningTaskContainer.computeIfPresent(taskId, (id, current) -> current == expected ? null : current);
        }
    }

    private void discardRolledBack(AcceptedRun run, boolean deleteArtifacts) {
        try {
            this.cleanupUnstarted(run.task);
            if (deleteArtifacts) {
                this.deleteTaskArtifacts(run.task, null);
            }
            run.task.setFinished(true);
            run.completed.complete(null);
        } catch (RuntimeException | Error failure) {
            run.task.setFinished(true);
            run.completed.completeExceptionally(failure);
            throw failure;
        } finally {
            this.forgetRuntime(run.task.getId(), run.task);
            this.release(run);
        }
    }

    private void dispatchCommitted(AcceptedRun run, boolean returnAcceptedTask) {
        try {
            // This run was admitted before close. The pause hook keeps the
            // executor and metadata dependencies alive until its ticket ends.
            this.runningTaskContainer.put(run.task.getId(), run.task);
            this.taskExecutor.execute(run.task, () -> this.complete(run));
        } catch (RuntimeException | Error failure) {
            this.failDispatch(run, failure, returnAcceptedTask, false, false);
            // A legacy batch is committed. One failure must not skip the later
            // dispatch callbacks or hide the accepted task IDs from the caller.
            if (!returnAcceptedTask && failure instanceof Error) {
                throw (Error) failure;
            }
        }
    }

    private void failDispatch(AcceptedRun run, Throwable failure, boolean legacyBatch,
                              boolean retryUndispatched, boolean restorePaused) {
        boolean persisted = false;
        boolean repairable = legacyBatch || retryUndispatched || restorePaused;
        run.retryUndispatched = retryUndispatched;
        LoadTask task = run.task;
        try {
            this.markDispatchFailed(task, failure);
            if (restorePaused && !task.isCleanupFailed()) {
                task.setStatus(LoadStatus.PAUSED);
            }
            if (task.getQueuedDispatchOwner() != null && !task.isCleanupFailed()) {
                this.confirmQueuedCleanup(task, failure, repairable && !run.dispatchRetryRevoked);
            }
            if (repairable) {
                synchronized (this.admissionLock) {
                    this.pendingDispatchFailures.put(task.getId(), run);
                }
            }
            try {
                this.persistDispatchFailure(run, repairable);
                persisted = true;
            } catch (RuntimeException | Error e) {
                // Dispatch failed after admission committed. Do not make the batch retryable.
                if (failure != e) {
                    failure.addSuppressed(e);
                }
                log.error("Failed to persist dispatch failure for load task {}", task.getId(), e);
            }
        } finally {
            synchronized (this.admissionLock) {
                if (persisted && repairable) {
                    this.pendingDispatchFailures.remove(task.getId(), run);
                }
                if (persisted && !task.isCleanupFailed()) {
                    run.completed.complete(null);
                } else {
                    run.completed.completeExceptionally(failure);
                }
                this.release(run);
            }
        }
    }

    private void confirmQueuedCleanup(LoadTask task, Throwable dispatchFailure, boolean permitRecovery) {
        String attempt = task.getQueuedDispatchOwner();
        String closed = attempt + (task.getStatus() == LoadStatus.PAUSED ?
                                   PAUSED_AFTER_CLEANUP_SUFFIX : CLEANUP_CONFIRMED_SUFFIX);
        TransactionTemplate transaction = new TransactionTemplate(this.transactionManager);
        transaction.setPropagationBehavior(TransactionDefinition.PROPAGATION_REQUIRES_NEW);
        try {
            transaction.executeWithoutResult(status -> {
                int updated = this.mapper.update(null, Wrappers.<LoadTask>update()
                                         .eq("id", task.getId())
                                         .eq("queued_dispatch_owner", attempt)
                                         .eq("load_status", LoadStatus.RUNNING.getValue())
                                         .set("queued_dispatch_owner", closed)
                                         .set("dispatch_retryable", permitRecovery));
                Ex.check(updated == 1, "Could not record cleanup for load task %s", task.getId());
            });
            task.setQueuedDispatchOwner(closed);
            this.syncDispatchMetadata();
        } catch (RuntimeException | Error e) {
            // Still publish the outcome if the metadata store recovers on the next write.
            if (dispatchFailure != e) {
                dispatchFailure.addSuppressed(e);
            }
        }
    }

    void retryDispatchFailure() {
        AcceptedRun run;
        synchronized (this.admissionLock) {
            if (this.closing) {
                return;
            }
        }
        synchronized (this.pendingDispatchFailures) {
            if (this.pendingDispatchFailures.isEmpty()) {
                return;
            }
            // Rotate one candidate per tick so a persistent error cannot starve other jobs.
            run = this.pendingDispatchFailures.values().iterator().next();
            this.pendingDispatchFailures.remove(run.task.getId());
            this.pendingDispatchFailures.put(run.task.getId(), run);
        }
        try (TaskReservation reservation = this.tryReserveJob(run.task.getJobId())) {
            if (reservation == null) {
                return;
            }
            synchronized (this.admissionLock) {
                if (this.closing || this.pendingDispatchFailures.get(run.task.getId()) != run ||
                    !run.completed.isCompletedExceptionally()) {
                    return;
                }
            }
            this.persistDispatchFailure(run, true);
            synchronized (this.admissionLock) {
                this.pendingDispatchFailures.remove(run.task.getId(), run);
                if (!run.task.isCleanupFailed()) {
                    this.acceptedRuns.remove(run);
                }
            }
        } catch (RuntimeException e) {
            log.debug("Dispatch failure for load task {} is still pending", run.task.getId(), e);
        }
    }

    public LoadTask pause(int taskId) {
        try (TaskReservation reservation = this.reserveTasks(Collections.singletonList(taskId))) {
            /*
             * The in-memory container is not repopulated on startup, so a task
             * that was RUNNING before a restart is only visible in the database
             */
            LoadTask task = this.runningTaskContainer.get(taskId);
            boolean loading = task != null;
            if (!loading) {
                task = this.get(taskId);
                ensureDispatchCleanupConfirmed(task);
            }
            Ex.check(task != null, "load.task.not-exist.id", taskId);
            Ex.check(task.getStatus() == LoadStatus.RUNNING,
                     "Can only pause the RUNNING task");
            // Mark status as paused, should set before context.stopLoading()
            task.setStatus(LoadStatus.PAUSED);
            if (loading) {
                // Let HugeGraphLoader stop
                task.stop();
            }

            task.lock();
            try {
                this.update(task);
                if (!task.isCleanupFailed()) {
                    this.forgetRuntime(taskId, task);
                }
            } finally {
                task.unlock();
            }
            return task;
        }
    }

    public LoadTask resume(int taskId, String token) {
        return this.resume(taskId, token, false);
    }

    public LoadTask resumeLegacyTask(int taskId, String token) {
        return this.resume(taskId, token, true);
    }

    private LoadTask resume(int taskId, String token, boolean legacyResume) {
        try (TaskReservation reservation = this.reserveTasks(Collections.singletonList(taskId))) {
            synchronized (this.admissionLock) {
                this.checkAcceptingLoads();
                this.ensureRuntimeCleanupComplete(taskId);
            }
            // A stopped native runner may still own its final metadata write.
            // Its callback does not take the task reservation; release admission
            // and the entity lock before joining, then read fresh state below.
            this.awaitTaskCallbacks(taskId);
            synchronized (this.admissionLock) {
                this.checkAcceptingLoads();
                this.ensureRuntimeCleanupComplete(taskId);
                LoadTask task = this.get(taskId);
                Ex.check(task != null, "load.task.not-exist.id", taskId);
                Ex.check(task.getStatus() == LoadStatus.PAUSED ||
                         task.getStatus() == LoadStatus.FAILED,
                         "Can only resume the PAUSED or FAILED task");
                task.lock();
                try {
                    // Resume loading from the last breakpoint.
                    task.getOptions().incrementalMode = true;
                    RetryMode mode = legacyResume && task.getStatus() == LoadStatus.PAUSED ?
                                     RetryMode.RESUME_PAUSED : RetryMode.STANDARD;
                    boolean retryUndispatched = this.reconnectForRetry(task, token, false,
                                                                         "load.task.resume.no-permission");
                    task.setStatus(LoadStatus.RUNNING);
                    this.updateAndExecute(task, retryUndispatched, mode);
                } finally {
                    task.unlock();
                }
                return task;
            }
        }
    }

    public LoadTask stop(int taskId) {
        try (TaskReservation reservation = this.reserveTasks(Collections.singletonList(taskId))) {
            return this.stop(taskId, false);
        }
    }

    LoadTask stopForDelete(int taskId) {
        LoadTask retained = this.runningTaskContainer.get(taskId);
        if (retained != null) {
            this.requestStopForDelete(retained);
        }
        // Do not write the row while its callback still needs that same row.
        // Neither admission nor the task entity lock is held during this join.
        this.awaitCallbacksForDelete(taskId);
        if (retained != null && !retained.isFinished()) {
            // Retained work from callers predating ticket registration still
            // needs the native completion certificate before deletion.
            retained.stop();
        }
        return this.stop(taskId, true);
    }

    void requestJobStopForDelete(int jobId) {
        Set<LoadTask> tasks = Collections.newSetFromMap(new java.util.IdentityHashMap<>());
        synchronized (this.admissionLock) {
            for (AcceptedRun run : this.acceptedRuns) {
                if (Objects.equals(run.task.getJobId(), jobId)) {
                    tasks.add(run.task);
                }
            }
            for (LoadTask task : this.runningTaskContainer.values()) {
                if (Objects.equals(task.getJobId(), jobId)) {
                    tasks.add(task);
                }
            }
        }
        Throwable failure = null;
        for (LoadTask task : tasks) {
            try {
                this.requestStopForDelete(task);
            } catch (RuntimeException | Error stopFailure) {
                failure = collectFailure(failure, stopFailure);
            }
        }
        throwFailure(failure);
    }

    private void requestStopForDelete(LoadTask task) {
        task.lock();
        try {
            if (task.getStatus().inRunning() || task.getStatus() == LoadStatus.PAUSED) {
                task.setStatus(LoadStatus.STOPPED);
                if (task.getLoader() != null) {
                    task.context().stopLoading();
                }
            }
        } finally {
            task.unlock();
        }
    }

    void awaitCallbacksForDelete(int taskId) {
        this.awaitTaskCallbacks(taskId);
    }

    void checkCallbackWaitAllowed(int taskId) {
        if (!TransactionSynchronizationManager.isActualTransactionActive()) {
            return;
        }
        synchronized (this.admissionLock) {
            for (AcceptedRun run : this.acceptedRuns) {
                Ex.check(!Objects.equals(run.task.getId(), taskId) || run.completed.isDone(),
                         "Task callbacks are still running; retry after the current transaction completes");
            }
        }
    }

    private void awaitTaskCallbacks(int taskId) {
        this.checkCallbackWaitAllowed(taskId);
        List<AcceptedRun> runs = new ArrayList<>();
        synchronized (this.admissionLock) {
            for (AcceptedRun run : this.acceptedRuns) {
                if (Objects.equals(run.task.getId(), taskId)) {
                    runs.add(run);
                }
            }
        }
        Throwable failure = null;
        for (AcceptedRun run : runs) {
            try {
                run.completed.join();
            } catch (CancellationException cancellation) {
                failure = collectFailure(failure, cancellation);
            } catch (CompletionException completion) {
                failure = collectFailure(failure, completion.getCause() == null ? completion : completion.getCause());
            }
        }
        throwFailure(failure);
    }

    private static void throwFailure(Throwable failure) {
        if (failure instanceof RuntimeException) {
            throw (RuntimeException) failure;
        }
        if (failure instanceof Error) {
            throw (Error) failure;
        }
        if (failure != null) {
            throw new CompletionException(failure);
        }
    }

    private LoadTask stop(int taskId, boolean deleting) {
        LoadTask task = this.runningTaskContainer.get(taskId);
        boolean loading = task != null;
        if (!loading) {
            task = this.get(taskId);
            ensureDispatchCleanupConfirmed(task);
        }
        Ex.check(task != null, "load.task.not-exist.id", taskId);
        LoadStatus status;
        task.lock();
        try {
            status = task.getStatus();
            if (deleting && (status == LoadStatus.SUCCEED || status == LoadStatus.FAILED ||
                             status == LoadStatus.STOPPED)) {
                // Only a retained runtime task can certify completed cleanup.
                Ex.check(loading && task.isFinished() && !task.isCleanupFailed(),
                         "Task cleanup is not confirmed; check graph loading mode before deleting");
                return task;
            }
            if (!deleting && loading && status == LoadStatus.STOPPED &&
                task.isFinished() && !task.isCleanupFailed()) {
                // A failed deletion can roll metadata back after native stop.
                // Reuse that safe runtime; do not stop or close its Loader twice.
                LoadTask persisted = this.get(taskId);
                Ex.check(persisted != null &&
                         (persisted.getStatus() == LoadStatus.RUNNING ||
                          persisted.getStatus() == LoadStatus.PAUSED),
                         "Can only stop the RUNNING or PAUSED task");
                this.update(task);
                this.forgetRuntimeAfterCommit(taskId, task);
                return task;
            }
            Ex.check(status == LoadStatus.RUNNING || status == LoadStatus.PAUSED,
                     "Can only stop the RUNNING or PAUSED task");
            task.setStatus(LoadStatus.STOPPED);
        } finally {
            task.unlock();
        }
        /*
         * Only a task taken from the in-memory container owns a loader, one
         * restored from the database has nothing running to interrupt, so
         * just persist the terminal status for it
         */
        if (loading && status == LoadStatus.RUNNING) {
            task.stop();
        }

        task.lock();
        try {
            if (deleting && loading) {
                // stop() waits outside the lock used by the runner's final
                // publication; independent cleanup errors must retain evidence.
                Ex.check(task.isFinished() && !task.isCleanupFailed(),
                         "Task cleanup failed; check graph loading mode before deleting");
            }
            this.update(task);
            // Deletion may still roll back after native stop. Keep the real
            // terminal runtime until remove() observes transaction commit.
            if (!deleting && !task.isCleanupFailed()) {
                this.forgetRuntime(taskId, task);
            }
        } finally {
            task.unlock();
        }
        return task;
    }

    void revokeDispatchRetries(int jobId) {
        List<Integer> confirmed;
        synchronized (this.pendingRetryRestorations) {
            confirmed = this.pendingRetryRestorations.values().stream()
                            .filter(pending -> pending.jobId() == jobId)
                            .map(RetryRestoration::taskId)
                            .toList();
        }
        if (!confirmed.isEmpty()) {
            // Disable revokes eligibility, but this process already proved cleanup for these attempts.
            this.mapper.update(null, Wrappers.<LoadTask>update()
                            .eq("job_id", jobId)
                            .in("id", confirmed)
                            .eq("load_status", LoadStatus.FAILED.getValue())
                            .eq("dispatch_cleanup_unconfirmed", true)
                            .set("dispatch_cleanup_unconfirmed", false));
        }
        int revoked = this.mapper.update(null, Wrappers.<LoadTask>update()
                                      .eq("job_id", jobId)
                                      .eq("dispatch_retryable", true)
                                      .set("dispatch_retryable", false));
        // A previous post-commit checkpoint can fail even though the eligible rows already changed.
        boolean checkpoint = revoked > 0 ? this.requiresFileDispatchCheckpoint() : this.retainExclusiveFileMetadata();
        TransactionSynchronizationManager.registerSynchronization(new TransactionSynchronization() {
            @Override
            public void afterCommit() {
                synchronized (LoadTaskService.this.pendingDispatchFailures) {
                    for (AcceptedRun run : LoadTaskService.this.pendingDispatchFailures.values()) {
                        if (Objects.equals(run.task.getJobId(), jobId)) {
                            run.dispatchRetryRevoked = true;
                        }
                    }
                }
                LoadTaskService.this.pendingRetryRestorations.values().removeIf(pending -> pending.jobId() == jobId);
                if (checkpoint) {
                    LoadTaskService.this.syncDispatchMetadata();
                }
            }
        });
    }

    private enum RetryMode { STANDARD, LEGACY, FAILED_BATCH, RESUME_PAUSED }

    public LoadTask retry(int taskId, String token) {
        return this.retry(taskId, token, RetryMode.STANDARD);
    }

    // The legacy controller holds the job reservation through admission.
    public LoadTask retryLegacyTask(int taskId, String token) {
        return this.retry(taskId, token, RetryMode.LEGACY);
    }

    public LoadTask retryFailedBatch(int taskId, String token) {
        return this.retry(taskId, token, RetryMode.FAILED_BATCH);
    }

    private LoadTask retry(int taskId, String token, RetryMode mode) {
        try (TaskReservation reservation = this.reserveTasks(Collections.singletonList(taskId))) {
            synchronized (this.admissionLock) {
                this.checkAcceptingLoads();
                this.ensureRuntimeCleanupComplete(taskId);
            }
            // A stopped native runner may still own its final metadata write.
            // Its callback does not take the task reservation; release admission
            // and the entity lock before joining, then read fresh state below.
            this.awaitTaskCallbacks(taskId);
            synchronized (this.admissionLock) {
                this.checkAcceptingLoads();
                this.ensureRuntimeCleanupComplete(taskId);
                LoadTask task = this.get(taskId);
                Ex.check(task != null, "load.task.not-exist.id", taskId);
                Ex.check(task.getStatus() == LoadStatus.FAILED ||
                         task.getStatus() == LoadStatus.STOPPED,
                         "Can only retry the FAILED or STOPPED task");
                task.lock();
                try {
                    // Set work mode in normal mode, load from begin
                    task.getOptions().incrementalMode = false;
                    boolean retryUndispatched = this.reconnectForRetry(task, token, mode == RetryMode.FAILED_BATCH,
                                                                         "load.task.retry.no-permission");
                    task.setStatus(LoadStatus.RUNNING);
                    task.setLastDuration(0L);
                    task.setCurrDuration(0L);
                    this.updateAndExecute(task, retryUndispatched, mode);
                } finally {
                    task.unlock();
                }
                return task;
            }
        }
    }

    void ensureDispatchCleanupConfirmed(LoadTask task) {
        if (task == null) {
            return;
        }
        LoadTask runtime = this.runningTaskContainer.get(task.getId());
        Ex.check(!Boolean.TRUE.equals(task.getDispatchCleanupUnconfirmed()) &&
                 (task.getQueuedDispatchOwner() == null ||
                  (runtime != null && task.getQueuedDispatchOwner().equals(runtime.getQueuedDispatchOwner()))),
                 "Task cleanup is incomplete; stop imports, inspect graph mode and recover before continuing");
    }

    private boolean reconnectForRetry(LoadTask task, String token, boolean requireRetryEligibility, String denied) {
        // Preserve the cleanup proof for this attempt until maintenance can publish it.
        Ex.check(!this.pendingRetryRestorations.containsKey(task.getId()), denied);
        ensureDispatchCleanupConfirmed(task);
        if (!Boolean.TRUE.equals(task.getDispatchRetryable())) {
            Ex.check(!requireRetryEligibility, denied);
            task.reconnect(token);
            return false;
        }
        Ex.check(token != null && !token.isEmpty(),
                 "A current authentication token is required to resume loading");
        // Reading the mapping does not allocate native resources. Preserve eligibility if it fails.
        LoadMapping mapping = LoadMapping.of(task.getOptions().file);
        // Invalidate the prior cleanup proof before constructing a new native Loader.
        boolean checkpoint = this.requiresFileDispatchCheckpoint();
        int updated = this.mapper.update(null, Wrappers.<LoadTask>update()
                                 .eq("id", task.getId())
                                 .eq("load_status", LoadStatus.FAILED.getValue())
                                 .eq("dispatch_retryable", true)
                                 .eq("dispatch_cleanup_unconfirmed", false)
                                 .set("dispatch_retryable", false)
                                 .set("dispatch_cleanup_unconfirmed", true));
        Ex.check(updated == 1, denied);
        task.setDispatchRetryable(false);
        task.setDispatchCleanupUnconfirmed(true);
        if (checkpoint) {
            try {
                this.syncDispatchMetadata();
            } catch (RuntimeException | Error failure) {
                // The failed checkpoint preceded construction, so there is no new Loader to close.
                this.restoreDispatchRetry(task, failure);
                throw failure;
            }
        }
        AtomicBoolean cleanupConfirmed = new AtomicBoolean();
        try {
            task.reconnect(token, mapping, failure -> {
                cleanupConfirmed.set(true);
                if (!(failure instanceof Error)) {
                    this.restoreDispatchRetry(task, failure);
                }
            });
        } catch (Throwable failure) {
            if (!cleanupConfirmed.get()) {
                // A constructor can fail before publishing the Loader reference.
                task.setCleanupFailed(true);
                task.setCleanupFailure(failure);
                task.setFinished(true);
                this.retainUnconfirmedCleanup(task, failure);
            }
            throw failure;
        }
        return true;
    }

    public String readLoadFailedReason(LoadTask task, FileMapping mapping) {
        if (mapping == null) {
            return NO_ERROR_FILE_REASON;
        }
        String path = mapping.getPath();
        File parentDir = FileUtils.getFile(path).getParentFile();
        Path owned = this.ownedMappingDirectory(task);
        if (owned != null) {
            parentDir = owned.toFile();
        }
        File mappingResults = new File(parentDir, "mapping");
        File failureDataDir = new File(mappingResults, "failure-data");
        if (owned != null && (Files.isSymbolicLink(mappingResults.toPath()) ||
                             Files.isSymbolicLink(failureDataDir.toPath()))) {
            return NO_ERROR_FILE_REASON;
        }
        // list error data file
        File[] errorFiles = failureDataDir.listFiles((dir, name) -> {
            File candidate = new File(dir, name);
            return name.endsWith("error") && candidate.isFile() &&
                   (owned == null || !Files.isSymbolicLink(candidate.toPath()));
        });
        if (errorFiles == null || errorFiles.length == 0) {
            return NO_ERROR_FILE_REASON;
        }
        /*
         * A single run can legitimately produce both a parse error file and
         * an insert error file, report the contents of all of them
         */
        Arrays.sort(errorFiles, Comparator.comparing(File::getName));
        StringBuilder reason = new StringBuilder();
        for (File errorFile : errorFiles) {
            if (reason.length() > 0) {
                reason.append(System.lineSeparator());
            }
            try {
                reason.append(FileUtils.readFileToString(
                              errorFile, Charset.defaultCharset()));
            } catch (IOException e) {
                throw new InternalException("Failed to read error file %s",
                                            e, errorFile);
            }
        }
        return reason.toString();
    }

    public void pauseAllTasks() {
        List<AcceptedRun> runs;
        List<LoadTask> runtimeTasks;
        synchronized (this.admissionLock) {
            this.closing = true;
            runs = new ArrayList<>(this.acceptedRuns);
            runtimeTasks = new ArrayList<>(this.runningTaskContainer.values());
            for (AcceptedRun run : runs) {
                if (runtimeTasks.stream().noneMatch(task -> task == run.task)) {
                    runtimeTasks.add(run.task);
                }
            }
        }
        Set<Integer> runtimeIds = new HashSet<>();
        for (LoadTask task : runtimeTasks) {
            runtimeIds.add(task.getId());
        }
        Throwable failure = null;
        List<LoadTask> failedTasks = new ArrayList<>();
        // Signal every accepted runner before waiting: a queued runner needs
        // the active workers to finish before it can observe its stop intent.
        for (AcceptedRun run : runs) {
            try {
                this.requestPause(run.task);
            } catch (RuntimeException | Error e) {
                failure = collectFailure(failure, e);
            }
        }
        for (AcceptedRun run : runs) {
            try {
                // finished only covers LoadTask.run(); this ticket also covers
                // its async callback and the final metadata update.
                run.completed.join();
            } catch (CancellationException e) {
                failure = collectFailure(failure, e);
                failedTasks.add(run.task);
            } catch (CompletionException e) {
                Throwable cause = e.getCause() == null ? e : e.getCause();
                failure = collectFailure(failure, cause);
                failedTasks.add(run.task);
            }
        }
        for (LoadTask task : runtimeTasks) {
            boolean handled = failedTasks.stream().noneMatch(failed -> failed == task);
            try {
                // Always attempt native cleanup before dropping a handle,
                // including when a callback or earlier cleanup failed.
                this.cleanupUnstarted(task);
            } catch (RuntimeException | Error e) {
                failure = collectFailure(failure, e);
                handled = false;
            }
            if (task.isCleanupFailed() && handled) {
                Throwable cleanup = task.getCleanupFailure();
                failure = collectFailure(failure, cleanup);
                handled = false;
            }
            if (handled) {
                this.forgetRuntime(task.getId(), task);
            } else {
                // Keep the unpersisted runtime and exceptional ticket visible.
                if (task.getId() != null) {
                    this.runningTaskContainer.putIfAbsent(task.getId(), task);
                }
            }
        }
        try {
            // Rows surviving a restart have no accepted runtime or Loader.
            for (LoadTask task : this.listAll()) {
                if (task.getStatus().inRunning() &&
                    task.getQueuedDispatchOwner() == null && !runtimeIds.contains(task.getId())) {
                    try {
                        task.setStatus(LoadStatus.PAUSED);
                        this.update(task);
                    } catch (RuntimeException | Error e) {
                        failure = collectFailure(failure, e);
                    }
                }
            }
        } catch (RuntimeException | Error e) {
            failure = collectFailure(failure, e);
        }
        if (failure instanceof RuntimeException) {
            throw (RuntimeException) failure;
        }
        if (failure instanceof Error) {
            throw (Error) failure;
        }
        if (failure != null) {
            throw new CompletionException(failure);
        }
    }

    private void checkAcceptingLoads() {
        if (this.closing) {
            throw new RejectedExecutionException("Hubble is closing");
        }
    }

    private void complete(AcceptedRun run) {
        Throwable failure = run.task.getCleanupFailure();
        run.task.lock();
        try {
            this.update(run.task);
        } catch (RuntimeException | Error metadataFailure) {
            if (failure == null) {
                failure = metadataFailure;
            } else if (failure != metadataFailure) {
                failure.addSuppressed(metadataFailure);
            }
        } finally {
            run.task.unlock();
        }
        if (failure == null) {
            run.completed.complete(null);
            this.release(run);
            return;
        }
        run.completed.completeExceptionally(failure);
        // Exceptional tickets remain registered even when the callback ended
        // before close, until their unresolved metadata/cleanup is reported.
        if (failure instanceof RuntimeException) {
            throw (RuntimeException) failure;
        }
        if (failure instanceof Error) {
            throw (Error) failure;
        }
        throw new CompletionException(failure);
    }

    private void release(AcceptedRun run) {
        synchronized (this.admissionLock) {
            if (!run.completed.isCompletedExceptionally()) {
                this.acceptedRuns.remove(run);
            }
        }
    }

    private void requestPause(LoadTask task) {
        task.lock();
        try {
            if (task.getStatus().inRunning()) {
                task.setStatus(LoadStatus.PAUSED);
                // Native stopLoading() only publishes a stop reason. It does
                // not wait for the queued/active runner or its callback.
                if (task.getLoader() != null) {
                    task.context().stopLoading();
                }
            }
        } finally {
            task.unlock();
        }
    }

    private static Throwable collectFailure(Throwable primary, Throwable failure) {
        if (primary == null) {
            return failure;
        }
        if (primary != failure) {
            primary.addSuppressed(failure);
        }
        return primary;
    }

    private static final class AcceptedRun {

        private final LoadTask task;
        private final CompletableFuture<Void> completed = new CompletableFuture<>();
        private boolean retryUndispatched;
        private volatile boolean dispatchRetryRevoked;

        private AcceptedRun(LoadTask task) {
            this.task = task;
        }
    }

    /**
     * Update progress periodically
     */
    @Scheduled(fixedDelay = 1 * 1000, scheduler = "maintenanceScheduler")
    public void updateLoadTaskProgress() {
        // Retry takes the job reservation before borrowing a database connection.
        this.retryDispatchFailure();
        this.retryPendingRestoration();
        this.reconcilePreviousDispatches();
        TransactionTemplate transaction = new TransactionTemplate(this.transactionManager);
        transaction.setIsolationLevel(TransactionDefinition.ISOLATION_READ_COMMITTED);
        transaction.executeWithoutResult(status -> this.persistLoadTaskProgress());
    }

    private void persistLoadTaskProgress() {
        for (LoadTask task : this.runningTaskContainer.values()) {
            if (!task.getStatus().inRunning()) {
                continue;
            }
            task.lock();
            try {
                if (task.getStatus().inRunning()) {
                    LoadContext context = task.context();
                    long readLines = context.newProgress().totalInputRead();
                    if (readLines == 0L) {
                        readLines = context.oldProgress().totalInputRead();
                    }
                    task.setFileReadLines(readLines);
                    task.refreshConfirmedWrites();
                    task.setCurrDuration(context.summary().totalTime());
                    this.update(task);
                }
            } finally {
                task.unlock();
            }
        }
    }

    private LoadTask buildLoadTask(GraphConnection connection, FileMapping fileMapping,
                                   HugeClient client, boolean ownMapping) {
        Path directory = null;
        try {
            LoadOptions options = this.buildLoadOptions(connection, fileMapping);
            // NOTE: For simplicity, one file corresponds to one import task
            LoadMapping mapping = this.buildLoadMapping(connection, fileMapping,
                                                        client);
            if (ownMapping) {
                directory = LoadTaskArtifacts.create(this.uploadLocation(), fileMapping.getJobId(),
                                                     fileMapping.getId());
            }
            this.bindMappingToOptions(options, mapping, directory == null ?
                                      Path.of(fileMapping.getPath()).toAbsolutePath().getParent() : directory);
            return new LoadTask(options, connection, fileMapping);
        } catch (Exception | Error failure) {
            if (directory != null) {
                try {
                    LoadTaskArtifacts.delete(directory);
                } catch (IOException cleanup) {
                    failure.addSuppressed(cleanup);
                }
            }
            if (failure instanceof Error) {
                throw (Error) failure;
            }
            throw new ExternalException("load.build-task.failed", Ex.rootCause(failure));
        }
    }

    private void bindMappingToOptions(LoadOptions options, LoadMapping mapping,
                                      Path directory) {
        String mappingPath = directory.resolve(Constant.MAPPING_FILE_NAME).toString();
        MappingUtil.write(mapping, mappingPath);
        log.info("Convert mapping file successfuly, stored at {}", mappingPath);
        // NOTE: HugeGraphLoader need specified mapping file(on disk)
        options.file = mappingPath;
    }

    private String uploadLocation() {
        return this.config.get(HubbleOptions.UPLOAD_FILE_LOCATION);
    }

    private Path ownedMappingDirectory(LoadTask task) {
        try {
            return LoadTaskArtifacts.ownedDirectory(this::uploadLocation, task);
        } catch (IOException | InvalidPathException failure) {
            log.warn("Could not identify artifacts for load task {}", task.getId(), failure);
            return null;
        }
    }

    private void deleteTaskArtifacts(LoadTask task, Throwable originalFailure) {
        Path directory = this.ownedMappingDirectory(task);
        if (directory == null) {
            return;
        }
        this.deleteTaskArtifacts(directory, task.getId(), originalFailure);
    }

    private void deleteTaskArtifacts(Path directory, Integer taskId, Throwable originalFailure) {
        try {
            LoadTaskArtifacts.delete(directory);
        } catch (IOException failure) {
            if (originalFailure != null) {
                originalFailure.addSuppressed(failure);
            }
            log.warn("Could not remove artifacts for load task {}", taskId, failure);
        }
    }

    private void deleteTaskArtifactsAfterCommit(LoadTask task) {
        if (task == null) {
            return;
        }
        Path directory = this.ownedMappingDirectory(task);
        if (directory == null) {
            return;
        }
        if (!TransactionSynchronizationManager.isSynchronizationActive()) {
            this.deleteTaskArtifacts(directory, task.getId(), null);
            return;
        }
        TransactionSynchronizationManager.registerSynchronization(new TransactionSynchronization() {
            @Override
            public void afterCommit() {
                deleteTaskArtifacts(directory, task.getId(), null);
            }
        });
    }

    private LoadOptions buildLoadOptions(GraphConnection connection,
                                         FileMapping fileMapping) {
        LoadOptions options = new LoadOptions();
        // Connection params
        options.file = fileMapping.getPath();
        boolean directServer = StringUtils.isNotEmpty(connection.getHost()) ||
                               connection.getPort() != null;
        if (StringUtils.isNotEmpty(connection.getGraphSpace())) {
            options.graphSpace = connection.getGraphSpace();
        }
        if (StringUtils.isNotEmpty(connection.getGraph())) {
            options.graph = connection.getGraph();
        }
        if (!directServer && StringUtils.isNotEmpty(connection.getPdPeers())) {
            options.pdPeers = connection.getPdPeers();
        }
        if (StringUtils.isNotEmpty(connection.getCluster())) {
            options.cluster = connection.getCluster();
        }
        if (StringUtils.isNotEmpty(connection.getRouteType())) {
            options.routeType = connection.getRouteType();
        }
        if (StringUtils.isNotEmpty(connection.getHost())) {
            options.host = connection.getHost();
        }
        if (connection.getPort() != null) {
            options.port = connection.getPort();
        }
        options.username = connection.getUsername();
        options.password = null;
        options.token = connection.getToken();
        options.protocol = StringUtils.isNotEmpty(connection.getProtocol()) ?
                           connection.getProtocol() : "http";
        // Load parameters
        LoadParameter parameter = fileMapping.getLoadParameter();
        options.checkVertex = parameter.isCheckVertex();
        options.timeout = parameter.getInsertTimeout();
        options.maxReadErrors = parameter.getMaxParseErrors();
        options.maxParseErrors = parameter.getMaxParseErrors();
        options.maxInsertErrors = parameter.getMaxInsertErrors();
        options.retryTimes = parameter.getRetryTimes();
        options.retryInterval = parameter.getRetryInterval();
        // Optimized for hubble (conservative defaults)
        options.batchInsertThreads = 4;
        options.singleInsertThreads = 4;
        options.batchSize = 100;
        return options;
    }

    private LoadMapping buildLoadMapping(GraphConnection connection,
                                         FileMapping fileMapping,
                                         HugeClient client) {
        FileSource source = this.buildFileSource(fileMapping);
        log.info("Building load mapping for file: {}, vertices: {}, edges: {}",
                 fileMapping.getName(),
                 fileMapping.getVertexMappings().size(),
                 fileMapping.getEdgeMappings().size());

        List<org.apache.hugegraph.loader.mapping.VertexMapping> vMappings;
        vMappings = this.buildVertexMappings(connection, fileMapping, client);
        List<org.apache.hugegraph.loader.mapping.EdgeMapping> eMappings;
        eMappings = this.buildEdgeMappings(connection, fileMapping, client);

        InputStruct inputStruct = new InputStruct(vMappings, eMappings);
        inputStruct.id("1");
        inputStruct.input(source);
        log.info("Built InputStruct id={}, vertices={}, edges={}",
                 inputStruct.id(), inputStruct.vertices().size(), inputStruct.edges().size());
        return new LoadMapping(ImmutableList.of(inputStruct));
    }

    private FileSource buildFileSource(FileMapping fileMapping) {
        // Set input source
        FileSource source = new FileSource();
        source.path(fileMapping.getPath());

        FileSetting setting = fileMapping.getFileSetting();
        Ex.check(setting.getColumnNames() != null,
                 "Must do file setting firstly");
        source.header(setting.getColumnNames().toArray(new String[]{}));
        source.hasHeader(setting.isHasHeader());
        // NOTE: format and delimiter must be CSV and "," temporarily
        source.format(FileFormat.valueOf(setting.getFormat()));
        source.delimiter(setting.getDelimiter());
        source.charset(setting.getCharset());
        source.dateFormat(setting.getDateFormat());
        source.timeZone(setting.getTimeZone());
        source.skippedLine().regex(setting.getSkippedLine());
        // Set list format
        source.listFormat(new org.apache.hugegraph.loader.source.file.ListFormat());
        ListFormat listFormat = setting.getListFormat();
        source.listFormat().startSymbol(listFormat.getStartSymbol());
        source.listFormat().endSymbol(listFormat.getEndSymbol());
        source.listFormat().elemDelimiter(listFormat.getElemDelimiter());
        return source;
    }

    private List<org.apache.hugegraph.loader.mapping.VertexMapping>
            buildVertexMappings(GraphConnection connection,
                                FileMapping fileMapping, HugeClient client) {
        List<org.apache.hugegraph.loader.mapping.VertexMapping> vMappings =
                new ArrayList<>();
        for (VertexMapping mapping : fileMapping.getVertexMappings()) {
            VertexLabelEntity vl = this.vlService.get(mapping.getLabel(),
                                                      client);
            List<String> idFields = mapping.getIdFields();
            Map<String, String> fieldMappings = mapping.fieldMappingToMap();

            org.apache.hugegraph.loader.mapping.VertexMapping vMapping;
            if (vl.getIdStrategy().isCustomize()) {
                Ex.check(idFields.size() == 1,
                         "When the ID strategy is CUSTOMIZED, you must " +
                         "select a column in the file as the id");
                vMapping = new org.apache.hugegraph.loader.mapping.VertexMapping(
                        idFields.get(0), true);
            } else {
                Ex.check(vl.getIdStrategy().isPrimaryKey(),
                         "Unsupported vertex id strategy: %s",
                         vl.getIdStrategy());
                List<String> primaryKeys = vl.getPrimaryKeys();
                if (idFields == null || idFields.isEmpty()) {
                    idFields = this.inferPrimaryKeyFields(fieldMappings,
                                                          primaryKeys);
                }
                Ex.check(idFields.size() >= 1 &&
                         idFields.size() == primaryKeys.size(),
                         "When the ID strategy is PRIMARY_KEY, you must " +
                         "select at least one column in the file as the " +
                         "primary keys");
                boolean unfold = idFields.size() == 1;
                vMapping = new org.apache.hugegraph.loader.mapping.VertexMapping(
                        null, unfold);
                for (int i = 0; i < primaryKeys.size(); i++) {
                    fieldMappings.put(idFields.get(i), primaryKeys.get(i));
                }
            }
            // set label
            vMapping.label(mapping.getLabel());
            // set field_mapping
            vMapping.mappingFields(fieldMappings);
            // set value_mapping
            vMapping.mappingValues(mapping.valueMappingToMap());
            // set selected fields
            vMapping.selectedFields().addAll(idFields);
            vMapping.selectedFields().addAll(fieldMappings.keySet());
            // set null_values
            Set<Object> nullValues = new HashSet<>();
            nullValues.addAll(mapping.getNullValues().getChecked());
            nullValues.addAll(mapping.getNullValues().getCustomized());
            vMapping.nullValues(nullValues);

            vMappings.add(vMapping);
        }
        return vMappings;
    }

    private List<String> inferPrimaryKeyFields(Map<String, String> fieldMappings,
                                               List<String> primaryKeys) {
        List<String> idFields = new ArrayList<>();
        for (String primaryKey : primaryKeys) {
            for (Map.Entry<String, String> entry : fieldMappings.entrySet()) {
                if (primaryKey.equals(entry.getValue())) {
                    idFields.add(entry.getKey());
                    break;
                }
            }
        }
        return idFields;
    }

    private List<org.apache.hugegraph.loader.mapping.EdgeMapping>
            buildEdgeMappings(GraphConnection connection,
                              FileMapping fileMapping, HugeClient client) {
        List<org.apache.hugegraph.loader.mapping.EdgeMapping> eMappings =
                new ArrayList<>();
        for (EdgeMapping mapping : fileMapping.getEdgeMappings()) {
            List<String> sourceFields = mapping.getSourceFields();
            List<String> targetFields = mapping.getTargetFields();
            EdgeLabelEntity el = this.elService.get(mapping.getLabel(), client);
            VertexLabelEntity svl = this.vlService.get(el.getSourceLabel(), client);
            VertexLabelEntity tvl = this.vlService.get(el.getTargetLabel(), client);
            Map<String, String> fieldMappings = mapping.fieldMappingToMap();

            boolean unfoldSource = true;
            if (svl.getIdStrategy().isPrimaryKey()) {
                List<String> primaryKeys = svl.getPrimaryKeys();
                Ex.check(sourceFields.size() >= 1 &&
                         sourceFields.size() == primaryKeys.size(),
                         "When the source vertex ID strategy is PRIMARY_KEY, " +
                         "you must select at least one column in the file " +
                         "as the id");
                for (int i = 0; i < primaryKeys.size(); i++) {
                    fieldMappings.put(sourceFields.get(i), primaryKeys.get(i));
                }
                if (sourceFields.size() > 1) {
                    unfoldSource = false;
                }
            }
            boolean unfoldTarget = true;
            if (tvl.getIdStrategy().isPrimaryKey()) {
                List<String> primaryKeys = tvl.getPrimaryKeys();
                Ex.check(targetFields.size() >= 1 &&
                         targetFields.size() == primaryKeys.size(),
                         "When the target vertex ID strategy is PRIMARY_KEY, " +
                         "you must select at least one column in the file " +
                         "as the id");
                for (int i = 0; i < primaryKeys.size(); i++) {
                    fieldMappings.put(targetFields.get(i), primaryKeys.get(i));
                }
                if (targetFields.size() > 1) {
                    unfoldTarget = false;
                }
            }

            org.apache.hugegraph.loader.mapping.EdgeMapping eMapping =
                    new org.apache.hugegraph.loader.mapping.EdgeMapping(
                            sourceFields, unfoldSource, targetFields, unfoldTarget);
            // set label
            eMapping.label(mapping.getLabel());
            // set field_mapping
            eMapping.mappingFields(fieldMappings);
            // set value_mapping
            eMapping.mappingValues(mapping.valueMappingToMap());
            // set selected fields
            eMapping.selectedFields().addAll(sourceFields);
            eMapping.selectedFields().addAll(targetFields);
            eMapping.selectedFields().addAll(fieldMappings.keySet());
            // set null_values
            Set<Object> nullValues = new HashSet<>();
            nullValues.addAll(mapping.getNullValues().getChecked());
            nullValues.addAll(mapping.getNullValues().getCustomized());
            eMapping.nullValues(nullValues);

            eMappings.add(eMapping);
        }
        return eMappings;
    }

    public void startCovid19(GraphConnection connection,
                                 String graphSpace, String graph,
                                 HugeClient client) {
        FileMapping fileMapping =
                new FileMapping(graphSpace, graph, "covid19",
                                "example/covid19/struct.json");
        LoadParameter loadParameter = new LoadParameter();
        fileMapping.setLoadParameter(loadParameter);

        LoadOptions options = this.buildLoadOptions(connection, fileMapping);
        // options.direct = true;
        // options.pdPeers = connection.getPdPeers();
        options.schema = "example/covid19/schema.groovy";
        options.host = connection.getHost();
        options.port = connection.getPort();
        options.protocol = connection.getProtocol();
        loader(options);
    }

    public void loader(LoadOptions options) {
        HugeGraphLoader loader = null;
        Throwable failure = null;
        try {
            loader = new HugeGraphLoader(options);
            loader.load();
        } catch (Throwable e) {
            failure = e;
        } finally {
            if (loader != null) {
                try {
                    loader.shutdown();
                } catch (Throwable e) {
                    if (failure == null) {
                        failure = e;
                    } else if (failure != e) {
                        failure.addSuppressed(e);
                    }
                }
            }
        }
        if (failure != null) {
            Printer.printError("Failed to start loading", failure);
        }
    }
}
