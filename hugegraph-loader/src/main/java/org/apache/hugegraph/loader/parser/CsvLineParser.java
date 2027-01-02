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

package org.apache.hugegraph.loader.parser;

import java.io.IOException;
import java.util.NoSuchElementException;

import org.apache.hugegraph.loader.constant.Constants;
import org.apache.hugegraph.loader.exception.ReadException;
import org.simpleflatmapper.csv.CsvParser;

public class CsvLineParser extends TextLineParser {

    private final char separator;
    private final CsvParser.DSL dsl;

    public CsvLineParser() {
        super(Constants.COMMA_STR);
        this.separator = this.delimiter().charAt(0);
        this.dsl = CsvParser.separator(this.separator);
    }

    @Override
    public String[] split(String line) {
        String[] fast = this.splitSimple(line);
        if (fast != null) {
            return fast;
        }
        try {
            return this.dsl.reader(line).iterator().next();
        } catch (IOException | NoSuchElementException e) {
            throw new ReadException(line, "Parse line '%s' error", e, line);
        }
    }

    /**
     * Fast splitter for simple unquoted single-line records. Returns null to
     * fall back to simpleflatmapper whenever quoting or line terminators appear
     * (or the line is null/empty), preserving identical behavior.
     */
    private String[] splitSimple(String line) {
        if (line == null || line.isEmpty()) {
            return null;
        }
        int len = line.length();
        char sep = this.separator;
        int sepCount = 0;
        int firstSep = -1;
        for (int i = 0; i < len; i++) {
            char c = line.charAt(i);
            if (c == '"' || c == '\n' || c == '\r') {
                return null;
            }
            if (c == sep) {
                if (sepCount == 0) {
                    firstSep = i;
                }
                sepCount++;
            }
        }
        if (sepCount == 0) {
            return new String[]{line};
        }
        if (sepCount == 1) {
            return new String[]{slice(line, 0, firstSep), slice(line, firstSep + 1, len)};
        }
        String[] fields = new String[sepCount + 1];
        fields[0] = slice(line, 0, firstSep);
        int start = firstSep + 1;
        int col = 1;
        while (col < sepCount) {
            int pos = line.indexOf(sep, start);
            fields[col++] = slice(line, start, pos);
            start = pos + 1;
        }
        fields[col] = slice(line, start, len);
        return fields;
    }

    private static String slice(String line, int start, int end) {
        return start == end ? Constants.EMPTY_STR : line.substring(start, end);
    }
}
