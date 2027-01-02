/*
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

package org.apache.hugegraph.loader.bypass;

import java.io.File;
import java.io.FileInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.lang.invoke.MethodHandle;
import java.lang.invoke.MethodHandles;
import java.lang.invoke.MethodType;
import java.nio.charset.Charset;
import java.nio.charset.IllegalCharsetNameException;
import java.nio.charset.StandardCharsets;
import java.nio.charset.UnsupportedCharsetException;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Comparator;
import java.util.List;
import java.util.Set;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Future;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Supplier;

import org.apache.commons.io.FileUtils;
import org.apache.hugegraph.id.Id;
import org.apache.hugegraph.id.IdGenerator;
import org.apache.hugegraph.loader.builder.SchemaCache;
import org.apache.hugegraph.loader.constant.Constants;
import org.apache.hugegraph.loader.constant.ElemType;
import org.apache.hugegraph.loader.exception.LoadException;
import org.apache.hugegraph.loader.executor.DirectWriter;
import org.apache.hugegraph.loader.executor.LoadContext;
import org.apache.hugegraph.loader.executor.LoadOptions;
import org.apache.hugegraph.loader.mapping.EdgeMapping;
import org.apache.hugegraph.loader.mapping.ElementMapping;
import org.apache.hugegraph.loader.mapping.InputStruct;
import org.apache.hugegraph.loader.mapping.VertexMapping;
import org.apache.hugegraph.loader.metrics.LoadMetrics;
import org.apache.hugegraph.loader.metrics.LoadSummary;
import org.apache.hugegraph.loader.source.SourceType;
import org.apache.hugegraph.loader.source.file.Compression;
import org.apache.hugegraph.loader.source.file.FileFilter;
import org.apache.hugegraph.loader.source.file.FileFormat;
import org.apache.hugegraph.loader.source.file.FileSource;
import org.apache.hugegraph.loader.source.file.SkippedLine;
import org.apache.hugegraph.pd.common.PartitionUtils;
import org.apache.hugegraph.serializer.BinaryElementSerializer;
import org.apache.hugegraph.serializer.BytesBuffer;
import org.apache.hugegraph.store.HgOwnerKey;
import org.apache.hugegraph.store.constant.HugeServerTables;
import org.apache.hugegraph.struct.schema.IndexLabel;
import org.apache.hugegraph.structure.constant.Frequency;
import org.apache.hugegraph.structure.constant.IdStrategy;
import org.apache.hugegraph.structure.schema.EdgeLabel;
import org.apache.hugegraph.structure.schema.SchemaLabel;
import org.apache.hugegraph.structure.schema.VertexLabel;
import org.apache.hugegraph.type.HugeType;
import org.apache.hugegraph.util.ExecutorUtil;

/**
 * Opt-in raw-byte fast path for eligible headerless FILE CSV/TEXT sources under --direct true.
 * Supports both CUSTOMIZE_NUMBER and CUSTOMIZE_STRING vertex IDs (including mixed-endpoint edges).
 * Never silently skips malformed data or falls back to the standard pipeline.
 */
public final class HstoreFastFileLoader {

    interface BatchSink extends AutoCloseable {

        boolean put(String table, HgOwnerKey key, int code, byte[] value);

        void commit();

        void rollback(Throwable failure);

        @Override
        void close();
    }

    static final int DEFAULT_CHUNK_SIZE = 4 * 1024 * 1024;
    private static final int MAX_ID_BYTES = Math.min(Constants.VERTEX_ID_LIMIT, BytesBuffer.ID_LEN_MAX);
    private static final int MAX_LINE_BYTES = 64 * 1024;
    private static final byte EDGE_ID_MARKER = 0x7e;
    private static final byte[] EDGE_VALUE = BytesBuffer.allocate(1).writeVInt(0).bytes();
    private static final Set<Object> DEFAULT_NULL_VALUES = Set.of(Constants.EMPTY_STR);

    private static final int FNV_OFFSET = (int) 2166136261L;
    private static final int FNV_PRIME = 16777619;

    private HstoreFastFileLoader() {
    }

    public static void validate(LoadOptions options, List<InputStruct> structs) {
        if (options.batchSize <= 0) {
            throw new LoadException("--direct-fast-path requires positive --batch-size, got %d", options.batchSize);
        }
        DirectWriter.validateFastPathOptions(options);
        for (InputStruct struct : structs) {
            if (!struct.skip()) {
                validateStruct(struct);
            }
        }
    }

    public static void load(DirectWriter writer, LoadContext context, List<InputStruct> structs) {
        if (!(writer instanceof HstoreGraph graph)) {
            throw new LoadException("--direct-fast-path requires HstoreGraph");
        }
        load(bindHstoreGraph(graph), context, structs, DEFAULT_CHUNK_SIZE);
    }

    static void load(Supplier<BatchSink> sinkSupplier, LoadContext context, List<InputStruct> structs) {
        load(sinkSupplier, context, structs, DEFAULT_CHUNK_SIZE);
    }

    static void load(Supplier<BatchSink> sinkSupplier, LoadContext context,
                     List<InputStruct> structs, int chunkSize) {
        if (chunkSize <= 0) {
            throw new LoadException("Chunk size must be positive, got %d", chunkSize);
        }
        LoadOptions options = context.options();
        validate(options, structs);

        SchemaCache schema = context.schemaCache();
        List<FileTask> tasks = new ArrayList<>();
        for (InputStruct struct : structs) {
            if (struct.skip()) {
                continue;
            }
            CompiledPlan plan = compilePlan(struct, schema);
            List<File> files = scanFiles(plan.source);
            for (File file : files) {
                tasks.add(new FileTask(struct, plan, file));
            }
        }
        if (tasks.isEmpty()) {
            return;
        }

        int maxWorkers = Math.max(1, Math.min(options.parseThreads, options.batchInsertThreads));
        int workerCount = Math.min(tasks.size(), maxWorkers);
        AtomicInteger nextTask = new AtomicInteger();
        AtomicReference<Throwable> firstFailure = new AtomicReference<>();

        if (workerCount == 1) {
            runWorker(sinkSupplier, context, options, tasks, nextTask, firstFailure, chunkSize);
            rethrowIfFailed(firstFailure.get());
            return;
        }

        ExecutorService pool = ExecutorUtil.newFixedThreadPool(workerCount, "direct-fast-worker");
        List<Future<?>> futures = new ArrayList<>(workerCount);
        try {
            for (int i = 0; i < workerCount; i++) {
                futures.add(pool.submit(() -> runWorker(sinkSupplier, context, options, tasks,
                                                        nextTask, firstFailure, chunkSize)));
            }
            for (Future<?> future : futures) {
                try {
                    future.get();
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                    context.failLoading(e);
                    recordFailure(firstFailure, e);
                } catch (Throwable t) {
                    Throwable cause = t.getCause() != null ? t.getCause() : t;
                    context.failLoading(cause);
                    recordFailure(firstFailure, cause);
                }
            }
        } finally {
            pool.shutdownNow();
        }
        rethrowIfFailed(firstFailure.get());
    }

