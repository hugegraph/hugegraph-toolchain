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

package org.apache.hugegraph.loader.bypass;

import java.io.File;
import java.io.IOException;
import java.lang.reflect.Field;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;

import org.apache.hugegraph.backend.BackendColumn;
import org.apache.hugegraph.id.EdgeId;
import org.apache.hugegraph.id.Id;
import org.apache.hugegraph.id.IdGenerator;
import org.apache.hugegraph.loader.builder.Record;
import org.apache.hugegraph.loader.builder.SchemaCache;
import org.apache.hugegraph.loader.constant.Constants;
import org.apache.hugegraph.loader.exception.LoadException;
import org.apache.hugegraph.loader.executor.DirectWriter;
import org.apache.hugegraph.loader.executor.LoadContext;
import org.apache.hugegraph.loader.executor.LoadOptions;
import org.apache.hugegraph.loader.mapping.EdgeMapping;
import org.apache.hugegraph.loader.mapping.InputStruct;
import org.apache.hugegraph.loader.mapping.LoadMapping;
import org.apache.hugegraph.loader.mapping.VertexMapping;
import org.apache.hugegraph.loader.metrics.LoadMetrics;
import org.apache.hugegraph.loader.source.file.Compression;
import org.apache.hugegraph.loader.source.file.FileFormat;
import org.apache.hugegraph.loader.source.file.FileSource;
import org.apache.hugegraph.loader.source.file.ListFormat;
import org.apache.hugegraph.loader.source.file.SkippedLine;
import org.apache.hugegraph.loader.source.graph.GraphSource;
import org.apache.hugegraph.pd.common.PartitionUtils;
import org.apache.hugegraph.serializer.BinaryElementSerializer;
import org.apache.hugegraph.serializer.BytesBuffer;
import org.apache.hugegraph.store.HgOwnerKey;
import org.apache.hugegraph.store.constant.HugeServerTables;
import org.apache.hugegraph.struct.schema.IndexLabel;
import org.apache.hugegraph.structure.constant.Frequency;
import org.apache.hugegraph.structure.graph.UpdateStrategy;
import org.apache.hugegraph.structure.schema.EdgeLabel;
import org.apache.hugegraph.structure.schema.SchemaLabel;
import org.apache.hugegraph.structure.schema.VertexLabel;
import org.apache.hugegraph.type.HugeType;
import org.apache.hugegraph.type.define.Directions;
import org.junit.Assert;
import org.junit.Before;
import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;

public class HstoreFastFileLoaderTest {

    @Rule
    public TemporaryFolder temp = new TemporaryFolder();

    private SchemaCache schema;

    @Before
    public void setup() {
        VertexLabel numIdx = new VertexLabel.BuilderImpl("numIdx", null).id(1L)
                                            .useCustomizeNumberId().enableLabelIndex(true).build();
        VertexLabel numNoIdx = new VertexLabel.BuilderImpl("numNoIdx", null).id(2L)
                                              .useCustomizeNumberId().enableLabelIndex(false).build();
        VertexLabel strIdx = new VertexLabel.BuilderImpl("strIdx", null).id(3L)
                                            .useCustomizeStringId().enableLabelIndex(true).build();
        VertexLabel strNoIdx = new VertexLabel.BuilderImpl("strNoIdx", null).id(4L)
                                              .useCustomizeStringId().enableLabelIndex(false).build();
        EdgeLabel nnIdx = new EdgeLabel.BuilderImpl("nnIdx", null).id(10L)
                                       .link("numIdx", "numIdx").singleTime().enableLabelIndex(true).build();
        EdgeLabel nnNoIdx = new EdgeLabel.BuilderImpl("nnNoIdx", null).id(11L)
                                         .link("numNoIdx", "numNoIdx").singleTime().enableLabelIndex(false).build();
        EdgeLabel ssIdx = new EdgeLabel.BuilderImpl("ssIdx", null).id(12L)
                                       .link("strIdx", "strIdx").singleTime().enableLabelIndex(true).build();
        EdgeLabel ssNoIdx = new EdgeLabel.BuilderImpl("ssNoIdx", null).id(13L)
                                         .link("strNoIdx", "strNoIdx").singleTime().enableLabelIndex(false).build();
        EdgeLabel nsIdx = new EdgeLabel.BuilderImpl("nsIdx", null).id(14L)
                                       .link("numIdx", "strIdx").singleTime().enableLabelIndex(true).build();
        EdgeLabel snNoIdx = new EdgeLabel.BuilderImpl("snNoIdx", null).id(15L)
                                         .link("strNoIdx", "numNoIdx").singleTime().enableLabelIndex(false).build();
        this.schema = new SchemaCache(List.of(),
                                      List.of(numIdx, numNoIdx, strIdx, strNoIdx),
                                      List.of(nnIdx, nnNoIdx, ssIdx, ssNoIdx, nsIdx, snNoIdx));
    }

