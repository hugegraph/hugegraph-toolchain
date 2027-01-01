# Distributed physical snapshot backup and restore (draft)

> **Status:** Draft RFC for discussion only. This document does not describe an
> implementation that is available today.
>
> Tracking issue: [#277](https://github.com/hugegraph/hugegraph-toolchain/issues/277)  
> Related: [#33](https://github.com/hugegraph/hugegraph-toolchain/issues/33) (Phase 1),
> [#276](https://github.com/hugegraph/hugegraph-toolchain/pull/276) (single-node RocksDB implementation)

## Summary

The single-node RocksDB path in #276 captures one local Server checkpoint and
restores it through the existing `snapshot_create` / `snapshot_resume` API.
HStore graphs are different: a graph is split into multiple partition Raft
groups distributed across Store nodes, while PD owns placement and topology
metadata.

This RFC proposes a graph-level physical backup and restore contract for HStore.
It deliberately does not prescribe a final implementation before the
consistency model and the Server/PD/Store boundary are agreed.

## Current state and gaps

### What exists

- HugeGraph Store already creates RocksDB checkpoints for JRaft snapshots.
  `SnapshotHandler` / `HgSnapshotHandler` own partition-level save/load paths,
  and the RocksDB session has checkpoint/load primitives.
- PD owns the cluster topology, store registration and partition placement.
- The Server talks to Store through the HStore client and uses PD to route
  requests by partition.
- The single-node tools implementation (#276) already provides a versioned,
  content-addressed repository model, verified restore staging and retention.

### What is missing

- There is no graph-level snapshot coordinator spanning Server, PD and Store.
- Store's JRaft snapshot is an internal replication/recovery primitive. It is
  not an externally selectable, exportable restore point with a graph-wide
  manifest.
- The current HStore provider does not expose a complete graph-level public
  snapshot create/resume contract; the Raft-backed provider explicitly rejects
  `resumeSnapshot` with `UnsupportedOperationException`.
- `hugegraph-tools` currently supports only RocksDB graphs and rejects HStore.
- There is no definition of point-in-time consistency across independent
  partition Raft groups.

Capturing every partition independently is not sufficient. Partition A can be
captured at one Raft index while partition B is captured later; a graph-wide
restore would then mix two different logical times.

## Goals

- Create a physical, versioned, restorable snapshot of one HStore graph.
- Define and document the graph-level consistency contract explicitly.
- Include schema, system and graph data for the selected graph.
- Preserve physical deletes and schema state at the selected restore point.
- Reuse the safe repository concepts from the single-node path: complete
  manifests, content hashes, deduplication, retention and staged publication.
- Produce a clear safe result when a node fails, leadership changes or a
  restore is interrupted.
- Keep failure domains and operator actions observable.

## Non-goals

- Whole-cluster backup across all graphs.
- Replacing the existing logical REST backup or non-RocksDB backends.
- Treating a partition-local snapshot as a graph-level backup.
- Solving general PD metadata disaster recovery in this design.
- Changing the single-node RocksDB feature before #276 is settled.

## Consistency model (to be decided)

The first blocking decision is what "point in time" means for a graph spanning
multiple Raft groups.

### Option A: Server/GraphManager write barrier

1. Acquire a graph-scoped barrier shared by all Server instances serving the
   graph.
2. Resolve all partition IDs and their current leaders through PD.
3. Capture a per-partition snapshot/export at the barrier, together with each
   Raft group's term and applied index.
4. Release the barrier after all partition captures are registered.
5. Persist the barrier epoch, PD topology version, partition map, Raft
   group/term/index values and the graph digest in the backup manifest.

Advantages:

- A conventional graph operation cannot straddle the capture point.
- The restore point is explainable to operators and testable deterministically.

Concerns:

- A graph-scoped barrier must cover every Server instance, not a single
  process-local lock.
- Capture must not wait for full data transfer; it should only pause long
  enough to pin the partition snapshot/export handles.
- Barrier timeout, Server crash and PD leader changes need explicit recovery.

### Option B: Versioned/multi-version snapshot

Each partition exposes a snapshot handle at a specified Raft index and keeps it
alive while the coordinator collects it. The coordinator needs a graph-wide
epoch or transaction boundary to correlate the per-partition indexes.

This may allow less write interference, but it depends on how graph writes and
cross-partition visibility are implemented. Without a graph-wide transactional
time, a set of partition indexes alone still does not define a consistent
graph snapshot.

### Option C: Partition-local capture only

This is useful as a development primitive and for recovery tests, but it is
**not an acceptable graph-level backup format** for issue #33 Phase 2. The
toolchain must reject or clearly label such a backup rather than presenting it
as point-in-time consistent.

## Proposed architecture (candidate)

```mermaid
sequenceDiagram
    participant CLI as hugegraph-tools
    participant S as HugeGraph Server
    participant P as PD
    participant S1 as Store leader 1
    participant S2 as Store leader 2

    CLI->>S: create graph snapshot
    S->>P: resolve partitions + topology epoch
    P-->>S: partition map and leaders
    S->>S: acquire graph-scoped write barrier
    par capture
        S->>S1: pin partition snapshot (id, term, index)
        S->>S2: pin partition snapshot (id, term, index)
    end
    S-->>CLI: snapshot token + manifest metadata
    S->>S: release write barrier
    CLI->>S1: stream/export partition checkpoint
    CLI->>S2: stream/export partition checkpoint
    CLI->>CLI: hash, store and publish graph manifest
```

The actual data path is intentionally left open:

- Server may proxy streams from Store to tools, or tools may connect to Store
  through an authenticated store endpoint.
- Export may reuse a RocksDB checkpoint copied to a temporary directory, or a
  streaming snapshot API. It must not expose a mutable live RocksDB directory.
- The graph manifest must describe every partition, its graph ID, PD topology
  epoch, Raft group, term, applied index and per-partition file digest.

## Proposed component responsibilities

### PD

- Return a consistent partition set and placement for a graph, with a topology
  epoch.
- Participate in any graph-scoped snapshot registration or lease if required.
- Prevent partition movement from invalidating an in-flight capture, or make
  the invalidation explicit and retryable.
- Never be the owner of graph data files.

### Store

- Expose partition snapshot export with graph/partition identity, Raft
  term/index, file list, sizes and checksums.
- Keep a captured checkpoint immutable until the coordinator releases it.
- Provide an install/restore operation that verifies the checkpoint, replaces
  only the intended replica, and lets Raft reject stale replicas.
- Report incomplete or conflicting restore state rather than silently
  returning to the old leader.

### Server

- Provide graph-level create/status/list/restore operations.
- Coordinate the barrier and capture across all Servers for that graph.
- Return a stable snapshot token and progress/state information.
- Make timeout and partial-failure outcomes explicit; a timed-out capture may
  still be active on the backend until reconciled.

### hugegraph-tools

- Keep the content-addressed repository and complete manifests.
- Add distributed manifests with partition metadata and a graph digest.
- Never publish a manifest until every partition artifact is durable and
  verified.
- Make restore an explicit staged protocol with resumable status and an
  operator-visible final state.

## Failure model and safety requirements

- **Leader changes during capture:** either pin leadership/checkpoint ownership
  or fail the attempt with a retryable reason. A mixture of terms must not be
  published as a valid graph snapshot.
- **Store node failure:** the coordinator must know which partitions are
  missing and must not publish a partial backup.
- **Barrier failure:** lease/barrier expiration must be safe under duplicate
  Server requests and retries.
- **Restore interruption:** some partitions may be restored while others are
  not. The system must expose this as an in-progress/failed state and define a
  forward-recovery path; it must not claim success early.
- **Topology changes:** partition splits/merges and stale replicas must be
  handled by a topology epoch check.
- **Idempotency:** retries with the same operation ID must not duplicate
  partition snapshots or publish multiple manifests.
- **Internal caches:** as with the 1.8 single-node path, cache invalidation
  after resume must be part of the contract.

## Testing strategy

### Single-host development

A Windows or Linux workstation with enough RAM can run a small Docker/WSL2
cluster for API and manifest development. This is useful for a prototype but
does not prove multi-node failure behavior. Data directories should live on a
Linux filesystem, not on a Windows bind mount.

### Required HA matrix

At least the following topology is needed for meaningful Raft and failover
tests:

- 3 PD nodes;
- 3 Store nodes;
- at least one Server node (two or more Server nodes for barrier/reload tests).

Suggested test cases:

- baseline graph with schema, system and graph data across several partitions;
- create/update/delete operations between two backups;
- schema change and restore of the older schema after the documented reload
  procedure;
- kill/restart one Store node during capture and during restore;
- move a partition leader between capture and restore;
- concurrent graph writes and barrier contention;
- duplicate and timed-out coordinator requests;
- interrupted restore followed by reconciliation;
- retention GC with every retained distributed version independently
  restorable.

True host/network failure, rack awareness and large-data throughput require a
multi-host environment or dedicated CI capacity. A single laptop can cover
functional correctness, not production claims.

## Delivery plan

1. **RFC (this PR):** agree on consistency semantics, ownership and failure
   model.
2. **Store partition export/install APIs:** tests for immutable checkpoint
   capture, verification and replica-safe load.
3. **PD topology/barrier support:** consistent partition enumeration and
   in-flight-capture rules.
4. **Server graph snapshot coordinator:** create/status/restore contract,
   timeout and reconciliation behavior.
5. **Tools integration:** distributed manifests, repository operations,
   incremental reuse, retention and CLI.
6. **Multi-node integration suite:** failure injection, performance and
   operator documentation.

Each step should be a separate reviewable PR. The implementation cannot be
treated as a small extension of the local checkpoint copy path.

## Open questions for maintainers

- Is a Server/GraphManager write barrier acceptable for Phase 2, or is a
  graph-wide multi-version snapshot expected?
- Which component is authoritative for barrier state when multiple Server
  instances form a graphspace?
- Should Store export data directly to object storage, or stream through
  Server/tools?
- What is the intended restore path for HStore: Raft install, offline replica
  replacement, or a new Store maintenance API?
- Is there an existing internal Store snapshot catalog that can be exposed
  without changing the data model?
- Which minimum cluster topology and test environment will the project use for
  distributed integration tests?
