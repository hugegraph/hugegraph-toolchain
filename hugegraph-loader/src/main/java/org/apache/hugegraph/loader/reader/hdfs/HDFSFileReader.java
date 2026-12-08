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

package org.apache.hugegraph.loader.reader.hdfs;

import java.io.IOException;
import java.io.InputStream;
import java.net.URI;
import java.nio.file.Files;
import java.nio.file.Paths;
import java.nio.file.StandardOpenOption;
import java.security.PrivilegedExceptionAction;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Map;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
import java.util.stream.Stream;

import org.apache.commons.lang3.StringUtils;
import org.apache.hadoop.conf.Configuration;
import org.apache.hadoop.fs.FileChecksum;
import org.apache.hadoop.fs.FileStatus;
import org.apache.hadoop.fs.FileSystem;
import org.apache.hadoop.fs.FileUtil;
import org.apache.hadoop.fs.Path;
import org.apache.hadoop.security.UserGroupInformation;
import org.apache.hugegraph.loader.constant.Constants;
import org.apache.hugegraph.loader.exception.LoadException;
import org.apache.hugegraph.loader.executor.LoadContext;
import org.apache.hugegraph.loader.mapping.InputStruct;
import org.apache.hugegraph.loader.progress.FileItemProgress;
import org.apache.hugegraph.loader.progress.InputItemProgress;
import org.apache.hugegraph.loader.reader.InputReader;
import org.apache.hugegraph.loader.reader.Readable;
import org.apache.hugegraph.loader.reader.file.FileLineFetcher;
import org.apache.hugegraph.loader.reader.file.FileReader;
import org.apache.hugegraph.loader.reader.file.OrcFileLineFetcher;
import org.apache.hugegraph.loader.reader.file.ParquetFileLineFetcher;
import org.apache.hugegraph.loader.source.InputSource;
import org.apache.hugegraph.loader.source.file.Compression;
import org.apache.hugegraph.loader.source.file.DirFilter;
import org.apache.hugegraph.loader.source.file.FileFilter;
import org.apache.hugegraph.loader.source.hdfs.HDFSSource;
import org.apache.hugegraph.loader.source.hdfs.KerberosConfig;
import org.apache.hugegraph.loader.util.JsonUtil;
import org.apache.hugegraph.util.Log;
import org.slf4j.Logger;

import com.google.common.collect.ImmutableSet;

public class HDFSFileReader extends FileReader {

    private static final Logger LOG = Log.logger(HDFSFileReader.class);

    private FileSystem hdfs;
    private final Configuration conf;
    private final PlannedFiles planned;
    private final int plannedIndex;

    /**
     * Only supports single cluster
     */
    private static KerberosLogin loginIdentity;
    private static UserGroupInformation loginUser;

    public static final ScheduledExecutorService RELOGIN_EXECUTOR =
            Executors.newSingleThreadScheduledExecutor(task -> {
                Thread thread = new Thread(task, "loader-kerberos-renewal");
                thread.setDaemon(true);
                return thread;
            });
    private static boolean isCheckKerberos = false;

    public HDFSFileReader(HDFSSource source) {
        this(source, loadConfiguration(source), null, null, -1);
        this.openFileSystem();
    }

    private HDFSFileReader(HDFSSource source, Configuration conf, FileSystem hdfs, PlannedFiles planned, int index) {
        super(source);
        this.conf = conf;
        this.hdfs = hdfs;
        this.planned = planned;
        this.plannedIndex = index;
    }

    private void openFileSystem() {
        try {
            this.enableKerberos(this.source());
            this.hdfs = this.planned == null ? this.getFileSystem(this.conf) : this.planned.acquire(this.conf);
        } catch (IOException e) {
            throw new LoadException("Failed to create HDFS file system", e);
        }
    }

    // Each mapping may specify its own JVM-wide Kerberos configuration.
    public static List<InputReader> planSplits(HDFSSource source) {
        try (ScanProcess scanProcess = new ScanProcess()) {
            scanProcess.start(source);
            if (!scanProcess.process.waitFor(2, TimeUnit.MINUTES)) {
                throw new LoadException("Timed out scanning secured HDFS input '%s'", source.path());
            }
            if (scanProcess.process.exitValue() != 0) {
                throw new LoadException("Failed to scan secured HDFS input '%s'", source.path());
            }
            Scan scan = JsonUtil.fromJson(Files.readString(scanProcess.manifest), Scan.class);
            List<Path> paths = scan.paths().stream().map(path -> new Path(URI.create(path))).toList();
            PlannedFiles files = new PlannedFiles(scan.directory() ? source.path() : null, paths);
            Configuration conf = loadConfiguration(source);
            List<InputReader> readers = new ArrayList<>(paths.size());
            for (int index = 0; index < paths.size(); index++) {
                readers.add(new HDFSFileReader(source, conf, null, files, index));
            }
            return readers;
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new LoadException("Interrupted scanning secured HDFS input '%s'", e, source.path());
        } catch (IOException e) {
            throw new LoadException("Failed to scan secured HDFS input '%s'", e, source.path());
        }
    }

