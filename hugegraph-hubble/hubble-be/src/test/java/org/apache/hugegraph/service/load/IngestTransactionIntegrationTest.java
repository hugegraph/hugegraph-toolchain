/*
 *
 * Licensed to the Apache Software Foundation (ASF) under one or more
 * contributor license agreements. See the NOTICE file distributed with this
 * work for additional information regarding copyright ownership. The ASF
 * licenses this file to You under the Apache License, Version 2.0 (the
 * "License"); you may not use this file except in compliance with the
 * License. You may obtain a copy of the License at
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

import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.put;

import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Date;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.function.Consumer;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionException;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.locks.ReadWriteLock;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

import javax.sql.DataSource;

import jakarta.servlet.ServletException;

import com.google.common.util.concurrent.Striped;
import com.sun.net.httpserver.HttpServer;
import com.baomidou.mybatisplus.core.conditions.update.UpdateWrapper;
import com.zaxxer.hikari.HikariDataSource;

import org.h2.api.ErrorCode;
import org.junit.After;
import org.junit.Rule;
import org.junit.rules.TemporaryFolder;
import org.junit.Before;
import org.junit.Test;
import org.junit.runner.RunWith;
import org.mockito.Mockito;
import org.mockito.MockedConstruction;
import org.mybatis.spring.annotation.MapperScan;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.context.ApplicationContext;
import org.springframework.context.ConfigurableApplicationContext;
import org.springframework.boot.SpringBootConfiguration;
import org.springframework.boot.WebApplicationType;
import org.springframework.boot.autoconfigure.EnableAutoConfiguration;
import org.springframework.boot.builder.SpringApplicationBuilder;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.context.annotation.Bean;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.annotation.DirtiesContext;
import org.springframework.test.context.junit4.SpringRunner;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.annotation.EnableTransactionManagement;
import org.springframework.transaction.support.TransactionSynchronizationManager;
import org.springframework.transaction.support.TransactionTemplate;

import org.apache.hugegraph.config.HugeConfig;
import org.apache.hugegraph.controller.ingest.IngestController;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.ResultActions;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;
import org.springframework.test.util.ReflectionTestUtils;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.delete;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;
import org.apache.hugegraph.client.RestClient;
import org.apache.hugegraph.common.Constant;
import org.apache.hugegraph.driver.HugeClient;
import org.apache.hugegraph.entity.GraphConnection;
import org.apache.hugegraph.entity.enums.FileMappingStatus;
import org.apache.hugegraph.entity.enums.JobStatus;
import org.apache.hugegraph.entity.enums.LoadStatus;
import org.apache.hugegraph.entity.load.FileMapping;
import org.apache.hugegraph.entity.load.FileSetting;
import org.apache.hugegraph.entity.load.JobManager;
import org.apache.hugegraph.entity.load.ListFormat;
import org.apache.hugegraph.entity.load.LoadParameter;
import org.apache.hugegraph.entity.load.LoadTask;
import org.apache.hugegraph.entity.load.NullValues;
import org.apache.hugegraph.entity.load.VertexMapping;
import org.apache.hugegraph.entity.schema.VertexLabelEntity;
import org.apache.hugegraph.handler.LoadTaskExecutor;
import org.apache.hugegraph.loader.executor.LoadOptions;
import org.apache.hugegraph.loader.mapping.LoadMapping;
import org.apache.hugegraph.loader.HugeGraphLoader;
import org.apache.hugegraph.loader.exception.LoadException;
import org.apache.hugegraph.loader.executor.LoadContext;
import org.apache.hugegraph.loader.util.LoadUtil;
import org.apache.hugegraph.mapper.load.LoadTaskMapper;
import org.apache.hugegraph.options.HubbleOptions;
import org.apache.hugegraph.exception.ExternalException;
import org.apache.hugegraph.service.schema.EdgeLabelService;
import org.apache.hugegraph.service.schema.VertexLabelService;
import org.apache.hugegraph.structure.constant.IdStrategy;
import org.apache.hugegraph.testutil.Assert;
import org.apache.hugegraph.testutil.NativeCleanupTestSupport;

@RunWith(SpringRunner.class)
@SpringBootTest(classes = IngestTransactionIntegrationTest.TestConfiguration.class,
                webEnvironment = SpringBootTest.WebEnvironment.NONE,
                properties = {
                    "spring.datasource.url=jdbc:h2:mem:ingest-tx;DB_CLOSE_DELAY=-1",
                    "spring.datasource.driver-class-name=org.h2.Driver",
                    "spring.datasource.username=sa",
                    "spring.datasource.password=",
                    "spring.sql.init.schema-locations=" +
                    "classpath:database/ingest-transaction-schema.sql",
                    "spring.sql.init.mode=always",
                    "spring.datasource.hikari.maximum-pool-size=2",
                    "spring.autoconfigure.exclude=" +
                    "org.mybatis.spring.boot.autoconfigure.MybatisAutoConfiguration," +
                    "org.springframework.boot.autoconfigure.elasticsearch." +
                    "ElasticsearchClientAutoConfiguration," +
                    "org.springframework.boot.autoconfigure.elasticsearch." +
                    "ElasticsearchRestClientAutoConfiguration",
                    "mybatis-plus.configuration.map-underscore-to-camel-case=true",
                    "mybatis-plus.configuration.use-generated-keys=true",
                    "mybatis-plus.global-config.banner=false"
                })
public class IngestTransactionIntegrationTest {

    @Rule
    public TemporaryFolder nativeFolder = new TemporaryFolder();

    private static final String UPLOAD_ROOT =
            "/tmp/hubble-ingest-transaction-test";

    @Autowired
    private JobManagerService jobService;
    @Autowired
    private FileMappingService mappingService;
    @Autowired
    private TestLoadTaskService taskService;
    @Autowired
    private RecordingLoadTaskExecutor executor;
    @Autowired
    private DataSource dataSource;
    @Autowired
    private HugeConfig config;
    @Autowired
    private PlatformTransactionManager transactionManager;
    @Autowired
    private ApplicationContext applicationContext;
    @MockitoBean
    private VertexLabelService vertexLabelService;
    @MockitoBean
    private EdgeLabelService edgeLabelService;

    private JdbcTemplate jdbc;

    @Before
    public void setup() {
        this.jdbc = new JdbcTemplate(this.dataSource);
        this.cleanup();
        this.executor.reset();
        this.taskService.failTaskInsert(false);
        this.taskService.useNativeStart(false);
        this.taskService.afterTaskSnapshot(null);
        this.taskService.afterStopCertificate(null);
        this.taskService.stubReconnect(false);
        this.taskService.beforeRestartRead(null);
        Mockito.when(this.config.get(HubbleOptions.UPLOAD_FILE_LOCATION))
               .thenReturn(UPLOAD_ROOT);
    }

    @After
    public void teardown() {
        this.cleanup();
    }

    @Test
    public void testConfirmedWriteMetricsPersistAcrossReads() {
        this.jobService.createIngestTask(this.job(), this.mapping(),
                                         this.connection(), this.client());
        LoadTask task = this.taskService.createdTask();
        task.setConfirmedVertexWrites(3L);
        task.setConfirmedEdgeWrites(1L);
        this.taskService.update(task);

        LoadTask persisted = this.taskService.get(task.getId());
        Assert.assertEquals(Long.valueOf(3L), persisted.getConfirmedVertexWrites());
        Assert.assertEquals(Long.valueOf(1L), persisted.getConfirmedEdgeWrites());
    }

    @Test
    public void testMappingInsertFailureRollsBackAllRowsAndDoesNotDispatch() {
        FileMapping mapping = this.mapping();
        mapping.setGraphSpace(null);

        Assert.assertThrows(RuntimeException.class, () -> {
            this.jobService.createIngestTask(this.job(), mapping,
                                             this.connection(), this.client());
        });

        this.assertTableCounts(0, 0, 0);
        Assert.assertEquals(0, this.executor.executions());
    }

    @Test
    public void testTaskInsertFailureRollsBackAllRowsAndDoesNotDispatch() {
        this.taskService.failTaskInsert(true);

        Throwable failure = Assert.assertThrows(RuntimeException.class, () -> {
            this.jobService.createIngestTask(this.job(), this.mapping(),
                                             this.connection(), this.client());
        });
        Throwable cause = failure;
        while (cause.getCause() != null) {
            cause = cause.getCause();
        }
        Assert.assertTrue("The task INSERT must reach the real H2 constraint", cause instanceof java.sql.SQLException);
        Assert.assertEquals("23502", ((java.sql.SQLException) cause).getSQLState());
        Assert.assertTrue(cause.getMessage().toLowerCase(java.util.Locale.ROOT).contains("file_id"));

        this.assertTableCounts(0, 0, 0);
        Assert.assertEquals(0, this.executor.executions());
    }

    @Test
    public void testCommitDispatchesExactlyOnce() {
        LoadTask task = this.jobService.createIngestTask(
                this.job(), this.mapping(), this.connection(), this.client());

        this.assertTableCounts(1, 1, 1);
        Assert.assertEquals(1, this.executor.executions());
        Assert.assertEquals(LoadStatus.RUNNING, this.taskService.get(task.getId())
                                                             .getStatus());
        Assert.assertEquals(JobStatus.LOADING,
                            this.jobService.get(task.getJobId()).getJobStatus());
    }

    @Test
    public void testLegacyBatchWithMissingMappingDoesNotDispatchAndCanRetry() throws Exception {
        JobManager job = this.saveLegacyJob();
        FileMapping first = this.persistedMapping(job.getId(), "first.csv");
        String endpoint = this.legacyTaskPath(job.getId());
        MockMvc mvc = this.loadTaskEndpoint();

        Throwable failure = Assert.assertThrows(ServletException.class,
                () -> mvc.perform(post(endpoint + "/start")
                        .param("file_mapping_ids", first.getId().toString(), "-1")));
        Assert.assertTrue(failure.getCause() instanceof ExternalException);

        this.assertTableCounts(1, 1, 0);
        Assert.assertEquals(0, this.executor.executions());
        Assert.assertEquals(JobStatus.SETTING, this.jobService.get(job.getId()).getJobStatus());

        FileMapping second = this.persistedMapping(job.getId(), "second.csv");
        mvc.perform(post(endpoint + "/start")
                   .param("file_mapping_ids", first.getId().toString(), second.getId().toString()))
           .andExpect(status().isOk())
           .andExpect(jsonPath("$.length()").value(2));
        this.assertTableCounts(1, 2, 2);
        Assert.assertEquals(2, this.executor.executions());
        Assert.assertEquals(JobStatus.LOADING, this.jobService.get(job.getId()).getJobStatus());
    }

    @Test
    public void testLegacyBatchDispatchRejectionKeepsAcceptedTasksQueryableAndStoppable() throws Exception {
        this.assertLegacyBatchDispatchOutcome(false);
    }

    @Test
    public void testLegacyBatchEarlyDispatchErrorDoesNotSkipLaterChild() throws Exception {
        this.assertLegacyBatchDispatchOutcome(true);
    }

    @Test
    public void testLegacyBatchShowsFailedChildWhileFailureWriteIsUnavailable() throws Exception {
        this.assertLegacyDispatchFailureRecovery(false);
    }

    @Test
    public void testLegacyBatchPersistsFailedChildWhenFailureWriteRecovers() throws Exception {
        this.assertLegacyDispatchFailureRecovery(true);
    }

    @Test
    public void testRejectedLegacyDispatchIsReconciledAfterProcessLoss() throws Exception {
        Path storage = this.nativeFolder.newFolder("dispatch-restart").toPath();
        Process producer = startCrashProcess(storage, "admit");
        try {
            Path ready = storage.resolve("pool-empty");
            long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(45);
            while (!Files.exists(ready) && System.nanoTime() < deadline &&
                   !producer.waitFor(25, TimeUnit.MILLISECONDS)) {
                // Wait for the producer to evict all pooled connections.
            }
            Assert.assertTrue(Files.readString(storage.resolve("admit.log")), Files.exists(ready));
            awaitCrashProcess(startCrashProcess(storage, "probe"), storage, "probe", 0);
            Assert.assertTrue("The database probe must run before the producer exits", producer.isAlive());
            Files.createFile(storage.resolve("halt"));
            awaitCrashProcess(producer, storage, "admit", LegacyDispatchCrashProcess.CRASH_EXIT_CODE);
        } finally {
            stopCrashProcess(producer);
        }
        awaitCrashProcess(startCrashProcess(storage, "restricted"), storage, "restricted", 0);
        awaitCrashProcess(startCrashProcess(storage, "reopen"), storage, "reopen", 0);
    }

    private static Process startCrashProcess(Path storage, String phase) throws Exception {
        String classpath = System.getProperty("surefire.test.class.path", System.getProperty("java.class.path"));
        return new ProcessBuilder(Path.of(System.getProperty("java.home"), "bin", "java").toString(),
                "-Xmx384m", "-XX:ActiveProcessorCount=2", "-Djava.util.concurrent.ForkJoinPool.common.parallelism=2",
                "-cp", classpath, LegacyDispatchCrashProcess.class.getName(),
                phase, storage.toString()).redirectErrorStream(true)
                .redirectOutput(storage.resolve(phase + ".log").toFile()).start();
    }

    private static void awaitCrashProcess(Process child, Path storage, String phase, int expectedExit)
                                          throws Exception {
        try {
            Assert.assertTrue("Dispatch " + phase + " process timed out", child.waitFor(45, TimeUnit.SECONDS));
            Assert.assertEquals(Files.readString(storage.resolve(phase + ".log")), expectedExit, child.exitValue());
        } finally {
            stopCrashProcess(child);
        }
    }

    private static void stopCrashProcess(Process child) throws InterruptedException {
        if (child.isAlive()) {
            child.destroyForcibly();
            Assert.assertTrue(child.waitFor(5, TimeUnit.SECONDS));
        }
    }

    @Test
    public void testLegacyBatchCanRetryWhenEveryDispatchWasRejected() throws Exception {
        this.assertLegacyRetryAfterAllDispatchesRejected(false);
    }

    @Test
    public void testLegacyBatchCannotRetryAfterExplicitDisable() throws Exception {
        this.assertLegacyRetryAfterAllDispatchesRejected(true);
    }

    @Test
    public void testLegacyResumeConsumesDispatchRetryEligibility() throws Exception {
        JobManager job = this.saveLegacyJob();
        Path uploadRoot = this.temporaryMappingArtifactRoot().getParent();
        FileMapping first = this.persistedNativeMapping(job.getId(), "first.csv",
                writeOrphanCleanupSource(uploadRoot, "first"));
        FileMapping second = this.persistedNativeMapping(job.getId(), "second.csv",
                writeOrphanCleanupSource(uploadRoot, "second"));
        String endpoint = this.legacyTaskPath(job.getId());
        MockMvc mvc = this.loadTaskEndpoint();
        this.taskService.useNativeStart(true);
        this.executor.rejectAt(1);

        try (MockedConstruction<HugeGraphLoader> loaders = Mockito.mockConstruction(HugeGraphLoader.class,
                (loader, ignored) -> Mockito.when(loader.context())
                    .thenReturn(Mockito.mock(LoadContext.class, Mockito.RETURNS_DEEP_STUBS)))) {
            mvc.perform(post(endpoint + "/start")
                       .param("file_mapping_ids", first.getId().toString(), second.getId().toString()))
               .andExpect(status().isOk());
            List<LoadTask> tasks = this.taskService.taskListByJob(job.getId());
            LoadTask failed = tasks.stream().filter(task -> first.getId().equals(task.getFileId()))
                                   .findFirst().orElseThrow();
            LoadTask sibling = tasks.stream().filter(task -> second.getId().equals(task.getFileId()))
                                    .findFirst().orElseThrow();
            Assert.assertEquals(LoadStatus.FAILED, failed.getStatus());
            Assert.assertEquals(Boolean.TRUE, failed.getDispatchRetryable());
            Assert.assertEquals(LoadStatus.RUNNING, sibling.getStatus());
            Assert.assertEquals(JobStatus.LOADING, this.jobService.get(job.getId()).getJobStatus());

            mvc.perform(post(endpoint + "/resume").sessionAttr(Constant.TOKEN_KEY, "fixture-current-token")
                       .param("task_id", failed.getId().toString()))
               .andExpect(status().isOk()).andExpect(jsonPath("$.id").value(failed.getId()));
            Assert.assertEquals(3, loaders.constructed().size());
            Assert.assertEquals(3, this.executor.executions());
            LoadTask resumed = this.taskService.get(failed.getId());
            Assert.assertEquals(LoadStatus.RUNNING, resumed.getStatus());
            Assert.assertEquals(Boolean.FALSE, resumed.getDispatchRetryable());

            LoadTask runtime = this.taskService.retainedTask(failed.getId());
            runtime.run();
            this.executor.complete(runtime);
            LoadTask completed = this.taskService.get(failed.getId());
            Assert.assertEquals(LoadStatus.FAILED, completed.getStatus());
            Assert.assertEquals(Boolean.FALSE, completed.getDispatchRetryable());
        }
    }

    @Test
    public void testLegacyDispatchCleanupFailureDoesNotPersistRetryEligibility() throws Exception {
        JobManager job = this.saveLegacyJob();
        Path uploadRoot = this.temporaryMappingArtifactRoot().getParent();
        FileMapping mapping = this.persistedNativeMapping(job.getId(), "unsafe.csv",
                writeOrphanCleanupSource(uploadRoot, "unsafe"));
        this.taskService.useNativeStart(true);
        this.executor.rejectAt(1);
        try (MockedConstruction<HugeGraphLoader> loaders = Mockito.mockConstruction(HugeGraphLoader.class,
                (loader, ignored) -> Mockito.doThrow(new IllegalStateException("fixture cleanup failed"))
                                            .doNothing().when(loader).shutdown())) {
            ResultActions admitted = this.loadTaskEndpoint().perform(post(this.legacyTaskPath(job.getId()) + "/start")
                    .param("file_mapping_ids", mapping.getId().toString())).andExpect(status().isOk());
            LoadTask persisted = this.taskService.taskListByJob(job.getId()).get(0);
            admitted.andExpect(jsonPath("$[0].id").value(persisted.getId()));
            Assert.assertEquals(1, this.executor.executions());
            Mockito.verify(loaders.constructed().get(0)).shutdown();
            Assert.assertTrue(this.taskService.retainedTask(persisted.getId()).isCleanupFailed());
            Assert.assertEquals(LoadStatus.FAILED, persisted.getStatus());
            Assert.assertEquals(Boolean.FALSE, persisted.getDispatchRetryable());
        }
    }

    @Test
    @DirtiesContext
    public void testExecutorRejectedRetryPersistsUnconfirmedCleanup() throws Exception {
        JobManager job = this.saveLegacyJob();
        Path uploadRoot = this.temporaryMappingArtifactRoot().getParent();
        FileMapping rejected = this.persistedNativeMapping(job.getId(), "rejected.csv",
                writeOrphanCleanupSource(uploadRoot, "rejected"));
        FileMapping sibling = this.persistedNativeMapping(job.getId(), "sibling.csv",
                writeOrphanCleanupSource(uploadRoot, "sibling"));
        String endpoint = this.legacyTaskPath(job.getId());
        MockMvc mvc = this.loadTaskEndpoint();
        this.taskService.useNativeStart(true);
        this.executor.rejectAt(1);
        try (MockedConstruction<HugeGraphLoader> loaders = Mockito.mockConstruction(HugeGraphLoader.class,
                (loader, construction) -> {
                    if (construction.getCount() == 3) {
                        Mockito.doThrow(new IllegalStateException("retry loader shutdown failed"))
                               .doNothing().when(loader).shutdown();
                    }
                })) {
            mvc.perform(post(endpoint + "/start")
                       .param("file_mapping_ids", rejected.getId().toString(), sibling.getId().toString()))
               .andExpect(status().isOk());
            List<LoadTask> children = this.taskService.taskListByJob(job.getId());
            LoadTask child = children.stream().filter(task -> rejected.getId().equals(task.getFileId()))
                                     .findFirst().orElseThrow();
            LoadTask running = children.stream().filter(task -> sibling.getId().equals(task.getFileId()))
                                       .findFirst().orElseThrow();
            Assert.assertEquals(Boolean.TRUE, child.getDispatchRetryable());
            Assert.assertEquals(LoadStatus.RUNNING, running.getStatus());

            this.executor.rejectAt(3);
            Assert.assertThrows(ServletException.class, () -> mvc.perform(post(endpoint + "/retry")
                    .sessionAttr(Constant.TOKEN_KEY, "fixture-current-token")
                    .param("task_id", child.getId().toString())),
                    e -> Assert.assertTrue(e.getCause() instanceof java.util.concurrent.RejectedExecutionException));
            Assert.assertEquals(3, loaders.constructed().size());
            Mockito.verify(loaders.constructed().get(2)).shutdown();
            Assert.assertTrue(this.taskService.retainedTask(child.getId()).isCleanupFailed());

            this.stopOnNativeSignal(this.taskService.retainedTask(running.getId()));
            mvc.perform(post(endpoint + "/stop").param("task_id", running.getId().toString()))
               .andExpect(status().isOk());
            Assert.assertEquals(LoadStatus.STOPPED, this.taskService.get(running.getId()).getStatus());

            this.assertFreshServiceBlocksUnconfirmedCleanup(child.getId());
            Assert.assertEquals(3, loaders.constructed().size());
            Assert.assertEquals(3, this.executor.executions());
            this.assertTableCounts(1, 2, 2);
        }
    }

    @Test
    public void testLegacyRetryRestoresEligibilityAfterFailedRunningWrite() throws Exception {
        this.assertLegacyRetryAfterFailedRunningWrite(false);
    }

    @Test
    public void testLegacyRetryKeepsEligibilityRevokedWhenCleanupFails() throws Exception {
        this.assertLegacyRetryAfterFailedRunningWrite(true);
    }

    private void assertLegacyRetryAfterFailedRunningWrite(boolean cleanupFails) throws Exception {
        JobManager job = this.saveLegacyJob();
        Path uploadRoot = this.temporaryMappingArtifactRoot().getParent();
        FileMapping mapping = this.persistedNativeMapping(job.getId(), "retry.csv",
                writeOrphanCleanupSource(uploadRoot, "retry"));
        String endpoint = this.legacyTaskPath(job.getId());
        MockMvc mvc = this.loadTaskEndpoint();
        this.taskService.useNativeStart(true);
        this.executor.rejectAt(1);

        try (MockedConstruction<HugeGraphLoader> loaders = Mockito.mockConstruction(HugeGraphLoader.class,
                (loader, construction) -> {
                    if (cleanupFails && construction.getCount() == 2) {
                        Mockito.doThrow(new IllegalStateException("fixture cleanup failed"))
                               .doNothing().when(loader).shutdown();
                    }
                })) {
            mvc.perform(post(endpoint + "/start").param("file_mapping_ids", mapping.getId().toString()))
               .andExpect(status().isOk());
            LoadTask child = this.taskService.taskListByJob(job.getId()).get(0);
            Assert.assertEquals(Boolean.TRUE, child.getDispatchRetryable());

            this.jdbc.execute("ALTER TABLE load_task ADD CONSTRAINT reject_retry_running CHECK (id <> " +
                              child.getId() + " OR load_status <> " + LoadStatus.RUNNING.getValue() + ")");
            try {
                Assert.assertThrows(ServletException.class, () -> mvc.perform(post(endpoint + "/retry")
                        .sessionAttr(Constant.TOKEN_KEY, "fixture-current-token")
                        .param("task_id", child.getId().toString())));
                Assert.assertEquals(1, this.executor.executions());
                Assert.assertEquals(2, loaders.constructed().size());
                Mockito.verify(loaders.constructed().get(1)).shutdown();
                LoadTask unchanged = this.taskService.get(child.getId());
                Assert.assertEquals(LoadStatus.FAILED, unchanged.getStatus());
                Assert.assertEquals(!cleanupFails, unchanged.getDispatchRetryable());
                Assert.assertEquals(JobStatus.FAILED, this.jobService.get(job.getId()).getJobStatus());
            } finally {
                this.jdbc.execute("ALTER TABLE load_task DROP CONSTRAINT reject_retry_running");
            }
            if (cleanupFails) {
                Assert.assertThrows(ServletException.class, () -> mvc.perform(post(endpoint + "/retry")
                        .sessionAttr(Constant.TOKEN_KEY, "fixture-current-token")
                        .param("task_id", child.getId().toString())));
                Assert.assertEquals(1, this.executor.executions());
                Assert.assertEquals(2, loaders.constructed().size());
            } else {
                mvc.perform(post(endpoint + "/retry").sessionAttr(Constant.TOKEN_KEY, "fixture-current-token")
                           .param("task_id", child.getId().toString()))
                   .andExpect(status().isOk());
                Assert.assertEquals(2, this.executor.executions());
                Assert.assertEquals(Boolean.FALSE, this.taskService.get(child.getId()).getDispatchRetryable());
            }
        }
    }

    @Test
    public void testFailedBatchRetryCommitsParentAndChildBeforeDispatch() throws Exception {
        JobManager job = this.saveLegacyJob();
        Path uploadRoot = this.temporaryMappingArtifactRoot().getParent();
        FileMapping mapping = this.persistedNativeMapping(job.getId(), "retry.csv",
                writeOrphanCleanupSource(uploadRoot, "retry"));
        String endpoint = this.legacyTaskPath(job.getId());
        MockMvc mvc = this.loadTaskEndpoint();
        this.taskService.useNativeStart(true);
        this.executor.rejectAt(1);

        try (MockedConstruction<HugeGraphLoader> loaders = Mockito.mockConstruction(HugeGraphLoader.class)) {
            mvc.perform(post(endpoint + "/start").param("file_mapping_ids", mapping.getId().toString()))
               .andExpect(status().isOk());
            LoadTask child = this.taskService.taskListByJob(job.getId()).get(0);
            Assert.assertEquals(Boolean.TRUE, child.getDispatchRetryable());

            this.jdbc.execute("ALTER TABLE job_manager ADD CONSTRAINT reject_parent_loading CHECK (id <> " +
                              job.getId() + " OR job_status <> " + JobStatus.LOADING.getValue() + ")");
            try {
                Assert.assertThrows(ServletException.class, () -> mvc.perform(post(endpoint + "/retry")
                        .sessionAttr(Constant.TOKEN_KEY, "fixture-current-token")
                        .param("task_id", child.getId().toString())));
                Assert.assertEquals(1, this.executor.executions());
                Mockito.verify(loaders.constructed().get(1)).shutdown();
                Assert.assertEquals(LoadStatus.FAILED, this.taskService.get(child.getId()).getStatus());
                Assert.assertEquals(Boolean.TRUE, this.taskService.get(child.getId()).getDispatchRetryable());
                Assert.assertEquals(JobStatus.FAILED, this.jobService.get(job.getId()).getJobStatus());
            } finally {
                this.jdbc.execute("ALTER TABLE job_manager DROP CONSTRAINT reject_parent_loading");
            }

            this.executor.onDispatch(task -> {
                Assert.assertFalse(TransactionSynchronizationManager.isActualTransactionActive());
                TransactionTemplate observer = new TransactionTemplate(this.transactionManager);
                observer.setPropagationBehavior(TransactionDefinition.PROPAGATION_REQUIRES_NEW);
                observer.executeWithoutResult(status -> {
                    Assert.assertEquals(JobStatus.LOADING, this.jobService.get(job.getId()).getJobStatus());
                    Assert.assertEquals(LoadStatus.RUNNING, this.taskService.get(task.getId()).getStatus());
                });
            });
            mvc.perform(post(endpoint + "/retry").sessionAttr(Constant.TOKEN_KEY, "fixture-current-token")
                       .param("task_id", child.getId().toString())).andExpect(status().isOk());
            Assert.assertEquals(2, this.executor.executions());
        }
    }

    @Test
    public void testRejectedFailedBatchRetryRepairsFailureMarkerAfterDatabaseRecovers() throws Exception {
        JobManager job = this.saveLegacyJob();
        Path uploadRoot = this.temporaryMappingArtifactRoot().getParent();
        FileMapping mapping = this.persistedNativeMapping(job.getId(), "retry.csv",
                writeOrphanCleanupSource(uploadRoot, "retry"));
        String endpoint = this.legacyTaskPath(job.getId());
        MockMvc mvc = this.loadTaskEndpoint();
        this.taskService.useNativeStart(true);
        this.executor.rejectAt(1);

        try (MockedConstruction<HugeGraphLoader> loaders = Mockito.mockConstruction(HugeGraphLoader.class)) {
            mvc.perform(post(endpoint + "/start").param("file_mapping_ids", mapping.getId().toString()))
               .andExpect(status().isOk());
            LoadTask child = this.taskService.taskListByJob(job.getId()).get(0);
            Assert.assertEquals(Boolean.TRUE, child.getDispatchRetryable());

            this.executor.rejectAt(2);
            try {
                // Reject publishing FAILED only after the retry reaches the executor.
                this.executor.onDispatch(task -> this.jdbc.execute("ALTER TABLE load_task " +
                        "ADD CONSTRAINT reject_retry_failure_write CHECK (load_status <> " +
                        LoadStatus.FAILED.getValue() + ") NOCHECK"));
                Assert.assertThrows(ServletException.class, () -> mvc.perform(post(endpoint + "/retry")
                        .sessionAttr(Constant.TOKEN_KEY, "fixture-current-token")
                        .param("task_id", child.getId().toString())));
                Assert.assertEquals(2, this.executor.executions());
                Mockito.verify(loaders.constructed().get(1)).shutdown();
                Assert.assertEquals(LoadStatus.RUNNING, this.taskService.get(child.getId()).getStatus());
                mvc.perform(get(endpoint + "/" + child.getId())).andExpect(status().isOk())
                   .andExpect(jsonPath("$.status").value("FAILED"));
            } finally {
                this.jdbc.execute("ALTER TABLE load_task DROP CONSTRAINT IF EXISTS reject_retry_failure_write");
                this.executor.onDispatch(task -> {});
            }

            this.taskService.retryDispatchFailure();
            Assert.assertEquals(LoadStatus.FAILED, this.taskService.get(child.getId()).getStatus());
            Assert.assertEquals(Boolean.TRUE, this.taskService.get(child.getId()).getDispatchRetryable());
            Assert.assertEquals(JobStatus.FAILED, this.jobService.get(job.getId()).getJobStatus());
            mvc.perform(post(endpoint + "/retry").sessionAttr(Constant.TOKEN_KEY, "fixture-current-token")
                       .param("task_id", child.getId().toString())).andExpect(status().isOk());
            Assert.assertEquals(3, this.executor.executions());
        }
    }

    @Test
    public void testFailedBatchRetryKeepsEligibilityWhenMappingIsUnavailable() throws Exception {
        JobManager job = this.saveLegacyJob();
        Path uploadRoot = this.temporaryMappingArtifactRoot().getParent();
        FileMapping mapping = this.persistedNativeMapping(job.getId(), "retry.csv",
                writeOrphanCleanupSource(uploadRoot, "retry"));
        String endpoint = this.legacyTaskPath(job.getId());
        MockMvc mvc = this.loadTaskEndpoint();
        this.taskService.useNativeStart(true);
        this.executor.rejectAt(1);
        try (MockedConstruction<HugeGraphLoader> ignored = Mockito.mockConstruction(HugeGraphLoader.class)) {
            mvc.perform(post(endpoint + "/start").param("file_mapping_ids", mapping.getId().toString()))
               .andExpect(status().isOk());
        }

        LoadTask child = this.taskService.taskListByJob(job.getId()).get(0);
        Assert.assertEquals(Boolean.TRUE, child.getDispatchRetryable());
        Path mappingPath = Path.of(child.getOptions().file);
        Path temporarilyUnavailable = mappingPath.resolveSibling("mapping-available-later.json");
        Files.move(mappingPath, temporarilyUnavailable);
        try {
            Throwable failure = Assert.assertThrows(ServletException.class, () -> mvc.perform(post(endpoint + "/retry")
                    .sessionAttr(Constant.TOKEN_KEY, "fixture-current-token")
                    .param("task_id", child.getId().toString())));
            Assert.assertTrue(failure.getCause() instanceof LoadException);
            Assert.assertEquals(1, this.executor.executions());
            Assert.assertEquals(LoadStatus.FAILED, this.taskService.get(child.getId()).getStatus());
            Assert.assertEquals(Boolean.TRUE, this.taskService.get(child.getId()).getDispatchRetryable());
        } finally {
            Files.move(temporarilyUnavailable, mappingPath);
        }

        try (MockedConstruction<HugeGraphLoader> loaders = Mockito.mockConstruction(HugeGraphLoader.class,
                (loader, construction) -> {
                    Assert.assertEquals(4, construction.arguments().size());
                    Assert.assertTrue(construction.arguments().get(1) instanceof LoadMapping);
                    Assert.assertEquals(Boolean.FALSE, construction.arguments().get(2));
                })) {
            mvc.perform(post(endpoint + "/retry").sessionAttr(Constant.TOKEN_KEY, "fixture-current-token")
                       .param("task_id", child.getId().toString())).andExpect(status().isOk());
            Assert.assertEquals(2, this.executor.executions());
            Assert.assertEquals(1, loaders.constructed().size());
            Assert.assertEquals(Boolean.FALSE, this.taskService.get(child.getId()).getDispatchRetryable());
        }
    }

    @Test
    public void testFailedBatchRetryKeepsEligibilityAfterServerHandshakeFails() throws Exception {
        this.assertFailedBatchRetryAfterServerHandshakeFails(false, false);
    }

    @Test
    public void testFailedBatchRetryKeepsEligibilityAfterIndirectHandshakeFails() throws Exception {
        this.assertFailedBatchRetryAfterServerHandshakeFails(true, false);
    }

    @Test
    public void testFailedBatchRetryRequiresConfirmedRestClientClose() throws Exception {
        this.assertFailedBatchRetryAfterServerHandshakeFails(false, true);
    }

    private void assertFailedBatchRetryAfterServerHandshakeFails(boolean direct, boolean cleanupFails)
                                                                 throws Exception {
        JobManager job = this.saveLegacyJob();
        Path uploadRoot = this.temporaryMappingArtifactRoot().getParent();
        FileMapping mapping = this.persistedNativeMapping(job.getId(), "retry.csv",
                writeOrphanCleanupSource(uploadRoot, "retry"));
        String endpoint = this.legacyTaskPath(job.getId());
        MockMvc mvc = this.loadTaskEndpoint();
        this.taskService.useNativeStart(true);
        this.executor.rejectAt(1);
        try (MockedConstruction<HugeGraphLoader> ignored = Mockito.mockConstruction(HugeGraphLoader.class)) {
            mvc.perform(post(endpoint + "/start").param("file_mapping_ids", mapping.getId().toString()))
               .andExpect(status().isOk());
        }

        LoadTask child = this.taskService.taskListByJob(job.getId()).get(0);
        HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        AtomicBoolean rejectHandshake = new AtomicBoolean(true);
        AtomicInteger attempts = new AtomicInteger();
        server.createContext("/versions", exchange -> {
            int attempt = attempts.incrementAndGet();
            boolean rejected = rejectHandshake.get() && (!direct || attempt > 2);
            String response = rejected ? "{\"message\":\"Authentication failed\"}" :
                    "{\"versions\":{\"core\":\"1.8.0\",\"api\":\"0.74\"}}";
            byte[] body = response.getBytes(StandardCharsets.UTF_8);
            exchange.getResponseHeaders().set("Content-Type", "application/json");
            exchange.sendResponseHeaders(rejected ? 401 : 200, body.length);
            try (var stream = exchange.getResponseBody()) {
                stream.write(body);
            }
        });
        server.start();
        try {
            Assert.assertEquals(Boolean.TRUE, child.getDispatchRetryable());
            child.getOptions().host = "127.0.0.1";
            child.getOptions().port = server.getAddress().getPort();
            child.getOptions().pdPeers = null;
            child.getOptions().direct = direct;
            this.taskService.update(child);

            if (cleanupFails) {
                IllegalStateException handshakeFailure = new IllegalStateException("fixture handshake failed");
                IllegalStateException closeFailure = new IllegalStateException("fixture REST close failed");
                try (MockedConstruction<RestClient> clients = Mockito.mockConstruction(RestClient.class,
                        (client, ignored) -> {
                            Mockito.when(client.getVersions(Mockito.anyString()))
                                   .thenThrow(handshakeFailure);
                            Mockito.doThrow(closeFailure).when(client).close();
                        })) {
                    Throwable failure = Assert.assertThrows(ServletException.class,
                            () -> mvc.perform(post(endpoint + "/retry")
                                     .sessionAttr(Constant.TOKEN_KEY, "fixture-current-token")
                                     .param("task_id", child.getId().toString())));
                    Assert.assertSame(handshakeFailure, failure.getCause());
                    Assert.assertArrayEquals(new Throwable[]{closeFailure}, handshakeFailure.getSuppressed());
                    Mockito.verify(clients.constructed().get(0)).close();
                }
                Assert.assertEquals(1, this.executor.executions());
                Assert.assertEquals(Boolean.FALSE, this.taskService.get(child.getId()).getDispatchRetryable());
                return;
            }

            Throwable failure = Assert.assertThrows(ServletException.class, () -> mvc.perform(post(endpoint + "/retry")
                    .sessionAttr(Constant.TOKEN_KEY, "fixture-current-token")
                    .param("task_id", child.getId().toString())));
            Assert.assertTrue(failure.getCause() instanceof LoadException);
            Assert.assertEquals(direct ? 3 : 1, attempts.get());
            Assert.assertEquals(1, this.executor.executions());
            Assert.assertEquals(LoadStatus.FAILED, this.taskService.get(child.getId()).getStatus());
            Assert.assertEquals(Boolean.TRUE, this.taskService.get(child.getId()).getDispatchRetryable());

            rejectHandshake.set(false);
            mvc.perform(post(endpoint + "/retry").sessionAttr(Constant.TOKEN_KEY, "fixture-current-token")
                       .param("task_id", child.getId().toString())).andExpect(status().isOk());
            Assert.assertEquals(direct ? 7 : 3, attempts.get());
            Assert.assertEquals(2, this.executor.executions());
            Assert.assertEquals(Boolean.FALSE, this.taskService.get(child.getId()).getDispatchRetryable());
        } finally {
            LoadTask retained = this.taskService.retainedTask(child.getId());
            try {
                if (retained != null && retained.getLoader() != null) {
                    retained.getLoader().shutdown();
                }
            } finally {
                server.stop(0);
            }
        }
    }

    @Test
    public void testPausedLegacyChildCanResumeAfterExecutorRejection() throws Exception {
        this.assertPausedLegacyChildCanResumeAfterExecutorRejection(false, false);
    }

    @Test
    public void testPausedLegacyChildCanResumeAfterRejectedStatusWriteRecovers() throws Exception {
        this.assertPausedLegacyChildCanResumeAfterExecutorRejection(true, false);
    }

    @Test
    @DirtiesContext
    public void testRejectedPausedResumeWithFailedShutdownPreservesGuard() throws Exception {
        this.assertPausedLegacyChildCanResumeAfterExecutorRejection(false, true);
    }

    private void assertPausedLegacyChildCanResumeAfterExecutorRejection(boolean rejectStatusWrite,
                                                                       boolean cleanupFails) throws Exception {
        JobManager job = this.saveLegacyJob();
        Path uploadRoot = this.temporaryMappingArtifactRoot().getParent();
        FileMapping mapping = this.persistedNativeMapping(job.getId(), "resume.csv",
                writeOrphanCleanupSource(uploadRoot, "resume"));
        String endpoint = this.legacyTaskPath(job.getId());
        MockMvc mvc = this.loadTaskEndpoint();
        this.taskService.useNativeStart(true);
        try (MockedConstruction<HugeGraphLoader> loaders = Mockito.mockConstruction(HugeGraphLoader.class,
                (loader, construction) -> {
                    if (cleanupFails && construction.getCount() == 2) {
                        Mockito.doThrow(new IllegalStateException("resume loader shutdown failed")).when(loader)
                               .shutdown();
                    }
                })) {
            mvc.perform(post(endpoint + "/start").param("file_mapping_ids", mapping.getId().toString()))
               .andExpect(status().isOk());
            LoadTask child = this.taskService.taskListByJob(job.getId()).get(0);
            String taskId = child.getId().toString();
            this.stopOnNativeSignal(this.taskService.retainedTask(child.getId()));
            mvc.perform(post(endpoint + "/pause").param("task_id", taskId)).andExpect(status().isOk());
            Assert.assertEquals(LoadStatus.PAUSED, this.taskService.get(child.getId()).getStatus());
            Assert.assertEquals(JobStatus.LOADING, this.jobService.get(job.getId()).getJobStatus());

            this.executor.rejectAt(2);
            if (rejectStatusWrite) {
                this.executor.onDispatch(ignored -> this.jdbc.execute(
                        "ALTER TABLE load_task ADD CONSTRAINT reject_paused_marker CHECK (load_status <> " +
                        LoadStatus.PAUSED.getValue() + ")"));
            }
            try {
                Assert.assertThrows(ServletException.class,
                        () -> mvc.perform(post(endpoint + "/resume").param("task_id", taskId)
                                         .sessionAttr(Constant.TOKEN_KEY, "fixture-current-token")),
                        failure -> Assert.assertTrue(failure.getCause() instanceof
                                                     org.springframework.core.task.TaskRejectedException));
                if (rejectStatusWrite) {
                    LoadTask read = this.taskService.get(child.getId());
                    Assert.assertEquals(LoadStatus.RUNNING, read.getStatus());
                    this.taskService.presentDispatchStatus(read);
                    Assert.assertEquals(LoadStatus.PAUSED, read.getStatus());
                }
            } finally {
                if (rejectStatusWrite) {
                    this.executor.onDispatch(ignored -> {});
                    this.jdbc.execute("ALTER TABLE load_task DROP CONSTRAINT IF EXISTS reject_paused_marker");
                    this.taskService.retryDispatchFailure();
                }
            }
            Assert.assertEquals(2, this.executor.executions());
            Mockito.verify(loaders.constructed().get(1)).shutdown();
            if (cleanupFails) {
                this.assertFreshServiceBlocksUnconfirmedCleanup(child.getId());
                Assert.assertEquals(JobStatus.FAILED, this.jobService.get(job.getId()).getJobStatus());
                return;
            }
            Assert.assertNull(this.taskService.retainedTask(child.getId()));
            LoadTask paused = this.taskService.get(child.getId());
            Assert.assertEquals(LoadStatus.PAUSED, paused.getStatus());
            Assert.assertEquals(Boolean.FALSE, paused.getDispatchRetryable());
            Assert.assertEquals(Boolean.FALSE, paused.getDispatchCleanupUnconfirmed());
            Assert.assertEquals(JobStatus.LOADING, this.jobService.get(job.getId()).getJobStatus());

            mvc.perform(post(endpoint + "/resume").param("task_id", taskId)
                       .sessionAttr(Constant.TOKEN_KEY, "fixture-current-token"))
               .andExpect(status().isOk()).andExpect(jsonPath("$.id").value(child.getId()));
            Assert.assertEquals(3, this.executor.executions());
            Assert.assertEquals(LoadStatus.RUNNING, this.taskService.get(child.getId()).getStatus());
            this.stopOnNativeSignal(this.taskService.retainedTask(child.getId()));
            mvc.perform(post(endpoint + "/stop").param("task_id", taskId)).andExpect(status().isOk());
        }
    }

    @Test
    public void testStoppedLegacyChildCanRetryAfterExecutorRejection() throws Exception {
        this.assertStoppedLegacyChildRetryAfterRejection(false);
    }

    @Test
    public void testDisablingJobRevokesStoppedChildRetryAfterExecutorRejection() throws Exception {
        this.assertStoppedLegacyChildRetryAfterRejection(true);
    }

    private void assertStoppedLegacyChildRetryAfterRejection(boolean disable) throws Exception {
        JobManager job = this.saveLegacyJob();
        Path uploadRoot = this.temporaryMappingArtifactRoot().getParent();
        FileMapping mapping = this.persistedNativeMapping(job.getId(), "retry.csv",
                writeOrphanCleanupSource(uploadRoot, "retry"));
        String endpoint = this.legacyTaskPath(job.getId());
        MockMvc mvc = this.loadTaskEndpoint();
        this.taskService.useNativeStart(true);
        try (MockedConstruction<HugeGraphLoader> loaders = Mockito.mockConstruction(HugeGraphLoader.class)) {
            mvc.perform(post(endpoint + "/start").param("file_mapping_ids", mapping.getId().toString()))
               .andExpect(status().isOk());
            LoadTask child = this.taskService.taskListByJob(job.getId()).get(0);
            this.stopOnNativeSignal(this.taskService.retainedTask(child.getId()));
            mvc.perform(post(endpoint + "/stop").param("task_id", child.getId().toString()))
               .andExpect(status().isOk());
            Assert.assertEquals(LoadStatus.STOPPED, this.taskService.get(child.getId()).getStatus());
            Assert.assertEquals(Boolean.FALSE, this.taskService.get(child.getId()).getDispatchRetryable());
            Assert.assertEquals(JobStatus.LOADING, this.jobService.get(job.getId()).getJobStatus());

            this.executor.rejectAt(2);
            Assert.assertThrows(ServletException.class, () -> mvc.perform(post(endpoint + "/retry")
                    .sessionAttr(Constant.TOKEN_KEY, "fixture-current-token")
                    .param("task_id", child.getId().toString())));
            Assert.assertEquals(2, this.executor.executions());
            Mockito.verify(loaders.constructed().get(1)).shutdown();
            Assert.assertNull(this.taskService.retainedTask(child.getId()));
            Assert.assertEquals(LoadStatus.FAILED, this.taskService.get(child.getId()).getStatus());
            Assert.assertEquals(Boolean.TRUE, this.taskService.get(child.getId()).getDispatchRetryable());
            Assert.assertEquals(JobStatus.FAILED, this.jobService.get(job.getId()).getJobStatus());

            if (disable) {
                this.ingestEndpoint().perform(put(Constant.API_VERSION + "ingest/tasks/" + job.getId() + "/disable"))
                    .andExpect(status().isOk());
                Assert.assertEquals(Boolean.FALSE, this.taskService.get(child.getId()).getDispatchRetryable());
                Assert.assertThrows(ServletException.class, () -> mvc.perform(post(endpoint + "/retry")
                        .sessionAttr(Constant.TOKEN_KEY, "fixture-current-token")
                        .param("task_id", child.getId().toString())));
                Assert.assertEquals(2, this.executor.executions());
            } else {
                mvc.perform(post(endpoint + "/retry").sessionAttr(Constant.TOKEN_KEY, "fixture-current-token")
                           .param("task_id", child.getId().toString())).andExpect(status().isOk());
                Assert.assertEquals(3, this.executor.executions());
                Assert.assertEquals(LoadStatus.RUNNING, this.taskService.get(child.getId()).getStatus());
                Assert.assertEquals(JobStatus.LOADING, this.jobService.get(job.getId()).getJobStatus());
            }
        }
    }

    @Test
    public void testMaintenanceRestoresRetryEligibilityAfterWriteRecovers() throws Exception {
        this.assertRetryRestorationAfterWriteRecovers(false);
    }

    @Test
    public void testDisablingJobCancelsPendingRetryEligibilityRestore() throws Exception {
        this.assertRetryRestorationAfterWriteRecovers(true);
    }

    private void assertRetryRestorationAfterWriteRecovers(boolean disable) throws Exception {
        JobManager job = this.saveLegacyJob();
        Path uploadRoot = this.temporaryMappingArtifactRoot().getParent();
        FileMapping mapping = this.persistedNativeMapping(job.getId(), "retry.csv",
                writeOrphanCleanupSource(uploadRoot, "retry"));
        String endpoint = this.legacyTaskPath(job.getId());
        MockMvc mvc = this.loadTaskEndpoint();
        this.taskService.useNativeStart(true);
        this.executor.rejectAt(1);

        try (MockedConstruction<HugeGraphLoader> loaders = Mockito.mockConstruction(HugeGraphLoader.class)) {
            mvc.perform(post(endpoint + "/start").param("file_mapping_ids", mapping.getId().toString()))
               .andExpect(status().isOk());
            LoadTask child = this.taskService.taskListByJob(job.getId()).get(0);
            Assert.assertEquals(Boolean.TRUE, child.getDispatchRetryable());
            this.jdbc.execute("ALTER TABLE load_task ADD CONSTRAINT reject_running_for_restore CHECK (id <> " +
                              child.getId() + " OR load_status <> " + LoadStatus.RUNNING.getValue() + ")");
            this.jdbc.execute("ALTER TABLE load_task ADD CONSTRAINT reject_eligibility_restore CHECK (id <> " +
                              child.getId() + " OR dispatch_retryable = FALSE) NOCHECK");
            try {
                Assert.assertThrows(ServletException.class, () -> mvc.perform(post(endpoint + "/retry")
                        .sessionAttr(Constant.TOKEN_KEY, "fixture-current-token")
                        .param("task_id", child.getId().toString())));
                Assert.assertEquals(1, this.executor.executions());
                Assert.assertEquals(2, loaders.constructed().size());
                Mockito.verify(loaders.constructed().get(1)).shutdown();
                Assert.assertEquals(LoadStatus.FAILED, this.taskService.get(child.getId()).getStatus());
                Assert.assertEquals(Boolean.FALSE, this.taskService.get(child.getId()).getDispatchRetryable());
                this.taskService.retryPendingRestoration();
                Assert.assertEquals(Boolean.FALSE, this.taskService.get(child.getId()).getDispatchRetryable());
                if (disable) {
                    this.ingestEndpoint().perform(put(Constant.API_VERSION + "ingest/tasks/" + job.getId() + "/disable"))
                        .andExpect(status().isOk());
                }
            } finally {
                this.jdbc.execute("ALTER TABLE load_task DROP CONSTRAINT reject_eligibility_restore");
                this.jdbc.execute("ALTER TABLE load_task DROP CONSTRAINT reject_running_for_restore");
            }

            this.taskService.retryPendingRestoration();
            Assert.assertEquals(!disable, this.taskService.get(child.getId()).getDispatchRetryable());
            Assert.assertEquals(Boolean.FALSE, this.taskService.get(child.getId()).getDispatchCleanupUnconfirmed());
            if (disable) {
                Assert.assertThrows(ServletException.class, () -> mvc.perform(post(endpoint + "/retry")
                        .sessionAttr(Constant.TOKEN_KEY, "fixture-current-token")
                        .param("task_id", child.getId().toString())));
                Assert.assertEquals(1, this.executor.executions());
            } else {
                mvc.perform(post(endpoint + "/retry").sessionAttr(Constant.TOKEN_KEY, "fixture-current-token")
                           .param("task_id", child.getId().toString())).andExpect(status().isOk());
                Assert.assertEquals(2, this.executor.executions());
                this.stopOnNativeSignal(this.taskService.retainedTask(child.getId()));
                mvc.perform(post(endpoint + "/stop").param("task_id", child.getId().toString()))
                   .andExpect(status().isOk());
            }
        }
    }

    @Test
    @DirtiesContext
    public void testLegacyRetryRejectsUnconfirmedClientShutdownWhileSiblingRuns() throws Exception {
        JobManager job = this.saveLegacyJob();
        Path uploadRoot = this.temporaryMappingArtifactRoot().getParent();
        FileMapping rejected = this.persistedNativeMapping(job.getId(), "rejected.csv",
                writeOrphanCleanupSource(uploadRoot, "rejected"));
        FileMapping sibling = this.persistedNativeMapping(job.getId(), "sibling.csv",
                writeOrphanCleanupSource(uploadRoot, "sibling"));
        String endpoint = this.legacyTaskPath(job.getId());
        MockMvc mvc = this.loadTaskEndpoint();
        this.taskService.useNativeStart(true);
        this.executor.rejectAt(1);
        try (MockedConstruction<HugeGraphLoader> ignored = Mockito.mockConstruction(HugeGraphLoader.class)) {
            mvc.perform(post(endpoint + "/start")
                       .param("file_mapping_ids", rejected.getId().toString(), sibling.getId().toString()))
               .andExpect(status().isOk());
        }
        LoadTask child = this.taskService.taskListByJob(job.getId()).stream()
                             .filter(task -> rejected.getId().equals(task.getFileId())).findFirst().orElseThrow();
        Assert.assertEquals(Boolean.TRUE, child.getDispatchRetryable());
        Assert.assertEquals(JobStatus.LOADING, this.jobService.get(job.getId()).getJobStatus());

        LoadTask running = this.taskService.taskListByJob(job.getId()).stream()
                               .filter(task -> sibling.getId().equals(task.getFileId())).findFirst().orElseThrow();
        this.stopOnNativeSignal(this.taskService.retainedTask(running.getId()));
        // Simulate a persisted guard with no failed runtime ticket for the child.
        this.jdbc.update("UPDATE load_task SET dispatch_retryable = FALSE, dispatch_cleanup_unconfirmed = TRUE " +
                         "WHERE id = ?", child.getId());
        try {
            Assert.assertThrows(ExternalException.class, () -> this.jobService.deleteJob(job.getId()));
            Assert.assertEquals(LoadStatus.RUNNING, this.taskService.get(running.getId()).getStatus());
        } finally {
            this.jdbc.update("UPDATE load_task SET dispatch_retryable = TRUE, dispatch_cleanup_unconfirmed = FALSE " +
                             "WHERE id = ?", child.getId());
        }

        try (MockedConstruction<RestClient> clients = Mockito.mockConstruction(RestClient.class,
                (client, ignored) -> {
                    Mockito.when(client.getVersions(Mockito.anyString()))
                           .thenThrow(new IllegalStateException("fixture handshake failed"));
                    Mockito.doThrow(new IllegalStateException("fixture REST close failed")).when(client).close();
                })) {
            Assert.assertThrows(ServletException.class, () -> mvc.perform(post(endpoint + "/retry")
                    .sessionAttr(Constant.TOKEN_KEY, "fixture-current-token")
                    .param("task_id", child.getId().toString())));
            Mockito.verify(clients.constructed().get(0)).close();
        }
        Assert.assertEquals(Boolean.FALSE, this.taskService.get(child.getId()).getDispatchRetryable());
        Assert.assertEquals(JobStatus.LOADING, this.jobService.get(job.getId()).getJobStatus());

        try (MockedConstruction<HugeGraphLoader> loaders = Mockito.mockConstruction(HugeGraphLoader.class)) {
            Assert.assertThrows(ServletException.class, () -> mvc.perform(post(endpoint + "/retry")
                    .sessionAttr(Constant.TOKEN_KEY, "fixture-current-token")
                    .param("task_id", child.getId().toString())));
            Assert.assertThrows(ServletException.class, () -> mvc.perform(post(endpoint + "/resume")
                    .sessionAttr(Constant.TOKEN_KEY, "fixture-current-token")
                    .param("task_id", child.getId().toString())));
            Assert.assertTrue(loaders.constructed().isEmpty());
            Assert.assertEquals(2, this.executor.executions());
        }
        LoadTaskService fresh = new LoadTaskService();
        this.applicationContext.getAutowireCapableBeanFactory().autowireBean(fresh);
        Assert.assertEquals(Boolean.TRUE, fresh.get(child.getId()).getDispatchCleanupUnconfirmed());
        Assert.assertThrows(ExternalException.class, () -> fresh.remove(child.getId()));
        try (MockedConstruction<HugeGraphLoader> loaders = Mockito.mockConstruction(HugeGraphLoader.class)) {
            Assert.assertThrows(ExternalException.class,
                                () -> fresh.retryLegacyTask(child.getId(), "fixture-current-token"));
            Assert.assertThrows(ExternalException.class,
                                () -> fresh.resume(child.getId(), "fixture-current-token"));
            Assert.assertTrue(loaders.constructed().isEmpty());
            Assert.assertEquals(2, this.executor.executions());
        }
        mvc.perform(post(endpoint + "/stop").param("task_id", running.getId().toString()))
           .andExpect(status().isOk());
    }

    private void assertLegacyRetryAfterAllDispatchesRejected(boolean disable) throws Exception {
        JobManager job = this.saveLegacyJob();
        Path uploadRoot = this.temporaryMappingArtifactRoot().getParent();
        FileMapping first = this.persistedNativeMapping(job.getId(), "first.csv",
                writeOrphanCleanupSource(uploadRoot, "first"));
        FileMapping second = this.persistedNativeMapping(job.getId(), "second.csv",
                writeOrphanCleanupSource(uploadRoot, "second"));
        String endpoint = this.legacyTaskPath(job.getId());
        MockMvc mvc = this.loadTaskEndpoint();
        this.taskService.useNativeStart(true);
        this.executor.reject(true);

        try (MockedConstruction<HugeGraphLoader> loaders = Mockito.mockConstruction(HugeGraphLoader.class,
                (loader, ignored) -> {
                    LoadContext context = Mockito.mock(LoadContext.class, Mockito.RETURNS_DEEP_STUBS);
                    Mockito.when(loader.context()).thenReturn(context);
                    Mockito.when(loader.load()).thenReturn(true);
                })) {
            ResultActions admitted = mvc.perform(post(endpoint + "/start")
                    .param("file_mapping_ids", first.getId().toString(), second.getId().toString()))
                .andExpect(status().isOk()).andExpect(jsonPath("$.length()").value(2));
            List<LoadTask> tasks = this.taskService.taskListByJob(job.getId());
            LoadTask child = tasks.stream().filter(task -> first.getId().equals(task.getFileId()))
                                  .findFirst().orElseThrow();
            LoadTask sibling = tasks.stream().filter(task -> second.getId().equals(task.getFileId()))
                                    .findFirst().orElseThrow();
            admitted.andExpect(jsonPath("$[0].id").value(child.getId()))
                    .andExpect(jsonPath("$[1].id").value(sibling.getId()));
            Assert.assertEquals(LoadStatus.FAILED, child.getStatus());
            Assert.assertEquals(LoadStatus.FAILED, sibling.getStatus());
            Assert.assertEquals(JobStatus.FAILED, this.jobService.get(job.getId()).getJobStatus());
            Assert.assertTrue(Files.isRegularFile(Path.of(child.getOptions().file)));
            Assert.assertTrue(Files.isRegularFile(Path.of(sibling.getOptions().file)));
            Assert.assertEquals(2, this.executor.executions());
            this.executor.reject(false);

            if (disable) {
                this.ingestEndpoint().perform(put(Constant.API_VERSION + "ingest/tasks/" + job.getId() + "/disable"))
                    .andExpect(status().isOk()).andExpect(jsonPath("$.status").value(Constant.STATUS_OK));
                Assert.assertThrows(ServletException.class, () -> mvc.perform(post(endpoint + "/retry")
                        .sessionAttr(Constant.TOKEN_KEY, "fixture-current-token")
                        .param("task_id", child.getId().toString())));
                Assert.assertEquals(2, this.executor.executions());
                Assert.assertEquals(2, loaders.constructed().size());
                Assert.assertEquals(LoadStatus.FAILED, this.taskService.get(child.getId()).getStatus());
                Assert.assertEquals(JobStatus.FAILED, this.jobService.get(job.getId()).getJobStatus());
                return;
            }

            this.executor.rejectAt(3);
            Assert.assertThrows(ServletException.class, () -> mvc.perform(post(endpoint + "/retry")
                    .sessionAttr(Constant.TOKEN_KEY, "fixture-current-token")
                    .param("task_id", child.getId().toString())));
            Assert.assertEquals("Retry must reach the executor even when it rejects again", 3,
                                this.executor.executions());
            Assert.assertEquals(LoadStatus.FAILED, this.taskService.get(child.getId()).getStatus());

            this.executor.rejectAt(0);
            mvc.perform(post(endpoint + "/retry").sessionAttr(Constant.TOKEN_KEY, "fixture-current-token")
                       .param("task_id", child.getId().toString()))
               .andExpect(status().isOk()).andExpect(jsonPath("$.id").value(child.getId()));
            Assert.assertEquals(4, this.executor.executions());
            Assert.assertEquals(4, loaders.constructed().size());
            LoadTask retried = this.taskService.get(child.getId());
            Assert.assertEquals(LoadStatus.RUNNING, retried.getStatus());
            Assert.assertEquals(child.getOptions().file, retried.getOptions().file);
            Assert.assertEquals(JobStatus.LOADING, this.jobService.get(job.getId()).getJobStatus());

            LoadTask runtime = this.taskService.retainedTask(child.getId());
            runtime.run();
            this.executor.complete(runtime);
            this.jobService.refreshStatus(this.jobService.get(job.getId()));
            Assert.assertEquals(LoadStatus.SUCCEED, this.taskService.get(child.getId()).getStatus());
            Assert.assertEquals(LoadStatus.FAILED, this.taskService.get(sibling.getId()).getStatus());
            Assert.assertEquals(JobStatus.FAILED, this.jobService.get(job.getId()).getJobStatus());

            mvc.perform(post(endpoint + "/retry").sessionAttr(Constant.TOKEN_KEY, "fixture-current-token")
                       .param("task_id", sibling.getId().toString()))
               .andExpect(status().isOk()).andExpect(jsonPath("$.id").value(sibling.getId()));
            Assert.assertEquals(5, this.executor.executions());
            Assert.assertEquals(5, loaders.constructed().size());
            LoadTask retriedSibling = this.taskService.get(sibling.getId());
            Assert.assertEquals(LoadStatus.RUNNING, retriedSibling.getStatus());
            Assert.assertEquals(sibling.getOptions().file, retriedSibling.getOptions().file);
            Assert.assertEquals(JobStatus.LOADING, this.jobService.get(job.getId()).getJobStatus());
        }
    }

    @Test
    public void testLegacyFailureRetryPreservesConcurrentParentTransition() throws Exception {
        JobManager job = this.saveLegacyJob();
        FileMapping mapping = this.persistedMapping(job.getId(), "rejected.csv");
        this.jdbc.execute("ALTER TABLE load_task ADD CONSTRAINT reject_failed_marker " +
                          "CHECK (load_status <> " + LoadStatus.FAILED.getValue() + ")");
        int childId;
        try {
            this.executor.onDispatch(task -> {
                throw new AssertionError("test executor dispatch fails before FAILED marker write");
            });
            this.loadTaskEndpoint().perform(post(this.legacyTaskPath(job.getId()) + "/start")
                                           .param("file_mapping_ids", mapping.getId().toString()))
                .andExpect(status().isOk());
            childId = this.taskService.taskListByJob(job.getId()).get(0).getId();
            Assert.assertEquals(LoadStatus.RUNNING, this.taskService.get(childId).getStatus());
        } finally {
            this.jdbc.execute("ALTER TABLE load_task DROP CONSTRAINT reject_failed_marker");
        }

        this.taskService.afterTaskSnapshot(() -> {
            TransactionTemplate concurrent = new TransactionTemplate(this.transactionManager);
            concurrent.setPropagationBehavior(TransactionDefinition.PROPAGATION_REQUIRES_NEW);
            concurrent.executeWithoutResult(status -> {
                JobManager current = this.jobService.get(job.getId());
                Assert.assertEquals(JobStatus.LOADING, current.getJobStatus());
                Assert.assertTrue(this.jobService.transitionStatus(current, JobStatus.SUCCESS));
            });
        });
        this.taskService.retryDispatchFailure();

        Assert.assertEquals(JobStatus.SUCCESS, this.jobService.get(job.getId()).getJobStatus());
        Assert.assertEquals(LoadStatus.FAILED, this.taskService.get(childId).getStatus());
        this.taskService.remove(childId);
    }

    @Test
    public void testLegacyAdminStatusChangeRevokesPendingDispatchRetryEligibility() throws Exception {
        JobManager job = this.saveLegacyJob();
        FileMapping mapping = this.persistedMapping(job.getId(), "rejected.csv");
        this.executor.rejectAt(1);
        this.jdbc.execute("ALTER TABLE load_task ADD CONSTRAINT reject_failed_marker " +
                          "CHECK (load_status <> " + LoadStatus.FAILED.getValue() + ")");
        int childId;
        try {
            this.loadTaskEndpoint().perform(post(this.legacyTaskPath(job.getId()) + "/start")
                                           .param("file_mapping_ids", mapping.getId().toString()))
                .andExpect(status().isOk());
            childId = this.taskService.taskListByJob(job.getId()).get(0).getId();
            Assert.assertEquals(LoadStatus.RUNNING, this.taskService.get(childId).getStatus());
            Assert.assertEquals(JobStatus.LOADING, this.jobService.get(job.getId()).getJobStatus());

            MockMvc ingest = this.ingestEndpoint();
            String task = Constant.API_VERSION + "ingest/tasks/" + job.getId();
            ingest.perform(put(task + "/disable"))
                  .andExpect(status().isOk()).andExpect(jsonPath("$.status").value(Constant.STATUS_OK));
            Assert.assertEquals(JobStatus.FAILED, this.jobService.get(job.getId()).getJobStatus());
            ingest.perform(put(task + "/enable"))
                  .andExpect(status().isOk()).andExpect(jsonPath("$.status").value(Constant.STATUS_OK));
            JobManager enabled = this.jobService.get(job.getId());
            Assert.assertEquals(JobStatus.DEFAULT, enabled.getJobStatus());
            Assert.assertTrue(this.jobService.transitionStatus(enabled, JobStatus.LOADING));
        } finally {
            this.jdbc.execute("ALTER TABLE load_task DROP CONSTRAINT reject_failed_marker");
        }

        this.taskService.retryDispatchFailure();

        LoadTask child = this.taskService.get(childId);
        Assert.assertEquals(LoadStatus.FAILED, child.getStatus());
        Assert.assertEquals(Boolean.FALSE, child.getDispatchRetryable());
        Assert.assertEquals(1, this.executor.executions());
    }

    private void assertLegacyDispatchFailureRecovery(boolean recover) throws Exception {
        JobManager job = this.saveLegacyJob();
        FileMapping rejected = this.persistedMapping(job.getId(), "rejected.csv");
        FileMapping accepted = this.persistedMapping(job.getId(), "accepted.csv");
        String endpoint = this.legacyTaskPath(job.getId());
        MockMvc mvc = this.loadTaskEndpoint();
        this.jdbc.execute("ALTER TABLE load_task ADD CONSTRAINT reject_failed_marker CHECK (file_id <> " +
                          rejected.getId() + " OR load_status <> " + LoadStatus.FAILED.getValue() + ")");
        int rejectedId;
        try {
            this.executor.onDispatch(task -> {
                if (rejected.getId().equals(task.getFileId())) {
                    throw new AssertionError("test first executor dispatch fails before FAILED marker write");
                }
            });
            ResultActions response = mvc.perform(post(endpoint + "/start")
                                        .param("file_mapping_ids", rejected.getId().toString(),
                                               accepted.getId().toString()))
                                        .andExpect(status().isOk())
                                        .andExpect(jsonPath("$.length()").value(2))
                                        .andExpect(jsonPath("$[0].status").value("FAILED"));
            List<LoadTask> rows = this.taskService.taskListByJob(job.getId());
            rejectedId = rows.stream().filter(task -> rejected.getId().equals(task.getFileId()))
                             .findFirst().orElseThrow().getId();
            int acceptedId = rows.stream().filter(task -> accepted.getId().equals(task.getFileId()))
                                 .findFirst().orElseThrow().getId();
            response.andExpect(jsonPath("$[0].id").value(rejectedId))
                    .andExpect(jsonPath("$[1].id").value(acceptedId));
            Assert.assertEquals(2, this.executor.executions());
            Assert.assertNull(this.taskService.retainedTask(rejectedId));
            LoadTask sibling = this.taskService.retainedTask(acceptedId);
            Assert.assertNotNull(sibling);
            this.executor.complete(sibling);

            if (!recover) {
                this.taskService.retryDispatchFailure();
                // Public reads report the terminal dispatch result without changing control's durable view.
                mvc.perform(get(endpoint + "/" + rejectedId)).andExpect(status().isOk())
                   .andExpect(jsonPath("$.status").value("FAILED"));
                mvc.perform(get(endpoint + "/ids").param("task_ids", String.valueOf(rejectedId)))
                   .andExpect(status().isOk()).andExpect(jsonPath("$[0].status").value("FAILED"));
                mvc.perform(get(endpoint)).andExpect(status().isOk())
                   .andExpect(jsonPath("$.records[?(@.id == " + rejectedId + ")].status")
                              .value(org.hamcrest.Matchers.contains("FAILED")));
                MockMvc ingest = this.ingestReadEndpoint();
                ingest.perform(get(Constant.API_VERSION + "ingest/jobs/" + rejectedId))
                      .andExpect(status().isOk()).andExpect(jsonPath("$.data.status").value("FAILED"));
                ingest.perform(get(Constant.API_VERSION + "ingest/jobs/list")
                               .param("taskid", job.getId().toString()))
                      .andExpect(status().isOk())
                      .andExpect(jsonPath("$.data.records[?(@.job_id == " + rejectedId + ")].job_status")
                                 .value(org.hamcrest.Matchers.contains("FAILED")));
                Assert.assertEquals(LoadStatus.RUNNING, this.taskService.get(rejectedId).getStatus());
                Assert.assertThrows(AssertionError.class, () -> this.taskService.remove(rejectedId));
                // Do not overwrite a newer durable state when the original marker can finally be written.
                this.jdbc.update("UPDATE load_task SET load_status = ? WHERE id = ?",
                                 LoadStatus.STOPPED.getValue(), rejectedId);
            } else {
                Assert.assertEquals(LoadStatus.RUNNING, this.taskService.get(rejectedId).getStatus());
            }
        } finally {
            this.jdbc.execute("ALTER TABLE load_task DROP CONSTRAINT reject_failed_marker");
            this.taskService.retryDispatchFailure();
        }
        Assert.assertEquals(recover ? LoadStatus.FAILED : LoadStatus.STOPPED,
                            this.taskService.get(rejectedId).getStatus());
        this.taskService.remove(rejectedId);
        Assert.assertNull(this.taskService.get(rejectedId));
    }

    @Test
    public void testDeleteRejectsFailedDispatchTicketBeforeStoppingHealthySibling() throws Exception {
        JobManager job = this.saveLegacyJob();
        FileMapping rejected = this.persistedMapping(job.getId(), "rejected.csv");
        FileMapping sibling = this.persistedMapping(job.getId(), "sibling.csv");
        MockMvc mvc = this.loadTaskEndpoint();
        String endpoint = this.legacyTaskPath(job.getId());
        this.executor.rejectAt(1);
        this.jdbc.execute("ALTER TABLE load_task ADD CONSTRAINT reject_delete_failed_marker " +
                          "CHECK (load_status <> " + LoadStatus.FAILED.getValue() + ")");
        try {
            mvc.perform(post(endpoint + "/start")
                       .param("file_mapping_ids", rejected.getId().toString(), sibling.getId().toString()))
               .andExpect(status().isOk());
            LoadTask running = this.taskService.taskListByJob(job.getId()).stream()
                                   .filter(task -> sibling.getId().equals(task.getFileId())).findFirst().orElseThrow();
            HugeGraphLoader loader = this.stopOnNativeSignal(this.taskService.retainedTask(running.getId()));
            Assert.assertThrows(org.springframework.core.task.TaskRejectedException.class,
                                () -> this.jobService.deleteJob(job.getId()));
            Assert.assertEquals(LoadStatus.RUNNING, this.taskService.get(running.getId()).getStatus());
            Mockito.verify(loader.context(), Mockito.never()).stopLoading();
            mvc.perform(post(endpoint + "/stop").param("task_id", running.getId().toString()))
               .andExpect(status().isOk());
            Assert.assertEquals(LoadStatus.STOPPED, this.taskService.get(running.getId()).getStatus());
        } finally {
            this.jdbc.execute("ALTER TABLE load_task DROP CONSTRAINT reject_delete_failed_marker");
            this.taskService.retryDispatchFailure();
        }
    }

    @Test
    public void testLoadTaskListsIncludeLegacyRowsWithTrailingOptionsJson() throws Exception {
        JobManager job = this.saveLegacyJob();
        FileMapping first = this.persistedMapping(job.getId(), "legacy.csv");
        FileMapping second = this.persistedMapping(job.getId(), "normal.csv");
        String endpoint = this.legacyTaskPath(job.getId());
        MockMvc mvc = this.loadTaskEndpoint();
        this.executor.reject(true);
        mvc.perform(post(endpoint + "/start")
                    .param("file_mapping_ids", first.getId().toString(), second.getId().toString()))
           .andExpect(status().isOk()).andExpect(jsonPath("$.length()").value(2));

        List<LoadTask> tasks = this.taskService.taskListByJob(job.getId());
        int legacyId = tasks.stream().filter(task -> first.getId().equals(task.getFileId()))
                            .findFirst().orElseThrow().getId();
        int normalId = tasks.stream().filter(task -> second.getId().equals(task.getFileId()))
                            .findFirst().orElseThrow().getId();
        String selectOptions = "SELECT options FROM load_task WHERE id = ?";
        String legacyOptions = this.jdbc.queryForObject(selectOptions, String.class, legacyId) +
                               " {\"password\":\"legacy-list-canary\"}";
        String normalOptions = this.jdbc.queryForObject(selectOptions, String.class, normalId);
        Assert.assertEquals(1, this.jdbc.update("UPDATE load_task SET options = ? WHERE id = ?",
                                                legacyOptions, legacyId));

        var expectedIds = org.hamcrest.Matchers.containsInAnyOrder(legacyId, normalId);
        mvc.perform(get(endpoint)).andExpect(status().isOk())
           .andExpect(jsonPath("$.records[*].id").value(expectedIds))
           .andExpect(jsonPath("$.records[*].options").isEmpty());
        mvc.perform(get(endpoint + "/ids").param("task_ids", String.valueOf(legacyId), String.valueOf(normalId)))
           .andExpect(status().isOk()).andExpect(jsonPath("$[*].id").value(expectedIds));
        this.ingestReadEndpoint().perform(get(Constant.API_VERSION + "ingest/jobs/list")
                                         .param("taskid", job.getId().toString()))
            .andExpect(status().isOk()).andExpect(jsonPath("$.data.records[*].job_id").value(expectedIds));
        Assert.assertEquals(legacyOptions, this.jdbc.queryForObject(selectOptions, String.class, legacyId));
        Assert.assertEquals(normalOptions, this.jdbc.queryForObject(selectOptions, String.class, normalId));
    }

    @Test
    public void testIngestTaskListShowsRejectedDispatchWhileFailureWriteIsUnavailable() throws Exception {
        JobManager job = this.saveLegacyJob();
        FileMapping mapping = this.persistedMapping(job.getId(), "rejected.csv");
        this.executor.rejectAt(1);
        this.jdbc.execute("ALTER TABLE load_task ADD CONSTRAINT reject_summary_failed_marker " +
                          "CHECK (load_status <> " + LoadStatus.FAILED.getValue() + ")");
        try {
            this.loadTaskEndpoint().perform(post(this.legacyTaskPath(job.getId()) + "/start")
                                            .param("file_mapping_ids", mapping.getId().toString()))
                .andExpect(status().isOk());
            LoadTask child = this.taskService.taskListByJob(job.getId()).get(0);
            Assert.assertEquals(LoadStatus.RUNNING, child.getStatus());

            this.ingestReadEndpoint().perform(get(Constant.API_VERSION + "ingest/tasks/list"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.records[0].task_id").value(job.getId()))
                .andExpect(jsonPath("$.data.records[0].last_metrics.status").value("FAILED"))
                .andExpect(jsonPath("$.data.records[0].job_summary.failed_count").value(1))
                .andExpect(jsonPath("$.data.records[0].job_summary.running_count").value(0));
            Assert.assertEquals(LoadStatus.RUNNING, this.taskService.get(child.getId()).getStatus());
        } finally {
            this.jdbc.execute("ALTER TABLE load_task DROP CONSTRAINT reject_summary_failed_marker");
            this.taskService.retryDispatchFailure();
        }
    }

    private MockMvc ingestReadEndpoint() {
        IngestController controller = new IngestController() {
            @Override
            protected HugeClient authClient(String graphSpace, String graph) {
                return null;
            }

            @Override
            protected void requireGraphSpaceAccess(HugeClient client, String graphSpace) {
                Assert.assertEquals("DEFAULT", graphSpace);
            }
        };
        ReflectionTestUtils.setField(controller, "loadTaskService", this.taskService);
        ReflectionTestUtils.setField(controller, "jobManagerService", this.jobService);
        return MockMvcBuilders.standaloneSetup(controller).build();
    }

    private void assertLegacyBatchDispatchOutcome(boolean earlyError) throws Exception {
        JobManager job = this.saveLegacyJob();
        FileMapping first = this.persistedMapping(job.getId(), "first.csv");
        FileMapping second = this.persistedMapping(job.getId(), "second.csv");
        String endpoint = this.legacyTaskPath(job.getId());
        MockMvc mvc = this.loadTaskEndpoint();
        if (!earlyError) {
            this.executor.rejectAt(2);
        }
        AtomicInteger committedRows = new AtomicInteger();
        AtomicReference<JobStatus> committedParent = new AtomicReference<>();
        AtomicBoolean boundConnection = new AtomicBoolean();
        TransactionTemplate observer = new TransactionTemplate(this.transactionManager);
        observer.setPropagationBehavior(TransactionDefinition.PROPAGATION_REQUIRES_NEW);
        this.executor.onDispatch(task -> {
            if (first.getId().equals(task.getFileId())) {
                boundConnection.set(TransactionSynchronizationManager.hasResource(this.dataSource));
                observer.executeWithoutResult(transaction -> {
                    committedRows.set(this.count("load_task"));
                    committedParent.set(this.jobService.get(job.getId()).getJobStatus());
                });
                if (earlyError) {
                    throw new AssertionError("test first executor dispatch fails");
                }
            }
        });

        var accepted = mvc.perform(post(endpoint + "/start")
                          .param("file_mapping_ids", first.getId().toString(), second.getId().toString()))
                          .andExpect(status().isOk())
                          .andExpect(jsonPath("$.length()").value(2));
        List<LoadTask> tasks = this.taskService.taskListByJob(job.getId());
        int firstId = tasks.stream().filter(task -> first.getId().equals(task.getFileId()))
                           .findFirst().orElseThrow().getId();
        int secondId = tasks.stream().filter(task -> second.getId().equals(task.getFileId()))
                            .findFirst().orElseThrow().getId();
        int activeId = earlyError ? secondId : firstId;
        int rejectedId = earlyError ? firstId : secondId;
        accepted.andExpect(jsonPath("$[0].id").value(firstId))
                .andExpect(jsonPath("$[1].id").value(secondId));
        mvc.perform(get(endpoint + "/" + activeId)).andExpect(status().isOk())
           .andExpect(jsonPath("$.id").value(activeId));
        mvc.perform(get(endpoint + "/" + rejectedId)).andExpect(status().isOk())
           .andExpect(jsonPath("$.id").value(rejectedId));
        Assert.assertEquals(LoadStatus.RUNNING, this.taskService.get(activeId).getStatus());
        Assert.assertEquals(LoadStatus.FAILED, this.taskService.get(rejectedId).getStatus());
        Assert.assertEquals(2, this.executor.executions());
        Assert.assertEquals(2, committedRows.get());
        Assert.assertEquals(JobStatus.LOADING, committedParent.get());
        Assert.assertFalse("Dispatch must not retain the batch database connection", boundConnection.get());
        Assert.assertEquals(JobStatus.LOADING, this.jobService.get(job.getId()).getJobStatus());

        HugeGraphLoader loader = this.stopOnNativeSignal(this.taskService.retainedTask(activeId));
        mvc.perform(post(endpoint + "/stop").param("task_id", String.valueOf(activeId)))
           .andExpect(status().isOk());
        Assert.assertEquals(JobStatus.LOADING, this.jobService.get(job.getId()).getJobStatus());
        Assert.assertEquals(LoadStatus.STOPPED, this.taskService.get(activeId).getStatus());
        Assert.assertNull(this.taskService.retainedTask(activeId));
        Mockito.verify(loader).shutdown();
    }

    @Test
    public void testLegacyBatchFailedSecondInsertRollsBackNativeLoaders() throws Exception {
        JobManager job = this.saveLegacyJob();
        Path artifactRoot = this.temporaryMappingArtifactRoot();
        Path directory = this.nativeFolder.newFolder().toPath();
        Path sharedMapping = directory.resolve(Constant.MAPPING_FILE_NAME);
        String sentinel = "{\"previous\":\"existing import mapping\"}";
        Files.writeString(sharedMapping, sentinel);
        Path source = Files.writeString(directory.resolve("people.csv"), "name\nexample\n");
        FileMapping first = this.persistedNativeMapping(job.getId(), "first.csv", source);
        FileMapping second = this.persistedNativeMapping(job.getId(), "second.csv", source);
        String endpoint = this.legacyTaskPath(job.getId());
        MockMvc mvc = this.loadTaskEndpoint();
        this.taskService.useNativeStart(true);
        this.jdbc.execute("ALTER TABLE load_task ADD CONSTRAINT reject_second_mapping CHECK (file_id <> " +
                          second.getId() + ")");
        List<Path> snapshots = new ArrayList<>();
        try (MockedConstruction<HugeGraphLoader> loaders = Mockito.mockConstruction(HugeGraphLoader.class,
                (loader, arguments) -> snapshots.add(Path.of(((LoadOptions) arguments.arguments().get(0)).file)))) {
            Throwable failure = Assert.assertThrows(ServletException.class, () -> mvc.perform(post(endpoint + "/start")
                    .param("file_mapping_ids", first.getId().toString(), second.getId().toString())));
            while (failure.getCause() != null) {
                failure = failure.getCause();
            }
            Assert.assertTrue(failure instanceof java.sql.SQLException);
            Assert.assertEquals("23513", ((java.sql.SQLException) failure).getSQLState());
            Assert.assertEquals(2, loaders.constructed().size());
            this.assertTableCounts(1, 2, 0);
            Assert.assertEquals(0, this.executor.executions());
            Assert.assertEquals(JobStatus.SETTING, this.jobService.get(job.getId()).getJobStatus());
            loaders.constructed().forEach(loader -> Mockito.verify(loader).shutdown());
            Assert.assertEquals(sentinel, Files.readString(sharedMapping));
            Assert.assertEquals("name\nexample\n", Files.readString(source));
            Assert.assertEquals(2, snapshots.size());
            for (Path snapshot : snapshots) {
                Assert.assertTrue(snapshot.startsWith(artifactRoot));
                Assert.assertFalse("Rolled-back task still owns a snapshot", Files.exists(snapshot.getParent()));
            }
        } finally {
            this.jdbc.execute("ALTER TABLE load_task DROP CONSTRAINT reject_second_mapping");
        }
    }

    @Test
    public void testLegacyBatchStoresPerTaskMappingAndFailureReasonForSharedSource() throws Exception {
        JobManager job = this.saveLegacyJob();
        Path artifactRoot = this.temporaryMappingArtifactRoot();
        Path directory = this.nativeFolder.newFolder().toPath();
        Path source = Files.writeString(directory.resolve("people.csv"), "name,header\nexample,marker\n");
        FileMapping first = this.persistedNativeMapping(job.getId(), "first.csv", source);
        FileMapping second = this.persistedNativeMapping(job.getId(), "second.csv", source);
        first.getFileSetting().setColumnNames(List.of("name", "first-header"));
        second.getFileSetting().setColumnNames(List.of("name", "second-header"));
        this.mappingService.update(first);
        this.mappingService.update(second);
        String endpoint = this.legacyTaskPath(job.getId());
        MockMvc mvc = this.loadTaskEndpoint();
        this.taskService.useNativeStart(true);
        this.executor.rejectAt(1);

        List<String> runtimePaths = new ArrayList<>();
        try (MockedConstruction<HugeGraphLoader> loaders = Mockito.mockConstruction(HugeGraphLoader.class,
                (loader, arguments) -> runtimePaths.add(((LoadOptions) arguments.arguments().get(0)).file))) {
            mvc.perform(post(endpoint + "/start")
                       .param("file_mapping_ids", first.getId().toString(), second.getId().toString()))
               .andExpect(status().isOk())
               .andExpect(jsonPath("$.length()").value(2));
            List<LoadTask> tasks = this.taskService.taskListByJob(job.getId());
            LoadTask firstTask = tasks.stream().filter(task -> first.getId().equals(task.getFileId()))
                                      .findFirst().orElseThrow();
            LoadTask secondTask = tasks.stream().filter(task -> second.getId().equals(task.getFileId()))
                                       .findFirst().orElseThrow();
            Path firstSnapshot = Path.of(firstTask.getOptions().file);
            Path secondSnapshot = Path.of(secondTask.getOptions().file);
            Assert.assertFalse(firstSnapshot.equals(secondSnapshot));
            Assert.assertTrue(firstSnapshot.startsWith(artifactRoot) && secondSnapshot.startsWith(artifactRoot));
            Assert.assertTrue(Files.readString(firstSnapshot).contains("first-header"));
            Assert.assertTrue(Files.readString(secondSnapshot).contains("second-header"));
            Assert.assertEquals(LoadStatus.FAILED, firstTask.getStatus());
            Assert.assertEquals(LoadStatus.RUNNING, secondTask.getStatus());
            Assert.assertEquals(List.of(firstSnapshot.toString(), secondSnapshot.toString()), runtimePaths);
            writeMappingFailureReason(firstTask.getOptions(), "first task failure");
            writeMappingFailureReason(secondTask.getOptions(), "second task failure");
            mvc.perform(get(endpoint + "/" + firstTask.getId() + "/reason"))
               .andExpect(status().isOk()).andExpect(jsonPath("$.data").value("first task failure"));
            mvc.perform(get(endpoint + "/" + secondTask.getId() + "/reason"))
               .andExpect(status().isOk()).andExpect(jsonPath("$.data").value("second task failure"));

            mvc.perform(post(endpoint + "/retry").sessionAttr(Constant.TOKEN_KEY, "fixture-current-token")
                       .param("task_id", firstTask.getId().toString()))
               .andExpect(status().isOk());
            Assert.assertEquals(3, loaders.constructed().size());
            Assert.assertEquals(firstSnapshot.toString(), runtimePaths.get(2));
            LoadTask retried = this.taskService.get(firstTask.getId());
            Assert.assertEquals(LoadStatus.RUNNING, retried.getStatus());
            Assert.assertEquals(firstSnapshot.toString(), retried.getOptions().file);

            secondTask.getOptions().file = directory.resolve(Constant.MAPPING_FILE_NAME).toString();
            this.taskService.update(secondTask);
            writeMappingFailureReason(secondTask.getOptions(), "historical shared failure");
            mvc.perform(get(endpoint + "/" + secondTask.getId() + "/reason"))
               .andExpect(status().isOk()).andExpect(jsonPath("$.data").value("historical shared failure"));

            this.stopOnNativeSignal(this.taskService.retainedTask(firstTask.getId()));
            mvc.perform(post(endpoint + "/stop").param("task_id", firstTask.getId().toString()))
               .andExpect(status().isOk());
            mvc.perform(delete(endpoint + "/" + firstTask.getId())).andExpect(status().isOk());
            Assert.assertFalse(Files.exists(firstSnapshot.getParent()));
            Assert.assertTrue(Files.exists(secondSnapshot));
            Assert.assertEquals("name,header\nexample,marker\n", Files.readString(source));
        }
    }

    private static void writeMappingFailureReason(LoadOptions options, String reason) throws Exception {
        Path failures = Files.createDirectories(Path.of(LoadUtil.getStructDirPrefix(options), "failure-data"));
        Files.writeString(failures.resolve("1.error"), reason);
    }

    @Test
    public void testLegacyStopCanRecoverActiveChildOfFailedParent() throws Exception {
        JobManager job = this.saveLegacyJob();
        FileMapping mapping = this.persistedMapping(job.getId(), "first.csv");
        String endpoint = this.legacyTaskPath(job.getId());
        MockMvc mvc = this.loadTaskEndpoint();
        mvc.perform(post(endpoint + "/start").param("file_mapping_ids", mapping.getId().toString()))
           .andExpect(status().isOk());
        LoadTask task = this.taskService.createdTask();
        job.setJobStatus(JobStatus.FAILED);
        this.jobService.update(job);

        HugeGraphLoader loader = this.stopOnNativeSignal(task);
        mvc.perform(post(endpoint + "/stop").param("task_id", task.getId().toString()))
           .andExpect(status().isOk());
        Assert.assertEquals(LoadStatus.STOPPED, this.taskService.get(task.getId()).getStatus());
        Assert.assertEquals(JobStatus.FAILED, this.jobService.get(job.getId()).getJobStatus());
        Mockito.verify(loader).shutdown();
    }

    @Test
    public void testLegacyStopWaitsForQueuedSiblingDispatch() throws Exception {
        JobManager job = this.saveLegacyJob();
        FileMapping first = this.persistedMapping(job.getId(), "first.csv");
        FileMapping second = this.persistedMapping(job.getId(), "second.csv");
        String endpoint = this.legacyTaskPath(job.getId());
        CountDownLatch firstDispatch = new CountDownLatch(1);
        CountDownLatch releaseDispatch = new CountDownLatch(1);
        CountDownLatch stopEntered = new CountDownLatch(1);
        AtomicReference<HugeGraphLoader> secondLoader = new AtomicReference<>();
        this.executor.onDispatch(task -> {
            if (first.getId().equals(task.getFileId())) {
                firstDispatch.countDown();
                try {
                    if (!releaseDispatch.await(5, TimeUnit.SECONDS)) {
                        throw new AssertionError("Timed out waiting to release the first dispatch");
                    }
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                    throw new AssertionError(e);
                }
            } else {
                secondLoader.set(this.stopOnNativeSignal(task));
            }
        });
        MockMvc startApi = this.loadTaskEndpoint();
        MockMvc stopApi = this.loadTaskEndpoint(stopEntered::countDown);
        ExecutorService pool = Executors.newFixedThreadPool(2);
        try {
            Future<ResultActions> start = pool.submit(() -> startApi.perform(post(endpoint + "/start")
                    .param("file_mapping_ids", first.getId().toString(), second.getId().toString())));
            Assert.assertTrue(firstDispatch.await(5, TimeUnit.SECONDS));
            int secondId = this.taskService.taskListByJob(job.getId()).stream()
                               .filter(task -> second.getId().equals(task.getFileId()))
                               .findFirst().orElseThrow().getId();
            Assert.assertNull(this.taskService.retainedTask(secondId));
            Future<ResultActions> stop = pool.submit(() -> stopApi.perform(post(endpoint + "/stop")
                    .param("task_id", String.valueOf(secondId))));
            try {
                Assert.assertTrue(stopEntered.await(5, TimeUnit.SECONDS));
                Assert.assertThrows(TimeoutException.class, () -> stop.get(300, TimeUnit.MILLISECONDS));
            } finally {
                releaseDispatch.countDown();
                start.get(5, TimeUnit.SECONDS).andExpect(status().isOk());
                stop.get(5, TimeUnit.SECONDS).andExpect(status().isOk());
            }
            Assert.assertEquals(2, this.executor.executions());
            Assert.assertEquals(LoadStatus.STOPPED, this.taskService.get(secondId).getStatus());
            Assert.assertNull(this.taskService.retainedTask(secondId));
            Mockito.verify(secondLoader.get()).shutdown();
        } finally {
            releaseDispatch.countDown();
            pool.shutdownNow();
            Assert.assertTrue(pool.awaitTermination(5, TimeUnit.SECONDS));
        }
    }

    @Test
    public void testLegacyBatchParentKeepsLoadingRegardlessOfFailedChildOrder() throws Exception {
        JobManager job = this.saveLegacyJob();
        FileMapping first = this.persistedMapping(job.getId(), "first.csv");
        FileMapping second = this.persistedMapping(job.getId(), "second.csv");
        this.loadTaskEndpoint().perform(post(this.legacyTaskPath(job.getId()) + "/start")
                .param("file_mapping_ids", first.getId().toString(), second.getId().toString()))
            .andExpect(status().isOk());
        List<LoadTask> tasks = this.taskService.taskListByJob(job.getId());
        for (int failedIndex : new int[]{1, 0}) {
            tasks.get(failedIndex).setStatus(LoadStatus.FAILED);
            tasks.get(1 - failedIndex).setStatus(LoadStatus.PAUSED);
            tasks.forEach(this.taskService::update);
            this.jobService.refreshStatus(this.jobService.get(job.getId()));
            Assert.assertEquals(JobStatus.LOADING, this.jobService.get(job.getId()).getJobStatus());
        }
    }

    @Test
    public void testLegacyRefreshUsesCachedStatusWhileRetryHoldsJob() throws Exception {
        this.executor.rejectAt(1);
        LoadTask task = this.jobService.createIngestTask(this.job(), this.mapping(),
                                                       this.connection(), this.client());
        JobManager job = this.jobService.get(task.getJobId());
        job.setJobStatus(JobStatus.LOADING);
        this.jobService.update(job);
        Assert.assertEquals(LoadStatus.FAILED, this.taskService.get(task.getId()).getStatus());

        CountDownLatch retryEntered = new CountDownLatch(1);
        CountDownLatch releaseRetry = new CountDownLatch(1);
        AtomicInteger childReads = new AtomicInteger();
        this.taskService.stubReconnect(true);
        this.taskService.beforeRestartRead(() -> {
            retryEntered.countDown();
            try {
                Assert.assertTrue(releaseRetry.await(5, TimeUnit.SECONDS));
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                throw new AssertionError(e);
            }
        });
        MockMvc mvc = this.loadTaskEndpoint();
        ExecutorService pool = Executors.newFixedThreadPool(2);
        try {
            Future<ResultActions> retry = pool.submit(() -> mvc.perform(post(this.legacyTaskPath(job.getId()) +
                                                                             "/retry")
                    .sessionAttr(Constant.TOKEN_KEY, "fixture-current-token")
                    .param("task_id", task.getId().toString())));
            Assert.assertTrue(retryEntered.await(5, TimeUnit.SECONDS));
            this.taskService.afterTaskSnapshot(childReads::incrementAndGet);
            Future<?> refresh = pool.submit(() -> this.jobService.refreshStatus(job));
            try {
                refresh.get(1, TimeUnit.SECONDS);
                Assert.assertEquals(JobStatus.LOADING, job.getJobStatus());
                Assert.assertEquals(0, childReads.get());
            } finally {
                releaseRetry.countDown();
                retry.get(5, TimeUnit.SECONDS).andExpect(status().isOk());
                refresh.get(5, TimeUnit.SECONDS);
            }
            this.jobService.refreshStatus(job);
            Assert.assertEquals(1, childReads.get());
            Assert.assertEquals(LoadStatus.RUNNING, this.taskService.get(task.getId()).getStatus());
            Assert.assertEquals(JobStatus.LOADING, job.getJobStatus());
            Assert.assertEquals(JobStatus.LOADING, this.jobService.get(job.getId()).getJobStatus());
            Assert.assertEquals(2, this.executor.executions());
        } finally {
            releaseRetry.countDown();
            pool.shutdownNow();
            Assert.assertTrue(pool.awaitTermination(5, TimeUnit.SECONDS));
        }
    }

    @Test
    public void testLegacyRefreshFindsCompletedChildDuringUnrelatedUpload() {
        LoadTask task = this.jobService.createIngestTask(this.job(), this.mapping(),
                                                       this.connection(), this.client());
        HugeGraphLoader loader = Mockito.mock(HugeGraphLoader.class);
        LoadContext context = Mockito.mock(LoadContext.class, Mockito.RETURNS_DEEP_STUBS);
        Mockito.when(loader.context()).thenReturn(context);
        Mockito.when(loader.load()).thenReturn(true);
        task.setLoader(loader);
        task.run();
        this.executor.complete(task);
        Assert.assertEquals(LoadStatus.SUCCEED, this.taskService.get(task.getId()).getStatus());

        JobManager job = this.jobService.get(task.getJobId());
        Assert.assertEquals(JobStatus.LOADING, job.getJobStatus());
        int unrelatedJobId = this.otherJobOnSameFormerStripe(job.getId());
        try (LoadTaskService.TaskReservation ignored = this.jobService.reserveUpload(unrelatedJobId)) {
            this.jobService.refreshStatus(job);
            Assert.assertEquals(JobStatus.SUCCESS, job.getJobStatus());
        }
        Assert.assertEquals(JobStatus.SUCCESS, this.jobService.get(job.getId()).getJobStatus());
    }

    @Test
    public void testModernCreateDoesNotWaitForUnrelatedJobControl() throws Exception {
        JobManager heldJob = this.saveLegacyJob();
        int modernId = this.otherJobOnSameFormerStripe(heldJob.getId());
        this.jdbc.execute("ALTER TABLE job_manager ALTER COLUMN id RESTART WITH " + modernId);
        JobManager modernJob = this.job();
        modernJob.setJobName("modern-collision");
        FileMapping mapping = this.mapping();
        mapping.setPath(this.nativeFolder.newFolder().toPath().resolve("people.csv").toString());
        this.taskService.useNativeStart(true);

        ExecutorService request = Executors.newSingleThreadExecutor();
        try {
            try (LoadTaskService.TaskReservation ignored = this.jobService.reserveJob(heldJob.getId())) {
                Future<LoadTask> creation = request.submit(() -> {
                    try (MockedConstruction<HugeGraphLoader> loaders =
                         Mockito.mockConstruction(HugeGraphLoader.class)) {
                        LoadTask task = this.jobService.createIngestTask(modernJob, mapping,
                                                                       this.connection(), this.client());
                        Assert.assertEquals(1, loaders.constructed().size());
                        return task;
                    }
                });
                LoadTask accepted = creation.get(2, TimeUnit.SECONDS);
                Assert.assertEquals(modernId, accepted.getJobId().intValue());
                Assert.assertEquals(1, this.executor.executions());
            }
            this.assertTableCounts(2, 1, 1);
        } finally {
            request.shutdown();
            Assert.assertTrue(request.awaitTermination(5, TimeUnit.SECONDS));
            this.jdbc.execute("ALTER TABLE job_manager ALTER COLUMN id RESTART WITH " + (heldJob.getId() + 1));
        }
        Map<?, ?> controls = (Map<?, ?>) ReflectionTestUtils.getField(this.taskService, "jobControls");
        Assert.assertFalse(controls.containsKey(heldJob.getId()));
        Assert.assertFalse(controls.containsKey(modernId));
    }

    private int otherJobOnSameFormerStripe(int jobId) {
        Striped<ReadWriteLock> formerStripes = Striped.readWriteLock(Runtime.getRuntime().availableProcessors() << 2);
        ReadWriteLock stripe = formerStripes.get(jobId);
        for (int candidate = jobId + 1; candidate <= jobId + 16 * formerStripes.size(); candidate++) {
            if (formerStripes.get(candidate) == stripe) {
                return candidate;
            }
        }
        throw new AssertionError("No different job found on the former reservation stripe");
    }

    @Test
    public void testLegacyConcurrentStartDoesNotHoldPoolConnectionWhileWaiting() throws Exception {
        JobManager job = this.saveLegacyJob();
        FileMapping mapping = this.persistedMapping(job.getId(), "first.csv");
        String endpoint = this.legacyTaskPath(job.getId()) + "/start";
        var poolStatus = this.dataSource.unwrap(HikariDataSource.class).getHikariPoolMXBean();
        CountDownLatch dispatchHeld = new CountDownLatch(1);
        CountDownLatch releaseDispatch = new CountDownLatch(1);
        CountDownLatch secondRequest = new CountDownLatch(1);
        this.executor.onDispatch(task -> {
            dispatchHeld.countDown();
            try {
                Assert.assertTrue(releaseDispatch.await(5, TimeUnit.SECONDS));
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                throw new AssertionError(e);
            }
        });
        MockMvc firstApi = this.loadTaskEndpoint();
        MockMvc secondApi = this.loadTaskEndpoint(secondRequest::countDown);
        ExecutorService requests = Executors.newFixedThreadPool(2);
        try {
            Future<ResultActions> first = requests.submit(() -> firstApi.perform(post(endpoint)
                    .param("file_mapping_ids", mapping.getId().toString())));
            Assert.assertTrue(dispatchHeld.await(5, TimeUnit.SECONDS));
            int activeBefore = poolStatus.getActiveConnections();
            Future<ResultActions> second = requests.submit(() -> secondApi.perform(post(endpoint)
                    .param("file_mapping_ids", mapping.getId().toString())));
            try {
                Assert.assertTrue(secondRequest.await(5, TimeUnit.SECONDS));
                Assert.assertThrows(TimeoutException.class, () -> second.get(300, TimeUnit.MILLISECONDS));
                Assert.assertEquals(activeBefore, poolStatus.getActiveConnections());
            } finally {
                releaseDispatch.countDown();
                first.get(5, TimeUnit.SECONDS).andExpect(status().isOk());
                Throwable rejected = Assert.assertThrows(java.util.concurrent.ExecutionException.class,
                                                         () -> second.get(5, TimeUnit.SECONDS));
                Assert.assertTrue(rejected.getCause().getCause() instanceof ExternalException);
            }
            this.assertTableCounts(1, 1, 1);
            Assert.assertEquals(1, this.executor.executions());
            Assert.assertEquals(LoadStatus.RUNNING, this.taskService.taskListByJob(job.getId()).get(0).getStatus());
        } finally {
            releaseDispatch.countDown();
            requests.shutdownNow();
            Assert.assertTrue(requests.awaitTermination(5, TimeUnit.SECONDS));
        }
    }

    @Test
    public void testLegacyBatchCannotBeReopenedByStaleJobEdits() throws Exception {
        JobManager job = this.job();
        job.setJobStatus(JobStatus.MAPPING);
        this.jobService.save(job);
        JobManager staleWizard = this.jobService.get(job.getId());
        this.jobService.advanceStatus(job, JobStatus.SETTING);
        JobManager staleEdit = this.jobService.get(job.getId());
        FileMapping mapping = this.persistedMapping(job.getId(), "first.csv");
        this.loadTaskEndpoint().perform(post(this.legacyTaskPath(job.getId()) + "/start")
                .param("file_mapping_ids", mapping.getId().toString()))
            .andExpect(status().isOk());

        staleEdit.setJobName("renamed");
        staleEdit.setJobRemarks("updated remarks");
        this.jobService.updateDetails(staleEdit);
        Assert.assertThrows(ExternalException.class,
                            () -> this.jobService.advanceStatus(staleWizard, JobStatus.SETTING));
        JobManager persisted = this.jobService.get(job.getId());
        Assert.assertEquals("renamed", persisted.getJobName());
        Assert.assertEquals("updated remarks", persisted.getJobRemarks());
        Assert.assertEquals(JobStatus.LOADING, persisted.getJobStatus());
        Assert.assertEquals(1, this.executor.executions());
    }

    @Test
    public void testServerTokenIsNotPersistedInLoadOptions() {
        GraphConnection connection = this.connection();
        connection.setToken("canary-server-token");

        LoadTask task = this.jobService.createIngestTask(
                this.job(), this.mapping(), connection, this.client());

        String options = this.jdbc.queryForObject(
                         "SELECT options FROM load_task WHERE id = ?",
                         String.class, task.getId());
        Assert.assertFalse(options.contains("canary-server-token"));
        Assert.assertEquals("canary-server-token", task.getOptions().token);
    }

    @Test
    public void testCredentialsAreNotPersistedWhenLoadTaskIsUpdated() {
        LoadTask task = this.jobService.createIngestTask(
                this.job(), this.mapping(), this.connection(), this.client());
        task.getOptions().password = "canary-password";
        task.getOptions().token = "canary-server-token";
        task.getOptions().pdToken = "canary-pd-token";
        task.getOptions().trustStoreToken = "canary-truststore-token";

        this.taskService.update(task);

        String options = this.jdbc.queryForObject(
                         "SELECT options FROM load_task WHERE id = ?",
                         String.class, task.getId());
        Assert.assertFalse(options.contains("canary-"));
        Assert.assertEquals("canary-server-token", task.getOptions().token);
    }

    @Test
    public void testConcurrentQuotaChangesAreAtomic() throws Exception {
        JobManager job = this.job();
        job.setJobSize(0L);
        this.jobService.save(job);
        FileMapping first = this.persistedMapping(job.getId(), "first.csv");
        FileMapping second = this.persistedMapping(job.getId(), "second.csv");

        this.runConcurrently(
                () -> this.jobService.completeUpload(first),
                () -> this.jobService.completeUpload(second));

        Assert.assertEquals(16L, this.jobService.get(job.getId()).getJobSize());

        this.runConcurrently(
                () -> this.jobService.deleteMappings(
                        job.getId(), Collections.singletonList(first)),
                () -> this.jobService.deleteMappings(
                        job.getId(), Collections.singletonList(second)));

        Assert.assertEquals(0L, this.jobService.get(job.getId()).getJobSize());
        Assert.assertEquals(0, this.count("file_mapping"));
    }

    @Test
    public void testQuotaFailureRollsBackMappingDeletion() {
        FileMapping mapping = this.persistedMapping(999, "orphan.csv");

        Assert.assertThrows(RuntimeException.class, () ->
            this.jobService.deleteMappings(
                    999, Collections.singletonList(mapping)));

        Assert.assertEquals(1, this.count("file_mapping"));
    }

    @Test
    public void testQuotaFailureRollsBackUploadCompletion() {
        FileMapping mapping = this.mapping();
        mapping.setJobId(999);
        mapping.setFileStatus(FileMappingStatus.UPLOADING);
        this.mappingService.save(mapping);

        mapping.setFileStatus(FileMappingStatus.COMPLETED);
        Assert.assertThrows(RuntimeException.class, () ->
            this.jobService.completeUpload(mapping));

        Integer status = this.jdbc.queryForObject(
                         "SELECT file_status FROM file_mapping WHERE id = ?",
                         Integer.class, mapping.getId());
        Assert.assertEquals((int) FileMappingStatus.UPLOADING.getValue(),
                            status.intValue());
    }

    @Test
    public void testFailedMappingDeletionDoesNotReleaseCompletedQuota() {
        JobManager job = this.job();
        job.setJobSize(8L);
        this.jobService.save(job);
        this.persistedMapping(job.getId(), "completed.csv");
        FileMapping failed = this.persistedMapping(job.getId(), "failed.csv");
        failed.setFileStatus(FileMappingStatus.FAILURE);
        this.mappingService.update(failed);

        this.jobService.deleteMappings(
                job.getId(), Collections.singletonList(failed));

        Assert.assertEquals(8L, this.jobService.get(job.getId()).getJobSize());
    }

    @Test
    public void testFailedDiskCleanupLeavesRetryableOrphanRecord() {
        JobManager job = this.job();
        job.setJobSize(8L);
        this.jobService.save(job);
        FileMapping mapping = this.persistedMapping(job.getId(), "orphan.csv");
        mapping.setPath("/outside-upload-root/orphan.csv");
        this.mappingService.update(mapping);

        this.jobService.deleteMappings(
                job.getId(), Collections.singletonList(mapping));

        Assert.assertEquals(1, this.count("file_mapping"));
        Assert.assertEquals(-mapping.getId(),
                            this.jdbc.queryForObject(
                            "SELECT job_id FROM file_mapping WHERE id = ?",
                            Integer.class, mapping.getId()).intValue());

        this.jdbc.update("UPDATE file_mapping SET path = ? WHERE id = ?",
                         UPLOAD_ROOT + "/retry/orphan.csv", mapping.getId());
        this.mappingService.deleteOrphanedJobFiles();
        Assert.assertEquals(0, this.count("file_mapping"));
    }

    @Test
    public void testGeneratedJobIdSkipsDetachedChildren() {
        this.executor.reject(true);
        LoadTask detached = this.jobService.createIngestTask(
                this.job(), this.mapping(), this.connection(), this.client());
        JobManager uploadsOnly = this.job();
        uploadsOnly.setJobName("uploads-only");
        this.jobService.save(uploadsOnly);
        FileMapping detachedUpload = this.persistedMapping(uploadsOnly.getId(), "upload.csv");
        this.jobService.removeByGraph("DEFAULT", "hugegraph");

        // Reproduce automatic IDs colliding with IDs explicitly assigned by an older version.
        this.jdbc.execute("ALTER TABLE job_manager ALTER COLUMN id RESTART WITH " + detached.getJobId());
        JobManager next = this.saveLegacyJob();

        Assert.assertNotEquals(detached.getJobId(), next.getId());
        Assert.assertNotEquals(uploadsOnly.getId(), next.getId());
        Assert.assertNull(this.jobService.get(detached.getJobId()));
        Assert.assertNull(this.jobService.get(uploadsOnly.getId()));
        Assert.assertEquals(detached.getJobId(), this.taskService.get(detached.getId()).getJobId());
        Assert.assertEquals(uploadsOnly.getId(), this.mappingService.get(detachedUpload.getId()).getJobId());
    }

    @Test
    public void testJobCreationDoesNotWaitOnReusedJobId() throws Exception {
        JobManager oldJob = this.saveLegacyJob();
        this.jobService.removeByGraph("DEFAULT", "hugegraph");
        this.jdbc.execute("ALTER TABLE job_manager ALTER COLUMN id RESTART WITH " + oldJob.getId());

        ExecutorService creator = Executors.newSingleThreadExecutor();
        try (LoadTaskService.TaskReservation writer = this.taskService.reserveJob(oldJob.getId())) {
            JobManager created = creator.submit(this::saveLegacyJob).get(5, TimeUnit.SECONDS);
            Assert.assertNotEquals(oldJob.getId(), created.getId());
            Assert.assertNull(this.jobService.get(oldJob.getId()));
        } finally {
            creator.shutdownNow();
        }
    }

    @Test
    public void testOrphanSweepRemovesOnlyProvenCompletedTaskArtifacts() throws Exception {
        this.assertOrphanSweepRemovesOnlyProvenCompletedTaskArtifacts(false);
    }

    @Test
    public void testOrphanSweepPreservesMappingWithTrailingOptionsJson() throws Exception {
        this.assertOrphanSweepRemovesOnlyProvenCompletedTaskArtifacts(true);
    }

    private void assertOrphanSweepRemovesOnlyProvenCompletedTaskArtifacts(boolean trailingOptions) throws Exception {
        JobManager job = this.saveLegacyJob();
        Path artifactRoot = this.temporaryMappingArtifactRoot();
        Path uploadRoot = artifactRoot.getParent();
        FileMapping corrupt = this.persistedNativeMapping(job.getId(), "corrupt.csv",
                writeOrphanCleanupSource(uploadRoot, "corrupt"));
        FileMapping complete = this.persistedNativeMapping(job.getId(), "complete.csv",
                writeOrphanCleanupSource(uploadRoot, "complete"));
        FileMapping running = this.persistedNativeMapping(job.getId(), "running.csv",
                writeOrphanCleanupSource(uploadRoot, "running"));
        FileMapping failed = this.persistedNativeMapping(job.getId(), "failed.csv",
                writeOrphanCleanupSource(uploadRoot, "failed"));
        this.taskService.useNativeStart(true);
        this.executor.onDispatch(task -> {
            if (!complete.getId().equals(task.getFileId())) {
                throw new org.springframework.core.task.TaskRejectedException("test detached task");
            }
        });
        try (MockedConstruction<HugeGraphLoader> loaders = Mockito.mockConstruction(HugeGraphLoader.class,
                (loader, ignored) -> {
                    LoadContext context = Mockito.mock(LoadContext.class, Mockito.RETURNS_DEEP_STUBS);
                    Mockito.when(loader.context()).thenReturn(context);
                    Mockito.when(loader.load()).thenReturn(true);
                })) {
            this.loadTaskEndpoint().perform(post(this.legacyTaskPath(job.getId()) + "/start")
                    .param("file_mapping_ids", corrupt.getId().toString(), complete.getId().toString(),
                           running.getId().toString(), failed.getId().toString())).andExpect(status().isOk());
            Assert.assertEquals(4, loaders.constructed().size());
        }

        List<LoadTask> tasks = this.taskService.taskListByJob(job.getId());
        LoadTask corruptTask = tasks.stream().filter(task -> corrupt.getId().equals(task.getFileId()))
                                    .findFirst().orElseThrow();
        LoadTask completeTask = tasks.stream().filter(task -> complete.getId().equals(task.getFileId()))
                                     .findFirst().orElseThrow();
        LoadTask runningTask = tasks.stream().filter(task -> running.getId().equals(task.getFileId()))
                                    .findFirst().orElseThrow();
        LoadTask failedTask = tasks.stream().filter(task -> failed.getId().equals(task.getFileId()))
                                   .findFirst().orElseThrow();
        LoadTask nativeTask = this.taskService.retainedTask(completeTask.getId());
        nativeTask.run();
        this.executor.complete(nativeTask);
        Assert.assertEquals(LoadStatus.SUCCEED, this.taskService.get(completeTask.getId()).getStatus());

        // Simulate rows left behind by a prior Hubble process without a runtime owner.
        Assert.assertNull(this.taskService.retainedTask(runningTask.getId()));
        Assert.assertNull(this.taskService.retainedTask(failedTask.getId()));
        runningTask.setStatus(LoadStatus.RUNNING);
        this.taskService.update(runningTask);
        Path corruptSnapshot = Path.of(corruptTask.getOptions().file);
        Path completedSnapshot = Path.of(completeTask.getOptions().file);
        Path runningSnapshot = Path.of(runningTask.getOptions().file);
        Path failedSnapshot = Path.of(failedTask.getOptions().file);
        Path unrelated = Files.writeString(Files.createDirectory(artifactRoot.resolve("unrelated"))
                                                .resolve(Constant.MAPPING_FILE_NAME), "other mapping");
        Assert.assertTrue(Files.isRegularFile(completedSnapshot));
        Assert.assertTrue(Files.isRegularFile(runningSnapshot));
        Assert.assertTrue(Files.isRegularFile(failedSnapshot));
        Assert.assertTrue(Files.isRegularFile(corruptSnapshot));
        Assert.assertTrue(corruptTask.getId() < completeTask.getId());
        // Keep the owned path marker in the malformed payload so the row is a sweep candidate.
        String malformedOptions = "{\"password\":\"fixture-sweep-secret-canary\",\"file\":\"" +
                                  corruptSnapshot + "\"";
        if (trailingOptions) {
            String originalOptions = this.jdbc.queryForObject("SELECT options FROM load_task WHERE id = ?",
                                                              String.class, corruptTask.getId());
            malformedOptions = originalOptions + " {\"password\":\"fixture-sweep-secret-canary\"}";
        }
        this.jdbc.update("UPDATE load_task SET load_status = ?, options = ? WHERE id = ?",
                         LoadStatus.SUCCEED.getValue(), malformedOptions, corruptTask.getId());

        new TransactionTemplate(this.transactionManager).executeWithoutResult(transaction -> {
            this.jobService.removeByGraph("DEFAULT", "hugegraph");
            Assert.assertNull(this.jobService.get(job.getId()));
            transaction.setRollbackOnly();
        });
        this.mappingService.deleteOrphanedJobFiles();
        Assert.assertNotNull(this.jobService.get(job.getId()));
        Assert.assertTrue(Files.exists(completedSnapshot));
        Assert.assertEquals(completedSnapshot.toString(), this.taskService.get(completeTask.getId()).getOptions().file);

        this.jobService.removeByGraph("DEFAULT", "hugegraph");
        if (!trailingOptions) {
            Path offlineArtifacts = artifactRoot.resolveSibling("offline-artifacts");
            Files.move(artifactRoot, offlineArtifacts);
            Files.createDirectory(artifactRoot);
            try {
                this.taskService.cleanupDetachedTaskArtifacts();
                Assert.assertEquals(completedSnapshot.toString(),
                                    this.taskService.get(completeTask.getId()).getOptions().file);
            } finally {
                Files.delete(artifactRoot);
                Files.move(offlineArtifacts, artifactRoot);
            }
        }
        this.mappingService.deleteOrphanedJobFiles();

        Assert.assertNull(this.jobService.get(job.getId()));
        Assert.assertFalse(Files.exists(completedSnapshot.getParent()));
        Assert.assertTrue(Files.exists(corruptSnapshot));
        Assert.assertEquals(malformedOptions, this.jdbc.queryForObject("SELECT options FROM load_task WHERE id = ?",
                                                                       String.class, corruptTask.getId()));
        Assert.assertTrue(Files.exists(runningSnapshot));
        Assert.assertTrue(Files.exists(failedSnapshot));
        Assert.assertEquals("other mapping", Files.readString(unrelated));
        LoadTask completed = this.taskService.get(completeTask.getId());
        Assert.assertEquals(LoadStatus.SUCCEED, completed.getStatus());
        Assert.assertNull(completed.getOptions().file);
        LoadTask detachedRunning = this.taskService.get(runningTask.getId());
        Assert.assertEquals(LoadStatus.RUNNING, detachedRunning.getStatus());
        Assert.assertEquals(runningSnapshot.toString(), detachedRunning.getOptions().file);
        LoadTask detachedFailed = this.taskService.get(failedTask.getId());
        Assert.assertEquals(LoadStatus.FAILED, detachedFailed.getStatus());
        Assert.assertEquals(failedSnapshot.toString(), detachedFailed.getOptions().file);
    }

    private static Path writeOrphanCleanupSource(Path uploadRoot, String directory) throws Exception {
        Path sourceDir = Files.createDirectory(uploadRoot.resolve(directory));
        return Files.writeString(sourceDir.resolve("people.csv"), "name\nexample\n");
    }

    @Test
    public void testRejectedDispatchCommitsFailedTaskAndJobWithoutThrowing() {
        this.executor.reject(true);

        LoadTask task = this.jobService.createIngestTask(
                this.job(), this.mapping(), this.connection(), this.client());

        this.assertTableCounts(1, 1, 1);
        Assert.assertEquals(1, this.executor.executions());
        Assert.assertEquals(LoadStatus.FAILED, this.taskService.get(task.getId())
                                                            .getStatus());
        Assert.assertEquals(JobStatus.FAILED,
                            this.jobService.get(task.getJobId()).getJobStatus());
    }

    @Test
    public void testUnscheduledLoadersCloseAfterSaveFailureRollbackAndRejection() {
        for (int outcome = 0; outcome < 3; outcome++) {
            this.cleanup();
            this.executor.reset();
            this.executor.reject(outcome == 2);
            JobManager job = this.job();
            this.jobService.save(job);
            FileMapping mapping = this.mapping();
            mapping.setJobId(job.getId());
            mapping.setPath(UPLOAD_ROOT + "/cleanup/people.csv");
            this.mappingService.save(mapping);
            TransactionTemplate transaction = new TransactionTemplate(this.transactionManager);
            if (outcome == 0) {
                this.jdbc.execute("ALTER TABLE load_task ADD CONSTRAINT reject_task CHECK (id < 0)");
            }
            final int result = outcome;
            try (MockedConstruction<HugeGraphLoader> construction = Mockito.mockConstruction(HugeGraphLoader.class)) {
                if (outcome == 0) {
                    Assert.assertThrows(RuntimeException.class, () -> transaction.execute(status ->
                            this.taskService.startLoader(this.connection(), mapping, this.client())));
                } else {
                    transaction.execute(status -> {
                        this.taskService.startLoader(this.connection(), mapping, this.client());
                        if (result == 1) {
                            status.setRollbackOnly();
                        }
                        return null;
                    });
                }
                Assert.assertEquals(1, construction.constructed().size());
                Mockito.verify(construction.constructed().get(0)).shutdown();
                if (outcome != 0) {
                    Assert.assertTrue(this.taskService.createdTask().isFinished());
                }
                Assert.assertEquals(outcome == 2 ? 1 : 0, this.count("load_task"));
                Assert.assertEquals(outcome == 2 ? 1 : 0, this.executor.executions());
            } finally {
                if (outcome == 0) {
                    this.jdbc.execute("ALTER TABLE load_task DROP CONSTRAINT reject_task");
                }
            }
        }
    }

    @Test
    public void testDeleteJobAcceptsCompletionAfterActualDatabaseSnapshot() throws Exception {
        this.deleteAfterSnapshot(false);
    }

    @Test
    public void testDeleteJobRetainsRowsAfterIndependentCleanupFailure() throws Exception {
        this.deleteAfterSnapshot(true);
    }

    private void deleteAfterSnapshot(boolean cleanupFailure) throws Exception {
        FileMapping mapping = this.mapping();
        mapping.setPath(UPLOAD_ROOT + "/delete-race-" + UUID.randomUUID() + "/people.csv");
        LoadTask task = this.jobService.createIngestTask(this.job(), mapping,
                                                       this.connection(), this.client());
        HugeGraphLoader loader = Mockito.mock(HugeGraphLoader.class);
        LoadContext context = Mockito.mock(LoadContext.class, Mockito.RETURNS_DEEP_STUBS);
        Mockito.when(loader.context()).thenReturn(context);
        Mockito.when(loader.load()).thenReturn(!cleanupFailure);
        if (cleanupFailure) {
            Mockito.doThrow(new IllegalStateException("release failed")).when(loader).shutdown();
        }
        task.setLoader(loader);
        ExecutorService runner = Executors.newSingleThreadExecutor();
        this.taskService.afterTaskSnapshot(() -> {
            try {
                // Independent thread uses the real Spring/MyBatis callback path
                // after the deletion transaction reads its RUNNING snapshot.
                runner.submit(() -> {
                    task.run();
                    this.executor.complete(task);
                }).get(5, TimeUnit.SECONDS);
            } catch (Exception e) {
                throw new AssertionError(e);
            }
        });
        try {
            if (cleanupFailure) {
                Assert.assertThrows(RuntimeException.class, () -> this.jobService.deleteJob(task.getJobId()));
                this.assertTableCounts(1, 1, 1);
                Assert.assertEquals(LoadStatus.FAILED, this.taskService.get(task.getId()).getStatus());
            } else {
                this.jobService.deleteJob(task.getJobId());
                Assert.assertEquals(0, this.count("job_manager"));
                Assert.assertEquals(0, this.count("load_task"));
            }
            Mockito.verify(loader).shutdown();
            Assert.assertTrue(task.isFinished());
        } finally {
            runner.shutdownNow();
            Assert.assertTrue(runner.awaitTermination(5, TimeUnit.SECONDS));
        }
    }

    @Test(timeout = 15000)
    public void testDeleteCertificateReservesIdentityAgainstFreshRetry() throws Exception {
        FileMapping mapping = this.mapping();
        mapping.setPath(UPLOAD_ROOT + "/reserved-delete-" + UUID.randomUUID() + "/people.csv");
        LoadTask task = this.jobService.createIngestTask(this.job(), mapping,
                                                       this.connection(), this.client());
        HugeGraphLoader loader = Mockito.mock(HugeGraphLoader.class);
        Mockito.when(loader.context()).thenReturn(Mockito.mock(LoadContext.class, Mockito.RETURNS_DEEP_STUBS));
        task.setLoader(loader);
        this.taskService.stubReconnect(true);
        ExecutorService callbacks = Executors.newSingleThreadExecutor();
        this.taskService.afterTaskSnapshot(() -> {
            try {
                callbacks.submit(() -> {
                    task.run();
                    this.executor.complete(task);
                }).get(5, TimeUnit.SECONDS);
            } catch (Exception e) {
                throw new AssertionError(e);
            }
        });
        CountDownLatch certified = new CountDownLatch(1);
        CountDownLatch delete = new CountDownLatch(1);
        this.taskService.afterStopCertificate(() -> {
            certified.countDown();
            try {
                Assert.assertTrue(delete.await(5, TimeUnit.SECONDS));
            } catch (InterruptedException e) {
                throw new AssertionError(e);
            }
        });
        ExecutorService requests = Executors.newFixedThreadPool(2);
        try {
            Future<?> deleting = requests.submit(() -> this.jobService.deleteJob(task.getJobId()));
            Assert.assertTrue(certified.await(5, TimeUnit.SECONDS));
            CountDownLatch retryEntered = new CountDownLatch(1);
            Future<LoadTask> retry = requests.submit(() -> {
                retryEntered.countDown();
                return this.taskService.retry(task.getId(), "current-session-token");
            });
            Assert.assertTrue(retryEntered.await(5, TimeUnit.SECONDS));
            try {
                retry.get(300, TimeUnit.MILLISECONDS);
                Assert.fail("retry crossed the completed-cleanup deletion reservation");
            } catch (TimeoutException expected) {
                // Deletion owns the task identity through its transaction.
            }
            delete.countDown();
            deleting.get(5, TimeUnit.SECONDS);
            Throwable rejected = Assert.assertThrows(
                    java.util.concurrent.ExecutionException.class, () -> retry.get(5, TimeUnit.SECONDS));
            Assert.assertTrue(rejected.getCause() instanceof RuntimeException);
            Assert.assertEquals(1, this.executor.executions());
            Assert.assertEquals(0, this.count("job_manager"));
            Assert.assertEquals(0, this.count("load_task"));
        } finally {
            delete.countDown();
            requests.shutdownNow();
            callbacks.shutdownNow();
            Assert.assertTrue(requests.awaitTermination(5, TimeUnit.SECONDS));
            Assert.assertTrue(callbacks.awaitTermination(5, TimeUnit.SECONDS));
        }
    }

    @Test
    public void testNativeResetFailureCannotCertifyDeletionAfterLoadFailure() throws Exception {
        FileMapping mapping = this.mapping();
        mapping.setPath(UPLOAD_ROOT + "/native-delete-" + UUID.randomUUID() + "/people.csv");
        LoadTask task = this.jobService.createIngestTask(this.job(), mapping,
                                                       this.connection(), this.client());
        ExecutorService callback = Executors.newSingleThreadExecutor();
        try (NativeCleanupTestSupport nativeCleanup = new NativeCleanupTestSupport(
                task, this.nativeFolder.newFile("mode-reset.json").toPath(), true, LoadStatus.RUNNING)) {
            this.taskService.afterTaskSnapshot(() -> {
                try {
                    callback.submit(() -> {
                        task.run();
                        this.executor.complete(task);
                    }).get(5, TimeUnit.SECONDS);
                } catch (Exception e) {
                    throw new AssertionError(e);
                }
            });

            Assert.assertThrows(RuntimeException.class, () -> this.jobService.deleteJob(task.getJobId()));

            this.assertTableCounts(1, 1, 1);
            Assert.assertEquals(LoadStatus.FAILED, this.taskService.get(task.getId()).getStatus());
            Assert.assertTrue(task.isCleanupFailed());
            Assert.assertNotSame(nativeCleanup.original, nativeCleanup.shutdownFailure.get());
            Assert.assertEquals("LOADING", nativeCleanup.mode());
            nativeCleanup.assertResourcesClosed();
            try (MockedConstruction<HugeGraphLoader> replacements = Mockito.mockConstruction(HugeGraphLoader.class)) {
                Assert.assertThrows(RuntimeException.class,
                                    () -> this.taskService.retry(task.getId(), "current-session-token"));
                Assert.assertThrows(RuntimeException.class,
                                    () -> this.taskService.resume(task.getId(), "current-session-token"));
                Assert.assertTrue(replacements.constructed().isEmpty());
                Assert.assertSame(nativeCleanup.loader, task.getLoader());
                Assert.assertEquals(1, this.executor.executions());
            }
        } finally {
            callback.shutdownNow();
            Assert.assertTrue(callback.awaitTermination(5, TimeUnit.SECONDS));
        }
    }

    @Test(timeout = 15000)
    public void testDeletionReservationSurvivesOuterTransactionUntilCommit() throws Exception {
        this.reserveUntilOuterCompletion(false);
    }

    @Test(timeout = 15000)
    public void testDeletionRollbackRetainsRuntimeAndReleasesReservation() throws Exception {
        this.reserveUntilOuterCompletion(true);
    }

    @Test(timeout = 15000)
    public void testIngestDeleteReservationBlocksFreshRetryUntilOuterCommit() throws Exception {
        this.reserveUntilOuterCompletion(false, true);
    }

    private void reserveUntilOuterCompletion(boolean rollback) throws Exception {
        this.reserveUntilOuterCompletion(rollback, false);
    }

    private void reserveUntilOuterCompletion(boolean rollback, boolean endpoint) throws Exception {
        FileMapping mapping = this.mapping();
        mapping.setPath(UPLOAD_ROOT + "/outer-delete-" + UUID.randomUUID() + "/people.csv");
        LoadTask task = this.jobService.createIngestTask(this.job(), mapping,
                                                       this.connection(), this.client());
        HugeGraphLoader loader = Mockito.mock(HugeGraphLoader.class);
        Mockito.when(loader.context()).thenReturn(Mockito.mock(LoadContext.class, Mockito.RETURNS_DEEP_STUBS));
        task.setLoader(loader);
        task.run();
        this.executor.complete(task);
        this.taskService.stubReconnect(true);
        CountDownLatch deleted = new CountDownLatch(1);
        CountDownLatch complete = new CountDownLatch(1);
        CountDownLatch restartRead = new CountDownLatch(1);
        ExecutorService requests = Executors.newFixedThreadPool(2);
        try {
            Future<?> deleting = requests.submit(() -> new TransactionTemplate(this.transactionManager)
                    .execute(status -> {
                        if (endpoint) {
                            try {
                                this.ingestEndpoint().perform(delete(org.apache.hugegraph.common.Constant.API_VERSION +
                                                                     "ingest/jobs/" + task.getId()))
                                                     .andExpect(status().isOk());
                            } catch (Exception e) {
                                throw new AssertionError(e);
                            }
                        } else {
                            this.jobService.deleteJob(task.getJobId());
                        }
                        deleted.countDown();
                        try {
                            Assert.assertTrue(complete.await(5, TimeUnit.SECONDS));
                        } catch (InterruptedException e) {
                            throw new AssertionError(e);
                        }
                        if (rollback) {
                            status.setRollbackOnly();
                        }
                        return null;
                    }));
            Assert.assertTrue(deleted.await(5, TimeUnit.SECONDS));
            // remove() now legitimately reads the task as well. Observe only
            // the fresh restart request after deletion has returned.
            this.taskService.beforeRestartRead(restartRead::countDown);
            Assert.assertSame(task, this.taskService.retainedTask(task.getId()));
            CountDownLatch retryEntered = new CountDownLatch(1);
            Future<LoadTask> retry = requests.submit(() -> {
                retryEntered.countDown();
                return this.taskService.retry(task.getId(), "current-session-token");
            });
            Assert.assertTrue(retryEntered.await(5, TimeUnit.SECONDS));
            Assert.assertFalse("restart read bypassed transaction reservation",
                               restartRead.await(300, TimeUnit.MILLISECONDS));
            complete.countDown();
            deleting.get(5, TimeUnit.SECONDS);
            if (rollback) {
                Assert.assertEquals(LoadStatus.RUNNING, retry.get(5, TimeUnit.SECONDS).getStatus());
                this.assertTableCounts(1, 1, 1);
                Assert.assertEquals(2, this.executor.executions());
            } else {
                Assert.assertThrows(java.util.concurrent.ExecutionException.class,
                                    () -> retry.get(5, TimeUnit.SECONDS));
                Assert.assertEquals(0, this.count("load_task"));
                Assert.assertEquals(endpoint ? 1 : 0, this.count("job_manager"));
                Assert.assertEquals(1, this.executor.executions());
            }
            Assert.assertTrue(restartRead.await(5, TimeUnit.SECONDS));
        } finally {
            complete.countDown();
            requests.shutdownNow();
            Assert.assertTrue(requests.awaitTermination(5, TimeUnit.SECONDS));
        }
    }

    @Test
    public void testIngestDeleteEndpointStopsActiveTaskBeforeRemovingRow() throws Exception {
        LoadTask task = this.jobService.createIngestTask(this.job(), this.mapping(),
                                                       this.connection(), this.client());
        HugeGraphLoader loader = this.stopOnNativeSignal(task);

        this.ingestEndpoint().perform(delete(org.apache.hugegraph.common.Constant.API_VERSION +
                                             "ingest/jobs/" + task.getId()))
                             .andExpect(status().isOk());

        Mockito.verify(loader).shutdown();
        Assert.assertTrue(task.isFinished());
        Assert.assertEquals(LoadStatus.STOPPED, task.getStatus());
        Assert.assertEquals(0, this.count("load_task"));
        Assert.assertNull(this.taskService.retainedTask(task.getId()));
    }

    @Test
    public void testTaskPageDeletionStopsActiveChildAndCleansMetadata() throws Exception {
        FileMapping mapping = this.mapping();
        mapping.setPath(UPLOAD_ROOT + "/legacy-delete-" + UUID.randomUUID() + "/people.csv");
        LoadTask task = this.jobService.createIngestTask(this.job(), mapping,
                                                       this.connection(), this.client());
        HugeGraphLoader loader = this.stopOnNativeSignal(task);
        this.ingestEndpoint().perform(delete(org.apache.hugegraph.common.Constant.API_VERSION +
                                             "ingest/tasks/" + task.getJobId()))
                             .andExpect(status().isOk());
        this.assertTableCounts(0, 0, 0);
        Assert.assertNull(this.taskService.retainedTask(task.getId()));
        Mockito.verify(loader).shutdown();
    }

    @Test
    public void testIngestDeleteEndpointRetainsNativeCleanupFailure() throws Exception {
        LoadTask task = this.jobService.createIngestTask(this.job(), this.mapping(),
                                                       this.connection(), this.client());
        try (NativeCleanupTestSupport nativeCleanup = new NativeCleanupTestSupport(
                task, this.nativeFolder.newFile("endpoint-reset.json").toPath(), true, LoadStatus.RUNNING)) {
            task.run();
            this.executor.complete(task);

            Assert.assertThrows(Exception.class, () -> this.ingestEndpoint().perform(
                    delete(org.apache.hugegraph.common.Constant.API_VERSION + "ingest/jobs/" + task.getId())));

            this.assertTableCounts(1, 1, 1);
            Assert.assertSame(task, this.taskService.retainedTask(task.getId()));
            Assert.assertTrue(task.isCleanupFailed());
            Assert.assertEquals("LOADING", nativeCleanup.mode());
            nativeCleanup.assertResourcesClosed();
        }
    }

    @Test
    public void testActiveStopDeletionFailureRollsBackAndKeepsRuntimeForDeletionRetry() {
        LoadTask task = this.jobService.createIngestTask(this.job(), this.mapping(),
                                                       this.connection(), this.client());
        HugeGraphLoader loader = this.stopOnNativeSignal(task);
        // Fail the later job-row DELETE after native stop and task removal,
        // using real H2 referential integrity rather than a mocked mapper.
        this.jdbc.execute("CREATE TABLE delete_guard (job_id INT REFERENCES job_manager(id))");
        try {
            this.jdbc.update("INSERT INTO delete_guard VALUES (?)", task.getJobId());
            Assert.assertThrows(RuntimeException.class, () -> this.jobService.deleteJob(task.getJobId()));
        } finally {
            this.jdbc.execute("DROP TABLE delete_guard");
        }

        this.assertTableCounts(1, 1, 1);
        // The final callback commits before the short deletion transaction.
        // A failed DELETE rolls back metadata removal, not that completed callback.
        Assert.assertEquals(LoadStatus.STOPPED, this.taskService.get(task.getId()).getStatus());
        Assert.assertSame(task, this.taskService.retainedTask(task.getId()));
        Assert.assertEquals(LoadStatus.STOPPED, task.getStatus());
        Assert.assertTrue(task.isFinished());
        Mockito.verify(loader).shutdown();
        // Periodic progress skips terminal runtimes; do not claim automatic
        // DB reconciliation. A later deletion can reuse the real certificate.
        this.jobService.deleteJob(task.getJobId());
        Assert.assertEquals(0, this.count("load_task"));
        Assert.assertEquals(0, this.count("job_manager"));
        Assert.assertNull(this.taskService.retainedTask(task.getId()));
        Mockito.verify(loader).shutdown();
    }

    @Test
    public void testPublicStopRecoversRunningRowAfterDeletionRollback() throws Exception {
        this.assertPublicStopAfterDeletionRollback(LoadStatus.RUNNING);
    }

    @Test
    public void testPublicStopRecoversPausedRowAfterDeletionRollback() throws Exception {
        this.assertPublicStopAfterDeletionRollback(LoadStatus.PAUSED);
    }

    @Test
    public void testRecoveredStopRetainsRuntimeOnOuterRollback() throws Exception {
        this.assertPublicStopAfterDeletionRollback(LoadStatus.RUNNING, true);
    }

    private void assertPublicStopAfterDeletionRollback(LoadStatus persisted) throws Exception {
        this.assertPublicStopAfterDeletionRollback(persisted, false);
    }

    private void assertPublicStopAfterDeletionRollback(LoadStatus persisted, boolean rollback) throws Exception {
        LoadTask task = this.jobService.createIngestTask(this.job(), this.mapping(),
                                                       this.connection(), this.client());
        HugeGraphLoader loader = this.stopOnNativeSignal(task);
        this.jdbc.execute("CREATE TABLE stop_recovery_guard (job_id INT REFERENCES job_manager(id))");
        try {
            this.jdbc.update("INSERT INTO stop_recovery_guard VALUES (?)", task.getJobId());
            Assert.assertThrows(RuntimeException.class, () -> this.jobService.deleteJob(task.getJobId()));
        } finally {
            this.jdbc.execute("DROP TABLE stop_recovery_guard");
        }
        this.jdbc.update("UPDATE load_task SET load_status = ? WHERE id = ?", persisted.getValue(), task.getId());
        Assert.assertEquals(persisted, this.taskService.get(task.getId()).getStatus());
        Assert.assertSame(task, this.taskService.retainedTask(task.getId()));
        Assert.assertTrue(task.isFinished());
        Assert.assertEquals(LoadStatus.STOPPED, task.getStatus());

        task.setCleanupFailed(true);
        Assert.assertThrows(RuntimeException.class, () -> this.taskService.stop(task.getId()));
        Assert.assertEquals(persisted, this.taskService.get(task.getId()).getStatus());
        Assert.assertSame(task, this.taskService.retainedTask(task.getId()));
        task.setCleanupFailed(false);
        task.setFinished(false);
        Assert.assertThrows(RuntimeException.class, () -> this.taskService.stop(task.getId()));
        Assert.assertEquals(persisted, this.taskService.get(task.getId()).getStatus());
        task.setFinished(true);

        if (rollback) {
            new TransactionTemplate(this.transactionManager).execute(transaction -> {
                this.taskService.stop(task.getId());
                Assert.assertEquals(LoadStatus.STOPPED, this.taskService.get(task.getId()).getStatus());
                Assert.assertSame(task, this.taskService.retainedTask(task.getId()));
                transaction.setRollbackOnly();
                return null;
            });
            Assert.assertEquals(persisted, this.taskService.get(task.getId()).getStatus());
            Assert.assertSame(task, this.taskService.retainedTask(task.getId()));
        }

        String endpoint = org.apache.hugegraph.common.Constant.API_VERSION +
                          "graphspaces/DEFAULT/graphs/hugegraph/job-manager/" + task.getJobId() + "/load-tasks/stop";
        this.loadTaskEndpoint().perform(org.springframework.test.web.servlet.request.MockMvcRequestBuilders
                                          .post(endpoint)
                                          .param("task_id", task.getId().toString()))
                               .andExpect(status().isOk());
        Assert.assertEquals(LoadStatus.STOPPED, this.taskService.get(task.getId()).getStatus());
        Assert.assertNull(this.taskService.retainedTask(task.getId()));
        Mockito.verify(loader).shutdown();
        Assert.assertThrows(Exception.class, () -> this.loadTaskEndpoint().perform(
                org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post(endpoint)
                   .param("task_id", task.getId().toString())));
        this.taskService.stubReconnect(true);
        int dispatched = this.executor.executions();
        this.taskService.retry(task.getId(), "fixture-current-token");
        Assert.assertEquals(dispatched + 1, this.executor.executions());
        Assert.assertEquals(LoadStatus.RUNNING, this.taskService.get(task.getId()).getStatus());
        Mockito.verify(loader).shutdown();
    }

    private MockMvc loadTaskEndpoint() {
        return this.loadTaskEndpoint(() -> {});
    }

    private MockMvc loadTaskEndpoint(Runnable onAuthorization) {
        org.apache.hugegraph.controller.load.LoadTaskController controller =
                new org.apache.hugegraph.controller.load.LoadTaskController(this.taskService) {
                    @Override
                    protected HugeClient requireGraphSpaceWrite(String graphSpace) {
                        onAuthorization.run();
                        return null;
                    }

                    @Override
                    protected HugeClient authClient(String graphSpace, String graph) {
                        return IngestTransactionIntegrationTest.this.client();
                    }
                };
        ReflectionTestUtils.setField(controller, "jobService", this.jobService);
        ReflectionTestUtils.setField(controller, "fmService", this.mappingService);
        ReflectionTestUtils.setField(controller, "config", this.config);
        Mockito.when(this.config.get(HubbleOptions.PD_ENABLED)).thenReturn(true);
        return MockMvcBuilders.standaloneSetup(controller).build();
    }

    private JobManager saveLegacyJob() {
        JobManager job = this.job();
        job.setJobStatus(JobStatus.SETTING);
        this.jobService.save(job);
        return job;
    }

    private String legacyTaskPath(int jobId) {
        return Constant.API_VERSION + "graphspaces/DEFAULT/graphs/hugegraph/job-manager/" +
               jobId + "/load-tasks";
    }

    private FileMapping persistedNativeMapping(int jobId, String name, Path source) {
        FileMapping mapping = this.mapping();
        mapping.setJobId(jobId);
        mapping.setName(name);
        mapping.setPath(source.toString());
        VertexMapping vertex = new VertexMapping(Collections.singletonList("name"));
        vertex.setId("fixture-person");
        vertex.setLabel("person");
        vertex.setNullValues(new NullValues(Collections.emptySet(), Collections.emptySet()));
        mapping.setVertexMappings(Collections.singleton(vertex));
        Mockito.when(this.vertexLabelService.get(Mockito.eq("person"), Mockito.any(HugeClient.class)))
               .thenReturn(VertexLabelEntity.builder().name("person").idStrategy(IdStrategy.CUSTOMIZE_STRING).build());
        this.mappingService.save(mapping);
        return mapping;
    }

    private Path temporaryMappingArtifactRoot() throws Exception {
        Path root = this.nativeFolder.newFolder().toPath().toRealPath();
        Mockito.when(this.config.get(HubbleOptions.UPLOAD_FILE_LOCATION)).thenReturn(root.toString());
        return root.resolve("load-task-mappings");
    }

    @Test
    public void testRejectedDispatchNativeCleanupFailureRetainsRowsAndBlocksReplacement() throws Exception {
        this.executor.reject(true);
        AtomicReference<LoadTask> created = new AtomicReference<>();
        AtomicReference<NativeCleanupTestSupport> boundary =
                new AtomicReference<>();
        try {
            new TransactionTemplate(this.transactionManager).execute(status -> {
                LoadTask task = this.jobService.createIngestTask(this.job(), this.mapping(),
                                                               this.connection(), this.client());
                created.set(task);
                try {
                    NativeCleanupTestSupport nativeCleanup = new NativeCleanupTestSupport(
                            task, this.nativeFolder.newFile("dispatch-reset.json").toPath(), true, LoadStatus.RUNNING);
                    boundary.set(nativeCleanup);
                    nativeCleanup.loader.context().failLoading(nativeCleanup.original);
                } catch (Exception e) {
                    throw new AssertionError(e);
                }
                return null;
            });
            LoadTask task = created.get();
            NativeCleanupTestSupport nativeCleanup = boundary.get();
            Assert.assertTrue(task.isFinished());
            Assert.assertTrue(task.isCleanupFailed());
            Assert.assertEquals(LoadStatus.FAILED, task.getStatus());
            Assert.assertSame(task, this.taskService.retainedTask(task.getId()));
            this.assertTableCounts(1, 1, 1);
            Assert.assertEquals(LoadStatus.FAILED, this.taskService.get(task.getId()).getStatus());
            Assert.assertEquals("LOADING", nativeCleanup.mode());
            nativeCleanup.assertResourcesClosed();
            try (MockedConstruction<HugeGraphLoader> replacements = Mockito.mockConstruction(HugeGraphLoader.class)) {
                Assert.assertThrows(RuntimeException.class, () -> this.taskService.retry(task.getId(),
                        "current-token"));
                Assert.assertThrows(RuntimeException.class, () -> this.taskService.resume(task.getId(),
                        "current-token"));
                Assert.assertThrows(RuntimeException.class, () -> this.taskService.remove(task.getId()));
                Assert.assertTrue(replacements.constructed().isEmpty());
                this.assertTableCounts(1, 1, 1);
                Assert.assertEquals(1, this.executor.executions());
            }
        } finally {
            if (boundary.get() != null) {
                boundary.get().close();
            }
        }
    }

    @Test
    @DirtiesContext
    public void testWorkerShutdownFailurePersistsUnconfirmedCleanup() throws Exception {
        LoadTask task = this.jobService.createIngestTask(this.job(), this.mapping(),
                                                       this.connection(), this.client());
        try (NativeCleanupTestSupport cleanup = new NativeCleanupTestSupport(
                task, this.nativeFolder.newFile("worker-mode-reset.json").toPath(), true, LoadStatus.RUNNING)) {
            task.run();
            this.executor.complete(task);
            Assert.assertTrue(task.isCleanupFailed());
            Assert.assertEquals("LOADING", cleanup.mode());
            cleanup.assertResourcesClosed();

            this.assertFreshServiceBlocksUnconfirmedCleanup(task.getId());
            Assert.assertEquals(1, this.executor.executions());
            this.assertTableCounts(1, 1, 1);
        }
    }

    @Test
    @DirtiesContext
    public void testPauseAndStopPersistUnconfirmedCleanupBeforeCallback() {
        for (boolean pause : new boolean[]{true, false}) {
            JobManager job = this.job();
            job.setJobName(pause ? "pause-cleanup" : "stop-cleanup");
            LoadTask task = this.jobService.createIngestTask(job, this.mapping(), this.connection(), this.client());
            HugeGraphLoader loader = Mockito.mock(HugeGraphLoader.class);
            LoadContext context = Mockito.mock(LoadContext.class, Mockito.RETURNS_DEEP_STUBS);
            Mockito.when(loader.context()).thenReturn(context);
            Mockito.when(context.stopped()).thenReturn(true);
            Mockito.doThrow(new IllegalStateException("fixture shutdown failed")).when(loader).shutdown();
            Mockito.doAnswer(invocation -> {
                task.run();
                return null;
            }).when(context).stopLoading();
            task.setLoader(loader);
            try {
                if (pause) {
                    this.taskService.pause(task.getId());
                } else {
                    this.taskService.stop(task.getId());
                }
                Assert.assertTrue(task.isCleanupFailed());
                this.assertFreshServiceBlocksUnconfirmedCleanup(task.getId());
            } finally {
                this.executor.complete(task);
            }
        }
    }

    private void assertFreshServiceBlocksUnconfirmedCleanup(int taskId) {
        LoadTaskService fresh = new LoadTaskService();
        this.applicationContext.getAutowireCapableBeanFactory().autowireBean(fresh);
        LoadTask task = fresh.get(taskId);
        Assert.assertEquals(LoadStatus.FAILED, task.getStatus());
        Assert.assertEquals(Boolean.FALSE, task.getDispatchRetryable());
        Assert.assertEquals(Boolean.TRUE, task.getDispatchCleanupUnconfirmed());
        String message = "Task cleanup is incomplete";
        Assert.assertThrows(ExternalException.class, () -> fresh.retry(taskId, "fixture-current-token"),
                            e -> Assert.assertTrue(e.getMessage().startsWith(message)));
        Assert.assertThrows(ExternalException.class, () -> fresh.resume(taskId, "fixture-current-token"),
                            e -> Assert.assertTrue(e.getMessage().startsWith(message)));
        Assert.assertThrows(ExternalException.class, () -> fresh.remove(taskId),
                            e -> Assert.assertTrue(e.getMessage().startsWith(message)));
    }

    @Test
    public void testMissingTaskDeletionKeepsExistingContracts() throws Exception {
        this.ingestEndpoint().perform(delete(org.apache.hugegraph.common.Constant.API_VERSION + "ingest/jobs/-1"))
                             .andExpect(status().isOk())
                             .andExpect(org.springframework.test.web.servlet.result.MockMvcResultMatchers
                                                           .jsonPath("$.status").value(404));
        Assert.assertThrows(org.apache.hugegraph.exception.InternalException.class,
                            () -> this.taskService.remove(-1));
        this.assertTableCounts(0, 0, 0);
    }

    private HugeGraphLoader stopOnNativeSignal(LoadTask task) {
        HugeGraphLoader loader = Mockito.mock(HugeGraphLoader.class);
        LoadContext context = Mockito.mock(LoadContext.class, Mockito.RETURNS_DEEP_STUBS);
        Mockito.when(loader.context()).thenReturn(context);
        Mockito.doAnswer(invocation -> {
            task.run();
            this.executor.complete(task);
            return null;
        }).when(context).stopLoading();
        task.setLoader(loader);
        return loader;
    }

    private MockMvc ingestEndpoint() {
        IngestController controller = new IngestController() {
            @Override
            protected HugeClient requireGraphSpaceWrite(String graphSpace) {
                // Only authentication is isolated: routing, controller, Spring
                // service proxy, transaction and MyBatis persistence are real.
                return null;
            }
        };
        ReflectionTestUtils.setField(controller, "loadTaskService", this.taskService);
        ReflectionTestUtils.setField(controller, "jobManagerService", this.jobService);
        return MockMvcBuilders.standaloneSetup(controller).build();
    }

    private JobManager job() {
        Date now = new Date();
        return JobManager.builder()
                         .graphSpace("DEFAULT")
                         .graph("hugegraph")
                         .jobName("tx-job")
                         .jobStatus(JobStatus.LOADING)
                         .createTime(now)
                         .updateTime(now)
                         .build();
    }

    private FileMapping mapping() {
        FileMapping mapping = new FileMapping();
        mapping.setGraphSpace("DEFAULT");
        mapping.setGraph("hugegraph");
        mapping.setName("people.csv");
        mapping.setPath("/tmp/people.csv");
        mapping.setTotalLines(1L);
        mapping.setTotalSize(8L);
        mapping.setFileStatus(FileMappingStatus.COMPLETED);
        mapping.setFileSetting(FileSetting.builder()
                                          .columnNames(Collections.singletonList("name"))
                                          .format("CSV")
                                          .delimiter(",")
                                          .charset("UTF-8")
                                          .dateFormat("yyyy-MM-dd HH:mm:ss")
                                          .timeZone("GMT+8")
                                          .skippedLine("(^#|^//).*")
                                          .listFormat(new ListFormat())
                                          .build());
        mapping.setVertexMappings(Collections.emptySet());
        mapping.setEdgeMappings(Collections.emptySet());
        mapping.setLoadParameter(new LoadParameter());
        mapping.setCreateTime(new Date());
        mapping.setUpdateTime(new Date());
        return mapping;
    }

    private FileMapping persistedMapping(int jobId, String name) {
        FileMapping mapping = this.mapping();
        mapping.setJobId(jobId);
        mapping.setName(name);
        mapping.setPath(UPLOAD_ROOT + "/" + name + "/" + name);
        this.mappingService.save(mapping);
        return mapping;
    }

    private void runConcurrently(Runnable first, Runnable second)
            throws Exception {
        ExecutorService pool = Executors.newFixedThreadPool(2);
        CountDownLatch ready = new CountDownLatch(2);
        CountDownLatch start = new CountDownLatch(1);
        try {
            Future<?> firstFuture = pool.submit(
                    () -> runAfterSignal(first, ready, start));
            Future<?> secondFuture = pool.submit(
                    () -> runAfterSignal(second, ready, start));
            Assert.assertTrue(ready.await(5L, TimeUnit.SECONDS));
            start.countDown();
            firstFuture.get(10L, TimeUnit.SECONDS);
            secondFuture.get(10L, TimeUnit.SECONDS);
        } finally {
            pool.shutdownNow();
        }
    }

    private static void runAfterSignal(Runnable action, CountDownLatch ready,
                                       CountDownLatch start) {
        ready.countDown();
        try {
            if (!start.await(5L, TimeUnit.SECONDS)) {
                throw new IllegalStateException("Concurrent test start timed out");
            }
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new IllegalStateException("Concurrent test interrupted", e);
        }
        action.run();
    }

    private GraphConnection connection() {
        GraphConnection connection = new GraphConnection();
        connection.setGraphSpace("DEFAULT");
        connection.setGraph("hugegraph");
        return connection;
    }

    private HugeClient client() {
        return Mockito.mock(HugeClient.class);
    }

    private void cleanup() {
        JdbcTemplate template = this.jdbc == null ?
                                new JdbcTemplate(this.dataSource) : this.jdbc;
        template.update("DELETE FROM load_task");
        template.update("DELETE FROM file_mapping");
        template.update("DELETE FROM job_manager");
    }

    private void assertTableCounts(int jobs, int mappings, int tasks) {
        Assert.assertEquals(jobs, this.count("job_manager"));
        Assert.assertEquals(mappings, this.count("file_mapping"));
        Assert.assertEquals(tasks, this.count("load_task"));
    }

    private int count(String table) {
        return this.jdbc.queryForObject("SELECT COUNT(*) FROM " + table,
                                        Integer.class);
    }

    public static final class LegacyDispatchCrashProcess {

        private static final int CRASH_EXIT_CODE = 23;

        public static void main(String[] args) throws Exception {
            boolean producer = "admit".equals(args[0]);
            boolean restricted = "restricted".equals(args[0]);
            Path storage = Path.of(args[1]).toRealPath();
            String configuredUrl = Files.readAllLines(Path.of("src/main/resources/application.properties")).stream()
                                        .filter(line -> line.startsWith("spring.datasource.url="))
                                        .findFirst().orElseThrow();
            String fileUrl = "jdbc:h2:file:" + storage.resolve("fixture");
            String url = restricted ? fileUrl :
                         fileUrl + configuredUrl.substring(configuredUrl.indexOf(';')) + ";WRITE_DELAY=60000";
            if ("probe".equals(args[0])) {
                SQLException locked = (SQLException) Assert.assertThrows(SQLException.class, () -> {
                    try (Connection ignored = DriverManager.getConnection(url + ";IFEXISTS=TRUE", "sa", "")) {
                        Assert.fail("A second JVM opened the producer's database");
                    }
                });
                Assert.assertEquals(ErrorCode.DATABASE_ALREADY_OPEN_1, locked.getErrorCode());
                return;
            }
            String[] properties = IngestTransactionIntegrationTest.class
                                  .getAnnotation(SpringBootTest.class).properties();
            try (ConfigurableApplicationContext context = new SpringApplicationBuilder(TestConfiguration.class)
                    .initializers(application -> {
                        application.getBeanFactory().registerSingleton("vertexLabelService",
                                                                      Mockito.mock(VertexLabelService.class));
                        application.getBeanFactory().registerSingleton("edgeLabelService",
                                                                      Mockito.mock(EdgeLabelService.class));
                    })
                    .web(WebApplicationType.NONE)
                    .properties(properties)
                    .run("--spring.datasource.url=" + url, "--spring.sql.init.mode=" +
                         (producer ? "always" : "never"), "--spring.main.banner-mode=off",
                         "--spring.sql.init.schema-locations=classpath:database/ingest-transaction-schema.sql",
                         "--spring.datasource.username=" + (restricted ? "operator" : "sa"),
                         "--spring.datasource.password=" + (restricted ? "fixture-only" : ""),
                         "--spring.datasource.hikari.connection-init-sql=" +
                         (restricted ? "SELECT 1" : "SET WRITE_DELAY 60000"),
                         "--spring.datasource.hikari.minimum-idle=0",
                         "--spring.datasource.hikari.maximum-pool-size=2")) {
                HugeConfig config = context.getBean(HugeConfig.class);
                Mockito.when(config.get(HubbleOptions.UPLOAD_FILE_LOCATION)).thenReturn(storage.toString());
                DataSource dataSource = context.getBean(DataSource.class);
                JdbcTemplate jdbc = new JdbcTemplate(dataSource);
                TestLoadTaskService tasks = context.getBean(TestLoadTaskService.class);
                RecordingLoadTaskExecutor executor = context.getBean(RecordingLoadTaskExecutor.class);
                if (producer) {
                    jdbc.execute("CREATE USER operator PASSWORD 'fixture-only'");
                    jdbc.execute("GRANT SELECT, UPDATE ON job_manager, load_task TO operator");
                    jdbc.execute("CHECKPOINT SYNC");
                    admitRejectedBatch(context, jdbc, tasks, executor, storage);
                    var pool = dataSource.unwrap(HikariDataSource.class).getHikariPoolMXBean();
                    pool.softEvictConnections();
                    long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5);
                    while (pool.getTotalConnections() > 0 && System.nanoTime() < deadline) {
                        Thread.sleep(25L);
                    }
                    Assert.assertEquals("The producer must hold the file independently of the pool",
                                        0, pool.getTotalConnections());
                    Files.createFile(storage.resolve("pool-empty"));
                    deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(60);
                    while (!Files.exists(storage.resolve("halt")) && System.nanoTime() < deadline) {
                        Thread.sleep(25L);
                    }
                    Assert.assertTrue("The producer did not receive the halt signal",
                                      Files.exists(storage.resolve("halt")));
                    Runtime.getRuntime().halt(CRASH_EXIT_CODE);
                }

                if (restricted) {
                    LoadTask retry = storedTask(jdbc, tasks, "retry.csv");
                    JobManagerService jobs = context.getBean(JobManagerService.class);
                    JobManager job = jobs.get(retry.getJobId());
                    tasks.updateLoadTaskProgress();
                    Assert.assertEquals(LoadStatus.RUNNING, tasks.get(retry.getId()).getStatus());
                    Assert.assertThrows(ExternalException.class,
                                        () -> jobs.changeScheduleStatus(job, JobStatus.SETTING));
                    Assert.assertEquals(JobStatus.LOADING, jobs.get(job.getId()).getJobStatus());
                    Assert.assertEquals(Boolean.TRUE, tasks.get(retry.getId()).getDispatchRetryable());
                    return;
                }

                int id = jdbc.queryForObject("SELECT id FROM load_task WHERE file_name = 'people.csv'",
                                             Integer.class);
                int claimedId = jdbc.queryForObject("SELECT id FROM load_task WHERE file_name = 'claimed.csv'",
                                                    Integer.class);
                Assert.assertEquals(LoadStatus.RUNNING, tasks.get(id).getStatus());
                Assert.assertNull(tasks.retainedTask(id));
                Assert.assertEquals(0, executor.executions());
                Assert.assertThrows(ExternalException.class, () -> tasks.stop(id));
                Assert.assertThrows(ExternalException.class, () -> tasks.pause(id));
                Assert.assertEquals(LoadStatus.RUNNING, tasks.get(id).getStatus());
                for (String name : List.of("retry", "resume", "revoked", "old_proof")) {
                    jdbc.execute("ALTER TABLE load_task DROP CONSTRAINT crash_reject_" + name);
                }
                LoadTask retry = storedTask(jdbc, tasks, "retry.csv");
                LoadTask resume = storedTask(jdbc, tasks, "resume.csv");
                LoadTask revoked = storedTask(jdbc, tasks, "revoked.csv");
                Assert.assertEquals(LoadStatus.RUNNING, retry.getStatus());
                Assert.assertEquals(LoadStatus.RUNNING, resume.getStatus());
                assertRecoverySkipsBusyTask(tasks, id, List.of(retry.getId(), resume.getId(), revoked.getId()));
                tasks.updateLoadTaskProgress();
                LoadTask recovered = tasks.get(id);
                Assert.assertEquals("A fresh process must reconcile the rejected dispatch",
                                    LoadStatus.FAILED, recovered.getStatus());
                Assert.assertEquals(Boolean.TRUE, recovered.getDispatchCleanupUnconfirmed());
                Assert.assertEquals(Boolean.FALSE, recovered.getDispatchRetryable());
                Assert.assertNull(recovered.getQueuedDispatchOwner());
                Assert.assertThrows(ExternalException.class, () -> tasks.retry(id, "fixture-token"));
                Assert.assertThrows(ExternalException.class, () -> tasks.remove(id));
                LoadTask claimed = tasks.get(claimedId);
                Assert.assertEquals(LoadStatus.RUNNING, claimed.getStatus());
                Assert.assertEquals(Boolean.FALSE, claimed.getDispatchCleanupUnconfirmed());
                Assert.assertNull(claimed.getQueuedDispatchOwner());
                JobManagerService jobs = context.getBean(JobManagerService.class);
                Assert.assertEquals(JobStatus.LOADING, jobs.get(recovered.getJobId()).getJobStatus());
                retry = tasks.get(retry.getId());
                resume = tasks.get(resume.getId());
                revoked = tasks.get(revoked.getId());
                Assert.assertEquals(LoadStatus.FAILED, retry.getStatus());
                Assert.assertEquals(Boolean.FALSE, retry.getDispatchCleanupUnconfirmed());
                Assert.assertEquals(Boolean.TRUE, retry.getDispatchRetryable());
                Assert.assertEquals(JobStatus.FAILED, jobs.get(retry.getJobId()).getJobStatus());
                Assert.assertEquals(LoadStatus.PAUSED, resume.getStatus());
                Assert.assertEquals(Boolean.FALSE, resume.getDispatchCleanupUnconfirmed());
                Assert.assertEquals(JobStatus.LOADING, jobs.get(resume.getJobId()).getJobStatus());
                Assert.assertEquals(LoadStatus.FAILED, revoked.getStatus());
                Assert.assertEquals(Boolean.FALSE, revoked.getDispatchRetryable());
                Assert.assertEquals(Boolean.FALSE, revoked.getDispatchCleanupUnconfirmed());
                tasks.remove(revoked.getId());
                Assert.assertNull(tasks.get(revoked.getId()));
                LoadTask oldProof = storedTask(jdbc, tasks, "old_proof.csv");
                Assert.assertEquals(LoadStatus.FAILED, oldProof.getStatus());
                Assert.assertEquals(Boolean.FALSE, oldProof.getDispatchRetryable());
                Assert.assertEquals(Boolean.TRUE, oldProof.getDispatchCleanupUnconfirmed());
                Assert.assertThrows(ExternalException.class, () -> tasks.retry(oldProof.getId(), "fixture-token"));
                Assert.assertEquals(0, executor.executions());

                IngestTransactionIntegrationTest fixture = new IngestTransactionIntegrationTest();
                fixture.taskService = tasks;
                fixture.jobService = jobs;
                fixture.config = config;
                MockMvc mvc = fixture.loadTaskEndpoint();
                try (MockedConstruction<HugeGraphLoader> ignored = Mockito.mockConstruction(HugeGraphLoader.class)) {
                    mvc.perform(post(fixture.legacyTaskPath(retry.getJobId()) + "/retry")
                               .param("task_id", retry.getId().toString())
                               .sessionAttr(Constant.TOKEN_KEY, "fixture-token")).andExpect(status().isOk());
                    mvc.perform(post(fixture.legacyTaskPath(resume.getJobId()) + "/resume")
                               .param("task_id", resume.getId().toString())
                               .sessionAttr(Constant.TOKEN_KEY, "fixture-token")).andExpect(status().isOk());
                }
                Assert.assertEquals(2, executor.executions());
            }
        }

        private static void assertRecoverySkipsBusyTask(TestLoadTaskService tasks, int id,
                                                        List<Integer> otherIds) throws Exception {
            Striped<?> controls = (Striped<?>) ReflectionTestUtils.getField(tasks, "taskControls");
            Object stripe = controls.get(id);
            int collidingId = id + 1;
            while (controls.get(collidingId) != stripe) {
                collidingId++;
            }
            ExecutorService maintenance = Executors.newSingleThreadExecutor();
            try (LoadTaskService.TaskReservation ignored = tasks.reserveTasks(List.of(collidingId))) {
                maintenance.submit(tasks::updateLoadTaskProgress).get(5, TimeUnit.SECONDS);
                Assert.assertEquals(LoadStatus.RUNNING, tasks.get(id).getStatus());
                Assert.assertTrue("Other task stripes must still reconcile",
                                  otherIds.stream().filter(other -> controls.get(other) != stripe)
                                          .anyMatch(other -> tasks.get(other).getQueuedDispatchOwner() == null));
            } finally {
                maintenance.shutdownNow();
            }
        }

        private static void admitRejectedBatch(ConfigurableApplicationContext context, JdbcTemplate jdbc,
                                               TestLoadTaskService tasks, RecordingLoadTaskExecutor executor,
                                               Path storage) throws Exception {
            IngestTransactionIntegrationTest fixture = new IngestTransactionIntegrationTest();
            JobManagerService jobs = context.getBean(JobManagerService.class);
            FileMappingService mappings = context.getBean(FileMappingService.class);
            JobManager job = fixture.job();
            job.setJobStatus(JobStatus.SETTING);
            jobs.save(job);
            FileMapping mapping = fixture.mapping();
            mapping.setJobId(job.getId());
            mapping.setPath(Files.writeString(storage.resolve("people.csv"), "name\nexample\n").toString());
            mappings.save(mapping);
            FileMapping sibling = fixture.mapping();
            sibling.setName("claimed.csv");
            sibling.setJobId(job.getId());
            sibling.setPath(Files.writeString(storage.resolve("claimed.csv"), "name\nsibling\n").toString());
            mappings.save(sibling);
            jdbc.execute("ALTER TABLE load_task ADD CONSTRAINT crash_reject_failed CHECK (load_status <> " +
                         LoadStatus.FAILED.getValue() + ")");
            executor.rejectAt(1);
            tasks.useNativeStart(true);
            AtomicReference<LoadTask> worker = new AtomicReference<>();
            AtomicInteger claimedCalls = new AtomicInteger();
            try (MockedConstruction<HugeGraphLoader> loaders = Mockito.mockConstruction(HugeGraphLoader.class,
                    (loader, mockContext) -> {
                        if (mockContext.getCount() == 1) {
                            Mockito.doThrow(new IllegalStateException("fixture cleanup failed"))
                                   .when(loader).shutdown();
                        } else if (mockContext.getCount() == 2) {
                            Mockito.when(loader.context())
                                   .thenReturn(Mockito.mock(LoadContext.class, Mockito.RETURNS_DEEP_STUBS));
                            Mockito.when(loader.load()).thenAnswer(invocation -> {
                                Assert.assertNull(tasks.get(worker.get().getId()).getQueuedDispatchOwner());
                                claimedCalls.incrementAndGet();
                                return true;
                            });
                        }
                    })) {
                List<LoadTask> accepted = jobs.startLegacyBatch(fixture.connection(), job.getId(),
                        List.of(mapping.getId(), sibling.getId()), fixture.client());
                Assert.assertEquals(2, loaders.constructed().size());
                Mockito.verify(loaders.constructed().get(0)).shutdown();
                Assert.assertEquals(2, executor.executions());
                LoadTask queued = tasks.get(accepted.get(0).getId());
                Assert.assertEquals(LoadStatus.RUNNING, queued.getStatus());
                Assert.assertNotNull("A failed write must leave the queued owner intact",
                                     queued.getQueuedDispatchOwner());
                Assert.assertEquals(Boolean.FALSE, queued.getDispatchCleanupUnconfirmed());

                worker.set(accepted.get(1));
                Assert.assertNotNull(tasks.get(worker.get().getId()).getQueuedDispatchOwner());
                worker.get().run();
                Assert.assertEquals(1, claimedCalls.get());
                // Simulate termination after native load but before its final status callback.
                Assert.assertEquals(LoadStatus.RUNNING, tasks.get(worker.get().getId()).getStatus());

                jdbc.execute("ALTER TABLE load_task DROP CONSTRAINT crash_reject_failed");
                fixture.vertexLabelService = context.getBean(VertexLabelService.class);
                fixture.mappingService = mappings;
                fixture.jobService = jobs;
                fixture.taskService = tasks;
                fixture.executor = executor;
                admitCleanRejectedAttempt(fixture, jdbc, storage, "retry");
                admitCleanRejectedAttempt(fixture, jdbc, storage, "resume");
                admitCleanRejectedAttempt(fixture, jdbc, storage, "revoked");
                admitCleanRejectedAttempt(fixture, jdbc, storage, "old_proof");
                LoadTask oldProof = storedTask(jdbc, tasks, "old_proof.csv");
                jdbc.update("UPDATE load_task SET queued_dispatch_owner = ? WHERE id = ?",
                            UUID.randomUUID() + ":" + UUID.randomUUID() + ":closed", oldProof.getId());
                jdbc.execute("CHECKPOINT SYNC");
                verifyCleanupProofErrorDoesNotSkipSibling(context, fixture, storage);
            }
        }

        private static void verifyCleanupProofErrorDoesNotSkipSibling(ConfigurableApplicationContext context,
                                                                     IngestTransactionIntegrationTest fixture,
                                                                     Path storage) throws Exception {
            LoadTaskMapper mapper = context.getBean(LoadTaskMapper.class);
            LoadTaskMapper fault = Mockito.mock(LoadTaskMapper.class, org.mockito.AdditionalAnswers.delegatesTo(mapper));
            Mockito.doAnswer(call -> {
                UpdateWrapper<?> update = call.getArgument(1);
                if (update.getParamNameValuePairs().values().stream()
                          .anyMatch(value -> value instanceof String token && token.endsWith(":closed"))) {
                    throw new AssertionError("fixture cleanup proof write interrupted");
                }
                return mapper.update(null, call.getArgument(1));
            }).when(fault).update(Mockito.isNull(), Mockito.any());

            JobManager job = fixture.job();
            job.setJobName("proof-error");
            job.setJobStatus(JobStatus.SETTING);
            fixture.jobService.save(job);
            FileMapping first = fixture.persistedNativeMapping(job.getId(), "proof-error.csv",
                    Files.writeString(storage.resolve("proof-error.csv"), "name\nerror\n"));
            FileMapping second = fixture.persistedNativeMapping(job.getId(), "next.csv",
                    Files.writeString(storage.resolve("next.csv"), "name\nnext\n"));
            Object taskService = org.springframework.test.util.AopTestUtils.getUltimateTargetObject(
                    fixture.taskService);
            int attempts = fixture.executor.executions();
            ReflectionTestUtils.setField(taskService, "mapper", fault);
            try {
                fixture.executor.rejectAt(attempts + 1);
                List<LoadTask> accepted = fixture.jobService.startLegacyBatch(fixture.connection(), job.getId(),
                        List.of(first.getId(), second.getId()), fixture.client());
                Assert.assertEquals(2, accepted.size());
                Assert.assertEquals(attempts + 2, fixture.executor.executions());
                Assert.assertEquals(LoadStatus.FAILED, fixture.taskService.get(accepted.get(0).getId()).getStatus());
                Assert.assertEquals(LoadStatus.RUNNING, fixture.taskService.get(accepted.get(1).getId()).getStatus());
            } finally {
                ReflectionTestUtils.setField(taskService, "mapper", mapper);
            }
        }

        private static LoadTask storedTask(JdbcTemplate jdbc, LoadTaskService tasks, String fileName) {
            int id = jdbc.queryForObject("SELECT id FROM load_task WHERE file_name = ?", Integer.class, fileName);
            return tasks.get(id);
        }

        private static void admitCleanRejectedAttempt(IngestTransactionIntegrationTest fixture, JdbcTemplate jdbc,
                                                      Path storage, String kind) throws Exception {
            TestLoadTaskService tasks = fixture.taskService;
            JobManagerService jobs = fixture.jobService;
            RecordingLoadTaskExecutor executor = fixture.executor;
            boolean resumed = "resume".equals(kind);
            JobManager job = fixture.job();
            job.setJobName(kind);
            job.setJobStatus(JobStatus.SETTING);
            jobs.save(job);
            String name = kind + ".csv";
            FileMapping file = fixture.persistedNativeMapping(job.getId(), name,
                    Files.writeString(storage.resolve(name), "name\nexample\n"));

            executor.rejectAt(resumed ? 0 : executor.executions() + 1);
            LoadTask task = jobs.startLegacyBatch(fixture.connection(), job.getId(),
                                                 List.of(file.getId()), fixture.client()).get(0);
            if (resumed) {
                fixture.stopOnNativeSignal(task);
                tasks.pause(task.getId());
                Assert.assertEquals(LoadStatus.PAUSED, tasks.get(task.getId()).getStatus());
            } else {
                Assert.assertEquals(LoadStatus.FAILED, tasks.get(task.getId()).getStatus());
                Assert.assertEquals(Boolean.TRUE, tasks.get(task.getId()).getDispatchRetryable());
            }

            if ("retry".equals(kind)) {
                assertPreConstructionCheckpointFailureIsRetryable(fixture, task.getId());
            }
            LoadStatus denied = resumed ? LoadStatus.PAUSED : LoadStatus.FAILED;
            executor.onDispatch(pending -> {
                Assert.assertEquals(task.getId(), pending.getId());
                Assert.assertNotNull(tasks.get(pending.getId()).getQueuedDispatchOwner());
                jdbc.execute("ALTER TABLE load_task ADD CONSTRAINT crash_reject_" + kind + " CHECK (id <> " +
                             task.getId() + " OR load_status <> " + denied.getValue() + ")");
            });
            executor.rejectAt(executor.executions() + 1);
            try {
                Assert.assertThrows(org.springframework.core.task.TaskRejectedException.class, () -> {
                    if (resumed) {
                        tasks.resumeLegacyTask(task.getId(), "fixture-token");
                    } else {
                        tasks.retryFailedBatch(task.getId(), "fixture-token");
                    }
                });
            } finally {
                executor.onDispatch(ignored -> {});
            }
            LoadTask pending = tasks.get(task.getId());
            Assert.assertEquals(LoadStatus.RUNNING, pending.getStatus());
            Assert.assertTrue(pending.getQueuedDispatchOwner().endsWith(resumed ? ":paused" : ":closed"));
            if ("revoked".equals(kind)) {
                assertRetryOfFailedRevocationCheckpoints(fixture, jobs, job.getId());
                Assert.assertEquals(Boolean.FALSE, tasks.get(task.getId()).getDispatchRetryable());
            }
        }

        private static void assertRetryOfFailedRevocationCheckpoints(IngestTransactionIntegrationTest fixture,
                                                                      JobManagerService jobs, int jobId)
                throws Exception {
            Object service = org.springframework.test.util.AopTestUtils.getUltimateTargetObject(fixture.taskService);
            Connection original = (Connection) ReflectionTestUtils.getField(service, "dispatchMetadataConnection");
            AtomicInteger checkpoints = new AtomicInteger();
            Connection fault = failFirstCheckpoint(original, checkpoints);
            ReflectionTestUtils.setField(service, "dispatchMetadataConnection", fault);
            try {
                Assert.assertThrows(CompletionException.class,
                                    () -> jobs.changeScheduleStatus(jobs.get(jobId), JobStatus.SETTING));
                Assert.assertEquals(JobStatus.SETTING, jobs.get(jobId).getJobStatus());
                // No retryable rows change now, but the previous failed checkpoint is still pending.
                assertCheckpointWhenCommonPoolIsBusy(jobs, jobId);
                Assert.assertEquals(2, checkpoints.get());
            } finally {
                ReflectionTestUtils.setField(service, "dispatchMetadataConnection", original);
            }
        }

        private static void assertPreConstructionCheckpointFailureIsRetryable(
                IngestTransactionIntegrationTest fixture, int taskId) throws Exception {
            TestLoadTaskService tasks = fixture.taskService;
            Object service = org.springframework.test.util.AopTestUtils.getUltimateTargetObject(tasks);
            Connection original = (Connection) ReflectionTestUtils.getField(service, "dispatchMetadataConnection");
            AtomicInteger checkpoints = new AtomicInteger();
            int executions = fixture.executor.executions();
            ReflectionTestUtils.setField(service, "dispatchMetadataConnection",
                                         failFirstCheckpoint(original, checkpoints));
            try {
                Assert.assertThrows(CompletionException.class, () -> tasks.retryFailedBatch(taskId, "fixture-token"));
                LoadTask saved = tasks.get(taskId);
                Assert.assertEquals(LoadStatus.FAILED, saved.getStatus());
                Assert.assertEquals(Boolean.TRUE, saved.getDispatchRetryable());
                Assert.assertEquals(Boolean.FALSE, saved.getDispatchCleanupUnconfirmed());
                Assert.assertEquals(executions, fixture.executor.executions());
            } finally {
                ReflectionTestUtils.setField(service, "dispatchMetadataConnection", original);
            }
        }

        private static Connection failFirstCheckpoint(Connection original, AtomicInteger checkpoints)
                throws SQLException {
            Connection fault = Mockito.mock(Connection.class, org.mockito.AdditionalAnswers.delegatesTo(original));
            Mockito.doAnswer(call -> {
                Statement statement = original.createStatement();
                Statement probe = Mockito.mock(Statement.class,
                                               org.mockito.AdditionalAnswers.delegatesTo(statement));
                Mockito.doAnswer(query -> {
                    if (checkpoints.getAndIncrement() == 0) {
                        throw new SQLException("fixture checkpoint failure");
                    }
                    return statement.execute("CHECKPOINT SYNC");
                }).when(probe).execute("CHECKPOINT SYNC");
                return probe;
            }).when(fault).createStatement();
            return fault;
        }

        private static void assertCheckpointWhenCommonPoolIsBusy(JobManagerService jobs, int jobId) throws Exception {
            CountDownLatch busy = new CountDownLatch(2);
            CountDownLatch release = new CountDownLatch(1);
            Runnable occupy = () -> {
                busy.countDown();
                try {
                    release.await();
                } catch (InterruptedException interrupted) {
                    Thread.currentThread().interrupt();
                }
            };
            CompletableFuture<?> first = CompletableFuture.runAsync(occupy);
            CompletableFuture<?> second = CompletableFuture.runAsync(occupy);
            ExecutorService caller = Executors.newSingleThreadExecutor();
            try {
                Assert.assertTrue(busy.await(5, TimeUnit.SECONDS));
                caller.submit(() -> jobs.changeScheduleStatus(jobs.get(jobId), JobStatus.LOADING))
                      .get(5, TimeUnit.SECONDS);
            } finally {
                release.countDown();
                caller.shutdownNow();
                CompletableFuture.allOf(first, second).join();
            }
        }

    }

    @SpringBootConfiguration
    @EnableAutoConfiguration
    @EnableTransactionManagement
    @MapperScan("org.apache.hugegraph.mapper.load")
    public static class TestConfiguration {

        @Bean
        public JobManagerService jobManagerService() {
            return new JobManagerService();
        }

        @Bean
        public TestLoadTaskService loadTaskService() {
            return new TestLoadTaskService();
        }

        @Bean
        public FileMappingService fileMappingService() {
            return new FileMappingService();
        }

        @Bean
        public RecordingLoadTaskExecutor loadTaskExecutor() {
            return new RecordingLoadTaskExecutor();
        }

        @Bean
        public HugeConfig hugeConfig() {
            return Mockito.mock(HugeConfig.class);
        }

    }

    public static class TestLoadTaskService extends LoadTaskService {

        private boolean failTaskInsert;
        private boolean nativeStart;
        private LoadTask createdTask;
        private Runnable afterTaskSnapshot;
        private Runnable afterStopCertificate;
        private boolean stubReconnect;
        private Runnable beforeRestartRead;

        public LoadTask retainedTask(int id) {
            try {
                java.lang.reflect.Field field = LoadTaskService.class.getDeclaredField("runningTaskContainer");
                field.setAccessible(true);
                @SuppressWarnings("unchecked")
                java.util.Map<Integer, LoadTask> running = (java.util.Map<Integer, LoadTask>) field.get(this);
                return running.get(id);
            } catch (ReflectiveOperationException e) {
                throw new AssertionError(e);
            }
        }

        public void beforeRestartRead(Runnable action) {
            this.beforeRestartRead = action;
        }

        public void afterStopCertificate(Runnable action) {
            this.afterStopCertificate = action;
        }

        public void stubReconnect(boolean enabled) {
            this.stubReconnect = enabled;
        }

        @Override
        public LoadTask get(int id) {
            if (this.stubReconnect && this.beforeRestartRead != null) {
                this.beforeRestartRead.run();
            }
            LoadTask task = super.get(id);
            if (this.stubReconnect && task != null) {
                task = Mockito.spy(task);
                Mockito.doNothing().when(task).reconnect(Mockito.anyString());
            }
            return task;
        }

        @Override
        LoadTask stopForDelete(int id) {
            LoadTask task = super.stopForDelete(id);
            Runnable action = this.afterStopCertificate;
            this.afterStopCertificate = null;
            if (action != null) {
                action.run();
            }
            return task;
        }

        public void afterTaskSnapshot(Runnable action) {
            this.afterTaskSnapshot = action;
        }

        @Override
        public List<LoadTask> taskListByJob(int jobId) {
            return this.notifyTaskSnapshot(super.taskListByJob(jobId));
        }

        @Override
        public List<LoadTask> taskMetadataByJob(int jobId) {
            return this.notifyTaskSnapshot(super.taskMetadataByJob(jobId));
        }

        private List<LoadTask> notifyTaskSnapshot(List<LoadTask> snapshot) {
            Runnable action = this.afterTaskSnapshot;
            this.afterTaskSnapshot = null;
            if (action != null) {
                action.run();
            }
            return snapshot;
        }

        public void failTaskInsert(boolean fail) {
            this.failTaskInsert = fail;
        }

        public void useNativeStart(boolean enabled) {
            this.nativeStart = enabled;
        }

        public LoadTask startLoader(GraphConnection connection, FileMapping mapping, HugeClient client) {
            this.createdTask = super.start(connection, mapping, client, null);
            return this.createdTask;
        }

        @Override
        public void save(LoadTask task) {
            this.createdTask = task;
            super.save(task);
        }

        public LoadTask createdTask() {
            return this.createdTask;
        }

        @Override
        public LoadTask start(GraphConnection connection, FileMapping mapping,
                              HugeClient client) {
            return this.start(connection, mapping, client, null);
        }

        @Override
        LoadTask start(GraphConnection connection, FileMapping mapping, HugeClient client,
                       List<Runnable> committedDispatches) {
            if (this.nativeStart) {
                return super.start(connection, mapping, client, committedDispatches);
            }
            LoadOptions options = new LoadOptions();
            options.token = connection.getToken();
            LoadTask task = LoadTask.builder()
                                    .graphSpace(connection.getGraphSpace())
                                    .graph(connection.getGraph())
                                    .jobId(mapping.getJobId())
                                    .fileId(this.failTaskInsert ? null : mapping.getId())
                                    .fileName(mapping.getName())
                                    .options(options)
                                    .vertices(Collections.emptySet())
                                    .edges(Collections.emptySet())
                                    .fileTotalLines(mapping.getTotalLines())
                                    .status(LoadStatus.RUNNING)
                                    .fileReadLines(0L)
                                    .lastDuration(0L)
                                    .currDuration(0L)
                                    .createTime(new Date())
                                    .build();
            this.save(task);
            this.executeAfterCommit(task, committedDispatches);
            return task;
        }
    }

    public static class RecordingLoadTaskExecutor extends LoadTaskExecutor {

        private final AtomicInteger executions = new AtomicInteger();
        private final java.util.Map<LoadTask, Runnable> callbacks =
                Collections.synchronizedMap(new java.util.IdentityHashMap<>());
        private volatile boolean reject;
        private volatile int rejectAt;
        private Consumer<LoadTask> onDispatch = task -> {};

        @Override
        public void execute(LoadTask task, Runnable callback) {
            int execution = this.executions.incrementAndGet();
            this.onDispatch.accept(task);
            if (this.reject || this.rejectAt == execution) {
                throw new org.springframework.core.task.TaskRejectedException(
                        "test executor queue is full");
            }
            this.callbacks.put(task, callback);
        }

        public void complete(LoadTask task) {
            Runnable callback = this.callbacks.remove(task);
            Assert.assertNotNull("A recorded dispatch must run its actual service callback", callback);
            try {
                callback.run();
            } catch (RuntimeException | Error failure) {
                if (!task.isCleanupFailed()) {
                    throw failure;
                }
                Assert.assertSame(task.getCleanupFailure(), failure);
            }
        }

        public int executions() {
            return this.executions.get();
        }

        public void reject(boolean reject) {
            this.reject = reject;
        }

        public void rejectAt(int execution) {
            this.rejectAt = execution;
        }

        public void onDispatch(Consumer<LoadTask> observer) {
            this.onDispatch = observer;
        }

        public void reset() {
            this.executions.set(0);
            this.callbacks.clear();
            this.reject = false;
            this.rejectAt = 0;
            this.onDispatch = task -> {};
        }
    }
}
