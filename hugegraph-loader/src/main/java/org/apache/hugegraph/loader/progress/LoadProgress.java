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

import java.io.BufferedReader;
import java.io.File;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.charset.Charset;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.NoSuchFileException;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Comparator;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.regex.Pattern;
import java.util.stream.Stream;

import org.apache.commons.io.FileUtils;

import org.apache.hugegraph.driver.HugeClient;
import org.apache.hugegraph.loader.exception.LoadException;
import org.apache.hugegraph.loader.util.HugeClientHolder;
import org.apache.hugegraph.loader.util.JsonUtil;
import org.apache.hugegraph.loader.util.LoadUtil;
import org.apache.hugegraph.loader.constant.Constants;
import org.apache.hugegraph.loader.executor.LoadContext;
import org.apache.hugegraph.loader.executor.LoadOptions;
import org.apache.hugegraph.loader.mapping.InputStruct;
import org.apache.hugegraph.loader.mapping.LoadMapping;
import org.apache.hugegraph.loader.reader.Readable;
import org.apache.hugegraph.loader.reader.file.FileReader;
import org.apache.hugegraph.loader.reader.InputReader;
import org.apache.hugegraph.loader.source.SourceType;
import org.apache.hugegraph.loader.source.file.FileSource;
import org.apache.hugegraph.util.E;

import com.fasterxml.jackson.annotation.JsonInclude;
import com.fasterxml.jackson.annotation.JsonProperty;
import com.fasterxml.jackson.core.JsonFactory;
import com.fasterxml.jackson.core.JsonGenerator;
import com.fasterxml.jackson.core.JsonParseException;
import com.fasterxml.jackson.core.JsonParser;
import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.core.JsonToken;
import com.fasterxml.jackson.databind.MapperFeature;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.SerializationFeature;
import com.fasterxml.jackson.databind.SerializerProvider;
import com.fasterxml.jackson.databind.json.JsonMapper;
import com.fasterxml.jackson.databind.module.SimpleModule;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.fasterxml.jackson.databind.ser.std.StdSerializer;
import com.google.common.hash.Hashing;
import com.google.common.io.MoreFiles;

import okhttp3.HttpUrl;

/**
 * LoadProgress was used to record progress of loading, in order to
 * continue loading when the last work was dropped out halfway.
 * The LoadProgress will only be operated by a single thread.
 */
public final class LoadProgress {

    static final String STAGING_DIRECTORY = ".loader-checkpoint-staging";
    private static final Pattern GENERATED_CHECKPOINT =
            Pattern.compile(Constants.LOAD_PROGRESS + "_[0-9]{8}-[0-9]{6}");
    private static final ObjectMapper BINDING_MAPPER = JsonMapper.builder()
            .enable(MapperFeature.SORT_PROPERTIES_ALPHABETICALLY)
            .enable(SerializationFeature.ORDER_MAP_ENTRIES_BY_KEYS)
            .addModule(new SimpleModule().addSerializer(new SortedSetSerializer()))
            .build();
    private static final String TARGET_FIELD = "checkpoint_target";
    private static final JsonFactory CHECKPOINT_FIELDS = new JsonFactory();

    @JsonProperty("vertex_progress")
    private long vertexLoaded;
    @JsonProperty("edge_progress")
    private long edgeLoaded;
    @JsonProperty("input_progress")
    private final Map<String, InputProgress> inputProgress;
    @JsonInclude(JsonInclude.Include.NON_NULL)
    @JsonProperty(TARGET_FIELD)
    private CheckpointTarget checkpointTarget;

    public LoadProgress() {
        this(null);
    }

    private LoadProgress(CheckpointTarget checkpointTarget) {
        this.checkpointTarget = checkpointTarget;
        this.vertexLoaded = 0L;
        this.edgeLoaded = 0L;
        this.inputProgress = new LinkedHashMap<>();
    }

    public boolean guarded() {
        return this.checkpointTarget != null;
    }