    @Test
    public void testLoadOptionsDefaultsAndValidation() throws IOException {
        LoadOptions defaults = new LoadOptions();
        Assert.assertFalse(defaults.direct);
        Assert.assertFalse(defaults.directFastPath);
        Assert.assertFalse(defaults.directSrcCache);

        File mapping = this.temp.newFile("mapping.json");
        Files.writeString(mapping.toPath(), "{\"version\":\"2.0\",\"structs\":[]}", StandardCharsets.UTF_8);
        LoadOptions parsed = LoadOptions.parseOptions(new String[]{
            "--file", mapping.getPath(),
            "--direct", "true",
            "--pd-peers", "127.0.0.1:8686",
            "--direct-fast-path", "true",
            "--direct-src-cache", "true"
        });
        Assert.assertTrue(parsed.direct);
        Assert.assertTrue(parsed.directFastPath);
        Assert.assertTrue(parsed.directSrcCache);

        assertValidateFails(false, true, false);
        assertValidateFails(false, false, true);
        assertValidateFails(false, true, true);
        assertValidateFails(true, false, true);

        LoadOptions ok = baseOptions(false);
        Assert.assertEquals(HstoreGraph.class, DirectWriter.validate(ok, List.of()).getDeclaringClass());
        ok.directSrcCache = true;
        Assert.assertEquals(HstoreGraph.class, DirectWriter.validate(ok, List.of()).getDeclaringClass());

        LoadOptions bad = baseOptions(false);
        bad.failureMode = true;
        assertThrowsLoad(() -> DirectWriter.validate(bad, List.of()));
        bad.failureMode = false;
        bad.incrementalMode = true;
        assertThrowsLoad(() -> DirectWriter.validate(bad, List.of()));
        bad.incrementalMode = false;
        bad.usePrefilter = true;
        assertThrowsLoad(() -> DirectWriter.validate(bad, List.of()));
        bad.usePrefilter = false;
        bad.maxReadLines = 10L;
        assertThrowsLoad(() -> DirectWriter.validate(bad, List.of()));
        bad.maxReadLines = Constants.NO_LIMIT;
        bad.startFile = 1;
        assertThrowsLoad(() -> DirectWriter.validate(bad, List.of()));
        bad.startFile = 0;
        bad.endFile = 2;
        assertThrowsLoad(() -> DirectWriter.validate(bad, List.of()));
        bad.endFile = -1;
        bad.vertexEdgeLimit = 5L;
        assertThrowsLoad(() -> DirectWriter.validate(bad, List.of()));
        bad.vertexEdgeLimit = Constants.NO_LIMIT;
        bad.batchSize = 0;
        assertThrowsLoad(() -> HstoreFastFileLoader.validate(bad, List.of()));
    }

    @Test
    public void testDirectWriterHookOverridesFallback() {
        AtomicBoolean invoked = new AtomicBoolean();
        DirectWriter custom = new DirectWriter() {
            @Override
            public void validate(String label, boolean vertices) {
            }

            @Override
            public void write(List<Record> batch, boolean vertices) {
            }

            @Override
            public boolean loadDirectFast(LoadContext context, List<InputStruct> structs) {
                invoked.set(true);
                return true;
            }

            @Override
            public void close() {
            }
        };
        DirectWriter.loadFast(custom, LoadContext.forOffline(baseOptions(false), this.schema), List.of());
        Assert.assertTrue(invoked.get());
    }

    @Test
    public void testNumericVerticesAllWidthsAndBoundaries() throws IOException {
        long[] ids = new long[]{
            0L, -1L, 1L, 2047L, 2048L, -2048L, -2049L,
            524287L, 524288L, -524288L, -524289L,
            134217727L, 134217728L, -134217728L, -134217729L,
            0x7ffffffffL, 0x800000000L, -0x800000000L, -0x800000001L,
            0x7ffffffffffL, 0x80000000000L, -0x80000000000L, -0x80000000001L,
            0x7ffffffffffffL, 0x8000000000000L, -0x8000000000000L, -0x8000000000001L,
            0x7ffffffffffffffL, 0x800000000000000L, -0x800000000000000L, -0x800000000000001L,
            0x8080808080808080L, Long.MAX_VALUE, Long.MIN_VALUE
        };
        StringBuilder content = new StringBuilder("-0\r\n");
        for (long id : ids) {
            content.append(id).append('\n');
        }
        // Remove trailing newline to also verify EOF without newline.
        content.setLength(content.length() - 1);
        File file = writeFile("nums.csv", content.toString());

        for (String label : new String[]{"numIdx", "numNoIdx"}) {
            boolean indexed = "numIdx".equals(label);
            RecordingSink sink = new RecordingSink();
            InputStruct struct = vertexStruct("v", file, FileFormat.CSV, ",", label);
            LoadOptions options = baseOptions(false);
            options.batchSize = 7;
            LoadContext context = newContext(options, struct);
            HstoreFastFileLoader.load(() -> sink, context, List.of(struct), 11);

            int expectedRows = ids.length + 1;
            Assert.assertEquals(expectedRows, context.summary().vertexLoaded());
            Assert.assertEquals(expectedRows, context.summary().metrics(struct).readSuccess());
            Assert.assertEquals(0, context.summary().totalParseFailures());
            Assert.assertEquals((expectedRows + 6) / 7, sink.commits.get());
            Assert.assertEquals(1, sink.closes.get());

            int step = indexed ? 2 : 1;
            Assert.assertEquals(expectedRows * step, sink.puts.size());
            long labelId = this.schema.getVertexLabel(label).id();
            assertVertexPut(sink.puts.get(0), 0L, labelId);
            if (indexed) {
                assertIndexPut(sink.puts.get(1), HugeType.VERTEX_LABEL_INDEX, HugeType.VERTEX,
                               labelId, IdGenerator.of(0L));
            }
            for (int i = 0; i < ids.length; i++) {
                int base = (i + 1) * step;
                assertVertexPut(sink.puts.get(base), ids[i], labelId);
                if (indexed) {
                    assertIndexPut(sink.puts.get(base + 1), HugeType.VERTEX_LABEL_INDEX, HugeType.VERTEX,
                                   labelId, IdGenerator.of(ids[i]));
                }
            }
        }
    }