    private static void runWorker(Supplier<BatchSink> sinkSupplier, LoadContext context,
                                  LoadOptions options, List<FileTask> tasks,
                                  AtomicInteger nextTask, AtomicReference<Throwable> firstFailure,
                                  int chunkSize) {
        BatchSink sink = null;
        try {
            sink = sinkSupplier.get();
            byte[] buf = new byte[chunkSize];
            while (!context.stopped()) {
                int idx = nextTask.getAndIncrement();
                if (idx >= tasks.size()) {
                    break;
                }
                processFile(sink, context, options, tasks.get(idx), buf);
            }
        } catch (Throwable failure) {
            context.failLoading(failure);
            recordFailure(firstFailure, failure);
            BatchSink toRollback = sink;
            sink = null;
            if (toRollback != null) {
                try {
                    toRollback.rollback(failure);
                } catch (Throwable rollbackFailure) {
                    if (rollbackFailure != failure) {
                        failure.addSuppressed(rollbackFailure);
                    }
                }
            }
        } finally {
            if (sink != null) {
                try {
                    sink.close();
                } catch (Throwable closeFailure) {
                    Throwable primary = firstFailure.get();
                    if (primary != null && primary != closeFailure) {
                        primary.addSuppressed(closeFailure);
                    } else {
                        context.failLoading(closeFailure);
                        recordFailure(firstFailure, closeFailure);
                    }
                }
            }
        }
    }

    private static void processFile(BatchSink sink, LoadContext context, LoadOptions options,
                                    FileTask task, byte[] buf) {
        CompiledPlan plan = task.plan;
        File file = task.file;
        LoadSummary summary = context.summary();
        LoadMetrics metrics = summary.metrics(task.struct);
        if (metrics != null) {
            metrics.startInFlight();
        }
        final int batchSize = options.batchSize;
        final SrcCache srcCache = (!plan.isVertex && options.directSrcCache) ? new SrcCache() : null;
        final BatchState state = new BatchState(sink, metrics, summary, plan, file, batchSize, srcCache);

        long startMs = System.currentTimeMillis();
        byte[] carry = null;
        int carryLen = 0;
        long lineNo = 0L;
        boolean aborted = false;

        try (InputStream in = new FileInputStream(file)) {
            while (true) {
                if (context.stopped()) {
                    aborted = true;
                    break;
                }
                int read = in.read(buf, 0, buf.length);
                if (read == -1) {
                    if (carryLen > 0) {
                        lineNo++;
                        processLine(carry, 0, carryLen, lineNo, state);
                    }
                    break;
                }
                int start = 0;
                for (int i = 0; i < read; i++) {
                    if (buf[i] == '\n') {
                        lineNo++;
                        if (carryLen > 0) {
                            int segLen = i - start;
                            carry = ensureCarry(carry, carryLen, segLen, file, lineNo);
                            System.arraycopy(buf, start, carry, carryLen, segLen);
                            int totalLen = carryLen + segLen;
                            carryLen = 0;
                            int lineEnd = (totalLen > 0 && carry[totalLen - 1] == '\r') ? totalLen - 1 : totalLen;
                            processLine(carry, 0, lineEnd, lineNo, state);
                        } else {
                            int lineEnd = (i > start && buf[i - 1] == '\r') ? i - 1 : i;
                            processLine(buf, start, lineEnd, lineNo, state);
                        }
                        if (context.stopped()) {
                            aborted = true;
                            break;
                        }
                        start = i + 1;
                    }
                }
                if (aborted) {
                    break;
                }
                if (start < read) {
                    int rem = read - start;
                    carry = ensureCarry(carry, carryLen, rem, file, lineNo + 1);
                    System.arraycopy(buf, start, carry, carryLen, rem);
                    carryLen += rem;
                }
            }

            if (aborted) {
                if (state.batchCount > 0) {
                    sink.rollback(new LoadException("Direct fast path stopped before committing batch in '%s'",
                                                    file));
                    state.batchCount = 0;
                }
            } else if (state.batchCount > 0) {
                state.commitBatch();
            }
        } catch (IOException e) {
            if (metrics != null) {
                metrics.increaseReadFailure();
            }
            throw new LoadException("Failed to read '%s' at line %d", e, file, lineNo + 1);
        } finally {
            long endMs = System.currentTimeMillis();
            if (endMs < startMs) {
                endMs = startMs;
            }
            summary.addTimeRange(plan.elemType, startMs, endMs);
            if (metrics != null) {
                metrics.stopInFlight();
            }
        }
    }

    private static void processLine(byte[] buf, int start, int end, long lineNo, BatchState state) {
        CompiledPlan plan = state.plan;
        int len = end - start;
        if (plan.skipDefaultComments &&
            (len == 0 || buf[start] == '#' || (len >= 2 && buf[start] == '/' && buf[start + 1] == '/'))) {
            return;
        }
        if (len == 0) {
            state.recordParseFailure();
            throw parseError(state.file, lineNo, "Empty line is not allowed");
        }

        try {
            if (plan.isVertex) {
                writeVertexLine(buf, start, end, lineNo, state);
            } else {
                writeEdgeLine(buf, start, end, lineNo, state);
            }
        } catch (LoadException e) {
            state.recordParseFailure();
            throw e;
        }

        state.batchCount++;
        if (state.batchCount >= state.batchSize) {
            state.commitBatch();
        }
    }

