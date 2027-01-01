# Physical snapshot backup and restore

`hugegraph-tools` has two backup paths:

- `backup` / `restore` remain the portable logical backup, based on the REST
  data API. They work with any backend and are the right choice for migrations.
- `snapshot-backup` / `snapshot-restore` implement the single-node RocksDB
  physical path. The Server creates a RocksDB checkpoint, the tools repository
  stores the immutable files with version history, and restore puts a selected
  version back through the Server's checkpoint resume API.

## Scope and prerequisites

The physical path is intentionally limited to:

- a single-node HugeGraph Server using the `rocksdb` backend;
- one graph, restored from a snapshot of that same graph;
- a tools host that can read the Server checkpoint directory and write the
  Server checkpoint staging directory. Run the tools on the Server host or
  mount the data directory on both hosts with the required permissions.
- a single checkpoint root for the graph (the default data-directory layout);
  custom multi-disk `table_disk_mapping` layouts that spread one graph's
  store checkpoints across roots are not covered by one `--snapshot-dir`.
- HugeGraph Server 1.8.0 or newer (API version 0.72 or newer). The 1.7.0
  snapshot resume path moves the checkpoint data files but leaves the live
  WAL in place, so WAL replay can re-apply post-checkpoint writes. That can
  produce a valid-looking but non-point-in-time graph. The 1.8.0 server
  replaces the checkpoint WAL with the checkpoint's WAL; 1.7.0 is therefore
  rejected for snapshot commands instead of silently returning mixed data.

The current Server snapshot API does not return or stream the checkpoint
files. This is why `--snapshot-dir` is required: it tells the tools where the
Server exposes that graph's checkpoint root. With the default
`rocksdb.data_path=./rocksdb-data/data`, the root is
`<HugeGraph server>/rocksdb-data/snapshot_data`; after `snapshot_create` it
contains the per-store `g/`, `m/` and `s/` checkpoint directories. Pass that
root, not its parent and not the live `rocksdb-data/data` directory. For a
single-root custom `rocksdb.data_path=/some/parent/name`, the corresponding
root is `/some/parent/snapshot_name`; do not pass the live `name` directory.

Only pass a dedicated `snapshot_*` directory. The tool refuses paths whose
final component does not start with `snapshot_`, and refuses backup and
restore paths that overlap the tools repository. Both checks guard against
deleting live RocksDB files after a mistyped path.

HStore, logical backup and cross-graph restore are out of scope for this
command set. A separate test-scoped cold-backup proof of concept is described
in [hstore-cold-snapshot-poc.md](hstore-cold-snapshot-poc.md); it does not add
a public HStore snapshot CLI.

## Repository layout

`--directory` is the repository root. Data is kept under
`<directory>/<graph>/`:

```text
backups/
└── hugegraph/
    ├── snapshot.lock
    ├── manifests/
    │   ├── 00000001.json
    │   └── 00000002.json
    └── objects/
        ├── <sha256 of file 1>
        ├── <sha256 of file 2>
        └── ...
```

Each manifest describes the **complete** physical state at one backup point:
every checkpoint file, its normalized relative path, size, SHA-256 and the
file identity used by the incremental fast path. A manifest is therefore
standalone. Incremental is an object-storage property, not a fragile chain of
delta manifests: unchanged files reuse existing objects, changed files create
new objects, and a deleted file disappears from the new manifest. Deleting an
older manifest during retention cannot make a newer restore point
unrestorable, and an older retained restore point still contains its complete
file list.

RocksDB checkpoint files are immutable and hard links in the checkpoint
preserve timestamps and file identity. In incremental mode, a file whose
path, size, nanosecond modification time, file identity and existing object
all match is assumed unchanged and its content is not copied again. The
referenced object is also re-hashed; if it has rotted, the source checkpoint
file is copied and the corrupt object is atomically replaced. Changed files
are always re-hashed and deduplicated by content. Use `--mode full` to force
a fresh baseline and re-read every file.

## Commands

### Full baseline and incremental backups

The first run automatically creates a full baseline even though the default
mode is incremental.

```bash
bin/hugegraph --url http://127.0.0.1:8080 --graph hugegraph \
  snapshot-backup \
  --directory /backups \
  --snapshot-dir /data/rocksdb-data/snapshot_data

# After the graph has been modified (including physical deletes)
bin/hugegraph --url http://127.0.0.1:8080 --graph hugegraph \
  snapshot-backup \
  --directory /backups \
  --snapshot-dir /data/rocksdb-data/snapshot_data \
  --mode incremental \
  --keep-num 7

# Force a new complete baseline without deleting older versions
bin/hugegraph --graph hugegraph snapshot-backup \
  --directory /backups \
  --snapshot-dir /data/rocksdb-data/snapshot_data \
  --mode full
```