    private static final class ScanProcess implements AutoCloseable {

        private final Thread shutdownHook = new Thread(this::cleanup, "loader-hdfs-scan-cleanup");
        private java.nio.file.Path manifest;
        private Process process;
        private boolean closed;

        private ScanProcess() {
            Runtime.getRuntime().addShutdownHook(this.shutdownHook);
        }

        private synchronized void start(HDFSSource source) throws IOException {
            if (this.closed) {
                throw new IOException("Loader is shutting down");
            }
            this.manifest = Files.createTempFile("loader-hdfs-splits-", ".json");
            Files.writeString(this.manifest, JsonUtil.toJson(source));
            String java = Paths.get(System.getProperty("java.home"), "bin", "java").toString();
            this.process = new ProcessBuilder(java, "-cp", System.getProperty("java.class.path"),
                                              SplitScanner.class.getName(), this.manifest.toString())
                           .redirectOutput(ProcessBuilder.Redirect.DISCARD)
                           .redirectError(ProcessBuilder.Redirect.INHERIT).start();
        }

        @Override
        public void close() {
            this.cleanup();
            try {
                Runtime.getRuntime().removeShutdownHook(this.shutdownHook);
            } catch (IllegalStateException ignored) {
                // The JVM has started shutdown and will run the hook itself.
            }
        }

        private synchronized void cleanup() {
            if (this.closed) {
                return;
            }
            this.closed = true;
            if (this.process != null && this.process.isAlive()) {
                this.process.destroyForcibly().onExit().completeOnTimeout(this.process, 5, TimeUnit.SECONDS).join();
            }
            if (this.manifest != null) {
                try {
                    Files.deleteIfExists(this.manifest);
                } catch (IOException e) {
                    LOG.warn("Failed to remove secured HDFS split manifest", e);
                }
            }
        }
    }

    @Override
    public void init(LoadContext context, InputStruct struct) {
        if (this.planned != null) {
            this.openFileSystem();
            FileLineFetcher fetcher = this.createLineFetcher();
            this.planned.readHeader(this.hdfs, fetcher);
            Path path = this.planned.paths.get(this.plannedIndex);
            this.prepareSingleReadable(new HDFSFile(this.hdfs, path, this.planned.root), fetcher);
        }
        super.init(context, struct);
    }

    private static final class PlannedFiles {

        private final String root;
        private final List<Path> paths;
        private FileSystem client;
        private int readers;
        private boolean headerResolved;

        private PlannedFiles(String root, List<Path> paths) {
            this.root = root;
            this.paths = paths;
        }

        private synchronized FileSystem acquire(Configuration conf) throws IOException {
            if (this.client == null) {
                this.client = FileSystem.newInstance(conf);
            }
            this.readers++;
            return this.client;
        }

        private synchronized void release() throws IOException {
            if (--this.readers == 0) {
                FileSystem closed = this.client;
                this.client = null;
                closed.close();
            }
        }

        private synchronized void readHeader(FileSystem fs, FileLineFetcher fetcher) {
            if (this.headerResolved) {
                return;
            }
            if (fetcher.needReadHeader()) {
                List<Readable> files = new ArrayList<>(this.paths.size());
                for (Path path : this.paths) {
                    files.add(new HDFSFile(fs, path, this.root));
                }
                fetcher.readHeaderIfNeeded(files);
            }
            this.headerResolved = true;
        }
    }

    private record Scan(boolean directory, List<String> paths) {

        Scan {
            paths = List.copyOf(paths);
        }
    }

    // This short-lived entry point keeps the Java and Hadoop security configuration out of the Loader JVM.
    public static final class SplitScanner {