    private static void writeVertexLine(byte[] buf, int start, int end, long lineNo, BatchState state) {
        CompiledPlan plan = state.plan;
        byte delim = plan.delim;
        for (int i = start; i < end; i++) {
            if (buf[i] == delim) {
                throw parseError(state.file, lineNo, "Expected 1 column, found extra delimiter");
            }
        }

        byte[] key;
        int code;
        if (plan.srcNumeric) {
            long id = parseStrictLong(buf, start, end, state.file, lineNo);
            key = new byte[encodedLongLen(id)];
            writeNumber(key, 0, id);
            code = hashLong(id);
        } else {
            validateStringId(buf, start, end, plan.isCsv, state.file, lineNo);
            int rawLen = end - start;
            int headerLen = encodedStringHeaderLen(rawLen);
            key = new byte[headerLen + rawLen];
            writeStringId(key, 0, buf, start, rawLen);
            code = finalizeHash(hashBytes(FNV_OFFSET, key, headerLen, rawLen));
        }

        state.put(HugeServerTables.VERTEX_TABLE, HgOwnerKey.of(code, key), code, plan.vertexValue);
        if (plan.indexPrefix != null) {
            int prefixLen = plan.indexPrefix.length;
            byte[] indexKey = new byte[prefixLen + key.length];
            System.arraycopy(plan.indexPrefix, 0, indexKey, 0, prefixLen);
            System.arraycopy(key, 0, indexKey, prefixLen, key.length);
            int indexCode = finalizeHash(hashBytes(plan.prefixHash, key, 0, key.length));
            state.put(HugeServerTables.INDEX_TABLE, HgOwnerKey.of(indexCode, indexKey),
                      indexCode, BytesBuffer.BYTES_EMPTY);
        }
    }

    private static void writeEdgeLine(byte[] buf, int start, int end, long lineNo, BatchState state) {
        CompiledPlan plan = state.plan;
        byte delim = plan.delim;
        int sep = -1;
        for (int i = start; i < end; i++) {
            if (buf[i] == delim) {
                if (sep >= 0) {
                    throw parseError(state.file, lineNo, "Expected 2 columns, found extra delimiter");
                }
                sep = i;
            }
        }
        if (sep < 0) {
            throw parseError(state.file, lineNo, "Expected 2 columns, found 1");
        }

        int srcStart = plan.srcCol == 0 ? start : sep + 1;
        int srcEnd = plan.srcCol == 0 ? sep : end;
        int dstStart = plan.dstCol == 0 ? start : sep + 1;
        int dstEnd = plan.dstCol == 0 ? sep : end;
        int srcRawLen = srcEnd - srcStart;
        int dstRawLen = dstEnd - dstStart;

        int srcCode;
        int srcEncLen;
        byte[] srcEnc = null;
        long srcNum = 0L;
        int idxAfterMidHash = 0;

        SrcCache cache = state.srcCache;
        if (cache != null && cache.matches(buf, srcStart, srcRawLen)) {
            srcEnc = cache.enc;
            srcEncLen = srcEnc.length;
            srcCode = cache.code;
            idxAfterMidHash = cache.idxAfterMidHash;
        } else if (plan.srcNumeric) {
            srcNum = parseStrictLong(buf, srcStart, srcEnd, state.file, lineNo);
            srcEncLen = encodedLongLen(srcNum);
            srcCode = hashLong(srcNum);
            if (cache != null && srcRawLen <= MAX_ID_BYTES) {
                srcEnc = new byte[srcEncLen];
                writeNumber(srcEnc, 0, srcNum);
                if (plan.indexPrefix != null) {
                    idxAfterMidHash = hashBytes(hashBytes(plan.prefixEdgeHash, srcEnc, 0, srcEncLen),
                                                plan.middleOut, 0, plan.middleOut.length);
                }
                cache.store(Arrays.copyOfRange(buf, srcStart, srcEnd), srcEnc, srcCode, idxAfterMidHash);
            }
        } else {
            validateStringId(buf, srcStart, srcEnd, plan.isCsv, state.file, lineNo);
            srcEncLen = encodedStringHeaderLen(srcRawLen) + srcRawLen;
            srcCode = finalizeHash(hashBytes(FNV_OFFSET, buf, srcStart, srcRawLen));
            if (cache != null) {
                byte[] rawCopy = Arrays.copyOfRange(buf, srcStart, srcEnd);
                srcEnc = new byte[srcEncLen];
                writeStringId(srcEnc, 0, rawCopy, 0, srcRawLen);
                if (plan.indexPrefix != null) {
                    idxAfterMidHash = hashBytes(hashBytes(plan.prefixEdgeHash, srcEnc, 0, srcEncLen),
                                                plan.middleOut, 0, plan.middleOut.length);
                }
                cache.store(rawCopy, srcEnc, srcCode, idxAfterMidHash);
            }
        }

        int dstCode;
        int dstEncLen;
        long dstNum = 0L;
        if (plan.dstNumeric) {
            dstNum = parseStrictLong(buf, dstStart, dstEnd, state.file, lineNo);
            dstEncLen = encodedLongLen(dstNum);
            dstCode = hashLong(dstNum);
        } else {
            validateStringId(buf, dstStart, dstEnd, plan.isCsv, state.file, lineNo);
            dstEncLen = encodedStringHeaderLen(dstRawLen) + dstRawLen;
            dstCode = finalizeHash(hashBytes(FNV_OFFSET, buf, dstStart, dstRawLen));
        }

        int midLen = plan.middleOut.length;
        int keyLen = srcEncLen + midLen + dstEncLen;
        byte[] outKey = new byte[keyLen];
        byte[] inKey = new byte[keyLen];

        int outPos;
        if (srcEnc != null) {
            System.arraycopy(srcEnc, 0, outKey, 0, srcEncLen);
            outPos = srcEncLen;
        } else if (plan.srcNumeric) {
            outPos = writeNumber(outKey, 0, srcNum);
        } else {
            outPos = writeStringId(outKey, 0, buf, srcStart, srcRawLen);
        }
        System.arraycopy(plan.middleOut, 0, outKey, outPos, midLen);
        outPos += midLen;
        if (plan.dstNumeric) {
            writeNumber(outKey, outPos, dstNum);
        } else {
            writeStringId(outKey, outPos, buf, dstStart, dstRawLen);
        }

        int inPos;
        if (plan.dstNumeric) {
            inPos = writeNumber(inKey, 0, dstNum);
        } else {
            inPos = writeStringId(inKey, 0, buf, dstStart, dstRawLen);
        }
        System.arraycopy(plan.middleIn, 0, inKey, inPos, midLen);
        inPos += midLen;
        if (srcEnc != null) {
            System.arraycopy(srcEnc, 0, inKey, inPos, srcEncLen);
        } else if (plan.srcNumeric) {
            writeNumber(inKey, inPos, srcNum);
        } else {
            writeStringId(inKey, inPos, buf, srcStart, srcRawLen);
        }

        state.put(HugeServerTables.OUT_EDGE_TABLE, HgOwnerKey.of(srcCode, outKey), srcCode, EDGE_VALUE);
        state.put(HugeServerTables.IN_EDGE_TABLE, HgOwnerKey.of(dstCode, inKey), dstCode, EDGE_VALUE);

        if (plan.indexPrefix != null) {
            int prefixLen = plan.indexPrefix.length;
            byte[] indexKey = new byte[prefixLen + 1 + keyLen];
            System.arraycopy(plan.indexPrefix, 0, indexKey, 0, prefixLen);
            indexKey[prefixLen] = EDGE_ID_MARKER;
            System.arraycopy(outKey, 0, indexKey, prefixLen + 1, keyLen);
            int indexCode;
            if (srcEnc != null) {
                indexCode = finalizeHash(hashBytes(idxAfterMidHash, outKey, srcEncLen + midLen, dstEncLen));
            } else {
                indexCode = finalizeHash(hashBytes(plan.prefixEdgeHash, outKey, 0, keyLen));
            }
            state.put(HugeServerTables.INDEX_TABLE, HgOwnerKey.of(indexCode, indexKey),
                      indexCode, BytesBuffer.BYTES_EMPTY);
        }
    }