    @Test
    public void testStringVerticesBoundariesAndUtf8() throws IOException {
        String s1 = "a";
        String s63 = "b".repeat(63);
        String s64 = "c".repeat(64);
        String s65 = "d".repeat(65);
        String s128 = "e".repeat(Constants.VERTEX_ID_LIMIT);
        String twoByte = "café-naïve";
        String cjk = "中".repeat(42); // 126 bytes UTF-8
        String emoji = "\uD83D\uDE00".repeat(32); // 32 * 4 = 128 bytes UTF-8
        List<String> values = List.of(s1, s63, s64, s65, s128, twoByte, cjk, emoji);
        File file = writeFile("strs.csv", String.join("\r\n", values));

        for (String label : new String[]{"strIdx", "strNoIdx"}) {
            boolean indexed = "strIdx".equals(label);
            RecordingSink sink = new RecordingSink();
            InputStruct struct = vertexStruct("vs", file, FileFormat.CSV, ",", label);
            LoadOptions options = baseOptions(false);
            options.batchSize = 3;
            LoadContext context = newContext(options, struct);
            // Tiny chunk size forces multi-byte UTF-8 and CRLF splits across chunk boundaries.
            HstoreFastFileLoader.load(() -> sink, context, List.of(struct), 5);

            Assert.assertEquals(values.size(), context.summary().vertexLoaded());
            Assert.assertEquals(3, sink.commits.get());
            int step = indexed ? 2 : 1;
            long labelId = this.schema.getVertexLabel(label).id();
            for (int i = 0; i < values.size(); i++) {
                String id = values.get(i);
                int base = i * step;
                assertVertexPut(sink.puts.get(base), id, labelId);
                if (indexed) {
                    assertIndexPut(sink.puts.get(base + 1), HugeType.VERTEX_LABEL_INDEX, HugeType.VERTEX,
                                   labelId, IdGenerator.of(id));
                }
            }
        }
    }

    @Test
    public void testEdgesAllEndpointMixesCacheModesAndReversedColumns() throws IOException {
        List<String[]> sortedNum = List.of(
                new String[]{"1", "2"}, new String[]{"1", "2048"},
                new String[]{"1", String.valueOf(Long.MIN_VALUE)},
                new String[]{"999999999999", String.valueOf(Long.MAX_VALUE)},
                new String[]{"999999999999", "-1"});
        List<String[]> unsortedNum = List.of(
                new String[]{"100", "2"}, new String[]{"-5", "100"}, new String[]{"100", "3"});
        List<String[]> sortedStr = List.of(
                new String[]{"123e4567-e89b-12d3-a456-426614174000", "中".repeat(22)},
                new String[]{"123e4567-e89b-12d3-a456-426614174000", "e".repeat(64)},
                new String[]{"123e4567-e89b-12d3-a456-426614174000", "e".repeat(65)},
                new String[]{"\uD83D\uDE00".repeat(32), "café"},
                new String[]{"\uD83D\uDE00".repeat(32), "x".repeat(128)});
        List<String[]> unsortedStr = List.of(
                new String[]{"zeta", "alpha"}, new String[]{"beta", "gamma"}, new String[]{"zeta", "delta"});
        List<String[]> mixedNS = List.of(
                new String[]{"42", "acct-1"}, new String[]{"42", "中".repeat(10)},
                new String[]{String.valueOf(Long.MIN_VALUE), "x".repeat(65)});
        List<String[]> mixedSN = List.of(
                new String[]{"acct-1", "42"}, new String[]{"acct-1", "-99"},
                new String[]{"\uD83D\uDE00", String.valueOf(Long.MAX_VALUE)});

        checkEdges("nnIdx", true, true, sortedNum, FileFormat.CSV, ",", false);
        checkEdges("nnNoIdx", true, true, unsortedNum, FileFormat.TEXT, "\t", false);
        checkEdges("ssIdx", false, false, sortedStr, FileFormat.CSV, ",", false);
        checkEdges("ssNoIdx", false, false, unsortedStr, FileFormat.TEXT, "|", true);
        checkEdges("nsIdx", true, false, mixedNS, FileFormat.CSV, ",", false);
        checkEdges("snNoIdx", false, true, mixedSN, FileFormat.TEXT, "|", true);
    }

    private void checkEdges(String label, boolean srcNum, boolean dstNum, List<String[]> rows,
                            FileFormat format, String delim, boolean reverseCols) throws IOException {
        EdgeLabel edgeLabel = this.schema.getEdgeLabel(label);
        boolean indexed = edgeLabel.enableLabelIndex();
        StringBuilder sb = new StringBuilder();
        for (int i = 0; i < rows.size(); i++) {
            String[] row = rows.get(i);
            sb.append(reverseCols ? row[1] : row[0]).append(delim).append(reverseCols ? row[0] : row[1]);
            sb.append(i % 2 == 0 ? "\r\n" : "\n");
        }
        // Remove the final line ending (\r\n or \n) to also verify EOF without newline.
        sb.setLength(sb.length() - (rows.size() % 2 == 1 ? 2 : 1));
        File file = writeFile(label + ".dat", sb.toString());

        RecordingSink noCacheSink = runEdgeLoad(file, format, delim, label, reverseCols, false, 7, rows.size());
        RecordingSink cachedSink = runEdgeLoad(file, format, delim, label, reverseCols, true, 7, rows.size());

        Assert.assertEquals(noCacheSink.puts.size(), cachedSink.puts.size());
        int step = indexed ? 3 : 2;
        Assert.assertEquals(rows.size() * step, noCacheSink.puts.size());
        for (int i = 0; i < noCacheSink.puts.size(); i++) {
            CapturedPut a = noCacheSink.puts.get(i);
            CapturedPut b = cachedSink.puts.get(i);
            Assert.assertEquals(a.table, b.table);
            Assert.assertEquals(a.code, b.code);
            Assert.assertArrayEquals(a.key, b.key);
            Assert.assertArrayEquals(a.value, b.value);
        }

        Id labelId = IdGenerator.of(edgeLabel.id());
        for (int i = 0; i < rows.size(); i++) {
            String[] row = rows.get(i);
            Id from = srcNum ? IdGenerator.of(Long.parseLong(row[0])) : IdGenerator.of(row[0]);
            Id to = dstNum ? IdGenerator.of(Long.parseLong(row[1])) : IdGenerator.of(row[1]);
            EdgeId out = new EdgeId(from, Directions.OUT, labelId, labelId, "", to);
            int base = i * step;
            assertEdgePut(noCacheSink.puts.get(base), HugeServerTables.OUT_EDGE_TABLE, out);
            assertEdgePut(noCacheSink.puts.get(base + 1), HugeServerTables.IN_EDGE_TABLE, out.switchDirection());
            if (indexed) {
                assertIndexPut(noCacheSink.puts.get(base + 2), HugeType.EDGE_LABEL_INDEX, HugeType.EDGE,
                               edgeLabel.id(), out);
            }
        }
    }