        public static void main(String[] args) throws Exception {
            java.nio.file.Path manifest = Paths.get(args[0]);
            HDFSSource source = (HDFSSource) JsonUtil.fromJson(Files.readString(manifest), InputSource.class);
            KerberosConfig kerberos = source.kerberosConfig();
            System.setProperty("java.security.krb5.conf", kerberos.krb5Conf());
            Configuration conf = loadConfiguration(source);
            UserGroupInformation.setConfiguration(conf);
            UserGroupInformation user = UserGroupInformation.loginUserFromKeytabAndReturnUGI(
                    kerberos.principal(), kerberos.keyTab());
            try {
                Scan scan = user.doAs((PrivilegedExceptionAction<Scan>) () -> {
                    try (FileSystem fs = FileSystem.newInstance(conf)) {
                        HDFSFileReader reader = new HDFSFileReader(source, conf, fs, null, -1);
                        List<Readable> files = reader.scanReadables();
                        files.sort(Comparator.comparing(Readable::name));
                        boolean directory = !files.isEmpty() && ((HDFSFile) files.get(0)).inputPath != null;
                        List<String> paths = files.stream().map(file -> fs.makeQualified(file.path()))
                                                  .map(path -> path.toUri().toString()).toList();
                        return new Scan(directory, paths);
                    }
                });
                Files.writeString(manifest, JsonUtil.toJson(scan),
                                  StandardOpenOption.WRITE, StandardOpenOption.TRUNCATE_EXISTING);
            } finally {
                user.logoutUserFromKeytab();
            }
        }
    }

    public FileSystem getFileSystem(Configuration conf) throws IOException {
        return FileSystem.get(conf);
    }

    public static boolean secured(InputSource source) {
        return source instanceof HDFSSource hdfs && hdfs.kerberosConfig() != null && hdfs.kerberosConfig().enable();
    }

    public static void activateKerberosInputs(Stream<InputSource> inputs) {
        activateKerberosInputs(inputs, false);
    }

    public static void activateKerberosInputs(Stream<InputSource> inputs, boolean standalone) {
        KerberosLogin selected = null;
        Configuration selectedConf = null;
        try {
            for (HDFSSource source : inputs.filter(HDFSFileReader::secured).map(HDFSSource.class::cast).toList()) {
                Configuration conf = loadConfiguration(source);
                KerberosLogin requested = KerberosLogin.from(source, conf);
                if (selected == null) {
                    selected = requested;
                    selectedConf = conf;
                } else if (!selected.compatibleWith(requested)) {
                    throw new LoadException("Selected HDFS inputs must use the same Kerberos and Hadoop configuration");
                }
            }
            if (selected != null) {
                enableKerberos(selected, selectedConf, standalone);
            }
        } catch (IOException e) {
            throw new LoadException("Failed to activate the selected HDFS Kerberos login", e);
        }
    }

    private static void checkKerberosLogin(KerberosLogin requested, boolean standalone) throws IOException {
        if (loginIdentity == null && standalone) {
            // A lookup before explicit CLI keytab login can create a default login from the ticket cache.
            return;
        }
        UserGroupInformation current = UserGroupInformation.getLoginUser();
        boolean matches = loginIdentity == null ? !current.hasKerberosCredentials() :
                          loginIdentity.compatibleWith(requested) && current.equals(loginUser) &&
                          sameFile(loginIdentity.identity().krb5Conf(), System.getProperty("java.security.krb5.conf"));
        if (!matches || !current.equals(UserGroupInformation.getCurrentUser())) {
            throw new LoadException("The active JVM login does not match the selected HDFS Kerberos configuration");
        }
    }

    private void enableKerberos(HDFSSource source) throws IOException {
        if (secured(source)) {
            enableKerberos(KerberosLogin.from(source, this.conf), this.conf, false);
        }
    }

    private static synchronized void enableKerberos(KerberosLogin requested, Configuration conf, boolean standalone)
            throws IOException {
        checkKerberosLogin(requested, standalone);
        if (loginIdentity == null) {
            KerberosIdentity identity = requested.identity();
            String previous = System.setProperty("java.security.krb5.conf", identity.krb5Conf());
            try {
                UserGroupInformation.setConfiguration(conf);
                UserGroupInformation.loginUserFromKeytab(identity.principal(), identity.keyTab());
            } catch (IOException | RuntimeException e) {
                if (previous == null) {
                    System.clearProperty("java.security.krb5.conf");
                } else {
                    System.setProperty("java.security.krb5.conf", previous);
                }
                throw e;
            }
            loginUser = UserGroupInformation.getLoginUser();
            loginIdentity = requested;
            cronCheckKerberos(loginUser);
        }
    }

