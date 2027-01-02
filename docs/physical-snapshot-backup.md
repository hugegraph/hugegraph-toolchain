# Physical snapshot backup and restore

`hugegraph-tools` has two backup paths:

- `backup` / `restore` remain the portable logical backup, based on the REST
  data API. They work with any backend and are the right choice for migrations.
- `snapshot-backup` / `snapshot-restore` implement the single-node RocksDB
  physical path. The Server creates a RocksDB checkpoint, the tools repository
  stores the immutable files with version history, and restore puts a selected
  version back through the Server's checkpoint resume API.
- `snapshot-verify` is the independent integrity inspection. It hashes every
  object referenced by the selected (or all retained) versions and reports
  every affected version.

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

The backup also requires the checkpoint to contain the `g/`, `m/` and `s/`
RocksDB store units. A backup refuses to publish a version when any required
unit has no captured file. The repository API accepts the expected unit set
explicitly; the single-node tools path supplies `g`, `m` and `s`, while a
future HStore coordinator can supply its expected partition/Raft-group units
instead of relying on local directory names.

HStore, logical backup and cross-graph restore are out of scope.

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
filesystem metadata and, where trusted, an immutable source identity. A
manifest is therefore standalone. Incremental is an object-storage property,
not a fragile chain of delta manifests: unchanged objects are reused, changed
files create new objects, and a deleted file disappears from the new manifest.
Deleting an older manifest during retention cannot make a newer restore point
unrestorable, and an older retained restore point still contains its complete
file list.

Incremental reuse is deliberately narrower than "same path and useful
metadata":

- Only a numerically named RocksDB SST (`<unit>/<digits>.sst`) in a unit whose
  `CURRENT` points to a MANIFEST can receive an immutable identity. The
  identity combines the persistent DB ID from the MANIFEST's first VersionEdit
  (the `kDbId` record RocksDB writes for durable DB identification) with the
  SST file number. This avoids conflating equal file numbers from a recreated
  database or from different store units.
- The current file must have a non-null filesystem `fileKey`. The prior
  manifest, current file and existing object must agree on that key, DB ID +
  SST number, byte size and nanosecond modification time, and the object must
  exist as a regular file of the expected size.
- `CURRENT`, `MANIFEST-*`, `OPTIONS-*`, `LOG*`, the standalone `IDENTITY` file
  and every unknown file name are always read, hashed and archived again.
  An SST whose ancestor metadata/identity is missing, or whose filesystem has
  no file key (for example the Windows provider), also takes this safe
  fallback.

RocksDB checkpoints normally hard-link SSTs, preserving the filesystem key and
modification time when the same immutable SST is included in a later
checkpoint. When compaction replaces an SST, its file number and identity
change and the new file is read normally. Reusing a trusted SST does **not**
read or hash the old repository object: the object store's immutable SST
identity is trusted for the fast path, so a silent same-size corruption is
found by `snapshot-verify`, not by the next incremental backup. Restore always
hashes every object it consumes and refuses corrupt content. An explicit
`--mode full` backup reads and hashes every current source file and atomically
replaces every matching object, which repairs corruption when a valid source
file is still available. An object referenced only by an old version cannot be
repaired from the current source after its source data is gone; keep an
independent copy of versions that must survive silent-storage failure until
they are pruned.

`Added bytes` in a manifest and command output means path/content additions
relative to the previous manifest, not I/O. The command also prints the
measured logical counters for that capture: reused files/bytes, source read
bytes, repository read bytes and object write bytes. These count bytes handled
by this repository implementation; they are not physical disk traffic and are
affected by page cache and filesystem behavior.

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
command prints the backup id, numeric version and file/byte statistics,
including the logical source/repository read and object write counters
described above.

`keep-num` removes old manifests and then garbage-collects only objects no
longer referenced by any retained manifest. Shared objects are kept. Even with
`--keep-num 0` (keep every version), a later successful backup removes orphan
objects, object temporary files and stale manifest temporary files.

### Listing versions

```bash
bin/hugegraph --graph hugegraph snapshot-list --directory /backups
```

Listing is local-only. It does not require a Server connection or credentials.

### Independent verification

```bash
# Hash every object referenced by every retained version once
bin/hugegraph --graph hugegraph snapshot-verify --directory /backups

# Inspect one version or backup id
bin/hugegraph --graph hugegraph snapshot-verify \
  --directory /backups --version 2
bin/hugegraph --graph hugegraph snapshot-verify \
  --directory /backups --backup-id 00000002-20261231T040000Z
```

Verification takes the repository lock, validates each manifest and hashes
each unique object only once, then reports the status of each version and any
corrupt or missing objects. It does not modify repository data and returns a
non-zero command result when any version is affected. This is intentionally a
separate operation from incremental backup: between two inspections an
unchanged trusted SST is not re-read, so silent same-size object corruption can
remain undetected during that window. Schedule verification according to the
storage reliability requirement, and run it before pruning the last independent
copy. Restore itself also hashes every object consumed for the selected version.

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