    private RecordingSink runEdgeLoad(File file, FileFormat format, String delim, String label,
                                      boolean reverseCols, boolean srcCache, int chunkSize, int expectedRows) {
        RecordingSink sink = new RecordingSink();
        InputStruct struct = edgeStruct("e-" + label, file, format, delim, label, reverseCols);
        LoadOptions options = baseOptions(srcCache);
        options.batchSize = 2;
        LoadContext context = newContext(options, struct);
        HstoreFastFileLoader.load(() -> sink, context, List.of(struct), chunkSize);
        Assert.assertEquals(0, context.summary().totalParseFailures());
        Assert.assertEquals(expectedRows, context.summary().edgeLoaded());
        return sink;
    }

    @Test
    public void testDirectoryParallelLoadingCommentsAndEmptyFile() throws IOException {
        File dir = this.temp.newFolder("edges-dir");
        Files.writeString(dir.toPath().resolve("a.csv"), "# comment\n// comment2\n\n1,2\n3,4\n",
                          StandardCharsets.UTF_8);
        Files.writeString(dir.toPath().resolve("b.csv"), "5,6\r\n7,8", StandardCharsets.UTF_8);
        Files.writeString(dir.toPath().resolve("c.csv"), "", StandardCharsets.UTF_8);
        Files.writeString(dir.toPath().resolve(".hidden.csv"), "bad,row\n", StandardCharsets.UTF_8);
        Assert.assertTrue(new File(dir, "subdir").mkdir());

        InputStruct struct = edgeStruct("dir-e", dir, FileFormat.CSV, ",", "nnIdx", false);
        LoadOptions options = baseOptions(true);
        options.parseThreads = 2;
        options.batchInsertThreads = 2;
        options.batchSize = 10;
        LoadContext context = newContext(options, struct);
        RecordingSink sink = new RecordingSink();

        HstoreFastFileLoader.load(() -> sink, context, List.of(struct), 4);
        Assert.assertEquals(4L, context.summary().edgeLoaded());
        Assert.assertEquals(12, sink.puts.size());
        Assert.assertEquals(0, context.summary().totalParseFailures());

        // Custom empty skipped_line regex disables skipping blank/# lines.
        File blank = writeFile("blank.csv", "\n1\n");
        InputStruct strictStruct = vertexStruct("strict", blank, FileFormat.CSV, ",", "numIdx");
        SkippedLine none = new SkippedLine();
        none.regex("");
        ((FileSource) strictStruct.input()).skippedLine(none);
        LoadContext strictCtx = newContext(baseOptions(false), strictStruct);
        assertThrowsLoad(() -> HstoreFastFileLoader.load(RecordingSink::new, strictCtx, List.of(strictStruct)));

        // Non-empty directory with only hidden/subdirectories fails loudly.
        File hiddenOnly = this.temp.newFolder("hidden-only");
        Files.writeString(hiddenOnly.toPath().resolve(".ignore"), "1,2\n", StandardCharsets.UTF_8);
        InputStruct hiddenStruct = edgeStruct("hd", hiddenOnly, FileFormat.CSV, ",", "nnIdx", false);
        LoadContext hiddenCtx = newContext(baseOptions(false), hiddenStruct);
        assertThrowsLoad(() -> HstoreFastFileLoader.load(RecordingSink::new, hiddenCtx, List.of(hiddenStruct)));
    }

    @Test
    public void testEmptyFileProducesZeroCommits() throws IOException {
        File empty = writeFile("empty.csv", "");
        InputStruct struct = vertexStruct("empty", empty, FileFormat.CSV, ",", "numIdx");
        LoadContext context = newContext(baseOptions(false), struct);
        RecordingSink sink = new RecordingSink();
        HstoreFastFileLoader.load(() -> sink, context, List.of(struct), 8);
        Assert.assertEquals(0L, context.summary().vertexLoaded());
        Assert.assertEquals(0, sink.puts.size());
        Assert.assertEquals(0, sink.commits.get());
    }