    private static void validateStruct(InputStruct struct) {
        if (!(struct.input() instanceof FileSource source) || source.type() != SourceType.FILE) {
            throw new LoadException("--direct-fast-path supports FILE sources only: %s", struct.id());
        }
        if (source.format() != FileFormat.CSV && source.format() != FileFormat.TEXT) {
            throw new LoadException("--direct-fast-path supports CSV/TEXT formats only: %s", source.format());
        }
        if (source.compression() != Compression.NONE) {
            throw new LoadException("--direct-fast-path does not support compression: %s", source.compression());
        }
        if (source.listFormat() != null) {
            throw new LoadException("--direct-fast-path does not support list_format in struct '%s'", struct.id());
        }
        if (source.splitCount() > 1) {
            throw new LoadException("--direct-fast-path does not support split_count > 1 in struct '%s'", struct.id());
        }
        String charsetName = source.charset();
        if (charsetName == null) {
            throw new LoadException("--direct-fast-path requires UTF-8 charset in struct '%s'", struct.id());
        }
        try {
            if (!StandardCharsets.UTF_8.equals(Charset.forName(charsetName))) {
                throw new LoadException("--direct-fast-path requires UTF-8 charset, got '%s'", charsetName);
            }
        } catch (IllegalCharsetNameException | UnsupportedCharsetException e) {
            throw new LoadException("--direct-fast-path invalid charset '%s'", e, charsetName);
        }

        String delimiter = source.delimiter();
        if (delimiter == null || delimiter.length() != 1) {
            throw new LoadException("--direct-fast-path requires a single-byte ASCII delimiter, got '%s'",
                                    delimiter);
        }
        char delimChar = delimiter.charAt(0);
        if (delimChar >= 0x80 || delimChar == '\n' || delimChar == '\r' || delimChar == '"' || delimChar == 0) {
            throw new LoadException("--direct-fast-path unsupported delimiter 0x%02x in struct '%s'",
                                    (int) delimChar, struct.id());
        }
        if (source.format() == FileFormat.CSV && delimChar != ',') {
            throw new LoadException("--direct-fast-path CSV delimiter must be ',', got '%s'", delimiter);
        }

        SkippedLine skipped = source.skippedLine();
        if (skipped != null && skipped.regex() != null && !skipped.regex().isEmpty() &&
            !Constants.SKIPPED_LINE_REGEX.equals(skipped.regex())) {
            throw new LoadException("--direct-fast-path unsupported skipped_line regex '%s'", skipped.regex());
        }

        String[] header = source.header();
        if (header == null || header.length == 0 || !Boolean.FALSE.equals(source.hasHeader())) {
            throw new LoadException("--direct-fast-path requires an explicit header and has_header=false " +
                                    "in struct '%s'", struct.id());
        }

        List<ElementMapping> active = new ArrayList<>();
        for (VertexMapping vm : struct.vertices()) {
            if (!vm.skip()) {
                active.add(vm);
            }
        }
        for (EdgeMapping em : struct.edges()) {
            if (!em.skip()) {
                active.add(em);
            }
        }
        if (active.size() != 1) {
            throw new LoadException("--direct-fast-path requires exactly one non-skipped vertex or edge " +
                                    "mapping in struct '%s', got %d", struct.id(), active.size());
        }

        ElementMapping mapping = active.get(0);
        if (!mapping.mappingFields().isEmpty() || !mapping.mappingValues().isEmpty() ||
            !mapping.selectedFields().isEmpty() || !mapping.ignoredFields().isEmpty() ||
            !mapping.updateStrategies().isEmpty()) {
            throw new LoadException("--direct-fast-path does not support field/value mappings, " +
                                    "selected/ignored fields or update strategies in struct '%s'", struct.id());
        }
        if (!mapping.nullValues().isEmpty() && !DEFAULT_NULL_VALUES.equals(mapping.nullValues())) {
            throw new LoadException("--direct-fast-path does not support custom null_values in struct '%s'",
                                    struct.id());
        }

        if (mapping instanceof VertexMapping vm) {
            if (vm.unfold()) {
                throw new LoadException("--direct-fast-path does not support unfold in struct '%s'", struct.id());
            }
            if (vm.idField() == null || vm.idField().isEmpty()) {
                throw new LoadException("--direct-fast-path requires an explicit vertex id field in struct '%s'",
                                        struct.id());
            }
            if (header.length != 1 || !header[0].equals(vm.idField())) {
                throw new LoadException("--direct-fast-path vertex header must contain only '%s', got %s",
                                        vm.idField(), Arrays.toString(header));
            }
        } else {
            EdgeMapping em = (EdgeMapping) mapping;
            if (em.unfoldSource() || em.unfoldTarget()) {
                throw new LoadException("--direct-fast-path does not support unfold_source/unfold_target " +
                                        "in struct '%s'", struct.id());
            }
            if (em.sourceFields() == null || em.sourceFields().size() != 1 ||
                em.targetFields() == null || em.targetFields().size() != 1) {
                throw new LoadException("--direct-fast-path requires single source and target fields " +
                                        "in struct '%s'", struct.id());
            }
            int srcCol = indexOf(header, em.sourceFields().get(0));
            int dstCol = indexOf(header, em.targetFields().get(0));
            if (header.length != 2 || srcCol < 0 || dstCol < 0 || srcCol == dstCol) {
                throw new LoadException("--direct-fast-path edge header must contain exactly distinct " +
                                        "source '%s' and target '%s', got %s",
                                        em.sourceFields().get(0), em.targetFields().get(0),
                                        Arrays.toString(header));
            }
        }
    }