    private static boolean sameFile(String first, String second) throws IOException {
        return second != null && (first.equals(second) || Files.isSameFile(Paths.get(first), Paths.get(second)));
    }

    private record KerberosIdentity(String principal, String keyTab, String krb5Conf) {

        private static KerberosIdentity from(HDFSSource source) {
            KerberosConfig kerberos = source.kerberosConfig();
            return new KerberosIdentity(kerberos.principal(), Paths.get(kerberos.keyTab()).toAbsolutePath().toString(),
                                        Paths.get(kerberos.krb5Conf()).toAbsolutePath().toString());
        }
    }

    private record KerberosLogin(KerberosIdentity identity, Map<String, String> security) {

        private static KerberosLogin from(HDFSSource source, Configuration conf) {
            return new KerberosLogin(KerberosIdentity.from(source),
                                     conf.getValByRegex("^hadoop\\.(security|kerberos)\\."));
        }

        private boolean compatibleWith(KerberosLogin other) throws IOException {
            return this.identity.principal().equals(other.identity.principal()) &&
                   sameFile(this.identity.keyTab(), other.identity.keyTab()) &&
                   sameFile(this.identity.krb5Conf(), other.identity.krb5Conf()) &&
                   this.security.equals(other.security);
        }
    }

    private static void cronCheckKerberos(UserGroupInformation user) {
        if (!isCheckKerberos) {
            RELOGIN_EXECUTOR.scheduleAtFixedRate(
                    new Runnable() {
                        @Override
                        public void run() {
                            try {
                                user.checkTGTAndReloginFromKeytab();
                                LOG.info("Check Kerberos Tgt And " +
                                         "Relogin From Keytab Finish.");
                            } catch (IOException e) {
                                LOG.error("Check Kerberos Tgt And Relogin " +
                                          "From Keytab Error", e);
                            }
                        }
                    }, 0, 10, TimeUnit.MINUTES);
            LOG.info("Start Check Keytab TGT And Relogin Job Success.");

            isCheckKerberos = true;
        }
    }

    public FileSystem fileSystem() {
        return this.hdfs;
    }

    @Override
    public HDFSSource source() {
        return (HDFSSource) super.source();
    }

    @Override
    public FileReader newFileReader(InputSource source, Readable readable) {
        HDFSFileReader reader = new HDFSFileReader((HDFSSource) source);
        reader.readables(ImmutableSet.of(readable).iterator());
        return reader;
    }

    @Override
    public void close() {
        if (this.planned == null) {
            super.close();
        } else if (this.hdfs != null) {
            try {
                super.close();
            } finally {
                this.hdfs = null;
                try {
                    this.planned.release();
                } catch (IOException e) {
                    LOG.warn("Failed to close planned HDFS reader for {}", this.source(), e);
                }
            }
        }
    }

    public void closeFileSystem(FileSystem fileSystem) {
        try {
            fileSystem.close();
        } catch (IOException e) {
            LOG.warn("Failed to close reader for {} with exception {}",
                     this.source(), e.getMessage(), e);
        }
    }

    @Override
    public boolean multiReaders() {
        return true;
    }

    @Override
    protected List<Readable> scanReadables() throws IOException {
        Path path = new Path(this.source().path());
        FileFilter filter = this.source().filter();
        List<Readable> paths = new ArrayList<>();
        FileStatus status = this.hdfs.getFileStatus(path);
        if (status.isFile()) {
            if (!filter.reserved(path.getName())) {
                throw new LoadException(
                          "Please check path name and extensions, ensure " +
                          "that at least one path is available for reading");
            }
            paths.add(new HDFSFile(this.hdfs, status.getPath()));
        } else {
            assert status.isDirectory();
            FileStatus[] statuses = this.hdfs.listStatus(path);
            Path[] subPaths = FileUtil.stat2Paths(statuses);
            for (Path subPath : subPaths) {
                FileStatus subStatus = this.hdfs.getFileStatus(subPath);
                if (subStatus.isFile() && this.isReservedFile(subPath)) {
                    paths.add(new HDFSFile(this.hdfs, subPath,
                                           this.source().path()));
                }
                if (subStatus.isDirectory()) {
                    for (Path dirSubPath : this.listDirWithFilter(subPath)) {
                        if (this.isReservedFile(dirSubPath)) {
                            paths.add(new HDFSFile(this.hdfs, dirSubPath,
                                                   this.source().path()));
                        }
                    }
                }
            }
        }
        return paths;
    }

