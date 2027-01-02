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

import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import java.lang.reflect.Field;
import java.util.ArrayList;
import java.util.List;

import org.apache.hugegraph.backend.BackendColumn;
import org.apache.hugegraph.id.EdgeId;
import org.apache.hugegraph.id.Id;
import org.apache.hugegraph.id.IdGenerator;
import org.apache.hugegraph.loader.builder.Record;
import org.apache.hugegraph.loader.builder.SchemaCache;
import org.apache.hugegraph.loader.executor.DirectWriter;
import org.apache.hugegraph.loader.executor.LoadContext;
import org.apache.hugegraph.loader.executor.LoadOptions;
import org.apache.hugegraph.loader.mapping.InputStruct;
import org.apache.hugegraph.loader.mapping.VertexMapping;
import org.apache.hugegraph.loader.task.InsertTask;
import org.apache.hugegraph.pd.common.PartitionUtils;
import org.apache.hugegraph.serializer.BinaryElementSerializer;
import org.apache.hugegraph.serializer.BytesBuffer;
import org.apache.hugegraph.store.HgOwnerKey;
import org.apache.hugegraph.struct.schema.IndexLabel;
import org.apache.hugegraph.structure.graph.Edge;
import org.apache.hugegraph.structure.graph.Vertex;
import org.apache.hugegraph.structure.schema.EdgeLabel;
import org.apache.hugegraph.structure.schema.VertexLabel;
import org.apache.hugegraph.type.HugeType;
import org.apache.hugegraph.type.define.Directions;
import org.apache.hugegraph.util.NumericUtil;
import org.apache.hugegraph.util.StringEncoding;
import org.junit.Assert;
import org.junit.Before;
import org.junit.Test;

public class HstoreBatchWriterTest {

    private static final long[] LONG_BOUNDARIES = new long[]{
            0L, -1L, 1L,
            0x7ffL, 0x800L, ~0x7ffL, ~0x7ffL - 1L,
            0x7ffffL, 0x80000L, ~0x7ffffL, ~0x7ffffL - 1L,
            0x7ffffffL, 0x8000000L, ~0x7ffffffL, ~0x7ffffffL - 1L,
            0x7ffffffffL, 0x800000000L, ~0x7ffffffffL, ~0x7ffffffffL - 1L,
            0x7ffffffffffL, 0x80000000000L, ~0x7ffffffffffL, ~0x7ffffffffffL - 1L,
            0x7ffffffffffffL, 0x8000000000000L, ~0x7ffffffffffffL, ~0x7ffffffffffffL - 1L,
            0x7ffffffffffffffL, 0x800000000000000L, ~0x7ffffffffffffffL, ~0x7ffffffffffffffL - 1L,
            0x8080808080808080L, 0xffffffffffffffffL, Long.MAX_VALUE, Long.MIN_VALUE
    };

    private final List<String> tables = new ArrayList<>();
    private final List<HgOwnerKey> keys = new ArrayList<>();
    private final List<Integer> codes = new ArrayList<>();
    private final List<byte[]> values = new ArrayList<>();
    private HstoreBatchWriter.Sink sink;
    private HstoreBatchWriter writer;

    @Before
    public void setup() {
        VertexLabel person = new VertexLabel.BuilderImpl("person", null).id(1L)
                                            .useCustomizeNumberId().enableLabelIndex(true).build();
        VertexLabel account = new VertexLabel.BuilderImpl("account", null).id(2L)
                                             .useCustomizeStringId().enableLabelIndex(false).build();
        VertexLabel tag = new VertexLabel.BuilderImpl("tag", null).id(5L)
                                         .useCustomizeStringId().enableLabelIndex(true).build();
        VertexLabel node = new VertexLabel.BuilderImpl("node", null).id(6L)
                                          .useCustomizeNumberId().enableLabelIndex(false).build();
        EdgeLabel follows = new EdgeLabel.BuilderImpl("follows", null).id(3L)
                                         .link("person", "account").singleTime().enableLabelIndex(true).build();
        EdgeLabel mentions = new EdgeLabel.BuilderImpl("mentions", null).id(7L)
                                          .link("account", "person").singleTime().enableLabelIndex(false).build();
        EdgeLabel links = new EdgeLabel.BuilderImpl("links", null).id(8L)
                                       .link("person", "node").singleTime().enableLabelIndex(true).build();
        EdgeLabel aliases = new EdgeLabel.BuilderImpl("aliases", null).id(9L)
                                         .link("tag", "account").singleTime().enableLabelIndex(false).build();
        this.writer = new HstoreBatchWriter(new SchemaCache(List.of(),
                List.of(person, account, tag, node), List.of(follows, mentions, links, aliases)));
        this.sink = (table, key, code, value) -> {
            this.tables.add(table);
            this.keys.add(key);
            this.codes.add(code);
            this.values.add(value);
            return true;
        };
    }

