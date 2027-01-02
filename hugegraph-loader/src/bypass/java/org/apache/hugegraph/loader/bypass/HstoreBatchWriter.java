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

import java.util.Arrays;
import java.util.List;

import org.apache.hugegraph.id.EdgeId;
import org.apache.hugegraph.id.Id;
import org.apache.hugegraph.id.IdGenerator;
import org.apache.hugegraph.loader.builder.Record;
import org.apache.hugegraph.loader.builder.SchemaCache;
import org.apache.hugegraph.serializer.BinaryElementSerializer;
import org.apache.hugegraph.serializer.BytesBuffer;
import org.apache.hugegraph.store.HgOwnerKey;
import org.apache.hugegraph.store.constant.HugeServerTables;
import org.apache.hugegraph.struct.schema.IndexLabel;
import org.apache.hugegraph.structure.GraphElement;
import org.apache.hugegraph.structure.constant.Frequency;
import org.apache.hugegraph.structure.constant.IdStrategy;
import org.apache.hugegraph.structure.graph.Edge;
import org.apache.hugegraph.structure.graph.Vertex;
import org.apache.hugegraph.structure.schema.EdgeLabel;
import org.apache.hugegraph.structure.schema.SchemaLabel;
import org.apache.hugegraph.structure.schema.VertexLabel;
import org.apache.hugegraph.type.HugeType;
import org.apache.hugegraph.type.define.Directions;

/**
 * HStore graph tables for property-free benchmark data. The caller owns the
 * transaction. All encoding state is batch-local, shared schema is read-only.
 */
public final class HstoreBatchWriter {

    @FunctionalInterface
    interface Sink {

        boolean put(String table, HgOwnerKey key, byte[] value);
    }

    private static final byte[] EDGE_VALUE = BytesBuffer.allocate(1).writeVInt(0).bytes();
    private final SchemaCache schema;

    public HstoreBatchWriter(SchemaCache schema) {
        this.schema = schema;
    }

    public void validate(String label, boolean vertices) {
        if (vertices) {
            this.vertexLabel(label);
        } else {
            EdgeLabel edge = this.edgeLabel(label);
            this.vertexLabel(edge.sourceLabel());
            this.vertexLabel(edge.targetLabel());
        }
    }

    private VertexLabel vertexLabel(String label) {
        VertexLabel vertex = this.schema.getVertexLabel(label);
        if (!supported(vertex) || vertex.ttl() != 0L ||
            vertex.idStrategy() != IdStrategy.CUSTOMIZE_NUMBER &&
            vertex.idStrategy() != IdStrategy.CUSTOMIZE_STRING) {
            throw new IllegalArgumentException("Direct writes require a property-free custom number/string " +
                                               "vertex label without TTL or secondary indexes: " + label);
        }
        return vertex;
    }

    private EdgeLabel edgeLabel(String label) {
        EdgeLabel edge = this.schema.getEdgeLabel(label);
        if (!supported(edge) || edge.ttl() != 0L || !edge.normal() || edge.links().size() != 1 ||
            edge.frequency() != Frequency.SINGLE || !edge.sortKeys().isEmpty()) {
            throw new IllegalArgumentException("Direct writes require a property-free SINGLE edge label " +
                                               "without TTL or secondary indexes: " + label);
        }
        return edge;
    }

    private static boolean supported(SchemaLabel label) {
        return label.id() != null && label.id() > 0L && label.properties().isEmpty() &&
               label.indexLabels().isEmpty();
    }

    public void write(Sink session, List<Record> batch, boolean vertices) {
        if (batch.isEmpty()) {
            return;
        }
        String label = batch.get(0).element().label();
        if (vertices) {
            this.writeVertices(session, batch, this.vertexLabel(label));
        } else {
            this.writeEdges(session, batch, this.edgeLabel(label));
        }
    }

    private void writeVertices(Sink session, List<Record> batch, VertexLabel label) {
        Id labelId = IdGenerator.of(label.id());
        byte[] value = BytesBuffer.allocate(12).writeId(labelId).writeVInt(0).bytes();
        byte[] prefix = indexPrefix(label, labelId, HugeType.VERTEX);
        BytesBuffer buffer = BytesBuffer.allocate(64);
        for (Record record : batch) {
            Vertex vertex = (Vertex) record.element();
            checkRecord(vertex, label);
            Id id = vertexId(vertex.id(), label);
            buffer.asByteBuffer().clear();
            byte[] key = copy(buffer.writeId(id));
            put(session, HugeServerTables.VERTEX_TABLE, id.asBytes(), key, value);
            if (prefix != null) {
                buffer.asByteBuffer().clear();
                buffer.write(prefix);
                putIndex(session, copy(buffer.writeId(id)));
            }
        }
    }