1. Confirm the Server's actual checkpoint directory. HugeGraph 1.8's resume
   API derives that directory from its graph data path and does not accept a
   target-directory parameter. The tools call `snapshot_create` and require
   the new checkpoint to appear at the supplied `--snapshot-dir`, then remove
   that verification checkpoint. This observes the Server's behavior (so a
   mount alias works) instead of comparing path strings. If the Server rejects
   the probe or writes elsewhere, restore aborts before staging and before
   `snapshot_resume`; graph data is not replaced. The probe is a real
   checkpoint: if it lands at a different real directory, it may have created
   or replaced a checkpoint there and is left for the operator to remove.
2. Verify the manifest structure and resolve every object while copying it
   with a SHA-256 check into a sibling staging directory.
3. Publish the verified staging directory as the Server's checkpoint
   directory.
4. Call `snapshot_resume` and wait for the synchronous Server response.
5. Remove the checkpoint directory after a successful resume, including any
   files the Server left in it.

After the probe succeeds, the staging directory is the directory the Server
will derive for this resume, and the selected manifest is published there
while the checkpoint-directory lock is held. Do not run another Server
snapshot operation or change the Server's data/checkpoint configuration during
restore. The tools lock serializes other tools processes; it cannot stop a
manual Server API call.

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
- A backup requires the expected `g`, `m` and `s` units before publishing.
  Missing units fail the capture and leave the previous versions and prune
  policy untouched. Future HStore integration can supply its expected units to
  the same repository API.
- A daily incremental backup avoids reading trusted, unchanged SST objects.
  Its reuse evidence is the RocksDB DB ID from the checkpoint MANIFEST, SST
  number, filesystem key, size and modification time; metadata and untrusted
  files are always read. Silent object corruption is handled by
  `snapshot-verify`, restore and explicit full backups rather than by the
  incremental fast path.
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
- Before staging, restore makes the Server create a checkpoint and only
  continues when it appears at the supplied path. This rejects the stale
  alternate-directory case before any `snapshot_resume` call. The probe may
  create or replace a checkpoint at the Server's real directory; see the
  restore section for cleanup and concurrency constraints.
- Restore never asks the Server to resume an unverified file set: each object
  is checked against the manifest checksum while it is staged.
- A successful restore is exact at the physical checkpoint level. RocksDB
  WAL, tombstones and MANIFEST state are carried in the checkpoint, so
  physical deletes recorded before the backup point are not resurrected.
- A backup that fails before its manifest is published may leave unreferenced
  objects until the next successful backup/prune; they are never referenced by
  a manifest and cannot affect restore correctness. `--keep-num 0` still runs
  that collector while retaining every version.

The repository format version is `2`. Future format changes must reject
unknown versions explicitly rather than silently reading them.

## Why checkpoint plus repository for this phase

RocksDB 8.10.2's JNI exposes `BackupEngine` and `BackupEngineOptions`, and
native BackupEngine shares SST files and maintains its own backup sequence.
`createNewBackup` needs a live RocksDB instance, however, and this repository
reaches the Server through REST. Adopting it would require adding a Server-side
backup endpoint integrated with each live `RocksDB` handle. It would also still
need a coordinator to publish one version across `g`, `m` and `s`, and the
native engine's single-database versions do not provide that cross-store
restore point.

The chosen path reuses the existing `snapshot_create` and `snapshot_resume`
APIs, so it works with HugeGraph 1.8 without a new Server endpoint. The tools
side owns the cross-unit manifest, retention, integrity inspection and
restore selection. The incremental identity work above closes the main
read-amplification gap for trusted SSTs, while the checkpoint APIs remain the
authority for RocksDB's physical delete/compaction semantics.

If a future Server endpoint exposes a DB-instance backup engine, the object
store, complete manifests, verification and retention policy can be kept; only
the source provider needs to change. The current phase does not claim that a
Server-native implementation would be slower or less maintainable; that
comparison needs an actual Server integration and an end-to-end benchmark.

## Relationship to later HStore work

The reusable boundary is a **logical restore point** made from physical
**snapshot units**, where each file's reusable identity is supplied by the
backend that owns it. In the single-node path the units are the `g`, `m` and
`s` RocksDB stores, and the backend evidence is the DB ID + SST number plus
the checkpoint file's filesystem identity. For HStore, the units become
partition/Raft groups (or another explicitly validated task scope), and the
cross-node identity must come from Store/PD metadata rather than a local inode.

The repository already keeps manifests complete and unit-prefixed, requires an
explicit expected-unit set before publishing, invokes object reuse only through
the trusted-identity rule, and separates verification/restore from retention.
Those are the parts intended to be shared. A distributed backend still has to:

- enumerate the expected groups for the task and prove all are present before
  publishing one global restore point;
- capture a consistent graph-level boundary across groups and record the
  topology/epoch that produced it;
- detect partition moves or duplicate results, and bind a restore to the
  intended graph range and topology;
- provide a cross-node SST identity after migration/recreation, falling back
  to reading content when identity is incomplete.

This PR does **not** implement distributed coordination, accepted topology
changes, cross-group consistency or HStore restore. It also does not make the
Server's multi-store resume atomic. Two repository tests protect the first
boundary rules: the same SST number in two units with different content is
kept distinct and restores independently, and a missing expected unit fails
before a manifest publishes or retention removes the previous version. The
HStore cold-copy PoC remains a separate test-scoped change.

## Verification performed

The implementation was exercised against a 1.8.0 Server candidate
(`86c05ef9c5d417bd37eab21d4ecd5af82bab17ef`, API 0.72.0.0). During
development, 1.7.0 exposed the WAL replay problem described above, which is
why the version gate rejects it.

The real-instance run used six `person` vertices, two `memo` vertices with
integer properties, three `knows` edges and two weighted `links` edges. The
acceptance test compares the exact `(source, label, target, weight)` edge
tuples, not only counts, and checks that every edge endpoint still exists. It:

1. Took a full baseline, then changed a vertex property, added a vertex,
   deleted two vertices and deleted one edge before the second incremental
   backup.
2. Left a checkpoint at the Server's real directory and tried to restore a
   different version through a different empty `snapshot_*` directory. The
   tools rejected it before `snapshot_resume`; the graph stayed at its current
   state, and the probe checkpoint was removed afterward.
3. Added unrelated vertices, restored version 1 by `--version`, and verified
   the exact baseline vertex/edge state.
4. Restored version 2 by `--backup-id` and verified the exact second state.

The client tests cover snapshot endpoint/status validation. The 22 client and
45 tools unit tests pass with zero Checkstyle violations (the CLI 5, manager
lifecycle 16, filesystem lock 2 and repository tests 22). On Windows two
repository cases are skipped because the filesystem does not expose `fileKey`
or symbolic links; the repository suite was rerun on Linux with 22/22
passing, including the trusted-SST fast path.

The Linux repository benchmark used eight initial 4 MiB SST files (32 MiB),
one local filesystem and elapsed wall-clock time inside one JVM. Its logical
I/O counters are:

| Capture | Reused SSTs | Source read | Repository read | Object writes | Elapsed |
| --- | ---: | ---: | ---: | ---: | ---: |
| Initial full | 0 | 33,554,520 B | 0 B | 33,554,476 B | 1808 ms |
| No source change | 8 / 33,554,432 B | 88 B | 0 B | 44 B | 25.7 ms |
| One new 4 MiB SST | 8 / 33,554,432 B | 4,194,420 B | 0 B | 4,194,376 B | 32.5 ms |
| Compaction replaced four SSTs | 5 / 20,971,520 B | 8,388,752 B | 0 B | 8,388,708 B | 44.8 ms |

After all four versions, 15 objects totalling 46,137,420 bytes were stored. A
separate regression corrupts an existing SST object to zeroes without
changing its size; the next incremental capture succeeds while reporting
`repositoryReadBytes=0`, `snapshot-verify` detects the corruption, and a
full capture repairs it from the still-valid source. These are measured
implementation counters, not strace or physical disk statistics.

Two independent restart checks were run on the same 1.8.0 Server:

- A backup was taken, a `postbackup` vertex was added and read, and the
  backup was restored. The vertex was absent from a label query after restart.
- A second backup was taken, a new `after_restore_probe` property key was
  created, then the backup was restored. The property key was still visible
  in the schema before restart and disappeared after restart. The post-restart
  vertex set and cycle/chain edge tuples matched the selected version.

An online-write smoke test ran 16 writer threads with 800 requests each per
phase on a graph of roughly 48k vertices at the end of the run. Baseline
before, during and baseline after reported P99 of 8.73 / 7.42 / 8.20 ms and
throughput of 4,353 / 4,954 / 5,290 writes/s; `snapshot_create` took 208.9 ms.
This is a single local run with warm caches, not a large-graph or production
capacity claim. It shows that the graph-level lock did not create a visible
write stop in this environment.

The remaining limits are explicit: the fast path depends on filesystem
`fileKey` and RocksDB's manifest DB ID; old-only objects need independent
copies because incremental backup does not inspect them; HStore's task scope,
topology and cross-node identity are not implemented here; and the Server's
multi-store resume is not one atomic transaction. Large-graph, compaction
stress, failure-injection and performance acceptance still need a dedicated
disposable test environment rather than this PR's local evidence.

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