    @Test
    public void testDirectTaskSendsOriginalBatchWithoutRest() {
        LoadOptions options = new LoadOptions();
        options.direct = true;
        options.pdPeers = "127.0.0.1:8686";
        Assert.assertEquals(HstoreGraph.class, DirectWriter.validate(options, List.of()).getDeclaringClass());

        LoadContext context = mock(LoadContext.class);
        DirectWriter direct = mock(DirectWriter.class);
        when(context.options()).thenReturn(options);
        when(context.directWriter()).thenReturn(direct);
        List<Record> records = List.of(new Record("42", new Vertex("person")));
        new InsertTask(context, InputStruct.EMPTY, new VertexMapping("id", false), records) {
            @Override
            public void execute() {
                this.insertBatch(this.batch, false);
            }
        }.execute();
        verify(direct).write(records, true);
        verify(context, never()).client();
    }

    @Test
    public void testEmptyBatchWritesNothing() {
        this.writer.write(this.sink, List.of(), true);
        this.writer.write(this.sink, List.of(), false);
        Assert.assertTrue(this.tables.isEmpty());
    }

    @Test
    public void testPendingKeysSurviveAcrossVaryingSizes() {
        Vertex first = new Vertex("account");
        first.id("x".repeat(63));
        Vertex second = new Vertex("account");
        second.id("y".repeat(160));
        Vertex last = new Vertex("account");
        last.id("z");
        this.writer.write(this.sink, List.of(new Record("", first), new Record("", second),
                                             new Record("", last)), true);
        Assert.assertEquals(3, this.keys.size());
        List<Vertex> expectedVertices = List.of(first, second, last);
        for (int i = 0; i < 3; i++) {
            String expected = (String) expectedVertices.get(i).id();
            Assert.assertEquals(expected, BytesBuffer.wrap(this.keys.get(i).getKey()).readId().asObject());
            this.checkCode(i, PartitionUtils.calcHashcode(StringEncoding.encode(expected)));
        }
        Assert.assertNotSame(this.keys.get(0).getKey(), this.keys.get(1).getKey());
        Assert.assertNotSame(this.keys.get(1).getKey(), this.keys.get(2).getKey());
    }

    @Test
    public void testLongWireFormatAndHashAcrossAllEightWidths() {
        List<Record> records = new ArrayList<>();
        for (long val : LONG_BOUNDARIES) {
            byte[] actual = new byte[HstoreBatchWriter.encodedLongLength(val)];
            int end = HstoreBatchWriter.writeNumber(actual, 0, val);
            Assert.assertEquals(actual.length, end);
            byte[] expected = BytesBuffer.allocate(16).writeId(IdGenerator.of(val)).bytes();
            Assert.assertArrayEquals("Mismatch for " + val, expected, actual);
            Assert.assertEquals("Hash mismatch for " + val,
                                PartitionUtils.calcHashcode(NumericUtil.longToBytes(val)),
                                HstoreBatchWriter.hashLong(val));
            Vertex vertex = new Vertex("person");
            vertex.id(val);
            records.add(new Record("", vertex));
        }
        this.writer.write(this.sink, records, true);
        Assert.assertEquals(LONG_BOUNDARIES.length * 2, this.keys.size());
        for (int i = 0; i < LONG_BOUNDARIES.length; i++) {
            long val = LONG_BOUNDARIES[i];
            int row = i * 2;
            Id id = IdGenerator.of(val);
            Assert.assertEquals("g+v", this.tables.get(row));
            Assert.assertArrayEquals(BytesBuffer.allocate(16).writeId(id).bytes(), this.keys.get(row).getKey());
            this.checkCode(row, PartitionUtils.calcHashcode(NumericUtil.longToBytes(val)));
            Assert.assertEquals("g+index", this.tables.get(row + 1));
            this.checkIndex(row + 1, HugeType.VERTEX_LABEL_INDEX, HugeType.VERTEX, 1L, id);
        }
    }