    private static CompiledPlan compilePlan(InputStruct struct, SchemaCache schema) {
        FileSource source = (FileSource) struct.input();
        ElementMapping mapping = struct.vertices().stream().filter(m -> !m.skip())
                                       .map(m -> (ElementMapping) m)
                                       .findFirst()
                                       .orElseGet(() -> struct.edges().stream().filter(m -> !m.skip())
                                                              .findFirst().orElseThrow());
        boolean skipDefaultComments = source.skippedLine() != null &&
                                      Constants.SKIPPED_LINE_REGEX.equals(source.skippedLine().regex());
        byte delim = (byte) source.delimiter().charAt(0);
        boolean isCsv = source.format() == FileFormat.CSV;

        if (mapping instanceof VertexMapping) {
            VertexLabel vl = requireSupportedVertexLabel(schema, mapping.label());
            Id labelId = IdGenerator.of(vl.id());
            byte[] vertexValue = BytesBuffer.allocate(12).writeId(labelId).writeVInt(0).bytes();
            byte[] prefix = indexPrefix(vl, labelId, HugeType.VERTEX);
            int prefixHash = prefix != null ? hashBytes(FNV_OFFSET, prefix, 0, prefix.length) : 0;
            boolean numeric = vl.idStrategy() == IdStrategy.CUSTOMIZE_NUMBER;
            return new CompiledPlan(source, mapping, ElemType.VERTEX, true, delim, isCsv,
                                    skipDefaultComments, 0, -1, numeric, false, vertexValue,
                                    null, null, prefix, prefixHash, 0);
        } else {
            EdgeMapping em = (EdgeMapping) mapping;
            EdgeLabel el = requireSupportedEdgeLabel(schema, em.label());
            VertexLabel srcLabel = requireSupportedVertexLabel(schema, el.sourceLabel());
            VertexLabel dstLabel = requireSupportedVertexLabel(schema, el.targetLabel());
            Id labelId = IdGenerator.of(el.id());
            byte[] labelIdBytes = BytesBuffer.allocate(10).writeId(labelId).bytes();
            byte[] middleOut = buildEdgeMiddle(HugeType.EDGE_OUT.code(), labelIdBytes);
            byte[] middleIn = buildEdgeMiddle(HugeType.EDGE_IN.code(), labelIdBytes);
            byte[] prefix = indexPrefix(el, labelId, HugeType.EDGE);
            int prefixHash = prefix != null ? hashBytes(FNV_OFFSET, prefix, 0, prefix.length) : 0;
            int prefixEdgeHash = prefix != null ? (prefixHash ^ EDGE_ID_MARKER) * FNV_PRIME : 0;
            int srcCol = indexOf(source.header(), em.sourceFields().get(0));
            int dstCol = indexOf(source.header(), em.targetFields().get(0));
            boolean srcNumeric = srcLabel.idStrategy() == IdStrategy.CUSTOMIZE_NUMBER;
            boolean dstNumeric = dstLabel.idStrategy() == IdStrategy.CUSTOMIZE_NUMBER;
            return new CompiledPlan(source, mapping, ElemType.EDGE, false, delim, isCsv,
                                    skipDefaultComments, srcCol, dstCol, srcNumeric, dstNumeric,
                                    null, middleOut, middleIn, prefix, prefixHash, prefixEdgeHash);
        }
    }

    private static VertexLabel requireSupportedVertexLabel(SchemaCache schema, String label) {
        VertexLabel vl = schema.getVertexLabel(label);
        if (vl == null || !supportedSchema(vl) || vl.ttl() != 0L ||
            (vl.idStrategy() != IdStrategy.CUSTOMIZE_NUMBER &&
             vl.idStrategy() != IdStrategy.CUSTOMIZE_STRING)) {
            throw new LoadException("--direct-fast-path requires a property-free custom number/string " +
                                    "vertex label without TTL or secondary indexes: %s", label);
        }
        return vl;
    }

    private static EdgeLabel requireSupportedEdgeLabel(SchemaCache schema, String label) {
        EdgeLabel el = schema.getEdgeLabel(label);
        if (el == null || !supportedSchema(el) || el.ttl() != 0L || !el.normal() ||
            el.links().size() != 1 || el.frequency() != Frequency.SINGLE || !el.sortKeys().isEmpty()) {
            throw new LoadException("--direct-fast-path requires a property-free SINGLE edge label " +
                                    "without TTL, sort keys or secondary indexes: %s", label);
        }
        return el;
    }

    private static boolean supportedSchema(SchemaLabel label) {
        return label.id() != null && label.id() > 0L && label.properties().isEmpty() &&
               label.indexLabels().isEmpty();
    }

    private static byte[] buildEdgeMiddle(byte dirCode, byte[] labelIdBytes) {
        byte[] middle = new byte[1 + labelIdBytes.length + labelIdBytes.length + 1];
        middle[0] = dirCode;
        System.arraycopy(labelIdBytes, 0, middle, 1, labelIdBytes.length);
        System.arraycopy(labelIdBytes, 0, middle, 1 + labelIdBytes.length, labelIdBytes.length);
        middle[middle.length - 1] = BytesBuffer.STRING_ENDING_BYTE;
        return middle;
    }

    private static byte[] indexPrefix(SchemaLabel label, Id labelId, HugeType type) {
        if (!label.enableLabelIndex()) {
            return null;
        }
        HugeType index = type == HugeType.VERTEX ? HugeType.VERTEX_LABEL_INDEX : HugeType.EDGE_LABEL_INDEX;
        Id id = BinaryElementSerializer.schemaIndexId(index, IndexLabel.label(type).id(), labelId);
        return BytesBuffer.allocate(32).writeIndexId(id, index).bytes();
    }

    private static List<File> scanFiles(FileSource source) {
        File path = FileUtils.getFile(source.path());
        if (!path.exists() || !path.canRead()) {
            throw new LoadException("Please ensure the file or directory exists and is readable: '%s'", path);
        }
        FileFilter filter = source.filter();
        List<File> files = new ArrayList<>();
        if (path.isFile()) {
            if (!filter.reserved(path.getName())) {
                throw new LoadException("No files match filter for path '%s'", path);
            }
            files.add(path);
        } else if (path.isDirectory()) {
            File[] children = path.listFiles();
            if (children == null) {
                throw new LoadException("Failed to list directory '%s'", path);
            }
            for (File child : children) {
                if (!child.isFile() || child.isHidden() || !filter.reserved(child.getName())) {
                    continue;
                }
                if (!child.canRead()) {
                    throw new LoadException("File is not readable: '%s'", child);
                }
                files.add(child);
            }
            files.sort(Comparator.comparing(File::getName));
            if (files.isEmpty()) {
                throw new LoadException("No readable files found in directory '%s'", path);
            }
        } else {
            throw new LoadException("Path is neither a regular file nor a directory: '%s'", path);
        }
        return files;
    }

