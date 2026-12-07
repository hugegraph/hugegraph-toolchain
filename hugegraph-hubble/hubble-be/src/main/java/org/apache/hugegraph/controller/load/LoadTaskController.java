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

import com.baomidou.mybatisplus.core.metadata.IPage;
import lombok.extern.log4j.Log4j2;
import org.apache.hugegraph.common.Constant;
import org.apache.hugegraph.common.Response;
import org.apache.hugegraph.config.HugeConfig;
import org.apache.hugegraph.controller.BaseController;
import org.apache.hugegraph.entity.GraphConnection;
import org.apache.hugegraph.entity.enums.JobStatus;
import org.apache.hugegraph.entity.enums.LoadStatus;
import org.apache.hugegraph.entity.load.FileMapping;
import org.apache.hugegraph.entity.load.JobManager;
import org.apache.hugegraph.entity.load.LoadTask;
import org.apache.hugegraph.exception.ExternalException;
import org.apache.hugegraph.options.HubbleOptions;
import org.apache.hugegraph.service.load.FileMappingService;
import org.apache.hugegraph.service.load.JobManagerService;
import org.apache.hugegraph.service.load.LoadTaskService;
import org.apache.hugegraph.util.Ex;
import org.apache.hugegraph.util.UrlUtil;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import java.util.List;
import java.util.function.Supplier;

@Log4j2
@RestController
@RequestMapping(Constant.API_VERSION + "graphspaces/{graphspace}/graphs" +
        "/{graph}/job-manager/{jobId}/load-tasks")
public class LoadTaskController extends BaseController {

    private static final int LIMIT = 500;

    @Autowired
    private FileMappingService fmService;
    @Autowired
    private JobManagerService jobService;
    @Autowired
    private HugeConfig config;

    private final LoadTaskService service;

    @Autowired
    public LoadTaskController(LoadTaskService service) {
        this.service = service;
    }

    @GetMapping
    public IPage<LoadTask> list(@PathVariable("graphspace") String graphSpace,
                                @PathVariable("graph") String graph,
                                @PathVariable("jobId") int jobId,
                                @RequestParam(name = "page_no",
                                              required = false,
                                              defaultValue = "1")
                                int pageNo,
                                @RequestParam(name = "page_size",
                                              required = false,
                                              defaultValue = "10")
                                int pageSize) {
        IPage<LoadTask> tasks = this.service.list(graphSpace, graph, jobId, pageNo, pageSize);
        tasks.getRecords().forEach(this.service::presentDispatchStatus);
        return tasks;
    }

    @GetMapping("ids")
    public List<LoadTask> list(@PathVariable("graphspace") String graphSpace,
                               @PathVariable("graph") String graph,
                               @PathVariable("jobId") int jobId,
                               @RequestParam("task_ids") List<Integer> taskIds) {
        List<LoadTask> tasks = this.service.list(graphSpace, graph, jobId, taskIds);
        tasks.forEach(this.service::presentDispatchStatus);
        return tasks;
    }

    @GetMapping("{id}")
    public LoadTask get(@PathVariable("graphspace") String graphSpace,
                        @PathVariable("graph") String graph,
                        @PathVariable("jobId") int jobId,
                        @PathVariable("id") int id) {
        LoadTask task = this.service.get(graphSpace, graph, jobId, id);
        if (task == null) {
            throw new ExternalException("load.task.not-exist.id", id);
        }
        this.service.presentDispatchStatus(task);
        return task;
    }

    @PostMapping
    public LoadTask create(@PathVariable("graphspace") String graphSpace,
                           @PathVariable("graph") String graph,
                           @PathVariable("jobId") int jobId,
                           @RequestBody LoadTask entity) {
        this.requireGraphSpaceWrite(graphSpace);
        JobManager jobEntity = this.jobService.get(graphSpace, graph, jobId);
        Ex.check(jobEntity != null, "job-manager.not-exist.id", jobId);
        Ex.check(jobEntity.getJobStatus() == JobStatus.SETTING,
                 "load.task.create.no-permission");
        synchronized (this.service) {
            Ex.check(this.service.count() < LIMIT,
                     "load.task.reached-limit", LIMIT);
            entity.setGraphSpace(graphSpace);
            entity.setGraph(graph);
            entity.setJobId(jobId);
            this.service.save(entity);
        }
        return entity;
    }

    @DeleteMapping("{id}")
    public void delete(@PathVariable("graphspace") String graphSpace,
                       @PathVariable("graph") String graph,
                       @PathVariable("jobId") int jobId,
                       @PathVariable("id") int id) {
        this.requireGraphSpaceWrite(graphSpace);
        LoadTask task = this.service.get(graphSpace, graph, jobId, id);
        if (task == null) {
            throw new ExternalException("load.task.not-exist.id", id);
        }
        /*
         * Removing a task that is still importing would leave the loader
         * thread writing to the graph with no task to report progress to
         */
        Ex.check(!task.getStatus().inRunning(),
                 "load.task.delete.task-in-running", id);
        this.service.remove(id);
    }