Options:

| Option | Meaning |
| --- | --- |
| `--directory`, `-d` | Snapshot repository root (required) |
| `--snapshot-dir` | Server graph checkpoint directory (required) |
| `--mode`, `-m` | `incremental` (default) or `full` |
| `--keep-num` | Keep the newest N versions; `0` means keep all |
| `--no-clean-snapshot` | Keep the Server checkpoint directory for inspection |

`snapshot_create` and `snapshot_resume` are single synchronous API calls whose
runtime grows with the physical data size. Both `snapshot-backup` and
`snapshot-restore` therefore raise the client HTTP timeout (`--timeout`) to at
least 86400 seconds (24 hours); a larger explicitly configured value is kept.
A client timeout does not cancel the Server operation. Treat a timed-out
create or resume as indeterminate: inspect the Server state before retrying.

After a successful backup the Server checkpoint directory is removed so the
next `snapshot_create` can run. The cleanup also runs if the later copy or
manifest step fails after `snapshot_create` returned successfully. If the
Server call itself fails, an unconfirmed partial checkpoint is left untouched
for inspection instead of being deleted. A leftover checkpoint directory blocks
the next backup/restore; verify it with the Server operator before removing it.
Pass `--no-clean-snapshot` to keep a confirmed checkpoint intentionally. The
command prints the backup id, numeric version and file/byte statistics.

`keep-num` removes old manifests and then garbage-collects only objects no
longer referenced by any retained manifest. Shared objects are kept. Even with
`--keep-num 0` (keep every version), a later successful backup removes orphan
objects, object temporary files and stale manifest temporary files.

### Listing versions

```bash
bin/hugegraph --graph hugegraph snapshot-list --directory /backups
```

Listing is local-only. It does not require a Server connection or credentials.

### Restore

Restore is destructive: the selected checkpoint replaces the graph's physical
RocksDB state. Stop writers and choose the target version deliberately.

```bash
# Restore the newest version
bin/hugegraph --url http://127.0.0.1:8080 --graph hugegraph \
  snapshot-restore \
  --directory /backups \
  --snapshot-dir /data/rocksdb-data/snapshot_data \
  --confirm

# Restore a specific numeric version or backup id
bin/hugegraph --graph hugegraph snapshot-restore \
  --directory /backups \
  --snapshot-dir /data/rocksdb-data/snapshot_data \
  --version 2 --confirm

bin/hugegraph --graph hugegraph snapshot-restore \
  --directory /backups \
  --snapshot-dir /data/rocksdb-data/snapshot_data \
  --backup-id 00000002-20261231T040000Z --confirm
```

`--version` and `--backup-id` are mutually exclusive. With neither, the newest
manifest is selected. `--confirm` is required.

Restore performs these steps:

1. Verify the manifest structure and resolve every object while copying it
   with a SHA-256 check into a sibling staging directory.
2. Publish the verified staging directory as the Server's checkpoint
   directory.
3. Call `snapshot_resume` and wait for the synchronous Server response.
4. Remove the checkpoint directory after a successful resume, including any
   files the Server left in it.

If the resume call fails after staging, the checkpoint directory is retained
because the Server may have restored some stores already. A failed or
timed-out resume can leave a partially restored graph and a partially consumed
checkpoint; the retained directory is not necessarily a complete retry
source. The error message includes the retained path. Do not delete it while
the Server has pending recovery state or before inspecting its logs and
performing a separate recovery assessment.

### Server caches after restore

The physical checkpoint includes the schema stores, and a Server restart after
restoring an older checkpoint shows the older schema and data. However,
HugeGraph 1.8.0's `snapshot_resume` restarts the RocksDB stores without
invalidating the Server's in-memory caches. The default-enabled vertex and edge
caches are not cleared, and the schema cache is not cleared either. Cached
reads can therefore return values from before the restore until the cache
expires or the Server is restarted, even when the schema did not change.
The same resume path does not emit the store events that normally clear caches,
so data reads can be stale as well as schema reads.

The tools command prints a `Restore status` line and a prominent warning after
every successful resume. Restart the Server after every restore before relying
on schema or data reads. The `PUT /graphs/manage` `reload` action can also
clear caches where the Server supports it, but it drops and reopens every
graph, requires sufficient privileges, and may be refused by a single-graph
Server. Do not rely on it as a per-graph refresh.

## Consistency and failure model

- `snapshot_create` is the only operation that captures live RocksDB state.
  All subsequent copying is from the immutable checkpoint.
