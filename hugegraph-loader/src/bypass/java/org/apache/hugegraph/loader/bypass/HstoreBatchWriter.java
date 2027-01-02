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

import java.util.List;

import org.apache.hugegraph.id.Id;
import org.apache.hugegraph.id.IdGenerator;
import org.apache.hugegraph.loader.builder.Record;
import org.apache.hugegraph.loader.builder.SchemaCache;
import org.apache.hugegraph.pd.common.PartitionUtils;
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
import org.apache.hugegraph.util.StringEncoding;

/**
 * HStore graph tables for property-free benchmark data. The caller owns the
 * transaction. All encoding state is batch-local, shared schema is read-only.
 */
public final class HstoreBatchWriter {

    @FunctionalInterface
    interface Sink {

        boolean put(String table, HgOwnerKey key, int code, byte[] value);
    }

    private static final int FNV_OFFSET_BASIS = (int) 2166136261L;
    private static final int FNV_PRIME = 16777619;
    private static final byte EDGE_ID_PREFIX = 0x7e;
    private static final byte EDGE_OUT_CODE = HugeType.EDGE_OUT.code();
    private static final byte EDGE_IN_CODE = HugeType.EDGE_IN.code();
    private static final byte[] EDGE_VALUE = new byte[]{0};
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
        int prefixHash = prefix == null ? 0 : fnvUpdate(FNV_OFFSET_BASIS, prefix, 0, prefix.length);
        boolean numeric = label.idStrategy() == IdStrategy.CUSTOMIZE_NUMBER;
        String labelName = label.name();
        for (Record record : batch) {
            Vertex vertex = (Vertex) record.element();
            checkRecord(vertex, labelName);
            byte[] key;
            int code;
            if (numeric) {
                long id = numericId(vertex.id(), labelName);
                key = encodeLongId(id);
                code = hashLong(id);
            } else {
                byte[] utf8 = encodeStringBytes(vertex.id(), labelName);
                key = new byte[encodedStringIdLength(utf8.length)];
                writeStringId(key, 0, utf8);
                code = finishHash(fnvUpdate(FNV_OFFSET_BASIS, utf8, 0, utf8.length));
            }
            put(session, HugeServerTables.VERTEX_TABLE, key, code, value);
            if (prefix != null) {
                byte[] indexKey = new byte[prefix.length + key.length];
                System.arraycopy(prefix, 0, indexKey, 0, prefix.length);
                System.arraycopy(key, 0, indexKey, prefix.length, key.length);
                int indexCode = finishHash(fnvUpdate(prefixHash, key, 0, key.length));
                put(session, HugeServerTables.INDEX_TABLE, indexKey, indexCode, BytesBuffer.BYTES_EMPTY);
            }
        }
    }

    private void writeEdges(Sink session, List<Record> batch, EdgeLabel label) {
        VertexLabel source = this.vertexLabel(label.sourceLabel());
        VertexLabel target = this.vertexLabel(label.targetLabel());
        Id labelId = IdGenerator.of(label.id());
        byte[] labelBytes = encodeLongId(label.id());
        byte[] outMid = edgeMiddle(EDGE_OUT_CODE, labelBytes);
        byte[] inMid = edgeMiddle(EDGE_IN_CODE, labelBytes);
        byte[] prefix = indexPrefix(label, labelId, HugeType.EDGE);
        int prefixHash = prefix == null ? 0 :
                         (fnvUpdate(FNV_OFFSET_BASIS, prefix, 0, prefix.length) ^ EDGE_ID_PREFIX) * FNV_PRIME;
        boolean sourceNumeric = source.idStrategy() == IdStrategy.CUSTOMIZE_NUMBER;
        boolean targetNumeric = target.idStrategy() == IdStrategy.CUSTOMIZE_NUMBER;
        int midLen = outMid.length;
        String edgeLabelName = label.name();
        String sourceLabelName = source.name();
        String targetLabelName = target.name();
        for (Record record : batch) {
            Edge edge = (Edge) record.element();
            checkRecord(edge, edgeLabelName);
            if (!sourceLabelName.equals(edge.sourceLabel()) || !targetLabelName.equals(edge.targetLabel())) {
                throw new IllegalArgumentException("Invalid endpoints for direct edge label " + edgeLabelName);
            }
            long fromLong = 0L;
            byte[] fromUtf8 = null;
            int fromLen;
            int fromCode;
            if (sourceNumeric) {
                fromLong = numericId(edge.sourceId(), sourceLabelName);
                fromLen = encodedLongLength(fromLong);
                fromCode = hashLong(fromLong);
            } else {
                fromUtf8 = encodeStringBytes(edge.sourceId(), sourceLabelName);
                fromLen = encodedStringIdLength(fromUtf8.length);
                fromCode = finishHash(fnvUpdate(FNV_OFFSET_BASIS, fromUtf8, 0, fromUtf8.length));
            }
            long toLong = 0L;
            byte[] toUtf8 = null;
            int toLen;
            int toCode;
            if (targetNumeric) {
                toLong = numericId(edge.targetId(), targetLabelName);
                toLen = encodedLongLength(toLong);
                toCode = hashLong(toLong);
            } else {
                toUtf8 = encodeStringBytes(edge.targetId(), targetLabelName);
                toLen = encodedStringIdLength(toUtf8.length);
                toCode = finishHash(fnvUpdate(FNV_OFFSET_BASIS, toUtf8, 0, toUtf8.length));
            }
            int edgeKeyLen = fromLen + midLen + toLen;
            // Every emitted key is an independent exact-sized array because Store retains references until commit.
            byte[] outKey = new byte[edgeKeyLen];
            int pos = writeEndpoint(outKey, 0, sourceNumeric, fromLong, fromUtf8);
            System.arraycopy(outMid, 0, outKey, pos, midLen);
            pos += midLen;
            writeEndpoint(outKey, pos, targetNumeric, toLong, toUtf8);

            byte[] inKey = new byte[edgeKeyLen];
            System.arraycopy(outKey, fromLen + midLen, inKey, 0, toLen);
            System.arraycopy(inMid, 0, inKey, toLen, midLen);
            System.arraycopy(outKey, 0, inKey, toLen + midLen, fromLen);

            put(session, HugeServerTables.OUT_EDGE_TABLE, outKey, fromCode, EDGE_VALUE);
            put(session, HugeServerTables.IN_EDGE_TABLE, inKey, toCode, EDGE_VALUE);
            if (prefix != null) {
                byte[] indexKey = new byte[prefix.length + 1 + edgeKeyLen];
                System.arraycopy(prefix, 0, indexKey, 0, prefix.length);
                indexKey[prefix.length] = EDGE_ID_PREFIX;
                System.arraycopy(outKey, 0, indexKey, prefix.length + 1, edgeKeyLen);
                int indexCode = finishHash(fnvUpdate(prefixHash, outKey, 0, edgeKeyLen));
                put(session, HugeServerTables.INDEX_TABLE, indexKey, indexCode, BytesBuffer.BYTES_EMPTY);
            }
        }
    }

    private static void checkRecord(GraphElement element, String labelName) {
        if (!labelName.equals(element.label()) || !element.properties().isEmpty()) {
            throw new IllegalArgumentException("Expected property-free records of label " + labelName);
        }
    }

    private static long numericId(Object value, String labelName) {
        if (value instanceof Long || value instanceof Integer) {
            return ((Number) value).longValue();
        }
        throw new IllegalArgumentException("Invalid direct vertex ID for label " + labelName);
    }

    private static byte[] encodeStringBytes(Object value, String labelName) {
        if (!(value instanceof String text) || text.isEmpty()) {
            throw new IllegalArgumentException("Invalid direct vertex ID for label " + labelName);
        }
        byte[] utf8 = StringEncoding.encode(text);
        if (utf8.length == 0) {
            throw new IllegalArgumentException("Can't write empty id");
        }
        if (utf8.length > BytesBuffer.ID_LEN_MAX) {
            throw new IllegalArgumentException("Big id max length is " + BytesBuffer.ID_LEN_MAX +
                                               ", but got " + utf8.length + " {" + text + "}");
        }
        return utf8;
    }

    private static byte[] edgeMiddle(byte direction, byte[] labelBytes) {
        int labelLen = labelBytes.length;
        byte[] middle = new byte[1 + labelLen * 2 + 1];
        middle[0] = direction;
        System.arraycopy(labelBytes, 0, middle, 1, labelLen);
        System.arraycopy(labelBytes, 0, middle, 1 + labelLen, labelLen);
        middle[middle.length - 1] = BytesBuffer.STRING_ENDING_BYTE;
        return middle;
    }

    private static byte[] encodeLongId(long val) {
        byte[] out = new byte[encodedLongLength(val)];
        writeNumber(out, 0, val);
        return out;
    }

    private static int writeEndpoint(byte[] out, int pos, boolean numeric, long longVal, byte[] utf8) {
        return numeric ? writeNumber(out, pos, longVal) : writeStringId(out, pos, utf8);
    }

    static int encodedLongLength(long val) {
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

    // Matches hugegraph-struct BytesBuffer.writeNumber(long) across all 8 widths (2..9 bytes).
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

    private static int encodedStringIdLength(int byteLen) {
        return byteLen <= 64 ? 1 + byteLen : 2 + byteLen;
    }

    // Matches hugegraph-struct BytesBuffer.writeId(Id) string header encoding.
    private static int writeStringId(byte[] out, int pos, byte[] utf8) {
        int len = utf8.length - 1;
        if (len <= 0x3f) {
            out[pos++] = (byte) (len | 0x80);
        } else {
            out[pos++] = (byte) ((len >>> 8) | 0xc0);
            out[pos++] = (byte) (len & 0xff);
        }
        System.arraycopy(utf8, 0, out, pos, utf8.length);
        return pos + utf8.length;
    }

    // Matches PartitionUtils.calcHashcode(NumericUtil.longToBytes(val)) with signed byte extension.
    static int hashLong(long val) {
        int hash = FNV_OFFSET_BASIS;
        hash = (hash ^ (byte) (val >>> 56)) * FNV_PRIME;
        hash = (hash ^ (byte) (val >>> 48)) * FNV_PRIME;
        hash = (hash ^ (byte) (val >>> 40)) * FNV_PRIME;
        hash = (hash ^ (byte) (val >>> 32)) * FNV_PRIME;
        hash = (hash ^ (byte) (val >>> 24)) * FNV_PRIME;
        hash = (hash ^ (byte) (val >>> 16)) * FNV_PRIME;
        hash = (hash ^ (byte) (val >>> 8)) * FNV_PRIME;
        hash = (hash ^ (byte) val) * FNV_PRIME;
        return finishHash(hash);
    }

    private static int fnvUpdate(int hash, byte[] bytes, int offset, int length) {
        int end = offset + length;
        for (int i = offset; i < end; i++) {
            hash = (hash ^ bytes[i]) * FNV_PRIME;
        }
        return hash;
    }

    private static int finishHash(int hash) {
        hash += hash << 13;
        hash ^= hash >> 7;
        hash += hash << 3;
        hash ^= hash >> 17;
        hash += hash << 5;
        hash &= PartitionUtils.MAX_VALUE;
        return hash == PartitionUtils.MAX_VALUE ? PartitionUtils.MAX_VALUE - 1 : hash;
    }

    // BinaryElementSerializer.formatSchemaIndex with the invariant label prefix encoded once per batch.
    private static byte[] indexPrefix(SchemaLabel label, Id labelId, HugeType type) {
        if (!label.enableLabelIndex()) {
            return null;
        }
        HugeType index = type == HugeType.VERTEX ? HugeType.VERTEX_LABEL_INDEX : HugeType.EDGE_LABEL_INDEX;
        Id id = BinaryElementSerializer.schemaIndexId(index, IndexLabel.label(type).id(), labelId);
        return BytesBuffer.allocate(32).writeIndexId(id, index).bytes();
    }

    private static void put(Sink session, String table, byte[] key, int code, byte[] value) {
        // GrpcStoreNodeSessionImpl.toKey sends only key bytes and precomputed keyCode.
        if (!session.put(table, HgOwnerKey.of(code, key), code, value)) {
            throw new IllegalStateException("HStore rejected write to " + table);
        }
    }
}
