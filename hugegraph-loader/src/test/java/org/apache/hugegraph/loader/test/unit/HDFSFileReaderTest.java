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
import java.lang.reflect.Constructor;
import java.lang.reflect.Method;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.stream.Collectors;
import java.util.stream.Stream;

import org.apache.hadoop.conf.Configuration;
import org.apache.hadoop.fs.FileSystem;
import org.apache.hadoop.security.SaslRpcServer;
import org.apache.hadoop.security.UserGroupInformation;
import org.apache.hugegraph.loader.exception.LoadException;
import org.apache.hugegraph.loader.reader.Readable;
import org.apache.hugegraph.loader.reader.file.FileLineFetcher;
import org.apache.hugegraph.loader.reader.hdfs.HDFSFileReader;
import org.apache.hugegraph.loader.source.InputSource;
import org.apache.hugegraph.loader.source.hdfs.HDFSSource;
import org.apache.hugegraph.loader.util.JsonUtil;
import org.apache.hugegraph.testutil.Assert;
import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;

public class HDFSFileReaderTest {

    @Rule
    public TemporaryFolder folder = new TemporaryFolder();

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
    public void testPlannedSplitsReadSharedHeaderOnce() throws Exception {
        Path directory = this.folder.newFolder().toPath();
        Path first = Files.writeString(directory.resolve("10.csv"), "name\nmarko\n");
        Path second = Files.writeString(directory.resolve("20.csv"), "ignored\nvadas\n");
        List<org.apache.hadoop.fs.Path> paths = List.of(
                new org.apache.hadoop.fs.Path(first.toUri()), new org.apache.hadoop.fs.Path(second.toUri()));
        HDFSSource source = new HDFSSource();
        AtomicInteger headerReads = new AtomicInteger();
        Class<?> planType = Class.forName(HDFSFileReader.class.getName() + "$PlannedFiles");
        Constructor<?> constructor = planType.getDeclaredConstructor(String.class, List.class);
        constructor.setAccessible(true);
        Object plan = constructor.newInstance(directory.toString(), paths);
        Method readHeader = planType.getDeclaredMethod("readHeader", FileSystem.class, FileLineFetcher.class);
        readHeader.setAccessible(true);
        try (FileSystem fs = FileSystem.newInstanceLocal(new Configuration())) {
            for (int index = 0; index < paths.size(); index++) {
                FileLineFetcher fetcher = new FileLineFetcher(source) {
                    @Override
                    public boolean needReadHeader() {
                        // ORC and Parquet fetchers keep requesting a header even when one exists.
                        return true;
                    }

                    @Override
                    public String[] readHeader(List<Readable> files) {
                        headerReads.incrementAndGet();
                        return super.readHeader(files);
                    }
                };
                readHeader.invoke(plan, fs, fetcher);
            }
        }
        Assert.assertEquals(1, headerReads.get());
        Assert.assertEquals(List.of("name"), List.of(source.header()));
    }

    @Test
    public void testSecuredInputRejectsExistingExternalKerberosLogin() throws Exception {
        UserGroupInformation original = UserGroupInformation.getLoginUser();
        UserGroupInformation external = UserGroupInformation.createRemoteUser("outside",
                                                                               SaslRpcServer.AuthMethod.KERBEROS);
        InputSource source = JsonUtil.fromJson("""
                {"type":"HDFS","path":"/unused","core_site_path":"core-site.xml",
                 "kerberos_config":{"enable":true,"principal":"selected","keytab":"user.keytab",
                                    "krb5_conf":"krb5.conf"}}
                """, InputSource.class);
        UserGroupInformation.setLoginUser(external);
        try {
            LoadException error = (LoadException) Assert.assertThrows(LoadException.class,
                    () -> HDFSFileReader.activateKerberosInputs(Stream.of(source)));
            Assert.assertTrue(error.getMessage().contains("active JVM login"));
            Assert.assertSame(external, UserGroupInformation.getLoginUser());
        } finally {
            UserGroupInformation.setLoginUser(original);
        }
    }

    private void assertScannedFiles(File dir, Set<String> expected) throws Exception {
        File coreSite = this.folder.newFile();
        Files.writeString(coreSite.toPath(), "<configuration>" +
                          "<property><name>fs.defaultFS</name><value>file:///</value></property>" +
                          "<property><name>fs.file.impl.disable.cache</name><value>true</value></property>" +
                          "</configuration>");
        String json = JsonUtil.toJson(Map.of(
                "type", "HDFS", "path", dir.toString(), "core_site_path", coreSite.toString(),
                "file_filter", Map.of("extensions", List.of("csv")),
                "dir_filter", Map.of("exclude_regex", "excluded")));
        HDFSSource source = (HDFSSource) JsonUtil.fromJson(json, InputSource.class);
        ScannableReader reader = new ScannableReader(source);
        try {
            List<Readable> files = reader.scan();
            Assert.assertEquals(expected.size(), files.size());
            Assert.assertEquals(expected, files.stream().map(Readable::name).collect(Collectors.toSet()));
        } finally {
            reader.closeFileSystem(reader.fileSystem());
        }
    }

    private static final class ScannableReader extends HDFSFileReader {

        private ScannableReader(HDFSSource source) {
            super(source);
        }

        private List<Readable> scan() throws IOException {
            return this.scanReadables();
        }
    }
}
