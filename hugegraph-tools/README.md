# HugeGraph-Tools

HugeGraph-Tools is a customizable command line utility for deploying, managing and backing up/restoring graphs from HugeGraph database.

## Main Functions

- Deploy and clear HugeGraph-Server and HugeGraph-Studio automatically.
- Manage graphs and query with Gremlin from multiple HugeGraph databases easily.
- Backup/restore graph schema and graph data from/to HugeGraph databases conveniently, also support backup periodically

## Backup and migration failures

If a vertex or edge data page still fails after retries, backup fails and `migrate` does not start restoring the target.
Partial backup files and shard diagnostics are retained for inspection; use a new backup directory when retrying.
The backup directory and `--log` directory are independent; the latter defaults to `./logs`.
Initialization clears files ending in `_shards` from the selected log directory. Before retrying, copy those diagnostic
files elsewhere or select a new `--log` directory as well as a new backup directory.
Use `migrate --keep-local-data` to retain the local backup after a successful restore, and verify the target data before
switching applications to it.

## Learn More

The [tools homepage](https://hugegraph.apache.org/docs/quickstart/hugegraph-tools/) contains more information about it. 

## Testing

The `BackupRestoreTest` functional tests clear the `hugegraph` graph. Run them only against a disposable server instance, explicitly selected with `-Dtools.test.disposable=true`. This applies even when `tools.test.url` is set. Without that opt-in, these tests skip before creating a client. Their default backup path uses Hadoop's `file:///` filesystem; `tools.test.hdfs` can select a separate filesystem fixture.

### Packaged CLI round trip

Use JDK 17, Python 3, Bash and `lsof`. Start an empty, disposable Server
on loopback with the [Tools CI](../.github/workflows/tools-ci.yml) fixture
launcher. Set `RUNNER_TEMP` to a new directory before startup. Keep the
Server and the test in the same execution session. Use the official Server
1.7.0 archive or the locked candidate Server.

```sh
mvn -pl hugegraph-client,hugegraph-loader,hugegraph-tools -am -DskipTests \
    -Dmaven.javadoc.skip=true -Dmaven.repo.local="$CANDIDATE_M2" \
    -Dsdk.validation.mode=candidate package -ntp
python3 hugegraph-tools/src/test/python/tools_cli_roundtrip.py \
    --tools hugegraph-tools/apache-hugegraph-tools-1.8.0 \
    --loader hugegraph-loader/apache-hugegraph-loader-1.8.0 \
    --fixture-root "$RUNNER_TEMP"
```

The test imports a CSV and a JSON Lines file through Loader, backs up the
source in both formats, and restores each archive to a separately created
empty graph. It compares Schema definitions and typed data by direct REST
reads. It also restores historical files and checks the real CLI exit code
and resulting partial graph for a malformed edge record.
Tools CI also runs this check when Loader runtime or CLI packaging inputs change.

The test checks the fixture process and empty Schema before the first write.
It drops only the target graphs it created and clears only its verified source
graph. Pass `--work-dir` with a new directory to retain logs and archives.
Stop the temporary Server when done.

#### Historical sample provenance

[`history-1.7.0.json`](src/test/resources/cli_roundtrip/history-1.7.0.json)
stores the original output filenames and bytes of Tools 1.7.0 backups in
plain and ZIP formats. Each file has a SHA-256 digest. The test reconstructs
the original files in a temporary directory and checks their digests before
restore. The source is the official
[Apache HugeGraph Toolchain 1.7.0 binary](https://archive.apache.org/dist/hugegraph/1.7.0/)
with the SHA-512 recorded in the manifest.

To reproduce the sample, use the command above with official Server 1.7.0,
adding `--historical-archive "$TOOLCHAIN_17_ARCHIVE"`,
`--historical-java-home "$JDK11"` and
`--generate-history /path/to/new-history.json`. The test verifies the archive
before unpacking its Tools distribution. ZIP timestamps can differ
between generations. Restore equivalence is checked on Schema and data.

### Optional Tools benchmark

Use the same packaged launchers and a fresh disposable fixture:

```sh
python3 hugegraph-tools/benchmarks/run-tools-benchmark.py \
    --distribution hugegraph-tools/apache-hugegraph-tools-1.8.0 \
    --loader-distribution hugegraph-loader/apache-hugegraph-loader-1.8.0 \
    --fixture-root "$RUNNER_TEMP" --rows 2 --output /path/to/new-report.json
```

The runner seeds the graph before timing. It warms up each format and records
separate backup and restore times, processed counts, archive bytes and CLI
peak RSS. It checks each restored graph before publishing the report. Run
formal measurements with `--baseline` in a dedicated Linux cgroup v2 with
at most four CPUs and 5 GiB of memory. Keep the disposable fixture and runner
in that cgroup. Run one group at a time and keep enough memory and disk reserve.

The runner samples growth on the filesystems holding the fixture, temporary
backup files, distributions and report. It requires 8 GiB free throughout and
defaults to a 256 MiB growth stop limit. A formal run with verified extra disk
headroom can set `--disk-growth-mib` explicitly, up to 1024 MiB. At startup the
available space must cover the reserve and the selected growth limit. The
report records the limit, starting free space and peak sampled growth.

## License

HugeGraph-Tools is licensed under Apache 2.0 License.