    @Test
    public void testStringIdBoundariesAndUtf8() {
        List<String> ids = List.of(
                "a",
                "b".repeat(63),
                "c".repeat(64),
                "d".repeat(65),
                "e".repeat(BytesBuffer.ID_LEN_MAX),
                "中文测试用户",
                "🚀".repeat(16),
                "🚀".repeat(17),
                "混".repeat(21) + "a",
                "混".repeat(22)
        );
        List<Record> records = new ArrayList<>();
        for (String text : ids) {
            Vertex vertex = new Vertex("tag");
            vertex.id(text);
            records.add(new Record("", vertex));
        }
        this.writer.write(this.sink, records, true);
        Assert.assertEquals(ids.size() * 2, this.keys.size());
        for (int i = 0; i < ids.size(); i++) {
            String text = ids.get(i);
            Id id = IdGenerator.of(text);
            int row = i * 2;
            Assert.assertEquals("g+v", this.tables.get(row));
            Assert.assertArrayEquals(BytesBuffer.allocate(64).writeId(id).bytes(), this.keys.get(row).getKey());
            this.checkCode(row, PartitionUtils.calcHashcode(StringEncoding.encode(text)));
            Assert.assertEquals("g+index", this.tables.get(row + 1));
            this.checkIndex(row + 1, HugeType.VERTEX_LABEL_INDEX, HugeType.VERTEX, 5L, id);
        }
    }

    @Test(expected = IllegalArgumentException.class)
    public void testStringIdExceedingMaxByteLengthRejected() {
        Vertex vertex = new Vertex("account");
        vertex.id("a".repeat(BytesBuffer.ID_LEN_MAX + 1));
        this.writer.write(this.sink, List.of(new Record("", vertex)), true);
    }

    @Test(expected = IllegalArgumentException.class)
    public void testMultiByteStringIdExceedingMaxByteLengthRejected() {
        Vertex vertex = new Vertex("account");
        vertex.id("中".repeat(BytesBuffer.ID_LEN_MAX / 3 + 1));
        this.writer.write(this.sink, List.of(new Record("", vertex)), true);
    }

    @Test(expected = IllegalArgumentException.class)
    public void testEmptyStringIdRejected() {
        Vertex vertex = new Vertex("account");
        vertex.id("");
        this.writer.write(this.sink, List.of(new Record("", vertex)), true);
    }

    @Test
    public void testVertexKeysAndOptionalLabelIndex() {
        Vertex person = new Vertex("person");
        person.id(42L);
        Vertex account = new Vertex("account");
        account.id("abc");
        this.writer.write(this.sink, List.of(new Record("", person)), true);
        this.writer.write(this.sink, List.of(new Record("", account)), true);

        Assert.assertEquals(List.of("g+v", "g+index", "g+v"), this.tables);
        this.checkCode(0, PartitionUtils.calcHashcode(IdGenerator.of(42L).asBytes()));
        Assert.assertEquals(IdGenerator.of(42L), BytesBuffer.wrap(this.keys.get(0).getKey()).readId());
        BytesBuffer value = BytesBuffer.wrap(this.values.get(0));
        Assert.assertEquals(IdGenerator.of(1L), value.readId());
        Assert.assertEquals(0, value.readVInt());
        Assert.assertEquals(0, value.remaining());
        this.checkIndex(1, HugeType.VERTEX_LABEL_INDEX, HugeType.VERTEX, 1L, IdGenerator.of(42L));
        Assert.assertEquals(IdGenerator.of("abc"), BytesBuffer.wrap(this.keys.get(2).getKey()).readId());
        this.checkCode(2, PartitionUtils.calcHashcode(IdGenerator.of("abc").asBytes()));
    }