- The object store is content-addressed. A partial new object is written to a
  temporary file, flushed with `fsync`, and atomically renamed only after the
  complete content has been hashed. A manifest is flushed and atomically
  renamed last, so an interrupted backup never becomes a selectable version.
  The objects directory is synced before publishing the manifest, and the
  manifests directory is synced after publishing or retention deletions.
  Newly created repository directories and their parent entries are synced
  before the repository is used; existing parent directories are not reopened,
  so an execute-only parent does not block an otherwise usable repository.
  Restore staging files and their directories are flushed before publication,
  and the checkpoint parent directory is synced after the publish rename where
  directory fsync is available.
- Windows does not expose directory fsync through Java NIO. There the design
  relies on fsynced file contents, atomic renames and the filesystem's own
  metadata ordering; directory-entry durability is therefore best-effort.
- The repository takes an exclusive filesystem lock for backup, restore and
  retention. A second concurrent tools process fails instead of corrupting
  manifests or garbage-collecting objects in use.
- A second filesystem lock sits next to the Server checkpoint root (for
  example `.snapshot_data.hg-snapshot.lock`). It serializes all tools
  operations that target the same `--snapshot-dir`, even when they use
  different backup repositories, and is held through staging, resume and
  cleanup.
- Restore never asks the Server to resume an unverified file set: each object
  is checked against the manifest checksum while it is staged.
- A successful restore is exact at the physical checkpoint level. RocksDB
  WAL, tombstones and MANIFEST state are carried in the checkpoint, so
  physical deletes recorded before the backup point are not resurrected.
- A backup that fails before its manifest is published may leave unreferenced
  objects until the next successful backup/prune; they are never referenced by
  a manifest and cannot affect restore correctness. `--keep-num 0` still runs
  that collector while retaining every version.

The repository format version is `1`. Future format changes must reject
unknown versions explicitly rather than silently reading them.

## Verification performed

The implementation was exercised against a 1.8.0 Server candidate
(`86c05ef9c5d417bd37eab21d4ecd5af82bab17ef`, API 0.72.0.0). During
development, 1.7.0 exposed the WAL replay problem described above, which is
why the version gate rejects it.

The real-instance run used six `person` vertices, two `memo` vertices with
integer properties, three `knows` edges and two weighted `links` edges. After
the full baseline it:

1. Created one vertex, changed one vertex property, deleted two vertices and
   deleted one edge.
2. Took an incremental backup (6 added files / 11,229 added bytes and 3
   deleted paths).
3. Added and deleted unrelated vertices as interference, restored version 1
   by `--version`, and verified all vertex/edge counts, labels and properties
   were exactly the baseline state.
4. Restored version 2 by `--backup-id`, then by default (newest), and
   verified the added vertex/property and the deleted vertices/edge were
   exactly the version-2 state.
5. Took a third backup with `--keep-num 1`, checked that only one manifest and
   its referenced objects remained, and restored that retained version.

The repository tests additionally cover manifest shape validation, path
traversal rejection, corrupt-object detection and repair, content
deduplication across paths, standalone old versions after retention,
cross-process directory locking and additive statistics. The client tests
cover snapshot endpoint/status validation.

On the automated side, the current revision runs 22 client tests and 34
tools unit tests (4 CLI, 12 manager lifecycle, 2 filesystem-lock and 16
repository tests; the symlink-swap case is skipped on hosts that cannot create
symbolic links), with no failures or errors and zero Checkstyle violations.
The added cases cover timeout classification and retained checkpoints,
pre-publication cleanup, two repositories sharing one checkpoint, overlapping
paths, non-RocksDB refusal, manifest validation on read/list, non-regular
repository paths, canonical manifest names, explicit-version selection beside
an invalid sibling, stale temporary/staging cleanup and selector validation
before side effects. The cleanup path is also checked against a swapped
manifest-directory symlink. `SnapshotBackupIT` also
passes against that 1.8.0 Server: after two incremental backups, interference
changes and restores by version and backup ID, the graph matches the
baseline/second snapshot exactly and the temporary checkpoint directory has
been removed.

A separate schema check confirmed part of the Server cache limitation above.
Adding a property key after version 1, restoring version 1, and querying schema
still showed the property key; after restarting the Server it was gone. The
physical checkpoint was therefore correct. Code inspection of the same 1.8.0
resume path shows that the default-enabled vertex/edge caches are not
invalidated either, which is why the warning requires a restart after every
restore rather than only when the schema changed.

`SnapshotBackupIT` is the automated version of the real-instance scenario. It
is skipped unless explicitly enabled because it clears the target graph. It
assumes a disposable, unauthenticated HugeGraph 1.8+ Server:

```bash
mvn test -pl hugegraph-client,hugegraph-tools -am \
  -Dtest=SnapshotBackupIT -Dsurefire.failIfNoSpecifiedTests=false \
  -Dsnapshot.it.disposable=true \
  -Dsnapshot.it.url=http://127.0.0.1:8080 \
  -Dsnapshot.it.snapshotDir=/server/rocksdb-data/snapshot_data
```
