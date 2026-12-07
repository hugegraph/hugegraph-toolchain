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

import java.io.File;
import java.io.IOException;
import java.net.URI;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.FileTime;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.TimeUnit;
import java.util.stream.Collectors;

import org.apache.hadoop.conf.Configuration;
import org.apache.hadoop.fs.FileChecksum;
import org.apache.hadoop.fs.FileSystem;
import org.apache.hadoop.fs.MD5MD5CRC32GzipFileChecksum;
import org.apache.hadoop.fs.RawLocalFileSystem;
import org.apache.hadoop.io.MD5Hash;
import org.apache.hugegraph.loader.builder.SchemaCache;
import org.apache.hugegraph.loader.constant.Constants;
import org.apache.hugegraph.loader.exception.LoadException;
import org.apache.hugegraph.loader.executor.LoadContext;
import org.apache.hugegraph.loader.executor.LoadOptions;
import org.apache.hugegraph.loader.mapping.InputStruct;
import org.apache.hugegraph.loader.progress.FileItemProgress;
import org.apache.hugegraph.loader.progress.InputProgress;
import org.apache.hugegraph.loader.reader.InputReader;
import org.apache.hugegraph.loader.reader.Readable;
import org.apache.hugegraph.loader.reader.hdfs.HDFSFileReader;
import org.apache.hugegraph.loader.source.InputSource;
import org.apache.hugegraph.loader.source.hdfs.HDFSSource;
import org.apache.hugegraph.loader.util.JsonUtil;
import org.apache.hugegraph.testutil.Assert;
import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;

import com.beust.jcommander.JCommander;

public class HDFSFileReaderTest {

    private static final long LAST_MODIFIED = 123_000L;
    private static final FileChecksum CHECKSUM = new MD5MD5CRC32GzipFileChecksum(512, 1, new MD5Hash());

    @Rule
    public TemporaryFolder folder = new TemporaryFolder();

    @Test
    public void testKerberosReloginSchedulerAllowsJvmExit() throws Exception {
        Path directory = this.folder.newFolder().toPath();
        Path completed = directory.resolve("renewal-thread.txt");
        Path output = directory.resolve("renewal.log");
        Path java = Path.of(System.getProperty("java.home"), "bin", "java");
        String classpath = System.getProperty("surefire.test.class.path", System.getProperty("java.class.path"));
        Process process = new ProcessBuilder(java.toString(), "-cp", classpath,
                                             KerberosReloginProcess.class.getName(), completed.toString())
                          .redirectErrorStream(true).redirectOutput(output.toFile()).start();
        try {
            boolean exited = process.waitFor(10, TimeUnit.SECONDS);
            Assert.assertTrue(Files.readString(output), Files.exists(completed));
            Assert.assertTrue("The periodic relogin task ran twice but its JVM stayed alive", exited);
            Assert.assertEquals(0, process.exitValue());
            Assert.assertEquals("hdfs-kerberos-relogin", Files.readString(completed));
        } finally {
            if (process.isAlive()) {
                process.destroyForcibly().waitFor(5, TimeUnit.SECONDS);
            }
        }
    }

    @Test
    public void testEachDirectFileIsScannedOnce() throws Exception {
        File dir = this.folder.newFolder();
        Files.writeString(dir.toPath().resolve("person-1.csv"), "name\nmarko\n");
        Files.writeString(dir.toPath().resolve("person-2.csv"), "name\nvadas\n");

        this.assertScannedFiles(dir, Set.of("person-1.csv", "person-2.csv"));
    }

    @Test
    public void testScanPreservesFileAndDirectoryFilters() throws Exception {
        File dir = this.folder.newFolder();
        Files.writeString(dir.toPath().resolve("person.csv"), "name\nmarko\n");
        Files.writeString(dir.toPath().resolve("person.dat"), "name\nfiltered\n");
        Files.writeString(dir.toPath().resolve("empty.csv"), "");
        Path nested = Files.createDirectory(dir.toPath().resolve("nested"));
        Files.writeString(nested.resolve("person.csv"), "name\nvadas\n");
        Files.writeString(nested.resolve("person.dat"), "name\nfiltered\n");
        Path excluded = Files.createDirectory(dir.toPath().resolve("excluded"));
        Files.writeString(excluded.resolve("person.csv"), "name\nfiltered\n");

        this.assertScannedFiles(dir, Set.of("person.csv", "nested/person.csv"));
    }

