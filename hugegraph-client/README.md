# hugegraph-client

[![License](https://img.shields.io/badge/license-Apache%202-0E78BA.svg)](https://www.apache.org/licenses/LICENSE-2.0.html)
[![Build Status](https://github.com/apache/hugegraph-toolchain/actions/workflows/client-ci.yml/badge.svg)](https://github.com/apache/hugegraph-toolchain/actions/workflows/client-ci.yml)
[![codecov](https://codecov.io/gh/hugegraph/hugegraph-client/branch/master/graph/badge.svg)](https://codecov.io/gh/hugegraph/hugegraph-client)
[![Maven Central](https://img.shields.io/maven-central/v/org.apache.hugegraph/hugegraph-client)](https://mvnrepository.com/artifact/org.apache.hugegraph/hugegraph-client)

hugegraph-client is a Java-written client of [HugeGraph](https://github.com/apache/hugegraph), providing operations of graph, schema, gremlin, variables and traversals etc. All these operations are interpreted and translated into RESTful requests to HugeGraph Server. Besides, hugegraph-client also checks arguments, serializes and deserializes structures and encapsulates server exceptions.

## Features

- Graph Operation, CRUD of vertexes and edges, batch load of vertexes and edges
- Schema Operation, CRUD of vertex label, edge label, index label and property key
- Gremlin Traversal Statements
- RESTful Traversals, shortest path, k-out, k-neighbor, paths and crosspoints etc.
- Variables, CRUD of variables

## JSON lists

`JsonUtil.fromJson2List(json, Element.class)` deserializes a JSON array into a
`List<Element>` using the client's shared Jackson mapper. For example,
`JsonUtil.fromJson2List("[1, 2]", Integer.class)` returns a list of integers.
An empty array returns an empty list, JSON `null` returns Java `null`, and null
array elements are preserved. A null input string throws `IllegalArgumentException`;
malformed JSON, non-array input, or incompatible element values throw
`SerializeException` with the original Jackson exception as the cause.

## Doc

The [client homepage](https://hugegraph.apache.org/docs/quickstart/hugegraph-client/) contains more information about it.

## Licence
The same as HugeGraph, hugegraph-client is also licensed under Apache 2.0 License.

### Copy a graph Schema

`client.graphs().cloneSchema(target, source, nickname)` creates a graph in the
current GraphSpace and copies its Schema on a Server supporting the synchronous
`schema-clone` endpoint (API 0.73 or later). Sources with any edge labels are
currently rejected before target creation. It does not copy graph data or cross GraphSpaces.
Older Servers reject the endpoint. After an error, inspect the target before
retrying because a partially initialized graph may remain.

## Client compatibility tests

Run the HTTP wire tests with JDK 17 and the SDK pinned by
[`client-ci.yml`](../.github/workflows/client-ci.yml). They exercise the public
Client API through a temporary loopback HTTP server.

```sh
mvn -pl hugegraph-client -Dtest=UnitTestSuite test -ntp
```

For the live API and pagination suites, first start the disposable HTTP and HTTPS
Server fixture from the CI workflow. Keep its HTTP port 8080 and set
`HUGEGRAPH_TEST_TRUST_STORE_FILE` to the HTTPS fixture truststore. The suites
modify the default test graph. Run each suite separately against the pinned
candidate and the official Server 1.7.0 where configured.

```sh
mvn -pl hugegraph-client -Dtest=ApiTestSuite test -ntp
mvn -pl hugegraph-client -Dtest=FuncTestSuite test -ntp
```

The wire checks compare decompressed request JSON with
[`batch-wire-contract.json`](src/test/resources/batch-wire-contract.json).
The real-Server pagination test checks exact batch IDs, duplicates, and exhaustion
for cursor and offset queries.

## Optional Client batch benchmark

Use the local runner with Python 3, Bash, and a Maven cache populated with
the pinned SDK and the Client test dependencies. Set `JAVA_HOME` to JDK 17.
Start with a bounded loopback smoke run from the repository root:

```sh
python3 hugegraph-client/benchmarks/run-client-benchmark.py loopback \
    --batch-size 2 --warmup 1 --samples 3
```

Pass `--maven-repo` for a prewarmed cache outside the Maven default. To measure a
real Server, use an archive and its SHA-256 from verified fixture provenance:

```sh
python3 hugegraph-client/benchmarks/run-client-benchmark.py server \
    --archive "$SERVER_ARCHIVE" --archive-sha256 "$VERIFIED_SHA256"
```

Server mode requires `lsof` and unused fixture ports. The runner starts its own
temporary fixture, checks the listeners before writing, and stops the fixture on
exit. Pass `--server-java-home` when the Server needs a different JDK.

Native smoke runs allow at most two vertices per batch, one warmup request
and three recorded requests. Use `--baseline` for a formal measurement.
That mode requires a dedicated Linux cgroup v2 with hard limits of at most
four CPUs and 5 GiB of memory. Run the runner as the initial process in that
cgroup, for example as the entrypoint of a resource-limited Linux container on
a local machine. The runner also checks remaining memory under the cgroup and
its ancestors. Baseline settings are capped at 100 vertices per batch, 100
warmup requests and 500 recorded requests.

Requests run serially. The runner checks host headroom, caps JVM heaps and
run time, and samples process-group memory and available disk. On Linux the
runner checks cgroup v2 memory headroom in both modes. Run one benchmark at
a time on a host with enough reserve.

Each report in `target/client-batch-*.json` contains recorded request latencies,
p50/p95, and throughput based on the wall time of the steady-state loop.
Request latencies time the public batch write call. Steady-state wall time also
includes payload construction and response checks. Warmup, persistent ID
verification, and graph cleanup are outside those measurements. Record the
machine, JDK, SDK, Server version and backend with any baseline. Keep loopback
and live-Server results separate. The runner enables TCP_NODELAY on the JDK 17
loopback fixture so a small response is not dominated by delayed ACKs. The
report records this setting.