    @PostMapping("start")
    public List<LoadTask> start(@PathVariable("graphspace") String graphSpace,
                                @PathVariable("graph") String graph,
                                @PathVariable("jobId") int jobId,
                                @RequestParam("file_mapping_ids")
                                List<Integer> fileIds) {
        this.requireGraphSpaceWrite(graphSpace);
        GraphConnection connection = new GraphConnection();

        connection.setCluster(config.get(HubbleOptions.PD_CLUSTER));
        connection.setRouteType(config.get(HubbleOptions.ROUTE_TYPE));
        connection.setPdPeers(config.get(HubbleOptions.PD_PEERS));
        connection.setGraphSpace(graphSpace);
        connection.setGraph(graph);
        connection.setToken(this.getToken());
        connection.setUsername(this.getUser());
        if (!config.get(HubbleOptions.PD_ENABLED)) {
            UrlUtil.Host host = UrlUtil.parseHost(config.get(HubbleOptions.SERVER_URL));
            connection.setProtocol(host.getScheme());
            connection.setHost(host.getHost());
            connection.setPort(host.getPort());
        }

        return this.jobService.startLegacyBatch(connection, jobId, fileIds,
                                                this.authClient(graphSpace, graph));
    }

    @PostMapping("pause")
    public LoadTask pause(@PathVariable("graphspace") String graphSpace,
                          @PathVariable("graph") String graph,
                          @PathVariable("jobId") int jobId,
                          @RequestParam("task_id") int taskId) {
        return this.controlTask(graphSpace, graph, jobId, taskId,
                                "load.task.pause.no-permission", FailedBatchAction.DENY,
                                () -> this.service.pause(taskId));
    }

    @PostMapping("resume")
    public LoadTask resume(@PathVariable("graphspace") String graphSpace,
                           @PathVariable("graph") String graph,
                           @PathVariable("jobId") int jobId,
                           @RequestParam("task_id") int taskId) {
        return this.controlTask(graphSpace, graph, jobId, taskId,
                                "load.task.resume.no-permission", FailedBatchAction.DENY,
                                () -> this.service.resume(taskId, this.getToken()));
    }

    @PostMapping("stop")
    public LoadTask stop(@PathVariable("graphspace") String graphSpace,
                         @PathVariable("graph") String graph,
                         @PathVariable("jobId") int jobId,
                         @RequestParam("task_id") int taskId) {
        return this.controlTask(graphSpace, graph, jobId, taskId,
                                "load.task.stop.no-permission", FailedBatchAction.STOP,
                                () -> this.service.stop(taskId));
    }

    @PostMapping("retry")
    public LoadTask retry(@PathVariable("graphspace") String graphSpace,
                          @PathVariable("graph") String graph,
                          @PathVariable("jobId") int jobId,
                          @RequestParam("task_id") int taskId) {
        return this.controlTask(graphSpace, graph, jobId, taskId,
                                "load.task.retry.no-permission", FailedBatchAction.RETRY,
                                () -> this.service.retry(taskId, this.getToken()));
    }

    private enum FailedBatchAction { DENY, STOP, RETRY }

    private LoadTask controlTask(String graphSpace, String graph, int jobId, int taskId,
                                 String denied, FailedBatchAction failedBatch, Supplier<LoadTask> action) {
        this.requireGraphSpaceWrite(graphSpace);
        // Admission holds this reservation until its committed children have runtime owners.
        try (LoadTaskService.TaskReservation reservation = this.jobService.reserveJob(jobId)) {
            JobManager job = this.jobService.get(graphSpace, graph, jobId);
            Ex.check(job != null, "job-manager.not-exist.id", jobId);
            LoadTask task = this.service.get(graphSpace, graph, jobId, taskId);
            Ex.check(task != null, "load.task.not-exist.id", taskId);
            if (job.getJobStatus() == JobStatus.FAILED) {
                if (failedBatch == FailedBatchAction.STOP &&
                    (task.getStatus() == LoadStatus.RUNNING || task.getStatus() == LoadStatus.PAUSED)) {
                    // A failed historical batch may still have active work to stop.
                    return action.get();
                }
                if (failedBatch == FailedBatchAction.RETRY && Boolean.TRUE.equals(task.getDispatchRetryable()) &&
                    task.getStatus() == LoadStatus.FAILED) {
                    LoadTask retried = action.get();
                    this.jobService.transitionStatus(job, JobStatus.LOADING);
                    return retried;
                }
            }
            Ex.check(job.getJobStatus() == JobStatus.LOADING, denied);
            try {
                return action.get();
            } finally {
                this.jobService.transitionStatus(job, JobStatus.LOADING);
            }
        }
    }

    @GetMapping("{id}/reason")
    public Response reason(@PathVariable("graphspace") String graphSpace,
                           @PathVariable("graph") String graph,
                           @PathVariable("jobId") int jobId,
                           @PathVariable("id") int id) {
        LoadTask task = this.service.get(graphSpace, graph, jobId, id);
        if (task == null) {
            throw new ExternalException("load.task.not-exist.id", id);
        }
        JobManager jobEntity = this.jobService.get(graphSpace, graph, jobId);
        Ex.check(jobEntity != null, "job-manager.not-exist.id", jobId);
        Integer fileId = task.getFileId();
        FileMapping mapping = this.fmService.get(graphSpace, graph, jobId,
                                                  fileId);
        /*
         * The file mapping may have been deleted while the task still
         * references its id, there is no error file to read in that case
         */
        String reason = mapping == null ?
                        LoadTaskService.NO_ERROR_FILE_REASON :
                        this.service.readLoadFailedReason(task, mapping);
        return Response.builder()
                       .status(Constant.STATUS_OK)
                       .data(reason)
                       .build();
    }
}