    @Test
    public void testBothEdgeDirectionsMixedEndpointsAndLabelIndexToggle() {
        Edge numToStr = new Edge("follows");
        numToStr.sourceLabel("person");
        numToStr.targetLabel("account");
        numToStr.sourceId(Long.MIN_VALUE);
        numToStr.targetId("中文🚀" + "x".repeat(65));
        this.writer.write(this.sink, List.of(new Record("", numToStr)), false);

        Edge strToNum = new Edge("mentions");
        strToNum.sourceLabel("account");
        strToNum.targetLabel("person");
        strToNum.sourceId("alice");
        strToNum.targetId(-2049L);
        this.writer.write(this.sink, List.of(new Record("", strToNum)), false);

        Edge numToNum = new Edge("links");
        numToNum.sourceLabel("person");
        numToNum.targetLabel("node");
        numToNum.sourceId(0L);
        numToNum.targetId(Long.MAX_VALUE);
        this.writer.write(this.sink, List.of(new Record("", numToNum)), false);

        Edge strToStr = new Edge("aliases");
        strToStr.sourceLabel("tag");
        strToStr.targetLabel("account");
        strToStr.sourceId("t".repeat(64));
        strToStr.targetId("z");
        this.writer.write(this.sink, List.of(new Record("", strToStr)), false);

        Assert.assertEquals(List.of("g+oe", "g+ie", "g+index",
                                    "g+oe", "g+ie",
                                    "g+oe", "g+ie", "g+index",
                                    "g+oe", "g+ie"), this.tables);
        this.checkEdgeWithOptionalIndex(0, Long.MIN_VALUE, "中文🚀" + "x".repeat(65), 3L, true);
        this.checkEdgeWithOptionalIndex(3, "alice", -2049L, 7L, false);
        this.checkEdgeWithOptionalIndex(5, 0L, Long.MAX_VALUE, 8L, true);
        this.checkEdgeWithOptionalIndex(8, "t".repeat(64), "z", 9L, false);
    }

    @Test
    public void testEdgeWithLargeLabelId() {
        VertexLabel left = new VertexLabel.BuilderImpl("left", null).id(1L)
                                          .useCustomizeNumberId().enableLabelIndex(false).build();
        VertexLabel right = new VertexLabel.BuilderImpl("right", null).id(2L)
                                           .useCustomizeStringId().enableLabelIndex(false).build();
        EdgeLabel huge = new EdgeLabel.BuilderImpl("huge", null).id(Long.MAX_VALUE)
                                      .link("left", "right").singleTime().enableLabelIndex(true).build();
        HstoreBatchWriter custom = new HstoreBatchWriter(new SchemaCache(List.of(),
                List.of(left, right), List.of(huge)));
        Edge edge = new Edge("huge");
        edge.sourceLabel("left");
        edge.targetLabel("right");
        edge.sourceId(2048L);
        edge.targetId("u");
        custom.write(this.sink, List.of(new Record("", edge)), false);
        Assert.assertEquals(List.of("g+oe", "g+ie", "g+index"), this.tables);
        this.checkEdgeWithOptionalIndex(0, 2048L, "u", Long.MAX_VALUE, true);
    }

    @Test(expected = IllegalArgumentException.class)
    public void testNoSilentVertexPropertyLoss() {
        Vertex vertex = new Vertex("person").property("name", "Alice");
        vertex.id(42L);
        this.writer.write(this.sink, List.of(new Record("", vertex)), true);
    }

    @Test(expected = IllegalArgumentException.class)
    public void testNoSilentEdgePropertyLoss() {
        Edge edge = new Edge("follows").property("weight", 1);
        edge.sourceLabel("person");
        edge.targetLabel("account");
        edge.sourceId(1L);
        edge.targetId("a");
        this.writer.write(this.sink, List.of(new Record("", edge)), false);
    }

    @Test(expected = IllegalArgumentException.class)
    public void testUnsupportedVertexTtl() {
        VertexLabel expiring = new VertexLabel.BuilderImpl("expiring", null).id(4L)
                                              .useCustomizeNumberId().ttl(10L).enableLabelIndex(true).build();
        new HstoreBatchWriter(new SchemaCache(List.of(), List.of(expiring), List.of())).validate("expiring", true);
    }

    @Test(expected = IllegalArgumentException.class)
    public void testUnsupportedVertexSecondaryIndex() throws Exception {
        VertexLabel indexed = new VertexLabel.BuilderImpl("indexed", null).id(4L)
                                             .useCustomizeNumberId().enableLabelIndex(true).build();
        Field field = indexed.getClass().getSuperclass().getDeclaredField("indexLabels");
        field.setAccessible(true);
        field.set(indexed, List.of("idx"));
        new HstoreBatchWriter(new SchemaCache(List.of(), List.of(indexed), List.of())).validate("indexed", true);
    }