    @Test
    public void testParseRejectionsAndRollbackMetrics() throws IOException {
        String[] badNumeric = new String[]{
            "9223372036854775808", "-9223372036854775809", "+1", " 1", "1 ", "-",
            "abc", "\"1\"", "1,2", "\u0661", "1\r2"
        };
        for (int i = 0; i < badNumeric.length; i++) {
            File file = writeFile("bad-num-" + i + ".csv", badNumeric[i] + "\n");
            InputStruct struct = vertexStruct("bn" + i, file, FileFormat.CSV, ",", "numIdx");
            assertParseRejected(struct, baseOptions(false), file);
        }

        String[] badString = new String[]{
            "\"abc\"", "a\\b", "a,b", "a".repeat(Constants.VERTEX_ID_LIMIT + 1),
            "中".repeat(43), "\uD83D\uDE00".repeat(33)
        };
        for (int i = 0; i < badString.length; i++) {
            File file = writeFile("bad-str-" + i + ".csv", badString[i] + "\n");
            InputStruct struct = vertexStruct("bs" + i, file, FileFormat.CSV, ",", "strIdx");
            assertParseRejected(struct, baseOptions(false), file);
        }

        byte[][] badRaw = new byte[][]{
            new byte[]{'a', 0x00, 'b', '\n'},
            new byte[]{'a', (byte) 0xff, 'b', '\n'},
            new byte[]{(byte) 0xc0, (byte) 0x80, '\n'},
            new byte[]{(byte) 0x80, '\n'},
            new byte[]{(byte) 0xed, (byte) 0xa0, (byte) 0x80, '\n'},
            new byte[]{'a', '\r', 'b', '\n'},
            new byte[]{'a', '\r'}
        };
        for (int i = 0; i < badRaw.length; i++) {
            File file = this.temp.newFile("bad-raw-" + i + ".csv");
            Files.write(file.toPath(), badRaw[i]);
            InputStruct struct = vertexStruct("br" + i, file, FileFormat.CSV, ",", "strNoIdx");
            assertParseRejected(struct, baseOptions(false), file);
        }

        String[] badEdges = new String[]{
            "1\n", "1,2,3\n", ",2\n", "1,\n", "1,\"2\"\n", "\"1,2\",3\n"
        };
        for (int i = 0; i < badEdges.length; i++) {
            File file = writeFile("bad-edge-" + i + ".csv", badEdges[i]);
            InputStruct struct = edgeStruct("be" + i, file, FileFormat.CSV, ",", "nsIdx", false);
            assertParseRejected(struct, baseOptions(true), file);
        }

        // First batch (2 lines) commits; line 4 fails inside batch 2 -> batch 2 rolls back.
        File mixed = writeFile("rollback.csv", "1,2\n1,3\n2,4\n2,bad\n");
        InputStruct struct = edgeStruct("rb", mixed, FileFormat.CSV, ",", "nnIdx", false);
        LoadOptions options = baseOptions(true);
        options.batchSize = 2;
        LoadContext context = newContext(options, struct);
        RecordingSink sink = new RecordingSink();
        LoadException ex = assertThrowsLoad(() -> HstoreFastFileLoader.load(() -> sink, context, List.of(struct), 6));
        Assert.assertTrue(ex.getMessage().contains(mixed.getName() + ":4"));
        Assert.assertEquals(1, sink.commits.get());
        Assert.assertEquals(1, sink.rollbacks.get());
        Assert.assertEquals(2L, context.summary().edgeLoaded());
        LoadMetrics metrics = context.summary().metrics(struct);
        Assert.assertEquals(1L, metrics.totalParseFailures());
        Assert.assertEquals(2L, metrics.insertSuccess(struct.edges().get(0)));
        Assert.assertTrue(context.stopped());
    }

    @Test
    public void testSinkRejectAndCommitFailureRollback() throws IOException {
        File file = writeFile("sink-err.csv", "1\n2\n");
        InputStruct struct = vertexStruct("se", file, FileFormat.CSV, ",", "numNoIdx");
        LoadOptions options = baseOptions(false);
        options.batchSize = 2;

        RecordingSink rejectSink = new RecordingSink();
        rejectSink.acceptPuts = false;
        LoadContext ctx1 = newContext(options, struct);
        assertThrowsLoad(() -> HstoreFastFileLoader.load(() -> rejectSink, ctx1, List.of(struct)));
        Assert.assertEquals(1, rejectSink.rollbacks.get());
        Assert.assertEquals(0L, ctx1.summary().vertexLoaded());
        Assert.assertEquals(1L, ctx1.summary().totalInsertFailures());

        RecordingSink commitFail = new RecordingSink();
        commitFail.commitFailure = new RuntimeException("boom");
        LoadContext ctx2 = newContext(options, struct);
        try {
            HstoreFastFileLoader.load(() -> commitFail, ctx2, List.of(struct));
            Assert.fail("Expected commit failure");
        } catch (RuntimeException expected) {
            Assert.assertEquals("boom", expected.getMessage());
        }
        Assert.assertEquals(1, commitFail.rollbacks.get());
        Assert.assertEquals(0L, ctx2.summary().vertexLoaded());
        Assert.assertEquals(2L, ctx2.summary().totalInsertFailures());

        // Rollback throwing must preserve the original failure, attach suppressed, and skip close().
        RecordingSink rollbackFail = new RecordingSink();
        rollbackFail.commitFailure = new RuntimeException("primary-commit");
        rollbackFail.rollbackFailure = new RuntimeException("secondary-rollback");
        LoadContext ctx3 = newContext(options, struct);
        try {
            HstoreFastFileLoader.load(() -> rollbackFail, ctx3, List.of(struct));
            Assert.fail("Expected primary commit failure");
        } catch (RuntimeException expected) {
            Assert.assertEquals("primary-commit", expected.getMessage());
            Assert.assertEquals(1, expected.getSuppressed().length);
            Assert.assertEquals("secondary-rollback", expected.getSuppressed()[0].getMessage());
        }
        Assert.assertEquals(1, rollbackFail.rollbacks.get());
        Assert.assertEquals(0, rollbackFail.closes.get());
        Assert.assertTrue(ctx3.stopped());
        Assert.assertFalse(ctx3.noError());
    }