    private static int indexOf(String[] header, String field) {
        for (int i = 0; i < header.length; i++) {
            if (header[i].equals(field)) {
                return i;
            }
        }
        return -1;
    }

    private static byte[] ensureCarry(byte[] carry, int carryLen, int addLen, File file, long lineNo) {
        long needed = (long) carryLen + addLen;
        if (needed > MAX_LINE_BYTES) {
            throw parseError(file, lineNo, "Line length exceeds fast-path limit %d bytes", MAX_LINE_BYTES);
        }
        if (carry == null) {
            return new byte[Math.max(256, (int) needed)];
        }
        if (carry.length >= needed) {
            return carry;
        }
        int newLen = (int) Math.min(MAX_LINE_BYTES, Math.max(needed, (long) carry.length * 2));
        return Arrays.copyOf(carry, newLen);
    }

    static long parseStrictLong(byte[] buf, int start, int end, File file, long lineNo) {
        if (start >= end) {
            throw parseError(file, lineNo, "Empty numeric vertex ID");
        }
        int i = start;
        boolean negative = false;
        if (buf[i] == '-') {
            negative = true;
            i++;
            if (i >= end) {
                throw parseError(file, lineNo, "Invalid numeric vertex ID '-'");
            }
        }
        long limit = negative ? Long.MIN_VALUE : -Long.MAX_VALUE;
        long multmin = limit / 10L;
        long result = 0L;
        while (i < end) {
            int b = buf[i++];
            if (b < '0' || b > '9') {
                throw parseError(file, lineNo, "Invalid byte 0x%02x in numeric vertex ID", b & 0xff);
            }
            int digit = b - '0';
            if (result < multmin) {
                throw parseError(file, lineNo, "Numeric vertex ID overflows signed long");
            }
            result *= 10L;
            if (result < limit + digit) {
                throw parseError(file, lineNo, "Numeric vertex ID overflows signed long");
            }
            result -= digit;
        }
        return negative ? result : -result;
    }

    static void validateStringId(byte[] buf, int start, int end, boolean isCsv, File file, long lineNo) {
        int len = end - start;
        if (len <= 0) {
            throw parseError(file, lineNo, "Empty string vertex ID");
        }
        if (len > MAX_ID_BYTES) {
            throw parseError(file, lineNo, "String vertex ID UTF-8 length %d exceeds limit %d",
                             len, MAX_ID_BYTES);
        }
        boolean hasNonAscii = false;
        for (int i = start; i < end; i++) {
            byte b = buf[i];
            if (b >= 0) {
                if (b == 0x00 || b == '"' || b == '\r' || (isCsv && b == '\\')) {
                    throw parseError(file, lineNo, "Invalid byte 0x%02x in string vertex ID", b & 0xff);
                }
            } else {
                if (b == (byte) 0xff) {
                    throw parseError(file, lineNo, "Invalid byte 0xff in string vertex ID");
                }
                hasNonAscii = true;
            }
        }
        if (hasNonAscii) {
            validateUtf8(buf, start, end, file, lineNo);
        }
    }

    private static void validateUtf8(byte[] buf, int start, int end, File file, long lineNo) {
        int i = start;
        while (i < end) {
            int b1 = buf[i++] & 0xff;
            if (b1 < 0x80) {
                continue;
            } else if (b1 >= 0xc2 && b1 <= 0xdf) {
                if (i >= end || (buf[i++] & 0xc0) != 0x80) {
                    throw parseError(file, lineNo, "Invalid UTF-8 sequence in string vertex ID");
                }
            } else if (b1 >= 0xe0 && b1 <= 0xef) {
                if (i + 1 >= end) {
                    throw parseError(file, lineNo, "Truncated UTF-8 sequence in string vertex ID");
                }
                int b2 = buf[i++] & 0xff;
                int b3 = buf[i++] & 0xff;
                if ((b2 & 0xc0) != 0x80 || (b3 & 0xc0) != 0x80 ||
                    (b1 == 0xe0 && b2 < 0xa0) || (b1 == 0xed && b2 > 0x9f)) {
                    throw parseError(file, lineNo, "Invalid UTF-8 sequence in string vertex ID");
                }
            } else if (b1 >= 0xf0 && b1 <= 0xf4) {
                if (i + 2 >= end) {
                    throw parseError(file, lineNo, "Truncated UTF-8 sequence in string vertex ID");
                }
                int b2 = buf[i++] & 0xff;
                int b3 = buf[i++] & 0xff;
                int b4 = buf[i++] & 0xff;
                if ((b2 & 0xc0) != 0x80 || (b3 & 0xc0) != 0x80 || (b4 & 0xc0) != 0x80 ||
                    (b1 == 0xf0 && b2 < 0x90) || (b1 == 0xf4 && b2 > 0x8f)) {
                    throw parseError(file, lineNo, "Invalid UTF-8 sequence in string vertex ID");
                }
            } else {
                throw parseError(file, lineNo, "Invalid UTF-8 lead byte 0x%02x in string vertex ID", b1);
            }
        }
    }

    static int encodedLongLen(long val) {
        if (~0x7ffL <= val && val <= 0x7ffL) {
            return 2;
        } else if (~0x7ffffL <= val && val <= 0x7ffffL) {
            return 3;
        } else if (~0x7ffffffL <= val && val <= 0x7ffffffL) {
            return 4;
        } else if (~0x7ffffffffL <= val && val <= 0x7ffffffffL) {
            return 5;
        } else if (~0x7ffffffffffL <= val && val <= 0x7ffffffffffL) {
            return 6;
        } else if (~0x7ffffffffffffL <= val && val <= 0x7ffffffffffffL) {
            return 7;
        } else if (~0x7ffffffffffffffL <= val && val <= 0x7ffffffffffffffL) {
            return 8;
        } else {
            return 9;
        }
    }

