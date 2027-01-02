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
import java.util.NoSuchElementException;

import org.apache.hugegraph.loader.exception.ReadException;
import org.apache.hugegraph.loader.parser.CsvLineParser;
import org.apache.hugegraph.loader.reader.line.Line;
import org.apache.hugegraph.testutil.Assert;
import org.junit.Test;
import org.simpleflatmapper.csv.CsvParser;

public class CsvLineParserTest {

    private final CsvLineParser parser = new CsvLineParser();
    private final CsvParser.DSL reference = CsvParser.separator(',');

    @Test
    public void testFastPathParityOnCommonAndEdgeCases() throws IOException {
        String[] cases = {
            // Single column & numeric/string CSV
            "a",
            "123",
            "123456,789012",
            "123456,789012,0.5",
            "d5294f8f-7bde-4df1-bcce-a349695024ee,00000000-0000-0000-0000-000000000001",
            "a,b,c,d,e,f,g,h,i,j",
            // Leading, middle, trailing empty fields
            ",",
            ",,",
            ",,,",
            ",b",
            "a,",
            ",a,",
            "a,,b",
            "a,b,",
            "a,b,,",
            // Whitespace preservation
            " ",
            "   ",
            "\t",
            " a",
            "a ",
            " a , b ",
            "a, b",
            "a,b ",
            " \t , b ",
            // Non-special punctuation treated literally by simpleflatmapper
            "a\tb",
            "a\\b",
            "a\\,b",
            "'a,b'",
            "''",
            "#comment,value",
            "//comment,value",
            "a\u0000b,c",
            "a\u0085b,c",
            "a\u2028b,c",
            "a\u2029b,c",
            // Unicode, CJK, emoji surrogate pairs
            "中文,北京",
            "用户-1,🎉,🚀",
            "prefix-\u00FF,\u00E9",
            // Quoted / escaped / newline fallback cases
            "\"a,b\"",
            "\"a,b\",",
            ",\"a,b\"",
            "\"marko, jr\",29,\"say \"\"hi\"\"\"",
            "\"\",",
            "\"a\"\"b\",c",
            "a\"b,c",
            " \"a,b\",c",
            "a\nb",
            "a\rb",
            "a\r\nb",
            "a,b\n",
            "a,b\r",
            "a,b\r\n",
            "\n",
            "\r",
            "\r\n",
            "\ra,b",
            "\na,b",
            // Lines longer than sfm-csv's default 4096 buffer
            "x".repeat(5000) + ",y",
            "x".repeat(5000) + ",y," + "z".repeat(2000)
        };
        for (String line : cases) {
            assertMatchesReference(line);
        }
    }

    @Test
    public void testAllBmpCharactersParity() throws IOException {
        for (int c = 0; c <= 0xFFFF; c++) {
            char ch = (char) c;
            assertMatchesReference(ch + "b,x");
            assertMatchesReference("a" + ch + "b,x");
            assertMatchesReference("a" + ch + ",x");
        }
    }

    @Test
    public void testEmptyAndNullLines() {
        Assert.assertThrows(ReadException.class, () -> {
            this.parser.split("");
        }, e -> {
            Assert.assertContains("Parse line '' error", e.getMessage());
            Assert.assertTrue(e.getCause() instanceof NoSuchElementException);
        });
        Assert.assertThrows(NullPointerException.class, () -> {
            this.parser.split(null);
        });
    }

    @Test
    public void testParseWithTextLineParserIntegration() {
        String[] header = {"src", "dst", "weight"};

        Line full = this.parser.parse(header, "1,2,0.5");
        Assert.assertArrayEquals(new Object[]{"1", "2", "0.5"}, full.values());

        Line trailingEmpty = this.parser.parse(header, "1,2,");
        Assert.assertArrayEquals(new Object[]{"1", "2", ""}, trailingEmpty.values());

        Line shortLine = this.parser.parse(header, "1");
        Assert.assertArrayEquals(new Object[]{"1", "", ""}, shortLine.values());

        Line leadingEmpty = this.parser.parse(header, ",2,3");
        Assert.assertArrayEquals(new Object[]{"", "2", "3"}, leadingEmpty.values());

        Line extraEmpty = this.parser.parse(header, "1,2,3,,");
        Assert.assertArrayEquals(new Object[]{"1", "2", "3"}, extraEmpty.values());

        Assert.assertThrows(ReadException.class, () -> {
            this.parser.parse(header, "1,2,3,4");
        });
    }

    private void assertMatchesReference(String line) throws IOException {
        String[] expected = this.reference.reader(line).iterator().next();
        String[] actual = this.parser.split(line);
        Assert.assertArrayEquals(expected, actual);
    }
}
