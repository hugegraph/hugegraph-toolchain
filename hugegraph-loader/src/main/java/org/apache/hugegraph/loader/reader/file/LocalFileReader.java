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

package org.apache.hugegraph.loader.reader.file;

import java.io.File;
import java.io.FileInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.util.ArrayList;
import java.util.List;
import java.util.zip.CRC32;
import java.util.zip.CheckedInputStream;

import org.apache.commons.io.FileUtils;
import org.apache.hadoop.fs.Path;

import org.apache.hugegraph.loader.constant.Constants;
import org.apache.hugegraph.loader.exception.LoadException;
import org.apache.hugegraph.loader.progress.FileItemProgress;
import org.apache.hugegraph.loader.progress.InputItemProgress;
import org.apache.hugegraph.loader.progress.IncrementalRunGuard;
import org.apache.hugegraph.loader.progress.LoadProgress;
import org.apache.hugegraph.loader.reader.InputReader;
import org.apache.hugegraph.loader.reader.Readable;
import org.apache.hugegraph.loader.source.InputSource;
import org.apache.hugegraph.loader.source.file.Compression;
import org.apache.hugegraph.loader.source.file.FileFilter;
import org.apache.hugegraph.loader.source.file.FileSource;
import com.google.common.collect.ImmutableSet;

public class LocalFileReader extends FileReader {

    private final boolean sharesProgressDirectory;
    private final boolean preserveProgressSlots;
    private java.nio.file.Path splitPath;

    public LocalFileReader(FileSource source) {
        this(source, false, false);
    }

    public LocalFileReader(FileSource source, boolean sharesProgressDirectory, boolean preserveProgressSlots) {
        super(source);
        this.sharesProgressDirectory = sharesProgressDirectory;
        this.preserveProgressSlots = preserveProgressSlots;
    }

    @Override
    public List<InputReader> split() {
        return super.split(this.preserveProgressSlots);
    }

    @Override
    protected boolean isDataFile(Readable readable) {
        if (!this.sharesProgressDirectory) {
            return true;
        }
        File file = ((LocalFile) readable).file();
        return !IncrementalRunGuard.isMarker(file.toPath()) && !LoadProgress.isGeneratedCheckpoint(file) &&
               !(Constants.FAILURE_DATA.equals(file.getName()) && file.isDirectory());
    }

    @Override
    public FileReader newFileReader(InputSource source, Readable readable) {
        LocalFileReader reader = new LocalFileReader((FileSource) source);
        reader.readables(ImmutableSet.of(readable).iterator());
        reader.splitPath = ((LocalFile) readable).file().toPath();
        return reader;
    }

    public java.nio.file.Path splitPath() {
        return this.splitPath;
    }

    public List<java.nio.file.Path> checkpointFiles() throws IOException {
        return this.scanReadables().stream().filter(this::isDataFile)
                   .map(file -> ((LocalFile) file).file().toPath()).toList();
    }

    @Override
    protected List<Readable> scanReadables() {
        File file = FileUtils.getFile(this.source().path());
        checkExistAndReadable(file);

        FileFilter filter = this.source().filter();
        List<Readable> files = new ArrayList<>();
        if (file.isFile()) {
            if (!filter.reserved(file.getName())) {
                throw new LoadException("Please check file name and extensions, ensure that " +
                                        "at least one file is available for reading");
            }
            files.add(new LocalFile(file));
        } else {
            assert file.isDirectory();
            File[] subFiles = file.listFiles();
            if (subFiles == null) {
                throw new LoadException("Error while listing the files of " +
                                        "path '%s'", file);
            }
            for (File subFile : subFiles) {
                if (this.sharesProgressDirectory && LoadProgress.isStagingDirectory(subFile.toPath())) {
                    // The new internal directory never occupies a file range slot.
                    continue;
                }
                if (filter.reserved(subFile.getName())) {
                    files.add(new LocalFile(subFile));
                }
            }
        }
        return files;
    }

    @Override
    protected FileLineFetcher createLineFetcher() {
        if (Compression.ORC == this.source().compression()) {
            return new OrcFileLineFetcher(this.source());
        } else if (Compression.PARQUET == this.source().compression()) {
            return new ParquetFileLineFetcher(this.source());
        } else {
            return new FileLineFetcher(this.source());
        }
    }

    private static void checkExistAndReadable(File file) {
        if (!file.exists()) {
            throw new LoadException("Please ensure the file or directory " +
                                    "exists: '%s'", file);
        }
        if (!file.canRead()) {
            throw new LoadException("Please ensure the file or directory " +
                                    "is readable: '%s'", file);
        }
    }

    public boolean multiReaders() {
        return true;
    }

    private static class LocalFile implements Readable {

        private final File file;

        public LocalFile(File file) {
            this.file = file;
        }

        public File file() {
            return this.file;
        }

        @Override
        public String name() {
            return this.file.getName();
        }

        @Override
        public Path path() {
            return new Path(this.file().getPath());
        }

        @Override
        public InputStream open() throws IOException {
            return new FileInputStream(this.file);
        }

        @Override
        public InputItemProgress inputItemProgress() {
            String name = this.file.getName();
            long timestamp = this.file.lastModified();
            CRC32 checksum = new CRC32();
            try (InputStream input = new CheckedInputStream(this.open(), checksum)) {
                input.transferTo(OutputStream.nullOutputStream());
            } catch (IOException e) {
                throw new LoadException("Failed to calculate checksum for " +
                                        "local file '%s'", e, this.file);
            }
            return new FileItemProgress(name, timestamp, Long.toString(checksum.getValue()), 0L);
        }

        @Override
        public String toString() {
            return "FILE: " + this.file;
        }
    }
}