    @Test
    public void testIneligibleSourcesAndSchemasRejected() throws Exception {
        File file = writeFile("valid.csv", "1\n");

        // Non-FILE source
        InputStruct graphStruct = new InputStruct(List.of(vertexMapping("numIdx", "id")), List.of());
        graphStruct.id("g");
        graphStruct.input(new GraphSource());
        assertThrowsLoad(() -> HstoreFastFileLoader.validate(baseOptions(false), List.of(graphStruct)));

        // JSON format
        InputStruct jsonStruct = vertexStruct("j", file, FileFormat.JSON, null, "numIdx");
        assertThrowsLoad(() -> HstoreFastFileLoader.validate(baseOptions(false), List.of(jsonStruct)));

        // Compression
        InputStruct gzStruct = vertexStruct("gz", file, FileFormat.CSV, ",", "numIdx");
        ((FileSource) gzStruct.input()).compression(Compression.GZIP);
        assertThrowsLoad(() -> HstoreFastFileLoader.validate(baseOptions(false), List.of(gzStruct)));

        // Non-UTF-8 charset
        InputStruct latinStruct = vertexStruct("lat", file, FileFormat.CSV, ",", "numIdx");
        ((FileSource) latinStruct.input()).charset("ISO-8859-1");
        assertThrowsLoad(() -> HstoreFastFileLoader.validate(baseOptions(false), List.of(latinStruct)));

        // Multi-byte / invalid delimiters
        for (String delim : new String[]{"||", "中", "\n", "\r", "\""}) {
            InputStruct badDelim = vertexStruct("d", file, FileFormat.TEXT, delim, "numIdx");
            assertThrowsLoad(() -> HstoreFastFileLoader.validate(baseOptions(false), List.of(badDelim)));
        }

        // Custom skipped_line regex
        InputStruct badSkip = vertexStruct("sk", file, FileFormat.CSV, ",", "numIdx");
        SkippedLine customSkip = new SkippedLine();
        customSkip.regex("^#.*");
        ((FileSource) badSkip.input()).skippedLine(customSkip);
        assertThrowsLoad(() -> HstoreFastFileLoader.validate(baseOptions(false), List.of(badSkip)));

        // Header missing or has_header=true or null
        InputStruct noHeader = vertexStruct("nh", file, FileFormat.CSV, ",", "numIdx");
        ((FileSource) noHeader.input()).header((String[]) null);
        assertThrowsLoad(() -> HstoreFastFileLoader.validate(baseOptions(false), List.of(noHeader)));

        InputStruct hasHeader = vertexStruct("hh", file, FileFormat.CSV, ",", "numIdx");
        ((FileSource) hasHeader.input()).hasHeader(true);
        assertThrowsLoad(() -> HstoreFastFileLoader.validate(baseOptions(false), List.of(hasHeader)));

        InputStruct nullHasHeader = vertexStruct("nhh", file, FileFormat.CSV, ",", "numIdx");
        Field hasHeaderField = FileSource.class.getDeclaredField("hasHeader");
        hasHeaderField.setAccessible(true);
        hasHeaderField.set(nullHasHeader.input(), null);
        assertThrowsLoad(() -> HstoreFastFileLoader.validate(baseOptions(false), List.of(nullHasHeader)));

        // list_format
        InputStruct listFmt = vertexStruct("lf", file, FileFormat.CSV, ",", "numIdx");
        ((FileSource) listFmt.input()).listFormat(new ListFormat());
        assertThrowsLoad(() -> HstoreFastFileLoader.validate(baseOptions(false), List.of(listFmt)));

        // Multiple active mappings
        InputStruct multi = new InputStruct(List.of(vertexMapping("numIdx", "id"), vertexMapping("strIdx", "id")),
                                            List.of());
        multi.id("multi");
        multi.input(fileSource(file, FileFormat.CSV, ",", new String[]{"id"}));
        assertThrowsLoad(() -> HstoreFastFileLoader.validate(baseOptions(false), List.of(multi)));

        // ElementMapping unsupported options
        InputStruct mapFields = vertexStruct("mf", file, FileFormat.CSV, ",", "numIdx");
        mapFields.vertices().get(0).mappingFields(Map.of("id", "x"));
        assertThrowsLoad(() -> HstoreFastFileLoader.validate(baseOptions(false), List.of(mapFields)));

        InputStruct mapVals = vertexStruct("mv", file, FileFormat.CSV, ",", "numIdx");
        mapVals.vertices().get(0).mappingValues(Map.of("id", Map.of("1", "2")));
        assertThrowsLoad(() -> HstoreFastFileLoader.validate(baseOptions(false), List.of(mapVals)));

        InputStruct sel = vertexStruct("sel", file, FileFormat.CSV, ",", "numIdx");
        sel.vertices().get(0).selectedFields(Set.of("id"));
        assertThrowsLoad(() -> HstoreFastFileLoader.validate(baseOptions(false), List.of(sel)));

        InputStruct ign = vertexStruct("ign", file, FileFormat.CSV, ",", "numIdx");
        ign.vertices().get(0).ignoredFields(Set.of("id"));
        assertThrowsLoad(() -> HstoreFastFileLoader.validate(baseOptions(false), List.of(ign)));

        InputStruct nullVals = vertexStruct("nv", file, FileFormat.CSV, ",", "numIdx");
        nullVals.vertices().get(0).nullValues(Set.of("NULL"));
        assertThrowsLoad(() -> HstoreFastFileLoader.validate(baseOptions(false), List.of(nullVals)));

        InputStruct upd = vertexStruct("upd", file, FileFormat.CSV, ",", "numIdx");
        upd.vertices().get(0).updateStrategies(Map.of("x", UpdateStrategy.SUM));
        assertThrowsLoad(() -> HstoreFastFileLoader.validate(baseOptions(false), List.of(upd)));

        InputStruct unfold = new InputStruct(List.of(new VertexMapping("id", true)), List.of());
        unfold.id("unfold");
        unfold.vertices().get(0).label("numIdx");
        unfold.input(fileSource(file, FileFormat.CSV, ",", new String[]{"id"}));
        assertThrowsLoad(() -> HstoreFastFileLoader.validate(baseOptions(false), List.of(unfold)));

        // Unsupported schemas (property, TTL, secondary index, non-SINGLE edge, sort keys)
        VertexLabel withProp = new VertexLabel.BuilderImpl("withProp", null).id(20L)
                                              .useCustomizeNumberId().properties("name").build();
        VertexLabel withTtl = new VertexLabel.BuilderImpl("withTtl", null).id(21L)
                                             .useCustomizeNumberId().ttl(10L).build();
        VertexLabel indexed = new VertexLabel.BuilderImpl("indexed", null).id(22L)
                                             .useCustomizeNumberId().build();
        Field indexLabelsField = SchemaLabel.class.getDeclaredField("indexLabels");
        indexLabelsField.setAccessible(true);
        indexLabelsField.set(indexed, new java.util.ArrayList<>(List.of("byName")));
        EdgeLabel multiEdge = new EdgeLabel.BuilderImpl("multiEdge", null).id(23L)
                                           .link("numIdx", "numIdx").frequency(Frequency.MULTIPLE).build();
        EdgeLabel sortEdge = new EdgeLabel.BuilderImpl("sortEdge", null).id(24L)
                                          .link("numIdx", "numIdx").frequency(Frequency.MULTIPLE)
                                          .sortKeys("ts").build();
        SchemaCache badSchema = new SchemaCache(List.of(),
                                                List.of(this.schema.getVertexLabel("numIdx"),
                                                        withProp, withTtl, indexed),
                                                List.of(multiEdge, sortEdge));
        for (String v : new String[]{"withProp", "withTtl", "indexed"}) {
            InputStruct s = vertexStruct(v, file, FileFormat.CSV, ",", v);
            LoadContext ctx = LoadContext.forOffline(baseOptions(false), badSchema);
            assertThrowsLoad(() -> HstoreFastFileLoader.load(RecordingSink::new, ctx, List.of(s)));
        }
        File ef = writeFile("edge.csv", "1,2\n");
        for (String e : new String[]{"multiEdge", "sortEdge"}) {
            InputStruct s = edgeStruct(e, ef, FileFormat.CSV, ",", e, false);
            LoadContext ctx = LoadContext.forOffline(baseOptions(false), badSchema);
            assertThrowsLoad(() -> HstoreFastFileLoader.load(RecordingSink::new, ctx, List.of(s)));
        }
    }