    static int writeNumber(byte[] out, int pos, long val) {
        int positive = val >= 0 ? 0x08 : 0x00;
        if (~0x7ffL <= val && val <= 0x7ffL) {
            out[pos++] = (byte) (0x00 | positive | ((int) (val >> 8) & 0x07));
            out[pos++] = (byte) val;
        } else if (~0x7ffffL <= val && val <= 0x7ffffL) {
            out[pos++] = (byte) (0x10 | positive | ((int) (val >> 16) & 0x07));
            out[pos++] = (byte) (val >> 8);
            out[pos++] = (byte) val;
        } else if (~0x7ffffffL <= val && val <= 0x7ffffffL) {
            out[pos++] = (byte) (0x20 | positive | ((int) (val >> 24) & 0x07));
            out[pos++] = (byte) (val >> 16);
            out[pos++] = (byte) (val >> 8);
            out[pos++] = (byte) val;
        } else if (~0x7ffffffffL <= val && val <= 0x7ffffffffL) {
            out[pos++] = (byte) (0x30 | positive | ((int) (val >> 32) & 0x07));
            out[pos++] = (byte) (val >> 24);
            out[pos++] = (byte) (val >> 16);
            out[pos++] = (byte) (val >> 8);
            out[pos++] = (byte) val;
        } else if (~0x7ffffffffffL <= val && val <= 0x7ffffffffffL) {
            out[pos++] = (byte) (0x40 | positive | ((int) (val >> 40) & 0x07));
            out[pos++] = (byte) (val >> 32);
            out[pos++] = (byte) (val >> 24);
            out[pos++] = (byte) (val >> 16);
            out[pos++] = (byte) (val >> 8);
            out[pos++] = (byte) val;
        } else if (~0x7ffffffffffffL <= val && val <= 0x7ffffffffffffL) {
            out[pos++] = (byte) (0x50 | positive | ((int) (val >> 48) & 0x07));
            out[pos++] = (byte) (val >> 40);
            out[pos++] = (byte) (val >> 32);
            out[pos++] = (byte) (val >> 24);
            out[pos++] = (byte) (val >> 16);
            out[pos++] = (byte) (val >> 8);
            out[pos++] = (byte) val;
        } else if (~0x7ffffffffffffffL <= val && val <= 0x7ffffffffffffffL) {
            out[pos++] = (byte) (0x60 | positive | ((int) (val >> 56) & 0x07));
            out[pos++] = (byte) (val >> 48);
            out[pos++] = (byte) (val >> 40);
            out[pos++] = (byte) (val >> 32);
            out[pos++] = (byte) (val >> 24);
            out[pos++] = (byte) (val >> 16);
            out[pos++] = (byte) (val >> 8);
            out[pos++] = (byte) val;
        } else {
            out[pos++] = (byte) (0x70 | positive);
            out[pos++] = (byte) (val >> 56);
            out[pos++] = (byte) (val >> 48);
            out[pos++] = (byte) (val >> 40);
            out[pos++] = (byte) (val >> 32);
            out[pos++] = (byte) (val >> 24);
            out[pos++] = (byte) (val >> 16);
            out[pos++] = (byte) (val >> 8);
            out[pos++] = (byte) val;
        }
        return pos;
    }

    static int encodedStringHeaderLen(int rawLen) {
        return (rawLen - 1) <= 0x3f ? 1 : 2;
    }

    static int writeStringId(byte[] out, int pos, byte[] raw, int rawStart, int rawLen) {
        int adj = rawLen - 1;
        if (adj <= 0x3f) {
            out[pos++] = (byte) (adj | 0x80);
        } else {
            out[pos++] = (byte) ((adj >> 8) | 0xc0);
            out[pos++] = (byte) (adj & 0xff);
        }
        System.arraycopy(raw, rawStart, out, pos, rawLen);
        return pos + rawLen;
    }

    static int hashLong(long value) {
        int hash = FNV_OFFSET;
        hash = (hash ^ (byte) (value >>> 56)) * FNV_PRIME;
        hash = (hash ^ (byte) (value >>> 48)) * FNV_PRIME;
        hash = (hash ^ (byte) (value >>> 40)) * FNV_PRIME;
        hash = (hash ^ (byte) (value >>> 32)) * FNV_PRIME;
        hash = (hash ^ (byte) (value >>> 24)) * FNV_PRIME;
        hash = (hash ^ (byte) (value >>> 16)) * FNV_PRIME;
        hash = (hash ^ (byte) (value >>> 8)) * FNV_PRIME;
        hash = (hash ^ (byte) value) * FNV_PRIME;
        return finalizeHash(hash);
    }

    static int hashBytes(int hash, byte[] buf, int off, int len) {
        for (int i = off, end = off + len; i < end; i++) {
            hash = (hash ^ buf[i]) * FNV_PRIME;
        }
        return hash;
    }

    static int finalizeHash(int hash) {
        hash += hash << 13;
        hash ^= hash >> 7;
        hash += hash << 3;
        hash ^= hash >> 17;
        hash += hash << 5;
        hash &= PartitionUtils.MAX_VALUE;
        if (hash == PartitionUtils.MAX_VALUE) {
            hash = PartitionUtils.MAX_VALUE - 1;
        }
        return hash;
    }

    private static LoadException parseError(File file, long lineNo, String format, Object... args) {
        String detail = String.format(format, args);
        return new LoadException("Fast path parse error at %s:%d: %s", file, lineNo, detail);
    }

    private static void recordFailure(AtomicReference<Throwable> firstFailure, Throwable failure) {
        if (!firstFailure.compareAndSet(null, failure)) {
            Throwable primary = firstFailure.get();
            if (primary != null && primary != failure) {
                primary.addSuppressed(failure);
            }
        }
    }

    private static void rethrowIfFailed(Throwable failure) {
        if (failure == null) {
            return;
        }
        if (failure instanceof RuntimeException runtime) {
            throw runtime;
        }
        if (failure instanceof Error error) {
            throw error;
        }
        throw new LoadException("Direct fast path failed", failure);
    }

    /**
     * Binds to HstoreGraph's package-private openBatchWorker() contract via MethodHandles so
     * this class compiles standalone in isolated workspaces before branch integration.
     */
    private static Supplier<BatchSink> bindHstoreGraph(HstoreGraph graph) {
        return bindWorkerSupplier(HstoreGraph.class, graph);
    }

    static Supplier<BatchSink> bindWorkerSupplier(Class<?> holderType, Object holder) {
        try {
            MethodHandles.Lookup lookup = MethodHandles.lookup();
            Class<?> workerType = holderType.getDeclaredMethod("openBatchWorker").getReturnType();
            MethodHandle open = lookup.findVirtual(holderType, "openBatchWorker",
                                                   MethodType.methodType(workerType));
            MethodHandle put = lookup.findVirtual(workerType, "put",
                                                  MethodType.methodType(boolean.class, String.class,
                                                                        HgOwnerKey.class, int.class, byte[].class));
            MethodHandle commit = lookup.findVirtual(workerType, "commit", MethodType.methodType(void.class));
            MethodHandle rollback = lookup.findVirtual(workerType, "rollback",
                                                       MethodType.methodType(void.class, Throwable.class));
            MethodHandle close = lookup.findVirtual(workerType, "close", MethodType.methodType(void.class));
            return () -> {
                try {
                    Object worker = open.invoke(holder);
                    return new BoundBatchSink(put.bindTo(worker), commit.bindTo(worker),
                                              rollback.bindTo(worker), close.bindTo(worker));
                } catch (Throwable t) {
                    rethrowIfFailed(t);
                    throw new AssertionError(t);
                }
            };
        } catch (ReflectiveOperationException e) {
            throw new LoadException("HstoreGraph does not expose openBatchWorker() required by --direct-fast-path", e);
        }
    }