    @Test
    public void testQualifiedAndRelativeRootsKeepNestedCheckpointNames() throws Exception {
        Path parent = this.folder.newFolder().toPath();
        Path dir = Files.createDirectory(parent.resolve("input"));
        this.writeCsv(dir.resolve("a/people.csv"), "first", "second");
        this.writeCsv(dir.resolve("b/people.csv"), "first", "second");
        for (String root : List.of(dir.toString(), dir.toUri().toString(), "input")) {
            ScannableReader reader = this.newReader(root);
            try {
                reader.fileSystem().setWorkingDirectory(new org.apache.hadoop.fs.Path(parent.toUri()));
                List<Readable> files = reader.scan();
                Assert.assertEquals(Set.of("a/people.csv", "b/people.csv"),
                                    files.stream().map(Readable::name).collect(Collectors.toSet()));
                Assert.assertEquals(2, files.size());
                List<FileItemProgress> descriptors = files.stream()
                        .map(file -> (FileItemProgress) file.inputItemProgress()).toList();
                Assert.assertNotEquals(descriptors.get(0), descriptors.get(1));
                for (int i = 0; i < files.size(); i++) {
                    Assert.assertEquals(files.get(i).name(), descriptors.get(i).name());
                    Assert.assertEquals(dir.resolve(files.get(i).name()),
                                        Path.of(URI.create(descriptors.get(i).hdfsFileUri())));
                }
            } finally {
                reader.closeFileSystem(reader.fileSystem());
            }
        }
    }

    @Test
    public void testTrustedLegacyOffsetResumesAnExplicitFile() throws Exception {
        Path dir = this.folder.newFolder().toPath();
        Path path = dir.resolve("a/people.csv");
        this.writeCsv(path, "a-first", "a-second");
        this.writeCsv(dir.resolve("b/people.csv"), "b-first", "b-second");
        ScannableReader scanner = this.newReader(path.toUri().toString());
        InputStruct struct = struct(scanner.source());
        LoadContext context = this.newContext("--trust-legacy-hdfs-file", "true");
        List<InputReader> readers = scanner.split();
        try {
            InputProgress old = context.oldProgress().addStruct(struct);
            String legacyDescriptor = JsonUtil.toJson(legacy("people.csv", 2));
            Assert.assertFalse(legacyDescriptor.contains("hdfs_file_uri"));
            old.addLoadingItem("people.csv", JsonUtil.fromJson(legacyDescriptor, FileItemProgress.class));
            Assert.assertEquals(1, readers.size());
            Assert.assertEquals(List.of("a-second"), read(readers.get(0), context, struct));
            InputProgress saved = context.newProgress().get(struct.id());
            FileItemProgress migrated = (FileItemProgress) saved.loadingItem("people.csv");
            Assert.assertEquals("people.csv", migrated.name());
            Assert.assertEquals(path, Path.of(URI.create(migrated.hdfsFileUri())));
            Assert.assertEquals(3L, migrated.offset());
        } finally {
            close(scanner, readers, context);
        }
    }

    @Test
    public void testUntrustedLegacySingleFileIsRejectedBeforeReading() throws Exception {
        Path path = this.folder.newFolder().toPath().resolve("people.csv");
        this.writeCsv(path, "first", "second");
        ScannableReader scanner = this.newReader(path.toUri().toString());
        InputStruct struct = struct(scanner.source());
        LoadContext context = this.newContext();
        List<InputReader> readers = scanner.split();
        try {
            context.oldProgress().addStruct(struct).addLoadingItem("people.csv", legacy("people.csv", 2));
            InputReader reader = readers.get(0);
            Assert.assertThrows(LoadException.class, () -> reader.init(context, struct),
                                e -> Assert.assertContains("--trust-legacy-hdfs-file true", e.getMessage()));
            Assert.assertNull(context.newProgress().get(struct.id()));
        } finally {
            close(scanner, readers, context);
        }
    }