    public LoadProgress nextGuardedCheckpoint() {
        return new LoadProgress(this.checkpointTarget);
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

    public static String csvBinding(LoadMapping mapping, Path source) throws IOException {
        // Use the same resolved source, but keep the name used to key file progress.
        ObjectNode snapshot = BINDING_MAPPER.valueToTree(mapping);
        ObjectNode input = (ObjectNode) snapshot.path("structs").path(0).path("input");
        Path resolved = source.toRealPath();
        input.put("path", resolved.toString());
        long modified = Files.getLastModifiedTime(resolved).toMillis();
        String checksum = MoreFiles.asByteSource(resolved).hash(Hashing.sha256()).toString();
        return binding(List.of(source.getFileName().toString(), modified, checksum, snapshot));
    }

    public static String csvDirectoryBinding(LoadMapping mapping, Path source,
                                             List<Path> files) throws IOException {
        ObjectNode snapshot = BINDING_MAPPER.valueToTree(mapping);
        ObjectNode input = (ObjectNode) snapshot.path("structs").path(0).path("input");
        input.put("path", source.toRealPath().toString());
        if (files.isEmpty()) {
            throw new LoadException("No files available for protected CSV directory import '%s'", source);
        }
        List<List<?>> entries = new ArrayList<>(files.size());
        for (Path file : files.stream().sorted(Comparator.comparing(Path::getFileName)).toList()) {
            Path resolved = file.toRealPath();
            if (!Files.isRegularFile(resolved)) {
                throw new LoadException("CSV directory input '%s' is not a regular file", file);
            }
            entries.add(List.of(file.getFileName().toString(), resolved.toString(),
                                Files.getLastModifiedTime(resolved).toMillis(),
                                MoreFiles.asByteSource(resolved).hash(Hashing.sha256()).toString()));
        }
        return binding(List.of(snapshot, entries));
    }

    public static String binding(List<?> configuration) {
        try {
            return Hashing.sha256().hashBytes(BINDING_MAPPER.writeValueAsBytes(configuration)).toString();
        } catch (IOException e) {
            throw new LoadException("Failed to identify checkpoint import configuration", e);
        }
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
        try (JsonParser checkpoint = CHECKPOINT_FIELDS.createParser(file)) {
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

    public static boolean isStagingDirectory(Path path) {
        return STAGING_DIRECTORY.equals(path.getFileName().toString()) &&
               Files.isDirectory(path, LinkOption.NOFOLLOW_LINKS);
    }

    static Path stageCheckpoint(Path destination, String prefix) throws IOException {
        Path directory = destination.toAbsolutePath().getParent().resolve(STAGING_DIRECTORY);
        Files.createDirectories(directory);
        if (!isStagingDirectory(directory)) {
            throw new IOException("Invalid Loader checkpoint staging directory " + directory);
        }
        return Files.createTempFile(directory, prefix, ".tmp");
    }

    public void write(LoadContext context) throws IOException {
        String directory = context.progressDirectory();
        String fileName = format(directory, context.timestamp());
        File file = FileUtils.getFile(fileName);
        String json = JsonUtil.toJson(this);
        File latest = latestProgressFile(directory, context.durableCheckpoint());
        if (context.guardedIncremental() && latest != null) {
            LoadProgress.read(latest).verifyTarget(this.checkpointTarget);
        } else if (!context.guardedIncremental()) {
            requireUnguardedCheckpoint(latest);
        }
        if (context.durableCheckpoint()) {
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
        return options.incrementalMode ? readLatest(LoadUtil.getStructDirPrefix(options)) : new LoadProgress();
    }

    private static LoadProgress readLatest(String directory) {
        try {
            File latest = latestProgressFile(directory, false);
            return latest == null ? new LoadProgress() : LoadProgress.read(latest);
        } catch (IOException | UncheckedIOException e) {
            throw new LoadException("Failed to read progress file", e);
        }
    }

    public static void validateGuardedCheckpoint(LoadOptions options, String guardedBinding, String directory) {
        readGuardedCheckpoint(options, guardedBinding, directory, true);
    }

    public static void migrateLegacyCsv(LoadOptions options, LoadMapping mapping, Path directory,
                                        String binding, List<Path> files) throws IOException {
        File latest = latestProgressFile(directory.toFile());
        if (latest == null || !Files.isRegularFile(latest.toPath(), LinkOption.NOFOLLOW_LINKS)) {
            throw new LoadException("No legacy CSV checkpoint to migrate");
        }
        Path checkpoint = latest.toPath();
        byte[] original = Files.readAllBytes(checkpoint);
        LoadProgress progress = JsonUtil.fromJson(new String(original, Constants.CHARSET), LoadProgress.class);
        if (progress == null || progress.guarded()) {
            throw new LoadException("CSV checkpoint is missing or already has a target binding");
        }
        InputStruct struct = mapping.structs().get(0);
        FileSource source = (FileSource) struct.input();
        InputProgress input = progress.inputProgress == null ? null : progress.inputProgress.get(struct.id());
        if (input == null || progress.inputProgress.size() != 1 || input.type() != SourceType.FILE ||
            input.loadedItems() == null || input.loadingItems() == null ||
            (input.loadedItems().isEmpty() && input.loadingItems().isEmpty())) {
            throw new LoadException("Legacy checkpoint does not have matching CSV file progress");
        }

        Map<String, Path> byName = new LinkedHashMap<>();
        for (Path file : files) {
            if (byName.putIfAbsent(file.getFileName().toString(), file) != null) {
                throw new LoadException("Legacy CSV checkpoint cannot identify duplicate file names");
            }
        }
        Set<String> seen = new HashSet<>();
        validateLegacyOffsets(input.loadedItems(), byName, source, seen, true);
        validateLegacyOffsets(input.loadingItems(), byName, source, seen, false);
        Path path = Path.of(source.path());
        String checkedBinding = Files.isDirectory(path) ?
                                csvDirectoryBinding(mapping, path, files) : csvBinding(mapping, path);
        if (!binding.equals(checkedBinding)) {
            throw new LoadException("CSV inputs changed while verifying the legacy checkpoint");
        }
        progress.checkpointTarget = CheckpointTarget.configured(options, checkedBinding);
        String checksum = Hashing.sha256().hashBytes(original).toString();
        Path backup = directory.resolve(STAGING_DIRECTORY).resolve("legacy-" + checksum + ".json");
        IncrementalRunGuard.publish(backup, original);
        // Make the backup directory durable before replacing the original checkpoint.
        IncrementalRunGuard.forceDirectory(directory);
        IncrementalRunGuard.publish(checkpoint, JsonUtil.toJson(progress).getBytes(Constants.CHARSET));
    }

    private static void validateLegacyOffsets(Map<String, InputItemProgress> items, Map<String, Path> files,
                                              FileSource source, Set<String> seen, boolean completed)
                                              throws IOException {
        Charset charset = Charset.forName(source.charset());
        for (Map.Entry<String, InputItemProgress> entry : items.entrySet()) {
            String name = entry.getKey();
            Path file = files.get(name);
            InputItemProgress item = entry.getValue();
            if (!seen.add(name) || file == null || !Files.isRegularFile(file) ||
                !(item instanceof FileItemProgress) || item.offset() < 0) {
                throw new LoadException("Invalid legacy checkpoint entry for CSV file '%s'", name);
            }
            FileItemProgress current = new FileItemProgress(name, Files.getLastModifiedTime(file).toMillis(),
                                                           Long.toString(FileUtils.checksumCRC32(file.toFile())), 0);
            if (!current.equals(item)) {
                throw new LoadException("CSV file '%s' does not match the legacy checkpoint", name);
            }
            try (BufferedReader reader = Files.newBufferedReader(file, charset)) {
                for (long line = 0; line < item.offset(); line++) {
                    if (reader.readLine() == null) {
                        throw new LoadException("Legacy checkpoint offset is beyond the end of CSV file '%s'", name);
                    }
                }
                if (completed) {
                    String line;
                    while ((line = reader.readLine()) != null) {
                        if (source.skippedLine() == null || !source.skippedLine().matches(line)) {
                            throw new LoadException("Legacy checkpoint marks CSV file '%s' complete before EOF", name);
                        }
                    }
                }
            }
        }
    }

    public static LoadProgress parseForLoad(LoadOptions options, String guardedBinding) {
        return parseForLoad(options, guardedBinding, null);
    }

    public static LoadProgress parseForLoad(LoadOptions options, String guardedBinding, String ownedDirectory) {
        String directory = ownedDirectory;
        if (directory == null &&
            (guardedBinding != null || options.incrementalMode ||
             (options.file != null && options.file.endsWith(Constants.JSON_SUFFIX)))) {
            directory = LoadUtil.getStructDirPrefix(options);
        }
        if (guardedBinding != null) {
            return readGuardedCheckpoint(options, guardedBinding, directory, false);
        }
        LoadProgress progress = options.incrementalMode ? readLatest(directory) : new LoadProgress();
        if (progress.checkpointTarget != null) {
            throw unguardedCheckpointError();
        }
        if (!options.incrementalMode && directory != null) {
            try {
                requireUnguardedCheckpoint(latestProgressFile(directory, false));
            } catch (IOException e) {
                throw new LoadException("Failed to read progress file", e);
            }
        }
        return progress;
    }

    private static LoadProgress readGuardedCheckpoint(LoadOptions options, String guardedBinding,
                                                      String directory, boolean allowMissingDirectory) {
        if (!options.incrementalMode || options.direct || (options.pdPeers != null && !options.pdPeers.isEmpty())) {
            throw new LoadException("Protected incremental import requires incremental mode " +
                                    "and a configured HTTP endpoint");
        }
        try {
            File dir = FileUtils.getFile(directory);
            File latest;
            try {
                latest = latestProgressFile(dir);
            } catch (NoSuchFileException e) {
                if (!allowMissingDirectory || !Files.notExists(dir.toPath(), LinkOption.NOFOLLOW_LINKS)) {
                    throw e;
                }
                latest = null;
            }

            CheckpointTarget expected = CheckpointTarget.configured(options, guardedBinding);
            if (latest == null) {
                return new LoadProgress(expected);
            }
            LoadProgress progress = LoadProgress.read(latest);
            progress.verifyTarget(expected);
            return progress;
        } catch (IOException | UncheckedIOException e) {
            throw new LoadException("Failed to read progress file", e);
        }
    }

    private void verifyTarget(CheckpointTarget expected) {
        if (this.checkpointTarget == null) {
            throw new LoadException("Checkpoint has no guarded target binding. " +
                                    "Reconcile the target before using --migrate-legacy-csv-checkpoint true.");
        }
        if (!Objects.equals(this.checkpointTarget.endpoint(), expected.endpoint()) ||
            !Objects.equals(this.checkpointTarget.graphSpace(), expected.graphSpace()) ||
            !Objects.equals(this.checkpointTarget.graph(), expected.graph())) {
            throw new LoadException("Checkpoint target does not match the configured endpoint, graph space, " +
                                    "or graph. Reconcile the target before starting protected incremental import.");
        }
        if (!Objects.equals(this.checkpointTarget.format(), expected.format())) {
            throw new LoadException("Unsupported protected CSV source checkpoint format. " +
                                    "Reconcile the target before starting protected incremental import.");
        }
        if (!Objects.equals(this.checkpointTarget.configuration(), expected.configuration())) {
            throw new LoadException("Checkpoint import mapping or Loader options do not match, " +
                                    "or the CSV source has changed. " +
                                    "Reconcile the target before starting protected incremental import.");
        }
    }

    private static void requireUnguardedCheckpoint(File latest) throws IOException {
        if (latest == null) {
            return;
        }
        // Non-incremental runs have never loaded legacy progress into memory.
        try (JsonParser parser = CHECKPOINT_FIELDS.createParser(latest)) {
            if (parser.nextToken() != JsonToken.START_OBJECT) {
                return;
            }
            while (parser.nextToken() == JsonToken.FIELD_NAME) {
                if (TARGET_FIELD.equals(parser.currentName())) {
                    throw unguardedCheckpointError();
                }
                parser.nextToken();
                parser.skipChildren();
            }
        } catch (JsonParseException ignored) {
            // Legacy, non-incremental runs can discard syntactically invalid unbound progress.
        }
    }

    private static LoadException unguardedCheckpointError() {
        return new LoadException("Checkpoint has a guarded target binding. Use protected incremental import.");
    }

    private static File latestProgressFile(String directory, boolean guardedIncremental) throws IOException {
        File dir = FileUtils.getFile(directory);
        if (guardedIncremental) {
            return latestProgressFile(dir);
        }
        File[] files = dir.listFiles((d, name) -> name.startsWith(Constants.LOAD_PROGRESS));
        return files == null ? null : Arrays.stream(files).max(Comparator.comparing(File::getName)).orElse(null);
    }

    private static File latestProgressFile(File dir) throws IOException {
        try (Stream<Path> paths = Files.list(dir.toPath())) {
            return paths.map(Path::toFile)
                        .filter(file -> file.getName().startsWith(Constants.LOAD_PROGRESS))
                        .max(Comparator.comparing(File::getName)).orElse(null);
        }
    }

    private record CheckpointTarget(@JsonProperty("format") String format,
                                    @JsonProperty("endpoint") String endpoint,
                                    @JsonProperty("graph_space") String graphSpace,
                                    @JsonProperty("graph") String graph,
                                    @JsonProperty("configuration") String configuration) {

        private static CheckpointTarget configured(LoadOptions options, String guardedBinding) {
            if (options.host == null || options.host.isBlank() || options.graph == null || options.graph.isEmpty()) {
                throw new LoadException("Protected incremental import requires a direct endpoint and a graph name");
            }
            String address = HugeClientHolder.configuredAddress(options);
            HttpUrl endpoint = HttpUrl.parse(address);
            if (endpoint == null || !endpoint.username().isEmpty() || !endpoint.password().isEmpty() ||
                !endpoint.encodedPath().equals("/") || endpoint.encodedQuery() != null ||
                endpoint.encodedFragment() != null) {
                throw new LoadException("Protected incremental import requires an endpoint " +
                                        "with only scheme, host and port");
            }
            String graphSpace = HugeClient.builder(address, options.graphSpace, options.graph).graphSpace();
            return new CheckpointTarget("guarded-endpoint-v3", endpoint.toString(), graphSpace,
                                        options.graph, guardedBinding);
        }
    }

    public static String format(LoadOptions options, String timestamp) {
        return format(LoadUtil.getStructDirPrefix(options), timestamp);
    }


    private static String format(String directory, String timestamp) {
        String name = Constants.LOAD_PROGRESS + Constants.UNDERLINE_STR + timestamp;
        return Paths.get(directory, name).toString();
    }

    private static final class SortedSetSerializer extends StdSerializer<Set<?>> {

        SortedSetSerializer() {
            super(Set.class, false);
        }

        @Override
        public void serialize(Set<?> value, JsonGenerator output, SerializerProvider provider) throws IOException {
            ObjectMapper mapper = (ObjectMapper) output.getCodec();
            List<String> elements = new ArrayList<>(value.size());
            for (Object element : value) {
                elements.add(mapper.writeValueAsString(element));
            }
            elements.sort(Comparator.naturalOrder());
            output.writeStartArray();
            for (String element : elements) {
                output.writeRawValue(element);
            }
            output.writeEndArray();
        }
    }

}
