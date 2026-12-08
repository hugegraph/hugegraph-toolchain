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

package org.apache.hugegraph.loader.progress;

import java.io.File;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.Arrays;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.regex.Pattern;
import java.util.stream.Stream;

import org.apache.commons.io.FileUtils;

import org.apache.hugegraph.loader.exception.LoadException;
import org.apache.hugegraph.loader.util.JsonUtil;
import org.apache.hugegraph.loader.util.LoadUtil;
import org.apache.hugegraph.loader.constant.Constants;
import org.apache.hugegraph.loader.executor.LoadContext;
import org.apache.hugegraph.loader.executor.LoadOptions;
import org.apache.hugegraph.loader.mapping.InputStruct;
import org.apache.hugegraph.loader.reader.Readable;
import org.apache.hugegraph.loader.reader.file.FileReader;
import org.apache.hugegraph.loader.reader.InputReader;
import org.apache.hugegraph.util.E;

import com.fasterxml.jackson.annotation.JsonProperty;
import com.fasterxml.jackson.core.JsonFactory;
import com.fasterxml.jackson.core.JsonParser;
import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.core.JsonToken;

/**
 * LoadProgress was used to record progress of loading, in order to
 * continue loading when the last work was dropped out halfway.
 * The LoadProgress will only be operated by a single thread.
 */
public final class LoadProgress {

    private static final Pattern GENERATED_CHECKPOINT =
            Pattern.compile(Constants.LOAD_PROGRESS + "_[0-9]{8}-[0-9]{6}");

    private static final JsonFactory CHECKPOINT_HEADER = new JsonFactory();

    @JsonProperty("vertex_progress")
    private long vertexLoaded;
    @JsonProperty("edge_progress")
    private long edgeLoaded;
    @JsonProperty("input_progress")
    private final Map<String, InputProgress> inputProgress;

    public LoadProgress() {
        this.vertexLoaded = 0L;
        this.edgeLoaded = 0L;
        this.inputProgress = new LinkedHashMap<>();
    }

    public long vertexLoaded() {
        return this.vertexLoaded;
    }

    public void plusVertexLoaded(long count) {
        this.vertexLoaded += count;
    }

    public long edgeLoaded() {
        return this.edgeLoaded;
    }

    public void plusEdgeLoaded(long count) {
        this.edgeLoaded += count;
    }

    public Map<String, InputProgress> inputProgress() {
        return this.inputProgress;
    }

    public long totalInputRead() {
        long count = 0L;
        for (InputProgress inputProgress : this.inputProgress.values()) {
            Map<String, InputItemProgress> itemProgresses =
                                           inputProgress.loadedItems();
            for (InputItemProgress itemProgress : itemProgresses.values()) {
                count += itemProgress.offset();
            }
            if (!inputProgress.loadingItems().isEmpty()) {
                for (InputItemProgress item :
                     inputProgress.loadingItems().values()) {
                    count += item.offset();
                }
            }
        }
        return count;
    }

    public InputProgress addStruct(InputStruct struct) {
        E.checkNotNull(struct, "mapping mapping");
        this.inputProgress.put(struct.id(), new InputProgress(struct));
        return this.inputProgress.get(struct.id());
    }

    public InputProgress get(String id) {
        return this.inputProgress.get(id);
    }

    public void markLoaded(InputStruct struct, InputReader reader,
                           boolean finish) {
        InputProgress progress = this.inputProgress.get(struct.id());
        Readable readable = null;
        if (reader instanceof FileReader fileReader) {
            readable = fileReader.readable();
        }
        E.checkArgumentNotNull(progress, "Invalid mapping '%s'", struct);
        progress.markLoaded(readable, finish);
    }

    public static boolean isGeneratedCheckpoint(File file) {
        if (!GENERATED_CHECKPOINT.matcher(file.getName()).matches() || !file.isFile()) {
            return false;
        }
        try (JsonParser checkpoint = CHECKPOINT_HEADER.createParser(file)) {
            // Identify the serialized header without reading each file's saved offsets.
            return checkpoint.nextToken() == JsonToken.START_OBJECT &&
                   "vertex_progress".equals(checkpoint.nextFieldName()) &&
                   checkpoint.nextToken() == JsonToken.VALUE_NUMBER_INT &&
                   "edge_progress".equals(checkpoint.nextFieldName()) &&
                   checkpoint.nextToken() == JsonToken.VALUE_NUMBER_INT &&
                   "input_progress".equals(checkpoint.nextFieldName()) &&
                   checkpoint.nextToken() == JsonToken.START_OBJECT;
        } catch (JsonProcessingException e) {
            // A timestamp-shaped filename can still contain ordinary input.
            return false;
        } catch (IOException e) {
            throw new LoadException("Failed to identify Loader checkpoint '%s'", e, file);
        }
    }

    public void write(LoadContext context) throws IOException {
        String fileName = format(context.options(), context.timestamp());
        File file = FileUtils.getFile(fileName);
        String json = JsonUtil.toJson(this);
        if (context.guardedIncremental()) {
            File latest = latestProgressFile(context.options(), true);
            if (latest != null && latest.getName().compareTo(file.getName()) > 0) {
                throw new IOException("The new checkpoint is older than the existing checkpoint " + latest);
            }
            IncrementalRunGuard.publish(Path.of(fileName), json.getBytes(Constants.CHARSET));
        } else {
            FileUtils.write(file, json, Constants.CHARSET, false);
        }
    }

    public static LoadProgress read(File file) throws IOException {
        String json = FileUtils.readFileToString(file, Constants.CHARSET);
        return JsonUtil.fromJson(json, LoadProgress.class);
    }

    public static LoadProgress parse(LoadOptions options) {
        return parse(options, false);
    }

    public static LoadProgress parse(LoadOptions options, boolean guardedIncremental) {
        if (!options.incrementalMode) {
            return new LoadProgress();
        }

        try {
            File latest = latestProgressFile(options, guardedIncremental);
            return latest == null ? new LoadProgress() : LoadProgress.read(latest);
        } catch (IOException | UncheckedIOException e) {
            throw new LoadException("Failed to read progress file", e);
        }
    }

    private static File latestProgressFile(LoadOptions options, boolean guardedIncremental) throws IOException {
        File dir = FileUtils.getFile(LoadUtil.getStructDirPrefix(options));
        if (guardedIncremental) {
            try (Stream<Path> paths = Files.list(dir.toPath())) {
                return paths.map(Path::toFile)
                            .filter(file -> file.getName().startsWith(Constants.LOAD_PROGRESS))
                            .max(Comparator.comparing(File::getName)).orElse(null);
            }
        }
        File[] files = dir.listFiles((d, name) -> name.startsWith(Constants.LOAD_PROGRESS));
        return files == null ? null : Arrays.stream(files).max(Comparator.comparing(File::getName)).orElse(null);
    }

    public static String format(LoadOptions options, String timestamp) {
        String dir = LoadUtil.getStructDirPrefix(options);
        String name = Constants.LOAD_PROGRESS + Constants.UNDERLINE_STR +
                      timestamp;
        return Paths.get(dir, name).toString();
    }
}