    @Test
    public void testDifferentQualifiedRootDoesNotReuseCheckpoint() throws Exception {
        Path parent = this.folder.newFolder().toPath();
        Path oldPath = parent.resolve("old/people.csv");
        Path newPath = parent.resolve("new/people.csv");
        this.writeCsv(oldPath, "first", "second");
        this.writeCsv(newPath, "first", "second");
        ScannableReader oldScanner = this.newReader(oldPath.getParent().toUri().toString());
        FileItemProgress previous;
        try {
            previous = (FileItemProgress) oldScanner.scan().get(0).inputItemProgress();
            previous.offset(2);
            previous.confirmOffset();
        } finally {
            oldScanner.closeFileSystem(oldScanner.fileSystem());
        }

        for (boolean loaded : List.of(true, false)) {
            ScannableReader scanner = this.newReader(newPath.getParent().toUri().toString());
            InputStruct struct = struct(scanner.source());
            LoadContext context = this.newContext();
            List<InputReader> readers = scanner.split();
            try {
                InputProgress old = context.oldProgress().addStruct(struct);
                if (loaded) {
                    old.addLoadedItem("people.csv", previous);
                } else {
                    old.addLoadingItem("people.csv", previous);
                }
                Assert.assertEquals(List.of("first", "second"), read(readers.get(0), context, struct));
                FileItemProgress current = (FileItemProgress) context.newProgress().get(struct.id())
                                                                    .loadingItem("people.csv");
                Assert.assertEquals(newPath, Path.of(URI.create(current.hdfsFileUri())));
                Assert.assertEquals(previous, current);
                Assert.assertNotEquals(previous.hdfsFileUri(), current.hdfsFileUri());
            } finally {
                close(scanner, readers, context);
            }
        }
    }

    @Test
    public void testAmbiguousLegacyBasenameFailsBeforeFirstSiblingReads() throws Exception {
        Path dir = this.folder.newFolder().toPath();
        this.writeCsv(dir.resolve("people.csv"), "direct-first", "direct-second");
        this.writeCsv(dir.resolve("z/people.csv"), "nested-first", "nested-second");
        for (boolean loaded : List.of(true, false)) {
            ScannableReader scanner = this.newReader(dir.toUri().toString());
            InputStruct struct = struct(scanner.source());
            LoadContext context = this.newContext("--trust-legacy-hdfs-file", "true");
            List<InputReader> readers = scanner.split();
            try {
                InputProgress old = context.oldProgress().addStruct(struct);
                if (loaded) {
                    old.addLoadedItem("people.csv", legacy("people.csv", 2));
                } else {
                    old.addLoadingItem("people.csv", legacy("people.csv", 2));
                }
                Assert.assertThrows(LoadException.class, () -> readers.get(0).init(context, struct),
                                    e -> Assert.assertContains("has no verified file identity", e.getMessage()));
                Assert.assertEquals("people.csv", ((HDFSFileReader) readers.get(0)).readable().name());
                Assert.assertNull(context.newProgress().get(struct.id()));
            } finally {
                close(scanner, readers, context);
            }
        }
    }

    @Test
    public void testLegacyRelativeKeyDoesNotProveIdentityAfterSiblingRemoval() throws Exception {
        Path dir = this.folder.newFolder().toPath();
        String key = "private-fixture-token/people.csv";
        this.writeCsv(dir.resolve(key), "first", "second");
        ScannableReader scanner = this.newReader(dir.toUri().toString());
        InputStruct struct = struct(scanner.source());
        LoadContext context = this.newContext();
        List<InputReader> readers = scanner.split();
        try {
            // The old matcher could have copied this descriptor from an identical a/people.csv.
            context.oldProgress().addStruct(struct).addLoadedItem(key, legacy("people.csv", 3));
            Assert.assertThrows(LoadException.class, () -> readers.get(0).init(context, struct), e -> {
                Assert.assertContains("has no verified file identity", e.getMessage());
                Assert.assertFalse(e.toString().contains("private-fixture-token"));
            });
            Assert.assertNull(context.newProgress().get(struct.id()));
        } finally {
            close(scanner, readers, context);
        }
    }

