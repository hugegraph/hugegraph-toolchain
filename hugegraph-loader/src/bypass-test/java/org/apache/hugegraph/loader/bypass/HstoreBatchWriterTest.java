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

import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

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
import org.apache.hugegraph.serializer.BinaryElementSerializer;
import org.apache.hugegraph.serializer.BytesBuffer;
import org.apache.hugegraph.store.HgOwnerKey;
import org.apache.hugegraph.store.HgStoreSession;
import org.apache.hugegraph.struct.schema.IndexLabel;
import org.apache.hugegraph.structure.graph.Edge;
import org.apache.hugegraph.structure.graph.Vertex;
import org.apache.hugegraph.structure.schema.EdgeLabel;
import org.apache.hugegraph.structure.schema.VertexLabel;
import org.apache.hugegraph.type.HugeType;
import org.apache.hugegraph.type.define.Directions;
import org.junit.Assert;
import org.junit.Before;
import org.junit.Test;

public class HstoreBatchWriterTest {

    private final List<String> tables = new ArrayList<>();
    private final List<HgOwnerKey> keys = new ArrayList<>();
    private final List<byte[]> values = new ArrayList<>();
    private final HgStoreSession session = mock(HgStoreSession.class);
    private HstoreBatchWriter writer;

    @Before
    public void setup() {
        VertexLabel person = new VertexLabel.BuilderImpl("person", null).id(1L)
                                            .useCustomizeNumberId().enableLabelIndex(true).build();
        VertexLabel account = new VertexLabel.BuilderImpl("account", null).id(2L)
                                             .useCustomizeStringId().enableLabelIndex(false).build();
        EdgeLabel follows = new EdgeLabel.BuilderImpl("follows", null).id(3L)
                                         .link("person", "account").singleTime().enableLabelIndex(true).build();
        this.writer = new HstoreBatchWriter(new SchemaCache(List.of(), List.of(person, account), List.of(follows)));
        when(this.session.put(anyString(), any(HgOwnerKey.class), any(byte[].class))).thenAnswer(call -> {
            this.tables.add(call.getArgument(0));
            this.keys.add(call.getArgument(1));
            this.values.add(call.getArgument(2));
            return true;
        });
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
    public void testPendingKeysSurviveBufferReuse() {
        Vertex first = new Vertex("account");
        first.id("x".repeat(63));
        Vertex second = new Vertex("account");
        second.id("y".repeat(160));
        Vertex last = new Vertex("account");
        last.id("z");
        this.writer.write(this.session::put, List.of(new Record("", first), new Record("", second),
                                                     new Record("", last)), true);
        Assert.assertEquals(3, this.keys.size());
        for (int i = 0; i < 3; i++) {
            Object expected = List.of(first, second, last).get(i).id();
            Assert.assertEquals(expected, BytesBuffer.wrap(this.keys.get(i).getKey()).readId().asObject());
        }
    }

    @Test
    public void testVertexKeysAndOptionalLabelIndex() {
        Vertex person = new Vertex("person");
        person.id(42L);
        Vertex account = new Vertex("account");
        account.id("abc");
        this.writer.write(this.session::put, List.of(new Record("", person)), true);
        this.writer.write(this.session::put, List.of(new Record("", account)), true);

        Assert.assertEquals(List.of("g+v", "g+index", "g+v"), this.tables);
        Assert.assertArrayEquals(IdGenerator.of(42L).asBytes(), this.keys.get(0).getOwner());
        Assert.assertEquals(IdGenerator.of(42L), BytesBuffer.wrap(this.keys.get(0).getKey()).readId());
        BytesBuffer value = BytesBuffer.wrap(this.values.get(0));
        Assert.assertEquals(IdGenerator.of(1L), value.readId());
        Assert.assertEquals(0, value.readVInt());
        Assert.assertEquals(0, value.remaining());
        this.checkIndex(1, HugeType.VERTEX_LABEL_INDEX, HugeType.VERTEX, 1L, IdGenerator.of(42L));
        Assert.assertEquals(IdGenerator.of("abc"), BytesBuffer.wrap(this.keys.get(2).getKey()).readId());
    }

    @Test
    public void testBothEdgeDirectionsAndOneLabelIndex() {
        Edge edge = new Edge("follows");
        edge.sourceLabel("person");
        edge.targetLabel("account");
        edge.sourceId(42L);
        edge.targetId("abc");
        this.writer.write(this.session::put, List.of(new Record("", edge)), false);

        Assert.assertEquals(List.of("g+oe", "g+ie", "g+index"), this.tables);
        Id from = IdGenerator.of(42L);
        Id to = IdGenerator.of("abc");
        Id label = IdGenerator.of(3L);
        EdgeId out = new EdgeId(from, Directions.OUT, label, label, "", to);
        this.checkEdge(0, out);
        this.checkEdge(1, out.switchDirection());
        this.checkIndex(2, HugeType.EDGE_LABEL_INDEX, HugeType.EDGE, 3L, out);
    }

    @Test(expected = IllegalArgumentException.class)
    public void testNoSilentPropertyLoss() {
        Vertex vertex = new Vertex("person").property("name", "Alice");
        vertex.id(42L);
        this.writer.write(this.session::put, List.of(new Record("", vertex)), true);
    }

    @Test(expected = IllegalArgumentException.class)
    public void testUnsupportedSchema() {
        VertexLabel expiring = new VertexLabel.BuilderImpl("expiring", null).id(4L)
                                              .useCustomizeNumberId().ttl(10L).enableLabelIndex(true).build();
        new HstoreBatchWriter(new SchemaCache(List.of(), List.of(expiring), List.of())).validate("expiring", true);
    }

    private void checkEdge(int row, EdgeId id) {
        Assert.assertArrayEquals(id.ownerVertexId().asBytes(), this.keys.get(row).getOwner());
        EdgeId actual = (EdgeId) BytesBuffer.wrap(this.keys.get(row).getKey()).readEdgeId();
        Assert.assertEquals(id.directed(true), actual.directed(true));
        Assert.assertArrayEquals(new byte[]{0}, this.values.get(row));
    }

    private void checkIndex(int row, HugeType index, HugeType type, long label, Id element) {
        BackendColumn expected = BinaryElementSerializer.getInstance().formatSchemaIndex(
                index, IndexLabel.label(type).id(), IdGenerator.of(label), element, true, false, 0L);
        Assert.assertArrayEquals(expected.name, this.keys.get(row).getKey());
        Assert.assertArrayEquals(expected.name, this.keys.get(row).getOwner());
        Assert.assertArrayEquals(expected.value, this.values.get(row));
    }
}
