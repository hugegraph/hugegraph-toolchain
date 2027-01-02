/*
 * Licensed to the Apache Software Foundation (ASF) under one or more
 * contributor license agreements.  See the NOTICE file distributed with this
 * work for additional information regarding copyright ownership.  The ASF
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

package org.apache.hugegraph.loader.bypass;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;

import org.apache.hugegraph.loader.builder.Record;
import org.apache.hugegraph.loader.builder.SchemaCache;
import org.apache.hugegraph.loader.exception.LoadException;
import org.apache.hugegraph.loader.executor.DirectWriter;
import org.apache.hugegraph.loader.executor.LoadOptions;
import org.apache.hugegraph.pd.client.PDClient;
import org.apache.hugegraph.pd.client.PDConfig;
import org.apache.hugegraph.pd.common.PDException;
import org.apache.hugegraph.pd.common.PartitionUtils;
import org.apache.hugegraph.store.HgOwnerKey;
import org.apache.hugegraph.store.HgStoreClient;
import org.apache.hugegraph.store.HgStoreSession;
import org.apache.hugegraph.store.client.HgStoreNode;
import org.apache.hugegraph.store.client.HgStoreNodeManager;
import org.apache.hugegraph.store.client.HgStoreNodePartitionerImpl;

/** One Store transaction per Loader batch, with a separate session per worker. */
public final class HstoreGraph implements DirectWriter {

    interface BatchWorker extends HstoreBatchWriter.Sink, AutoCloseable {

        @Override
        boolean put(String table, HgOwnerKey key, int code, byte[] value);

        void commit();

        void rollback(Throwable failure);

        @Override
        void close();
    }

    private final HstoreBatchWriter writer;
    private final int[] routes = new int[PartitionUtils.MAX_VALUE];
    private final ThreadLocal<Worker> workers;

    public HstoreGraph(LoadOptions options, SchemaCache schema) {
        this.writer = new HstoreBatchWriter(schema);
        // BackendProviderFactory opens space/graph. HstoreSessionsImpl appends
        // BackendStoreProvider.GRAPH_STORE. The cluster prefixes PD metadata only.
        String name = options.graphSpace + "/" + options.graph + "/g";
        List<HgStoreNode> nodes = this.routes(open(options, name), name);
        this.workers = ThreadLocal.withInitial(() -> new Worker(nodes, name));
    }

    private static synchronized HgStoreClient open(LoadOptions options, String name) {
        // HgStoreClient installs a JVM-wide partitioner and caches nodes by ID.
        if (HgStoreNodeManager.getInstance().getNodePartitioner() != null) {
            throw new LoadException("Run each --direct import in a fresh JVM");
        }
        PDConfig config = PDConfig.of(options.pdPeers).setEnableCache(true);
        if (options.pdToken != null) {
            config.setAuthority("hg", options.pdToken);
        }
        PDClient pd = PDClient.create(config);
        try {
            if (!name.equals(pd.getGraph(name).getGraphName())) {
                throw new LoadException("PD did not return the requested HStore graph '%s'", name);
            }
        } catch (PDException e) {
            throw new LoadException("Failed to verify HStore graph '%s' in PD", e, name);
        }
        return HgStoreClient.create(pd);
    }

    // Benchmark against a stable topology. Resolve the entire PD hash space once.
    // A failed commit stops the load; never blindly replay a partially committed batch.
    private List<HgStoreNode> routes(HgStoreClient client, String name) {
        PDClient pd = client.getPdClient();
        HgStoreNodeManager manager = HgStoreNodeManager.getInstance();
        HgStoreNodePartitionerImpl provider = new HgStoreNodePartitionerImpl(pd, manager);
        List<HgStoreNode> nodes = new ArrayList<>();
        try {
            for (int start = 0; start < this.routes.length; ) {
                var partition = pd.getPartitionByCode(name, start);
                // PD rounds the last equal-width partition past the end of the hash space.
                int end = (int) Math.min(this.routes.length, partition.getKey().getEndKey());
                if (partition.getKey().getStartKey() != start || end <= start) {
                    throw new LoadException("Invalid PD partition range at code %s", start);
                }
                long leader = partition.getValue().getStoreId();
                HgStoreNode node = manager.getStoreNode(leader);
                if (node == null) {
                    node = manager.addNode(name, provider.apply(name, leader));
                }
                int nodeIndex = nodes.indexOf(node);
                if (nodeIndex < 0) {
                    nodeIndex = nodes.size();
                    nodes.add(node);
                }
                Arrays.fill(this.routes, start, end, nodeIndex);
                start = end;
            }
            return nodes;
        } catch (PDException e) {
            throw new LoadException("Failed to resolve HStore partitions", e);
        }
    }

    /** Returns the calling thread's worker; must be used and closed on the same thread. */
    BatchWorker openBatchWorker() {
        return this.workers.get();
    }

    @Override
    public void validate(String label, boolean vertices) {
        this.writer.validate(label, vertices);
    }

    @Override
    public void write(List<Record> batch, boolean vertices) {
        Worker worker = this.workers.get();
        try {
            this.writer.write(worker, batch, vertices);
            worker.commit();
        } catch (RuntimeException | Error failure) {
            worker.rollback(failure);
            throw failure;
        }
    }

    @Override
    public void close() {
        this.workers.remove();
    }

    private final class Worker implements BatchWorker {

        private final HgStoreSession[] sessions;

        Worker(List<HgStoreNode> nodes, String name) {
            this.sessions = nodes.stream().map(node -> node.openSession(name)).toArray(HgStoreSession[]::new);
        }

        @Override
        public boolean put(String table, HgOwnerKey key, int code, byte[] value) {
            HgStoreSession session = this.sessions[routes[code]];
            if (!session.isTx()) {
                session.beginTx();
            }
            return session.put(table, key.setKeyCode(code), value);
        }

        @Override
        public void commit() {
            if (this.sessions.length == 1) {
                if (this.sessions[0].isTx()) {
                    this.sessions[0].commit();
                }
                return;
            }
            // Join every RPC before rollback or closing the worker.
            List<Throwable> failures = Arrays.stream(this.sessions).parallel().filter(HgStoreSession::isTx)
                    .<Throwable>map(session -> {
                        try {
                            session.commit();
                            return null;
                        } catch (RuntimeException | Error failure) {
                            return failure;
                        }
                    }).filter(java.util.Objects::nonNull).toList();
            if (!failures.isEmpty()) {
                LoadException error = new LoadException("HStore batch may be partially committed", failures.get(0));
                failures.stream().skip(1).forEach(error::addSuppressed);
                throw error;
            }
        }

        @Override
        public void rollback(Throwable failure) {
            Throwable first = rollbackSessions(failure);
            if (failure == null && first != null) {
                rethrow(first);
            }
        }

        @Override
        public void close() {
            this.rollback(null);
        }

        private Throwable rollbackSessions(Throwable failure) {
            Throwable first = failure;
            try {
                for (HgStoreSession session : this.sessions) {
                    try {
                        if (session.isTx()) {
                            session.rollback();
                        }
                    } catch (RuntimeException | Error rollback) {
                        if (first == null) {
                            first = rollback;
                        } else {
                            first.addSuppressed(rollback);
                        }
                    }
                }
            } finally {
                HstoreGraph.this.workers.remove();
            }
            return first;
        }
    }

    private static void rethrow(Throwable failure) {
        if (failure instanceof RuntimeException runtime) {
            throw runtime;
        }
        throw (Error) failure;
    }
}
