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

package org.apache.hugegraph.loader.test.unit;

import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.CharBuffer;
import java.nio.charset.CharsetEncoder;
import java.nio.charset.CoderResult;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;

import org.apache.hugegraph.loader.builder.SchemaCache;
import org.apache.hugegraph.loader.builder.VertexBuilder;
import org.apache.hugegraph.loader.constant.Constants;
import org.apache.hugegraph.loader.executor.LoadContext;
import org.apache.hugegraph.loader.executor.LoadOptions;
import org.apache.hugegraph.loader.mapping.InputStruct;
import org.apache.hugegraph.loader.mapping.LoadMapping;
import org.apache.hugegraph.structure.constant.IdStrategy;
import org.apache.hugegraph.structure.graph.Vertex;
import org.apache.hugegraph.structure.schema.VertexLabel;
import org.apache.hugegraph.testutil.Assert;
import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;

public class ElementBuilderTest {

    @Rule
    public final TemporaryFolder folder = new TemporaryFolder();

    @Test
    public void testVertexIdLengthAsciiAndEmpty() throws IOException {
        LoadContext context = openContext(IdStrategy.CUSTOMIZE_STRING);
        try {
            VertexBuilder builder = vertexBuilder(context);
            // Empty string is accepted by checkVertexIdLength and yields no vertex
            Assert.assertTrue(builder.build(new String[]{"id"}, new Object[]{""}).isEmpty());

            int limit = Constants.VERTEX_ID_LIMIT;
            int[] validLengths = {1, 36, limit / 3, limit / 3 + 1, 63, 64, 65, limit - 1, limit};
            for (int len : validLengths) {
                assertMatchesEncoder(builder, "a".repeat(len));
            }
            assertMatchesEncoder(builder, "a".repeat(limit + 1));
            assertMatchesEncoder(builder, "\u0000".repeat(limit));
            assertMatchesEncoder(builder, "\u0000".repeat(limit + 1));
        } finally {
            context.close();
        }
    }

    @Test
    public void testVertexIdLengthTwoByteUtf8() throws IOException {
        LoadContext context = openContext(IdStrategy.CUSTOMIZE_STRING);
        try {
            VertexBuilder builder = vertexBuilder(context);
            // U+0080, U+00FF, U+07FF and 'é' each take 2 UTF-8 bytes
            assertMatchesEncoder(builder, "\u0080".repeat(64));
            assertMatchesEncoder(builder, "\u0080".repeat(64) + "a");
            assertMatchesEncoder(builder, "\u00FF".repeat(64));
            assertMatchesEncoder(builder, "\u00FF".repeat(65));
            assertMatchesEncoder(builder, "\u07FF".repeat(64));
            assertMatchesEncoder(builder, "\u07FF".repeat(65));
            assertMatchesEncoder(builder, "é".repeat(64));
            assertMatchesEncoder(builder, "é".repeat(64) + "x");
        } finally {
            context.close();
        }
    }

    @Test
    public void testVertexIdLengthThreeByteCjk() throws IOException {
        LoadContext context = openContext(IdStrategy.CUSTOMIZE_STRING);
        try {
            VertexBuilder builder = vertexBuilder(context);
            // 42 CJK chars = 126 bytes (at LIMIT/3), +2 bytes = 128, 43 CJK chars = 129 bytes
            String cjk42 = "中".repeat(42);
            assertMatchesEncoder(builder, cjk42);
            assertMatchesEncoder(builder, cjk42 + "ab");
            assertMatchesEncoder(builder, cjk42 + "é");
            assertMatchesEncoder(builder, cjk42 + "abc");
            assertMatchesEncoder(builder, "中".repeat(43));
            assertMatchesEncoder(builder, "\u0800".repeat(42));
            assertMatchesEncoder(builder, "\u0800".repeat(43));
            assertMatchesEncoder(builder, "\uD7FF".repeat(42));
            assertMatchesEncoder(builder, "\uE000".repeat(42));
            assertMatchesEncoder(builder, "\uFFFF".repeat(42));
            assertMatchesEncoder(builder, "\uFFFF".repeat(43));
        } finally {
            context.close();
        }
    }