    private void writeEdges(Sink session, List<Record> batch, EdgeLabel label) {
        VertexLabel source = this.vertexLabel(label.sourceLabel());
        VertexLabel target = this.vertexLabel(label.targetLabel());
        Id labelId = IdGenerator.of(label.id());
        byte[] prefix = indexPrefix(label, labelId, HugeType.EDGE);
        BytesBuffer buffer = BytesBuffer.allocate(64);
        for (Record record : batch) {
            Edge edge = (Edge) record.element();
            checkRecord(edge, label);
            if (!source.name().equals(edge.sourceLabel()) || !target.name().equals(edge.targetLabel())) {
                throw new IllegalArgumentException("Invalid endpoints for direct edge label " + label.name());
            }
            Id from = vertexId(edge.sourceId(), source);
            Id to = vertexId(edge.targetId(), target);
            EdgeId out = new EdgeId(from, Directions.OUT, labelId, labelId, "", to);
            buffer.asByteBuffer().clear();
            byte[] outKey;
            byte[] indexKey = null;
            if (prefix == null) {
                outKey = copy(buffer.writeEdgeId(out));
            } else {
                // writeId(EDGE) emits one type byte followed by the complete outgoing key.
                buffer.write(prefix);
                indexKey = copy(buffer.writeId(out));
                outKey = Arrays.copyOfRange(indexKey, prefix.length + 1, indexKey.length);
            }
            buffer.asByteBuffer().clear();
            byte[] inKey = copy(buffer.writeEdgeId(out.switchDirection()));
            put(session, HugeServerTables.OUT_EDGE_TABLE, from.asBytes(), outKey, EDGE_VALUE);
            put(session, HugeServerTables.IN_EDGE_TABLE, to.asBytes(), inKey, EDGE_VALUE);
            if (prefix != null) {
                putIndex(session, indexKey);
            }
        }
    }

    private static void checkRecord(GraphElement element, SchemaLabel label) {
        if (!label.name().equals(element.label()) || !element.properties().isEmpty()) {
            throw new IllegalArgumentException("Expected property-free records of label " + label.name());
        }
    }

    private static Id vertexId(Object value, VertexLabel label) {
        if (label.idStrategy() == IdStrategy.CUSTOMIZE_NUMBER) {
            if (value instanceof Long || value instanceof Integer) {
                return IdGenerator.of(((Number) value).longValue());
            }
        } else if (value instanceof String text && !text.isEmpty()) {
            return IdGenerator.of(text);
        }
        throw new IllegalArgumentException("Invalid direct vertex ID for label " + label.name());
    }

    // BinaryElementSerializer.formatSchemaIndex with the invariant label
    // prefix encoded once per batch. Label indexes never need a hashed key.
    private static byte[] indexPrefix(SchemaLabel label, Id labelId, HugeType type) {
        if (!label.enableLabelIndex()) {
            return null;
        }
        HugeType index = type == HugeType.VERTEX ? HugeType.VERTEX_LABEL_INDEX : HugeType.EDGE_LABEL_INDEX;
        Id id = BinaryElementSerializer.schemaIndexId(index, IndexLabel.label(type).id(), labelId);
        return BytesBuffer.allocate(32).writeIndexId(id, index).bytes();
    }

    private static byte[] copy(BytesBuffer buffer) {
        // bytes() can alias the scratch array at exact capacity. Store retains keys until commit.
        return Arrays.copyOf(buffer.array(), buffer.position());
    }

    private static void putIndex(Sink session, byte[] key) {
        // HstoreTable.getInsertOwner routes label indexes by the complete
        // column name, not by the element's owner or the common label prefix.
        put(session, HugeServerTables.INDEX_TABLE, key, key, BytesBuffer.BYTES_EMPTY);
    }

    private static void put(Sink session, String table, byte[] owner, byte[] key, byte[] value) {
        if (!session.put(table, HgOwnerKey.of(owner, key), value)) {
            throw new IllegalStateException("HStore rejected write to " + table);
        }
    }
}