    private void assertParseRejected(InputStruct struct, LoadOptions options, File file) {
        LoadContext context = newContext(options, struct);
        RecordingSink sink = new RecordingSink();
        LoadException ex = assertThrowsLoad(() -> HstoreFastFileLoader.load(() -> sink, context, List.of(struct), 4));
        Assert.assertTrue(ex.getMessage(), ex.getMessage().contains(file.getName()));
        Assert.assertEquals(0L, context.summary().vertexLoaded() + context.summary().edgeLoaded());
        Assert.assertEquals(1, sink.rollbacks.get());
        Assert.assertEquals(1L, context.summary().totalParseFailures());
    }

    private static void assertValidateFails(boolean direct, boolean fastPath, boolean srcCache) {
        LoadOptions options = new LoadOptions();
        options.direct = direct;
        options.pdPeers = "127.0.0.1:8686";
        options.directFastPath = fastPath;
        options.directSrcCache = srcCache;
        assertThrowsLoad(() -> DirectWriter.validate(options, List.of()));
    }

    private static LoadException assertThrowsLoad(Runnable action) {
        try {
            action.run();
            Assert.fail("Expected LoadException");
            throw new AssertionError();
        } catch (LoadException e) {
            return e;
        }
    }

    private static void assertVertexPut(CapturedPut put, Object idValue, long labelId) {
        Assert.assertEquals(HugeServerTables.VERTEX_TABLE, put.table);
        Id id = idValue instanceof Long l ? IdGenerator.of(l) : IdGenerator.of((String) idValue);
        byte[] expectedKey = BytesBuffer.allocate(160).writeId(id).bytes();
        byte[] expectedValue = BytesBuffer.allocate(12).writeId(IdGenerator.of(labelId)).writeVInt(0).bytes();
        Assert.assertArrayEquals(expectedKey, put.key);
        Assert.assertArrayEquals(expectedValue, put.value);
        Assert.assertEquals(PartitionUtils.calcHashcode(id.asBytes()), put.code);
        Assert.assertEquals(put.code, put.keyCode);
    }

    private static void assertEdgePut(CapturedPut put, String table, EdgeId edgeId) {
        Assert.assertEquals(table, put.table);
        byte[] expectedKey = BytesBuffer.allocate(320).writeEdgeId(edgeId).bytes();
        Assert.assertArrayEquals(expectedKey, put.key);
        Assert.assertArrayEquals(new byte[]{0}, put.value);
        Assert.assertEquals(PartitionUtils.calcHashcode(edgeId.ownerVertexId().asBytes()), put.code);
        Assert.assertEquals(put.code, put.keyCode);
    }

    private static void assertIndexPut(CapturedPut put, HugeType indexType, HugeType baseType,
                                       long labelId, Id elementId) {
        Assert.assertEquals(HugeServerTables.INDEX_TABLE, put.table);
        BackendColumn expected = BinaryElementSerializer.getInstance().formatSchemaIndex(
                indexType, IndexLabel.label(baseType).id(), IdGenerator.of(labelId),
                elementId, true, false, 0L);
        Assert.assertArrayEquals(expected.name, put.key);
        Assert.assertArrayEquals(expected.value, put.value);
        Assert.assertEquals(PartitionUtils.calcHashcode(expected.name), put.code);
        Assert.assertEquals(put.code, put.keyCode);
    }

