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

package org.apache.hugegraph.cmd;

import org.apache.hugegraph.testutil.Assert;
import org.junit.Test;

import com.beust.jcommander.JCommander;
import com.beust.jcommander.ParameterException;

public class SnapshotCommandTest {

    @Test
    public void testSnapshotBackupOptionsAndDefaults() {
        HugeGraphCommand command = new HugeGraphCommand();
        command.jcommander().parse(
                "--url", "http://127.0.0.1:8080",
                "snapshot-backup",
                "--directory", "backups",
                "--snapshot-dir", "snapshot_hugegraph",
                "--mode", "full",
                "--keep-num", "3",
                "--no-clean-snapshot");
        SubCommands.SnapshotBackup backup =
                command.subCommand("snapshot-backup");
        Assert.assertEquals("backups", backup.directory());
        Assert.assertEquals("snapshot_hugegraph", backup.snapshotDir());
        Assert.assertEquals("full", backup.mode());
        Assert.assertEquals(3, backup.keepNum());
        Assert.assertFalse(backup.cleanSnapshot());

        HugeGraphCommand defaults = new HugeGraphCommand();
        defaults.jcommander().parse(
                "snapshot-backup",
                "-d", "backups",
                "--snapshot-dir", "snapshot_hugegraph");
        SubCommands.SnapshotBackup defaultBackup =
                defaults.subCommand("snapshot-backup");
        Assert.assertEquals("incremental", defaultBackup.mode());
        Assert.assertEquals(0, defaultBackup.keepNum());
        Assert.assertTrue(defaultBackup.cleanSnapshot());
    }

    @Test
    public void testSnapshotRestoreSelectorsAndConfirmation() {
        HugeGraphCommand command = new HugeGraphCommand();
        command.jcommander().parse(
                "snapshot-restore",
                "-d", "backups",
                "--snapshot-dir", "snapshot_hugegraph",
                "--version", "2",
                "--confirm");
        SubCommands.SnapshotRestore restore =
                command.subCommand("snapshot-restore");
        Assert.assertEquals(Long.valueOf(2L), restore.version());
        Assert.assertNull(restore.backupId());
        Assert.assertTrue(restore.confirm());

        HugeGraphCommand byId = new HugeGraphCommand();
        byId.jcommander().parse(
                "snapshot-restore",
                "-d", "backups",
                "--snapshot-dir", "snapshot_hugegraph",
                "--backup-id", "00000001-20261231T040000Z");
        SubCommands.SnapshotRestore idRestore =
                byId.subCommand("snapshot-restore");
        Assert.assertNull(idRestore.version());
        Assert.assertEquals("00000001-20261231T040000Z",
                            idRestore.backupId());
        Assert.assertFalse(idRestore.confirm());
    }

    @Test
    public void testSnapshotVerifySelectors() {
        HugeGraphCommand all = new HugeGraphCommand();
        all.jcommander().parse(
                "snapshot-verify", "-d", "backups");
        SubCommands.SnapshotVerify allVerify =
                all.subCommand("snapshot-verify");
        Assert.assertEquals("backups", allVerify.directory());
        Assert.assertNull(allVerify.version());
        Assert.assertNull(allVerify.backupId());

        HugeGraphCommand selected = new HugeGraphCommand();
        selected.jcommander().parse(
                "snapshot-verify", "-d", "backups",
                "--backup-id", "00000001-20261231T040000Z");
        SubCommands.SnapshotVerify selectedVerify =
                selected.subCommand("snapshot-verify");
        Assert.assertEquals("00000001-20261231T040000Z",
                            selectedVerify.backupId());
    }

    @Test
    public void testSnapshotCommandValidators() {
        HugeGraphCommand command = new HugeGraphCommand();
        JCommander parser = command.jcommander();
        Assert.assertThrows(ParameterException.class, () -> parser.parse(
                "snapshot-backup",
                "-d", "backups",
                "--snapshot-dir", "snapshot_hugegraph",
                "--mode", "delta"));
        Assert.assertThrows(ParameterException.class, () -> parser.parse(
                "snapshot-backup",
                "-d", "backups",
                "--snapshot-dir", "snapshot_hugegraph",
                "--keep-num", "many"));
    }

    @Test
    public void testSnapshotCommandsRaiseTheHttpTimeout() {
        Assert.assertEquals(HugeGraphCommand.SNAPSHOT_DEFAULT_TIMEOUT,
                            HugeGraphCommand.snapshotTimeout(30));
        int explicit = HugeGraphCommand.SNAPSHOT_DEFAULT_TIMEOUT + 1;
        Assert.assertEquals(explicit,
                            HugeGraphCommand.snapshotTimeout(explicit));
    }
}