    @Test
    public void testVertexIdLengthFourByteEmojiAndUnpairedSurrogates() throws IOException {
        LoadContext context = openContext(IdStrategy.CUSTOMIZE_STRING);
        try {
            VertexBuilder builder = vertexBuilder(context);
            // 32 emoji surrogate pairs = 64 UTF-16 chars = 128 UTF-8 bytes
            String emoji = "\uD83D\uDE00";
            assertMatchesEncoder(builder, emoji.repeat(32));
            assertMatchesEncoder(builder, emoji.repeat(32) + "a");
            assertMatchesEncoder(builder, emoji.repeat(33));
            // Mixed 1 + 2 + 3 + 4 = 10 -> 12 * 10 + 4 + 3 + 1 = 128 bytes
            String exact128 = ("aé中" + emoji).repeat(12) + emoji + "中a";
            assertMatchesEncoder(builder, exact128);
            assertMatchesEncoder(builder, exact128 + "x");
            // Unpaired surrogates must fall back to CharsetEncoder and fail identically
            assertMatchesEncoder(builder, "\uD800");
            assertMatchesEncoder(builder, "\uDC00");
            assertMatchesEncoder(builder, "\uDC00\uD800");
            assertMatchesEncoder(builder, "\uD800a");
            assertMatchesEncoder(builder, "a\uD800");
            assertMatchesEncoder(builder, "a".repeat(127) + "\uD800");
            assertMatchesEncoder(builder, "a".repeat(127) + "\uDC00");
            assertMatchesEncoder(builder, "\uD800".repeat(129));
        } finally {
            context.close();
        }
    }

    private void assertMatchesEncoder(VertexBuilder builder, String id) {
        CharsetEncoder encoder = Constants.CHARSET.newEncoder();
        ByteBuffer buffer = ByteBuffer.allocate(Constants.VERTEX_ID_LIMIT);
        CoderResult r = encoder.encode(CharBuffer.wrap(id.toCharArray()), buffer, true);
        boolean expectedValid = r.isUnderflow();
        if (expectedValid) {
            List<Vertex> vertices = builder.build(new String[]{"id"}, new Object[]{id});
            Assert.assertEquals(1, vertices.size());
            Assert.assertEquals(id, vertices.get(0).id());
        } else {
            Assert.assertThrows(IllegalArgumentException.class, () -> {
                builder.build(new String[]{"id"}, new Object[]{id});
            }, e -> {
                Assert.assertContains("The vertex id length exceeds limit " +
                                      Constants.VERTEX_ID_LIMIT, e.getMessage());
            });
        }
    }

    private LoadContext openContext(IdStrategy strategy) throws IOException {
        Path file = this.folder.newFile("mapping.json").toPath();
        Files.writeString(file, """
                                {"version":"2.0","structs":[
                                  {"id":"v-input","input":{"type":"file","path":"v.csv","format":"CSV",
                                                          "header":["id"]},
                                   "vertices":[{"label":"person","id":"id"}]}
                                ]}
                                """);
        LoadOptions options = LoadOptions.parseOptions(
                new String[]{"--file", file.toString(), "--test-mode", "true"});
        VertexLabel person = new VertexLabel("person");
        person.idStrategy(strategy);
        LoadContext context = LoadContext.forOffline(options,
                                                     new SchemaCache(List.of(), List.of(person), List.of()));
        context.summary().initMetrics(LoadMapping.of(file.toString()));
        return context;
    }

    private VertexBuilder vertexBuilder(LoadContext context) {
        InputStruct struct = LoadMapping.of(context.options().file).structs().get(0);
        return new VertexBuilder(context, struct, struct.vertices().get(0));
    }
}