    @Test
    public void testMarkedDirectCheckpointCanCoexistWithNestedBasename() throws Exception {
        Path dir = this.folder.newFolder().toPath();
        this.writeCsv(dir.resolve("people.csv"), "direct-first", "direct-second");
        this.writeCsv(dir.resolve("z/people.csv"), "nested-first", "nested-second");
        ScannableReader scanner = this.newReader(dir.toUri().toString());
        InputStruct struct = struct(scanner.source());
        LoadContext context = this.newContext();
        List<InputReader> readers = scanner.split();
        try {
            FileItemProgress direct = (FileItemProgress) scanner.scan().stream()
                    .filter(file -> file.name().equals("people.csv")).findFirst().orElseThrow().inputItemProgress();
            direct.offset(3);
            direct.confirmOffset();
            InputProgress old = context.oldProgress().addStruct(struct);
            String descriptor = JsonUtil.toJson(direct);
            FileItemProgress saved = JsonUtil.fromJson(descriptor, FileItemProgress.class);
            Assert.assertEquals(direct.hdfsFileUri(), saved.hdfsFileUri());
            old.addLoadedItem("people.csv", saved);
            Assert.assertEquals(List.of(), read(readers.get(0), context, struct));
            Assert.assertEquals(List.of("nested-first", "nested-second"),
                                read(readers.get(1), context, struct));
        } finally {
            close(scanner, readers, context);
        }
    }

    @Test
    public void testRetainingUnvisitedEntriesKeepsCurrentFileStatus() {
        InputStruct mapping = struct(new HDFSSource());
        InputProgress previous = new InputProgress(mapping);
        previous.addLoadedItem("selected.csv", legacy("selected.csv", 7L));
        previous.addLoadingItem("finished.csv", legacy("finished.csv", 3L));
        previous.addLoadedItem("unselected-done.csv", legacy("unselected-done.csv", 9L));
        previous.addLoadingItem("unselected-partial.csv", legacy("unselected-partial.csv", 4L));
        InputProgress current = new InputProgress(mapping);
        current.addLoadingItem("selected.csv", legacy("selected.csv", 2L));
        current.addLoadedItem("finished.csv", legacy("finished.csv", 8L));

        current.retainUnvisitedItems(previous);

        Assert.assertEquals(2L, current.loadingItem("selected.csv").offset());
        Assert.assertNull(current.loadedItem("selected.csv"));
        Assert.assertEquals(8L, current.loadedItem("finished.csv").offset());
        Assert.assertNull(current.loadingItem("finished.csv"));
        Assert.assertEquals(9L, current.loadedItem("unselected-done.csv").offset());
        Assert.assertEquals(4L, current.loadingItem("unselected-partial.csv").offset());
    }

    private void assertScannedFiles(File dir, Set<String> expected) throws Exception {
        File coreSite = this.folder.newFile();
        Files.writeString(coreSite.toPath(), "<configuration>" +
                          "<property><name>fs.defaultFS</name><value>file:///</value></property>" +
                          "<property><name>fs.file.impl.disable.cache</name><value>true</value></property>" +
                          "</configuration>");
        ScannableReader reader = newReader(dir.toString(), coreSite);
        try {
            List<Readable> files = reader.scan();
            Assert.assertEquals(expected.size(), files.size());
            Assert.assertEquals(expected, files.stream().map(Readable::name).collect(Collectors.toSet()));
        } finally {
            reader.closeFileSystem(reader.fileSystem());
        }
    }