    private boolean isReservedFile(Path path) throws IOException {
        FileStatus status = this.hdfs.getFileStatus(path);
        FileFilter filter = this.source().filter();

        if (status.getLen() > 0 && filter.reserved(path.getName())) {
            return true;
        }
        return false;
    }

    private List<Path> listDirWithFilter(Path dir) throws IOException {
        DirFilter dirFilter = this.source().dirFilter();
        List<Path> files  = new ArrayList<>();
        FileStatus status = this.hdfs.getFileStatus(dir);

        if (status.isFile()) {
            files.add(dir);
        }

        if (status.isDirectory() && dirFilter.reserved(dir.getName())) {
            FileStatus[] statuses = this.hdfs.listStatus(dir);
            Path[] subPaths = FileUtil.stat2Paths(statuses);
            if (subPaths == null) {
                throw new LoadException("Error while listing the files of " +
                                        "dir path '%s'", dir);
            }
            for (Path subFile : subPaths) {
                if (this.hdfs.getFileStatus(subFile).isFile()) {
                    files.add(subFile);
                }
                if (this.hdfs.getFileStatus(subFile).isDirectory()) {
                    files.addAll(this.listDirWithFilter(subFile));
                }
            }
        }

        return files;
    }

    @Override
    protected FileLineFetcher createLineFetcher() {
        FileSystem client = this.planned == null ? null : this.hdfs;
        if (Compression.ORC == this.source().compression()) {
            return new OrcFileLineFetcher(this.source(), this.conf, client);
        } else if (Compression.PARQUET == this.source().compression()) {
            return new ParquetFileLineFetcher(this.source(), this.conf, client);
        } else {
            return new FileLineFetcher(this.source());
        }
    }

    private static Configuration loadConfiguration(HDFSSource source) {
        Configuration conf = new Configuration();
        conf.addResource(new Path(source.coreSitePath()));
        if (source.hdfsSitePath() != null) {
            conf.addResource(new Path(source.hdfsSitePath()));
        }
        return conf;
    }

    private void checkExist(Path path) {
        try {
            LOG.debug("to check exist {}", path.getName());
            if (!this.hdfs.exists(path)) {
                throw new LoadException("Please ensure the file or directory " +
                                        "exists: '%s'", path);
            }
            LOG.debug("finished check exist {}", path.getName());
        } catch (IOException e) {
            throw new LoadException("An exception occurred while checking " +
                                    "HDFS path: '%s'", e, path);
        }
    }

    private static class HDFSFile implements Readable {

        private final FileSystem hdfs;
        private final Path path;
        private final String inputPath;

        private HDFSFile(FileSystem hdfs, Path path) {
            this(hdfs, path, null);
        }

        private HDFSFile(FileSystem hdfs, Path path, String inputpath) {
            this.hdfs = hdfs;
            this.path = path;
            this.inputPath = inputpath;
        }

        public FileSystem hdfs() {
            return this.hdfs;
        }

        @Override
        public String name() {
            return this.relativeName();
        }

        private String relativeName() {
            if (!StringUtils.isEmpty(inputPath) &&
                Paths.get(inputPath).isAbsolute()) {
                String strPath = this.path.toUri().getPath();
                return Paths.get(inputPath)
                            .relativize(Paths.get(strPath)).toString();
            }

            return this.path.getName();
        }

        @Override
        public Path path() {
            return this.path;
        }

        @Override
        public InputStream open() throws IOException {
            return this.hdfs.open(this.path);
        }

        @Override
        public InputItemProgress inputItemProgress() {
            String name = this.path.getName();
            long timestamp;
            try {
                timestamp = this.hdfs.getFileStatus(this.path)
                                     .getModificationTime();
            } catch (IOException e) {
                throw new LoadException("Failed to get last modified time " +
                                        "for HDFS path '%s'", e, this.path);
            }
            byte[] bytes;
            try {
                FileChecksum checksum = this.hdfs.getFileChecksum(this.path);
                if (checksum == null) {
                    throw new LoadException("The checksum of HDFS path '%s' " +
                                            "is null", this.path);
                }
                bytes = checksum.getBytes();
            } catch (IOException e) {
                throw new LoadException("Failed to calculate checksum " +
                                        "for HDFS path '%s'", e, this.path);
            }
            String checkSum = new String(bytes, Constants.CHARSET);
            return new FileItemProgress(name, timestamp, checkSum, 0L);
        }

        @Override
        public String toString() {
            return "HDFS: " + this.path;
        }
    }
}