    private static final class BoundBatchSink implements BatchSink {

        private final MethodHandle put;
        private final MethodHandle commit;
        private final MethodHandle rollback;
        private final MethodHandle close;

        BoundBatchSink(MethodHandle put, MethodHandle commit,
                       MethodHandle rollback, MethodHandle close) {
            this.put = put;
            this.commit = commit;
            this.rollback = rollback;
            this.close = close;
        }

        @Override
        public boolean put(String table, HgOwnerKey key, int code, byte[] value) {
            try {
                return (boolean) this.put.invokeExact(table, key, code, value);
            } catch (Throwable t) {
                rethrowIfFailed(t);
                throw new AssertionError(t);
            }
        }

        @Override
        public void commit() {
            try {
                this.commit.invokeExact();
            } catch (Throwable t) {
                rethrowIfFailed(t);
            }
        }

        @Override
        public void rollback(Throwable failure) {
            try {
                this.rollback.invokeExact(failure);
            } catch (Throwable t) {
                if (failure == null) {
                    rethrowIfFailed(t);
                } else if (failure != t) {
                    failure.addSuppressed(t);
                }
            }
        }

        @Override
        public void close() {
            try {
                this.close.invokeExact();
            } catch (Throwable t) {
                rethrowIfFailed(t);
            }
        }
    }

    private static final class BatchState {

        private final BatchSink sink;
        private final LoadMetrics metrics;
        private final LoadSummary summary;
        private final CompiledPlan plan;
        private final File file;
        private final int batchSize;
        private final SrcCache srcCache;
        private int batchCount;

        BatchState(BatchSink sink, LoadMetrics metrics, LoadSummary summary,
                   CompiledPlan plan, File file, int batchSize, SrcCache srcCache) {
            this.sink = sink;
            this.metrics = metrics;
            this.summary = summary;
            this.plan = plan;
            this.file = file;
            this.batchSize = batchSize;
            this.srcCache = srcCache;
        }

        void put(String table, HgOwnerKey key, int code, byte[] value) {
            boolean accepted;
            try {
                accepted = this.sink.put(table, key, code, value);
            } catch (RuntimeException | Error e) {
                this.recordInsertFailures(this.batchCount + 1);
                throw e;
            }
            if (!accepted) {
                this.recordInsertFailures(this.batchCount + 1);
                throw new LoadException("HStore rejected write to %s while loading '%s'", table, this.file);
            }
        }

        void commitBatch() {
            int count = this.batchCount;
            try {
                this.sink.commit();
            } catch (RuntimeException | Error e) {
                this.recordInsertFailures(count);
                throw e;
            }
            this.batchCount = 0;
            if (this.metrics != null) {
                this.metrics.plusReadSuccess(count);
                this.metrics.plusParseSuccess(this.plan.mapping, count);
                this.metrics.plusInsertSuccess(this.plan.mapping, count);
            }
            this.summary.plusLoaded(this.plan.elemType, count);
        }

        void recordParseFailure() {
            if (this.metrics != null) {
                this.metrics.increaseReadSuccess();
                this.metrics.increaseParseFailure(this.plan.mapping);
            }
        }

        private void recordInsertFailures(int count) {
            if (this.metrics != null) {
                this.metrics.plusReadSuccess(count);
                this.metrics.plusParseSuccess(this.plan.mapping, count);
                for (int i = 0; i < count; i++) {
                    this.metrics.increaseInsertFailure(this.plan.mapping);
                }
            }
        }
    }

    private static final class SrcCache {

        private byte[] raw;
        private byte[] enc;
        private int code;
        private int idxAfterMidHash;

        boolean matches(byte[] buf, int start, int len) {
            return this.raw != null && this.raw.length == len &&
                   Arrays.equals(this.raw, 0, len, buf, start, start + len);
        }

        void store(byte[] raw, byte[] enc, int code, int idxAfterMidHash) {
            this.raw = raw;
            this.enc = enc;
            this.code = code;
            this.idxAfterMidHash = idxAfterMidHash;
        }
    }

    private static final class FileTask {

        private final InputStruct struct;
        private final CompiledPlan plan;
        private final File file;

        FileTask(InputStruct struct, CompiledPlan plan, File file) {
            this.struct = struct;
            this.plan = plan;
            this.file = file;
        }
    }

    private static final class CompiledPlan {

        private final FileSource source;
        private final ElementMapping mapping;
        private final ElemType elemType;
        private final boolean isVertex;
        private final byte delim;
        private final boolean isCsv;
        private final boolean skipDefaultComments;
        private final int srcCol;
        private final int dstCol;
        private final boolean srcNumeric;
        private final boolean dstNumeric;
        private final byte[] vertexValue;
        private final byte[] middleOut;
        private final byte[] middleIn;
        private final byte[] indexPrefix;
        private final int prefixHash;
        private final int prefixEdgeHash;

        CompiledPlan(FileSource source, ElementMapping mapping, ElemType elemType, boolean isVertex,
                     byte delim, boolean isCsv, boolean skipDefaultComments, int srcCol, int dstCol,
                     boolean srcNumeric, boolean dstNumeric, byte[] vertexValue, byte[] middleOut,
                     byte[] middleIn, byte[] indexPrefix, int prefixHash, int prefixEdgeHash) {
            this.source = source;
            this.mapping = mapping;
            this.elemType = elemType;
            this.isVertex = isVertex;
            this.delim = delim;
            this.isCsv = isCsv;
            this.skipDefaultComments = skipDefaultComments;
            this.srcCol = srcCol;
            this.dstCol = dstCol;
            this.srcNumeric = srcNumeric;
            this.dstNumeric = dstNumeric;
            this.vertexValue = vertexValue;
            this.middleOut = middleOut;
            this.middleIn = middleIn;
            this.indexPrefix = indexPrefix;
            this.prefixHash = prefixHash;
            this.prefixEdgeHash = prefixEdgeHash;
        }
    }
}