    private ScannableReader newReader(String root) throws IOException {
        File coreSite = this.folder.newFile();
        Files.writeString(coreSite.toPath(), "<configuration>" +
                          "<property><name>fs.defaultFS</name><value>file:///</value></property>" +
                          "<property><name>fs.file.impl.disable.cache</name><value>true</value></property>" +
                          "</configuration>");
        return newReader(root, coreSite);
    }

    private static ScannableReader newReader(String root, File coreSite) {
        String json = JsonUtil.toJson(Map.of(
                "type", "HDFS", "path", root, "core_site_path", coreSite.toString(),
                "file_filter", Map.of("extensions", List.of("csv")),
                "dir_filter", Map.of("exclude_regex", "excluded")));
        return new ScannableReader((HDFSSource) JsonUtil.fromJson(json, InputSource.class));
    }

    private void writeCsv(Path path, String first, String second) throws IOException {
        Files.createDirectories(path.getParent());
        Files.write(path, List.of("name", first, second));
        Files.setLastModifiedTime(path, FileTime.fromMillis(LAST_MODIFIED));
    }

    private LoadContext newContext(String... args) throws IOException {
        LoadOptions options = new LoadOptions();
        File mapping = File.createTempFile("mapping-", ".json", this.folder.getRoot());
        List<String> command = new ArrayList<>(List.of("-f", mapping.getAbsolutePath(), "--incremental-mode", "true"));
        command.addAll(List.of(args));
        JCommander.newBuilder().addObject(options).build().parse(command.toArray(String[]::new));
        return LoadContext.forOffline(options, new SchemaCache(List.of(), List.of(), List.of()));
    }

    private static InputStruct struct(InputSource source) {
        InputStruct struct = new InputStruct(List.of(), List.of());
        struct.id("nested");
        struct.input(source);
        return struct;
    }

    private static FileItemProgress legacy(String name, long offset) {
        return new FileItemProgress(name, LAST_MODIFIED, new String(CHECKSUM.getBytes(), Constants.CHARSET), offset);
    }

    private static List<String> read(InputReader reader, LoadContext context, InputStruct struct) {
        reader.init(context, struct);
        List<String> lines = new ArrayList<>();
        while (reader.hasNext()) {
            lines.add(reader.next().rawLine());
            reader.confirmOffset();
        }
        return lines;
    }

    private static void close(ScannableReader scanner, List<InputReader> readers, LoadContext context) {
        for (InputReader input : readers) {
            HDFSFileReader reader = (HDFSFileReader) input;
            reader.close();
            reader.closeFileSystem(reader.fileSystem());
        }
        scanner.closeFileSystem(scanner.fileSystem());
        context.close(false);
    }

    public static final class KerberosReloginProcess {

        public static void main(String[] args) throws Exception {
            ArrayBlockingQueue<String> renewalThreads = new ArrayBlockingQueue<>(2);
            HDFSFileReader.RELOGIN_EXECUTOR.scheduleAtFixedRate(
                    () -> renewalThreads.offer(Thread.currentThread().getName()), 0L, 10L, TimeUnit.MILLISECONDS);
            String workerName = renewalThreads.poll(5, TimeUnit.SECONDS);
            if (workerName == null || !workerName.equals(renewalThreads.poll(5, TimeUnit.SECONDS))) {
                throw new IllegalStateException("The relogin scheduler did not run both callbacks");
            }
            Files.writeString(Path.of(args[0]), workerName);
        }
    }

    private static final class ScannableReader extends HDFSFileReader {

        private ScannableReader(HDFSSource source) {
            super(source);
        }

        private List<Readable> scan() throws IOException {
            return this.scanReadables();
        }

        @Override
        public FileSystem getFileSystem(Configuration conf) throws IOException {
            RawLocalFileSystem local = new RawLocalFileSystem() {
                @Override
                public FileChecksum getFileChecksum(org.apache.hadoop.fs.Path path) {
                    return CHECKSUM;
                }
            };
            local.initialize(URI.create("file:///"), conf);
            return local;
        }
    }
}