    private LoadOptions baseOptions(boolean srcCache) {
        LoadOptions options = new LoadOptions();
        options.direct = true;
        options.pdPeers = "127.0.0.1:8686";
        options.directFastPath = true;
        options.directSrcCache = srcCache;
        options.batchSize = 500;
        options.parseThreads = 1;
        options.batchInsertThreads = 1;
        return options;
    }

    private LoadContext newContext(LoadOptions options, InputStruct struct) {
        LoadContext context = LoadContext.forOffline(options, this.schema);
        LoadMapping mapping = new LoadMapping(List.of(struct));
        context.summary().initMetrics(mapping);
        return context;
    }

    private File writeFile(String name, String content) throws IOException {
        File file = this.temp.newFile(name);
        Files.writeString(file.toPath(), content, StandardCharsets.UTF_8);
        return file;
    }

    private static InputStruct vertexStruct(String id, File file, FileFormat format, String delim, String label) {
        InputStruct struct = new InputStruct(List.of(vertexMapping(label, "id")), List.of());
        struct.id(id);
        struct.input(fileSource(file, format, delim, new String[]{"id"}));
        return struct;
    }

    private static InputStruct edgeStruct(String id, File file, FileFormat format, String delim,
                                          String label, boolean reverseCols) {
        EdgeMapping em = new EdgeMapping(List.of("src"), false, List.of("dst"), false);
        em.label(label);
        InputStruct struct = new InputStruct(List.of(), List.of(em));
        struct.id(id);
        String[] header = reverseCols ? new String[]{"dst", "src"} : new String[]{"src", "dst"};
        struct.input(fileSource(file, format, delim, header));
        return struct;
    }

    private static VertexMapping vertexMapping(String label, String idField) {
        VertexMapping vm = new VertexMapping(idField, false);
        vm.label(label);
        return vm;
    }

    private static FileSource fileSource(File file, FileFormat format, String delim, String[] header) {
        FileSource source = new FileSource();
        source.path(file.getAbsolutePath());
        source.format(format);
        source.delimiter(delim);
        source.header(header);
        source.hasHeader(false);
        return source;
    }

    private static final class CapturedPut {

        private final String table;
        private final byte[] key;
        private final int code;
        private final int keyCode;
        private final byte[] value;

        CapturedPut(String table, HgOwnerKey key, int code, byte[] value) {
            this.table = table;
            this.key = key.getKey();
            this.code = code;
            this.keyCode = key.getKeyCode();
            this.value = value;
        }
    }

    private static final class RecordingSink implements HstoreFastFileLoader.BatchSink {

        private final List<CapturedPut> puts = new CopyOnWriteArrayList<>();
        private final AtomicInteger commits = new AtomicInteger();
        private final AtomicInteger rollbacks = new AtomicInteger();
        private final AtomicInteger closes = new AtomicInteger();
        private volatile boolean acceptPuts = true;
        private volatile RuntimeException commitFailure;
        private volatile RuntimeException rollbackFailure;

        @Override
        public boolean put(String table, HgOwnerKey key, int code, byte[] value) {
            if (!this.acceptPuts) {
                return false;
            }
            this.puts.add(new CapturedPut(table, key, code, value));
            return true;
        }

        @Override
        public void commit() {
            if (this.commitFailure != null) {
                throw this.commitFailure;
            }
            this.commits.incrementAndGet();
        }

        @Override
        public void rollback(Throwable failure) {
            this.rollbacks.incrementAndGet();
            if (this.rollbackFailure != null) {
                throw this.rollbackFailure;
            }
        }

        @Override
        public void close() {
            this.closes.incrementAndGet();
        }
    }

    @Test
    public void testBindWorkerContractMatchesPrivateInnerImpl() {
        FakeBatchWorkerHolder holder = new FakeBatchWorkerHolder();
        HstoreFastFileLoader.BatchSink bound =
                HstoreFastFileLoader.bindWorkerSupplier(FakeBatchWorkerHolder.class, holder).get();
        Assert.assertTrue(bound.put("g+v", HgOwnerKey.of(7, new byte[]{1}), 7, new byte[]{2}));
        bound.commit();
        bound.rollback(new RuntimeException("rb"));
        bound.close();
        Assert.assertEquals(1, holder.worker.puts);
        Assert.assertEquals(1, holder.worker.commits);
        Assert.assertEquals(1, holder.worker.rollbacks);
        Assert.assertEquals(1, holder.worker.closes);

        // BoundBatchSink.rollback(null) must rethrow instead of swallowing.
        holder.worker.rollbackFailure = new RuntimeException("rb-null");
        try {
            bound.rollback(null);
            Assert.fail("Expected rollback(null) to rethrow");
        } catch (RuntimeException expected) {
            Assert.assertEquals("rb-null", expected.getMessage());
        }
    }

    private static final class FakeBatchWorkerHolder {

        private final FakeWorkerImpl worker = new FakeWorkerImpl();

        @SuppressWarnings("unused")
        FakeBatchWorker openBatchWorker() {
            return this.worker;
        }

        private static final class FakeWorkerImpl implements FakeBatchWorker {

            private int puts;
            private int commits;
            private int rollbacks;
            private int closes;
            private RuntimeException rollbackFailure;

            @Override
            public boolean put(String table, HgOwnerKey key, int code, byte[] value) {
                this.puts++;
                return true;
            }

            @Override
            public void commit() {
                this.commits++;
            }

            @Override
            public void rollback(Throwable failure) {
                this.rollbacks++;
                if (this.rollbackFailure != null) {
                    throw this.rollbackFailure;
                }
            }

            @Override
            public void close() {
                this.closes++;
            }
        }
    }

    interface FakeBatchWorker extends AutoCloseable {

        boolean put(String table, HgOwnerKey key, int code, byte[] value);

        void commit();

        void rollback(Throwable failure);

        @Override
        void close();
    }
}