    @Test(expected = IllegalArgumentException.class)
    public void testUnsupportedEdgeNonSingle() {
        VertexLabel person = new VertexLabel.BuilderImpl("person", null).id(1L)
                                            .useCustomizeNumberId().enableLabelIndex(false).build();
        EdgeLabel multi = new EdgeLabel.BuilderImpl("multi", null).id(10L)
                                       .link("person", "person").multiTimes().enableLabelIndex(false).build();
        new HstoreBatchWriter(new SchemaCache(List.of(), List.of(person), List.of(multi))).validate("multi", false);
    }

    @Test(expected = IllegalArgumentException.class)
    public void testUnsupportedEdgeSortKeys() {
        VertexLabel person = new VertexLabel.BuilderImpl("person", null).id(1L)
                                            .useCustomizeNumberId().enableLabelIndex(false).build();
        EdgeLabel sorted = new EdgeLabel.BuilderImpl("sorted", null).id(11L)
                                        .link("person", "person").multiTimes().sortKeys("ts")
                                        .enableLabelIndex(false).build();
        new HstoreBatchWriter(new SchemaCache(List.of(), List.of(person), List.of(sorted))).validate("sorted", false);
    }

    @Test(expected = IllegalArgumentException.class)
    public void testUnsupportedEdgeTtl() {
        VertexLabel person = new VertexLabel.BuilderImpl("person", null).id(1L)
                                            .useCustomizeNumberId().enableLabelIndex(false).build();
        EdgeLabel expiring = new EdgeLabel.BuilderImpl("expiring", null).id(12L)
                                          .link("person", "person").singleTime().ttl(5L)
                                          .enableLabelIndex(false).build();
        new HstoreBatchWriter(new SchemaCache(List.of(), List.of(person), List.of(expiring)))
                .validate("expiring", false);
    }

    @Test(expected = IllegalArgumentException.class)
    public void testInvalidNumericIdTypeRejected() {
        Vertex vertex = new Vertex("person");
        vertex.id(3.14);
        this.writer.write(this.sink, List.of(new Record("", vertex)), true);
    }

    @Test(expected = IllegalArgumentException.class)
    public void testInvalidStringIdTypeRejected() {
        Vertex vertex = new Vertex("account");
        vertex.id(42L);
        this.writer.write(this.sink, List.of(new Record("", vertex)), true);
    }

    private void checkEdgeWithOptionalIndex(int row, Object fromObj, Object toObj, long labelVal, boolean indexed) {
        Id from = IdGenerator.of(fromObj);
        Id to = IdGenerator.of(toObj);
        Id label = IdGenerator.of(labelVal);
        EdgeId out = new EdgeId(from, Directions.OUT, label, label, "", to);
        this.checkEdge(row, out);
        this.checkEdge(row + 1, out.switchDirection());
        if (indexed) {
            this.checkIndex(row + 2, HugeType.EDGE_LABEL_INDEX, HugeType.EDGE, labelVal, out);
        }
    }

    private void checkEdge(int row, EdgeId id) {
        byte[] expectedKey = BytesBuffer.allocate(64).writeEdgeId(id).bytes();
        Assert.assertArrayEquals(expectedKey, this.keys.get(row).getKey());
        this.checkCode(row, PartitionUtils.calcHashcode(id.ownerVertexId().asBytes()));
        EdgeId actual = (EdgeId) BytesBuffer.wrap(this.keys.get(row).getKey()).readEdgeId();
        Assert.assertEquals(id.directed(true), actual.directed(true));
        Assert.assertArrayEquals(new byte[]{0}, this.values.get(row));
    }

    private void checkIndex(int row, HugeType index, HugeType type, long label, Id element) {
        BackendColumn expected = BinaryElementSerializer.getInstance().formatSchemaIndex(
                index, IndexLabel.label(type).id(), IdGenerator.of(label), element, true, false, 0L);
        Assert.assertArrayEquals(expected.name, this.keys.get(row).getKey());
        this.checkCode(row, PartitionUtils.calcHashcode(expected.name));
        Assert.assertArrayEquals(expected.value, this.values.get(row));
    }

    private void checkCode(int row, int expectedCode) {
        Assert.assertEquals(expectedCode, this.codes.get(row).intValue());
        Assert.assertEquals(expectedCode, this.keys.get(row).getKeyCode());
    }
}
