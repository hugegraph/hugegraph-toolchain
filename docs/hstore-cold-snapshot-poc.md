# HStore cold-snapshot PoC

This document describes the test-scoped proof of concept for physical backup
and restore of one distributed HStore graph, tracked by
[issue #277](https://github.com/hugegraph/hugegraph-toolchain/issues/277).
It is intentionally smaller than a production snapshot feature:

- the dedicated test cluster contains one graph and runs one PD, three Stores
  and one Server;
- the caller quiesces application writes;
- all five services are stopped while PD and Store directories are copied;
- one complete restore point is stored in the existing content-addressed
  repository, with `cluster.json` recording topology and node identity;
- restore verifies all hashes before stopping anything, keeps an explicit
  rollback copy, replaces the data directories in place and restarts the
  cluster;
- a failed restart tries to put the original directories back and start the
  original data.

The PoC does **not** add a public `hugegraph snapshot-*` command and does not
change PR #276, which remains the single-node RocksDB implementation. HStore
snapshot support is not available through the public CLI.

## Topology

The Compose deployment lives in the HugeGraph repository at
`docker/hstore-poc`:

```text
pd       one PD, publishing its REST API on host port 8620
store0   Store node
store1   Store node
store2   Store node
server   one HStore Server, publishing REST on host port 8080
```

The PD default shard count is three. The graph is therefore distributed over
all three Stores rather than existing on only one node.

The Compose file also sets
`-Djraft.log_storage.segment.max.size.bytes=4194304` for Store JVMs. The image
default preallocates 1 GiB Raft segment files per partition group, which can
consume over 100 GB for a tiny graph. The 4 MiB setting keeps this disposable
topology within workstation disk limits.

PD and Store data use host bind mounts:

```text
<hugegraph>/docker/hstore-poc/data/pd
<hugegraph>/docker/hstore-poc/data/store0
<hugegraph>/docker/hstore-poc/data/store1
<hugegraph>/docker/hstore-poc/data/store2
```

The Server has no graph data directory to copy for this backend. It is stopped
before Stores and started after them.

## Prerequisites

- Docker Engine with Compose v2 and at least 6 GB available to Docker.
- PD, Store and Server image tags from the same HugeGraph version. Pin
  `HUGEGRAPH_VERSION`; the Compose default is `latest`.
- One dedicated graph. The integration test clears that graph and is
  destructive. Do not point these properties at a shared cluster.
- A local PD secret exported as `HG_PD_AUTH_SECRET_KEY`. The same value is
  supplied to the test as a system property; it is never written to the
  snapshot.
- On Linux, host data directories must be writable by UID/GID `10001:10001`.
  The supplied `start.sh` performs that ownership change when run as root.
  Docker Desktop on Windows normally maps the directories without this step.

## Start the disposable cluster

From `<hugegraph>/docker/hstore-poc`:

```bash
export HG_PD_AUTH_SECRET_KEY="$(openssl rand -hex 24)"
export HUGEGRAPH_VERSION=latest
./start.sh
```

On Windows PowerShell, use the Compose commands directly:

```powershell
$env:HG_PD_AUTH_SECRET_KEY = "use-a-local-poc-secret"
$env:HUGEGRAPH_VERSION = "latest"
New-Item -ItemType Directory -Force data\pd,data\store0,data\store1,data\store2 | Out-Null
docker compose up -d --wait --wait-timeout 300
docker compose ps
```

Check PD, Stores and the Server before running destructive tests:

```powershell
curl.exe -fsS -u "hg:$env:HG_PD_AUTH_SECRET_KEY" http://localhost:8620/v1/health
curl.exe -fsS -u "hg:$env:HG_PD_AUTH_SECRET_KEY" http://localhost:8620/v1/stores
curl.exe -fsS http://localhost:8080/versions
```

Stop the cluster with:

```bash
./stop.sh
```

or, in PowerShell:

```powershell
docker compose stop -t 60 server store0 store1 store2 pd
```

## Run the acceptance test

The test is named `HstoreColdSnapshotIT` and is skipped unless explicitly
enabled. It starts the cluster, seeds one graph and takes a cold baseline
backup, verifies the restart, mutates data (including physical vertex and edge
deletion), and takes a second cold backup. It corrupts a copied object to check
rejection, restores the second backup and verifies that the physical deletes
are preserved, then restores the baseline and verifies that the deleted
elements and properties return to the earlier point in time. It stops the
cluster at the end.

```powershell
mvn -pl hugegraph-tools test -Dtest=HstoreColdSnapshotIT `
  -Dsnapshot.hstore.it=true `
  -Dsnapshot.hstore.composeFile=C:\path\to\hugegraph\docker\hstore-poc\docker-compose.yml `
  -Dsnapshot.hstore.pdSecret=use-a-local-poc-secret
```

The default graph is `hugegraph`, Server URL is `http://127.0.0.1:8080`, and
PD URL is `http://127.0.0.1:8620`. Override them with
`-Dsnapshot.hstore.graph`, `-Dsnapshot.hstore.serverUrl`, and
`-Dsnapshot.hstore.pdUrl` when needed. The Compose data root is derived from
the Compose file's directory and must be `./data` as described above. Use
`-Dsnapshot.hstore.backupDir=<directory>` to keep the repository for
inspection.

The test clears the target graph and stops the Compose project. Only run it
against the disposable PoC cluster.

## Repository and safety behavior

The runner reuses `SnapshotRepository`. Each PoC backup is a complete `full`
manifest under:

```text
<backup-dir>/<graph>/manifests/00000001.json
<backup-dir>/<graph>/objects/<sha256>
```

The staged tree contains `cluster.json` plus one `nodes/<service>` directory
for every data node. `cluster.json` records the graph, capture time, node
inventory, raw PD health/members/Stores/partitions/graphs responses, the
Server `/versions` response and Compose image references. It does not record
the PD secret. The topology is captured while the cluster is healthy before
any service is stopped and is marked with `topologyPhase=pre-stop` and a
separate `topologyCapturedAt`. Store shutdown can move leaders and change
terms, so this topology is audit metadata rather than an exact Raft position.
Restore does not reconstruct Raft state from it; the complete PD and Store
directories are restored together.

The runner authenticates every PD REST request. Depending on the image, even
`/v1/health` may require the same Basic credentials; the Server `/versions`
request is unauthenticated.

The runner refuses to use a backup destination whose repository, work or
rollback paths overlap any live PD/Store data directory. Paths are resolved
through existing ancestors so a symlinked destination cannot hide an overlap.
It refuses to publish if any data node directory is missing or empty, if
topology capture fails, or if any copy or repository step fails. It restarts a
cluster it stopped. If repository publication succeeded but restart failed,
the operation reports that the complete manifest exists and that the restart
failed; it does not claim the capture was incomplete. `SnapshotRepository`
hashes each object during ingest; restore verifies every object again before
changing data.

Backup and restore operations take a cross-process lock derived from the
cluster data directories. The repository lock is held for the same full
maintenance sequence, including recovery and restart, so a second backup or
restore cannot interleave with a stopped cluster.

Restore verifies the manifest and every object hash, materializes to staging,
validates the metadata node set, and prepares the replacement directories
before stopping the cluster. On POSIX file systems it also applies the live
node tree's owner, group and permissions to the replacement tree. Paths that
are absent from the live tree get the root ownership and non-executable,
non-world-writable defaults. A live file removed by RocksDB background
cleanup while restore is preparing is treated as absent rather than aborting
the restore. The runner must therefore run as root or as the owner identity
used by the HugeGraph containers (for the Compose topology, UID/GID
`10001:10001`); if the ownership cannot be preserved, restore fails before
entering the maintenance window. Non-POSIX file systems skip this step.

After stopping all services, restore copies the current node directories to:

```text
<backup-dir>/hstore-poc-rollbacks/rollback-<backup-id>-<suffix>/
```

That rollback directory is retained after both successful and failed restores.
If startup fails after replacement, the runner stops any partially started
cluster, reverses the directory swaps and starts the original data again. A
recovery failure is reported with the rollback path and must be handled by an
operator.

Restore always stops and restarts the complete Server, Stores and PD. The
Server's in-memory schema, vertex and edge caches are therefore rebuilt from
restored state; preserving those caches across restore without a restart is
not a goal of this PoC.

The public `hugegraph snapshot-backup`, `snapshot-restore` and `snapshot-list`
commands are unchanged and still target the single-node RocksDB path.

## Limits

This is a cold-backup prototype, not an online feature. It does not support:

- zero-downtime capture or restore;
- HA, leader failover or multi-host fault injection;
- partial backup of one graph in a shared cluster;
- incremental restore chains, retention or garbage collection policy;
- production auth, audit, performance or cross-version upgrades.

The integration test also needs the local Compose images to be available. It
does not emulate a distributed cluster with a single-node RocksDB server.
