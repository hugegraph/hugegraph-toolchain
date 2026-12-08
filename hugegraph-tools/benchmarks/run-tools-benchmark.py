#!/usr/bin/env python3
#
# Licensed to the Apache Software Foundation (ASF) under one or more
# contributor license agreements. See the NOTICE file distributed with this
# work for additional information regarding copyright ownership.
# The ASF licenses this file to You under the Apache License, Version 2.0
# (the "License"); you may not use this file except in compliance with
# the License. You may obtain a copy of the License at
#
#     http://www.apache.org/licenses/LICENSE-2.0
#
# Unless required by applicable law or agreed to in writing, software
# distributed under the License is distributed on an "AS IS" BASIS,
# WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
# See the License for the specific language governing permissions and
# limitations under the License.

"""Measure the packaged Tools CLI with plain and ZIP backups."""

import argparse
import csv
import hashlib
import json
import os
import platform
import random
import re
import resource
import shutil
import signal
import statistics
import subprocess
import sys
import tempfile
import time
import uuid
from datetime import datetime, timezone
from pathlib import Path
from urllib.parse import urlencode
from zipfile import is_zipfile


sys.path.insert(0, str(Path(__file__).resolve().parents[1] / "src/test/python"))
import tools_cli_roundtrip as roundtrip


MIB = 2 ** 20
MEMORY_RESERVE = 2048 * MIB
DISK_RESERVE = 8192 * MIB
CGROUP_RESERVE = 512 * MIB
CLI_BUDGET = 1024 * MIB
DEFAULT_DISK_GROWTH_MIB = 256
MAX_BASELINE_DISK_GROWTH_MIB = 1024
JAVA_OPTIONS = "-Xms64m -Xmx512m -XX:MaxDirectMemorySize=128m -XX:ActiveProcessorCount=2"
SOURCE = "hugegraph"
VERTEX_LABEL = "bench_person"
EDGE_LABEL = "bench_knows"


def output(*command):
    return subprocess.check_output(command, text=True, timeout=5,
                                   env={**os.environ, "LC_ALL": "C"})


def cgroup(pid):
    for line in Path(f"/proc/{pid}/cgroup").read_text().splitlines():
        if line.startswith("0::"):
            return Path("/sys/fs/cgroup") / line[3:].lstrip("/")
    raise RuntimeError("cannot find a cgroup v2 membership")


def process_stat(pid):
    # Linux comm can contain parentheses and spaces.
    fields = Path(f"/proc/{pid}/stat").read_text().rsplit(")", 1)[1].split()
    return int(fields[1]), int(fields[2]), int(fields[19])


def available_memory():
    if platform.system() == "Linux":
        line = re.search(r"^MemAvailable:\s+(\d+) kB$", Path("/proc/meminfo").read_text(), re.M)
        return int(line[1]) * 1024 if line else 0
    if platform.system() == "Darwin":
        line = re.search(r"System-wide memory free percentage:\s+(\d+)%",
                         output("memory_pressure", "-Q"))
        return int(output("sysctl", "-n", "hw.memsize")) * int(line[1]) // 100 if line else 0
    raise RuntimeError("benchmark supports Linux and macOS")


def owned_server_pids(fixture):
    fixture.assert_owned()
    http_pid, cwd, _started = fixture.identity
    result = subprocess.run(["lsof", "-nP", "-t", "-iTCP:8443", "-sTCP:LISTEN"],
                            check=False, capture_output=True, text=True, timeout=5)
    listeners = set(result.stdout.split())
    if result.returncode == 1 and not listeners and not result.stderr:
        return {int(http_pid)}
    if result.returncode or len(listeners) != 1 or not next(iter(listeners)).isdecimal():
        raise RuntimeError("cannot verify the fixture's HTTPS listener")
    https_pid = next(iter(listeners))
    fields = output("lsof", "-a", "-p", https_pid, "-d", "cwd", "-Fn").splitlines()
    directory = next((Path(line[1:]).resolve() for line in fields if line.startswith("n")), None)
    staging = next(path for path in cwd.parents if path.name.startswith("hugegraph-servers."))
    if (directory != staging / "hugegraph_https" or https_pid == http_pid
            or Path(output("ps", "-o", "comm=", "-p", https_pid).strip()).name != "java"):
        raise RuntimeError("the HTTPS listener does not belong to the HTTP fixture")
    return {int(http_pid), int(https_pid)}


class Budget:

    def __init__(self, paths, fixture, args):
        self.deadline = args.deadline
        self.filesystems = {path.stat().st_dev: path for path in paths}
        self.initial_free = {device: shutil.disk_usage(path).free
                             for device, path in self.filesystems.items()}
        self.disk_growth_limit = args.disk_growth_mib * MIB
        self.peak_disk_growth = 0
        initial_free = min(self.initial_free.values())
        if initial_free < DISK_RESERVE + self.disk_growth_limit:
            raise RuntimeError(f"disk preflight has {initial_free // MIB} MiB free, "
                               f"requires {(DISK_RESERVE + self.disk_growth_limit) // MIB} MiB "
                               "including the 8 GiB reserve")
        if (os.cpu_count() or 1) - os.getloadavg()[0] < 2:
            raise RuntimeError("benchmark requires at least two approximately idle CPUs")
        self.limits = {}
        self.dedicated = None
        self.cpu_quota = None
        if platform.system() == "Linux":
            mount = Path("/sys/fs/cgroup")
            current = cgroup("self")
            if not current.is_dir():
                raise RuntimeError("cannot locate this process's cgroup v2")
            for group in (current, *current.parents):
                if group != mount and mount not in group.parents:
                    break
                limit = group / "memory.max"
                if limit.is_file() and (value := limit.read_text().strip()) != "max":
                    self.limits[group] = int(value)
            if args.baseline:
                self.configure_dedicated(current, fixture)
        elif args.baseline:
            raise RuntimeError("formal runs require a dedicated Linux cgroup v2")
        self.check(preflight=True)

    def configure_dedicated(self, current, fixture):
        quota, period = (current / "cpu.max").read_text().split()
        if (current not in self.limits or self.limits[current] > 5120 * MIB
                or quota == "max" or int(quota) / int(period) > 4):
            raise RuntimeError("formal runs require CPU and memory limits of at most 4 cores and 5 GiB")
        self.cpu_quota = int(quota) / int(period)
        self.dedicated = current
        self.server_pids = owned_server_pids(fixture)
        if any(cgroup(pid) != current for pid in self.server_pids):
            raise RuntimeError("place Tools and the owned Server fixture in one dedicated cgroup")
        self.allowed = {pid: process_stat(pid)[2] for pid in self.server_pids}
        pid = os.getpid()
        while pid > 0:
            parent, _group, started = process_stat(pid)
            self.allowed[pid] = started
            pid = parent

    def check_members(self, child_group):
        if any(path.is_dir() for path in self.dedicated.iterdir()):
            raise RuntimeError("benchmark cgroup must not contain child groups")
        members = {int(pid) for pid in (self.dedicated / "cgroup.procs").read_text().split()}
        if not self.server_pids <= members:
            raise RuntimeError("an owned Server left the benchmark cgroup")
        for pid in members:
            try:
                _parent, group, started = process_stat(pid)
            except FileNotFoundError:
                if pid in self.server_pids:
                    raise RuntimeError("an owned Server stopped during the benchmark") from None
                continue
            if self.allowed.get(pid) == started:
                continue
            if pid not in self.allowed and child_group is not None and group == child_group:
                continue
            raise RuntimeError(f"benchmark cgroup has an unrelated or replaced process (PID {pid})")

    def check(self, preflight=False, child_group=None):
        if time.monotonic() >= self.deadline:
            raise RuntimeError("benchmark's outer deadline expired")
        if self.dedicated is not None:
            self.check_members(child_group)
        extra = CLI_BUDGET if preflight else 0
        if available_memory() < MEMORY_RESERVE + extra:
            raise RuntimeError("insufficient headroom above the 2 GiB host memory reserve")
        for group, limit in self.limits.items():
            if limit - int((group / "memory.current").read_text()) < CGROUP_RESERVE + extra:
                raise RuntimeError("insufficient headroom above the 512 MiB cgroup memory reserve")
        for device, path in self.filesystems.items():
            free = shutil.disk_usage(path).free
            growth = self.initial_free[device] - free
            self.peak_disk_growth = max(self.peak_disk_growth, growth)
            if free < DISK_RESERVE:
                raise RuntimeError(f"filesystem at {path} has {free // MIB} MiB free, below the 8 GiB reserve")
            if growth > self.disk_growth_limit:
                raise RuntimeError(f"filesystem at {path} grew by {growth / MIB:.1f} MiB, "
                                   f"above the {self.disk_growth_limit // MIB} MiB stop limit")
        if child_group is not None:
            processes = (line.split() for line in output("ps", "-axo", "pgid=,rss=").splitlines())
            resident = sum(int(rss) * 1024 for group, rss in processes if int(group) == child_group)
            if resident > CLI_BUDGET:
                raise RuntimeError("CLI process group exceeded its 1 GiB RSS budget")


def cli_environment():
    env = {key: value for key, value in os.environ.items()
           if key not in {"JAVA_TOOL_OPTIONS", "JDK_JAVA_OPTIONS", "_JAVA_OPTIONS", "CLASSPATH"}}
    env.update(JAVA_OPTIONS=JAVA_OPTIONS, JVM_OPTS=JAVA_OPTIONS)
    return env


def launch(command, work, operation, fixture, budget, env):
    def child_limits():
        resource.setrlimit(resource.RLIMIT_FSIZE, (16 * MIB, 16 * MIB))
        resource.setrlimit(resource.RLIMIT_CPU, (60, 60))

    fixture.assert_owned()
    budget.check(preflight=True)
    with (work / f"{operation}.log").open("wb") as log:
        started = time.monotonic()
        process = subprocess.Popen(command, cwd=work, env=env, stdin=subprocess.DEVNULL,
                                   stdout=log, stderr=subprocess.STDOUT, start_new_session=True,
                                   preexec_fn=child_limits)
        try:
            deadline = min(budget.deadline, started + 60)
            next_check = started
            while True:
                waited, status, usage = os.wait4(process.pid, os.WNOHANG)
                if waited:
                    elapsed = time.monotonic() - started
                    process.returncode = os.waitstatus_to_exitcode(status)
                    break
                now = time.monotonic()
                if now >= deadline:
                    raise RuntimeError(f"{operation} timed out")
                if now >= next_check:
                    budget.check(child_group=process.pid)
                    next_check = now + 0.5
                time.sleep(0.025)
        finally:
            try:
                os.killpg(process.pid, signal.SIGKILL)
            except ProcessLookupError:
                pass
            process.wait(timeout=5)
    if process.returncode:
        raise RuntimeError(f"{operation} exited with status {process.returncode}")
    peak_rss = usage.ru_maxrss * (1024 if platform.system() == "Linux" else 1)
    if not 0 < peak_rss <= CLI_BUDGET:
        raise RuntimeError(f"{operation} has invalid or excessive peak RSS")
    budget.check()
    return {"wall_seconds": elapsed, "cli_peak_rss_bytes": peak_rss}


def seed_input(work, count, seed):
    random_values = random.Random(seed)
    vertices = {}
    edges = {}
    with (work / "vertices.csv").open("w", encoding="utf-8", newline="") as vertex_file, \
            (work / "edges.jsonl").open("w", encoding="utf-8") as edge_file:
        writer = csv.writer(vertex_file, lineterminator="\n")
        writer.writerow(("vid", "years"))
        for number in range(count):
            source = f"v{number:06d}"
            target = f"v{(number + 1) % count:06d}"
            vertices[source] = random_values.randint(1, 100000)
            edges[source, target] = (2 * random_values.getrandbits(15) + 1) / 2048
            writer.writerow((source, vertices[source]))
            json.dump({"source": source, "target": target, "score": edges[source, target]},
                      edge_file)
            edge_file.write("\n")

    def input_spec(name, file_format):
        return {"type": "file", "path": str(work / name), "format": file_format,
                "charset": "UTF-8"}

    mapping = {
        "vertices": [{"label": VERTEX_LABEL, "id": "vid",
                      "input": input_spec("vertices.csv", "CSV")}],
        "edges": [{"label": EDGE_LABEL, "source": ["source"], "target": ["target"],
                   "input": input_spec("edges.jsonl", "JSON")}],
    }
    (work / "mapping.json").write_text(json.dumps(mapping), encoding="utf-8")
    (work / "schema.groovy").write_text(
        f' schema.propertyKey("years").asInt().create();\n'
        f' schema.propertyKey("score").asDouble().create();\n'
        f' schema.vertexLabel("{VERTEX_LABEL}").useCustomizeStringId().properties("years").create();\n'
        f' schema.edgeLabel("{EDGE_LABEL}").sourceLabel("{VERTEX_LABEL}").targetLabel("{VERTEX_LABEL}")'
        f'.properties("score").create();\n', encoding="utf-8")
    return vertices, edges


def records(fixture, graph, kind, expected_count, budget):
    page = ""
    pages = set()
    total = 0
    while page is not None:
        budget.check()
        if page in pages or len(pages) > expected_count:
            raise RuntimeError(f"{kind} pagination did not terminate")
        pages.add(page)
        query = urlencode({"page": page, "limit": 128})
        result = fixture.request(f"{fixture.collection}/{graph}/graph/{kind}?{query}")
        page = result.get("page")
        for row in result[kind]:
            total += 1
            if total > expected_count:
                raise RuntimeError(f"{graph} returned too many {kind}")
            yield row


def verify(fixture, graph, vertices, edges, budget):
    fixture.assert_owned()
    for kind, label, prop, data_type, expected in (
            ("vertices", VERTEX_LABEL, "years", int, vertices),
            ("edges", EDGE_LABEL, "score", float, edges)):
        actual = {}
        ids = set()
        for row in records(fixture, graph, kind, len(expected), budget):
            key = row["id"] if kind == "vertices" else (row["outV"], row["inV"])
            value = row["properties"].get(prop)
            if row["label"] != label or set(row["properties"]) != {prop} \
                    or type(value) is not data_type or key in actual or row["id"] in ids:
                raise RuntimeError(f"{graph} has an unexpected, mistyped or repeated {kind} record")
            actual[key] = value
            ids.add(row["id"])
        if actual != expected:
            raise RuntimeError(f"{graph} {kind} did not match the generated input")
    schema = fixture.request(f"{fixture.collection}/{graph}/schema?format=json")
    expected_schema = {
        "propertykeys": [["score", "DOUBLE", "SINGLE"], ["years", "INT", "SINGLE"]],
        "vertexlabels": [[VERTEX_LABEL, "CUSTOMIZE_STRING", ["years"], []]],
        "edgelabels": [[EDGE_LABEL, VERTEX_LABEL, VERTEX_LABEL, "SINGLE", ["score"]]],
        "indexlabels": [],
    }
    actual_schema = {
        kind: sorted([[item[field] for field in fields] for item in schema[kind]])
        for kind, fields in roundtrip.SCHEMA_FIELDS.items()
    }
    if actual_schema != expected_schema:
        raise RuntimeError(f"{graph} schema differs from the synthetic dataset")


def archive_inventory(directory, compressed):
    files = [path for path in directory.rglob("*") if path.is_file()]
    if not files or any(path.is_symlink() or is_zipfile(path) != compressed for path in files):
        raise RuntimeError("backup files do not match the requested archive format")
    size = sum(path.stat().st_size for path in files)
    if not 0 < size <= 64 * MIB:
        raise RuntimeError("backup exceeded its size budget or produced no data")
    inventory = {str(path.relative_to(directory)): sha256(path) for path in files}
    return {"backup_files": len(files), "backup_bytes": size}, inventory


def cleanup(action, *args):
    # REST has its own request timeout. Leave time to clean the owned fixture if
    # the benchmark deadline expires during the request.
    remaining, interval = signal.setitimer(signal.ITIMER_REAL, 0)
    expires = time.monotonic() + remaining
    try:
        action(*args)
    finally:
        remaining = expires - time.monotonic()
        if remaining > 0:
            signal.setitimer(signal.ITIMER_REAL, remaining, interval)


def sample(fixture, distribution, work, compressed, vertices, edges, budget, env):
    graph = f"bench_tools_{uuid.uuid4().hex[:12]}"
    destination = work / "archive"
    backup = launch(roundtrip.tools_command(distribution, SOURCE,
                                            *roundtrip.backup_args(destination, work / "backup-logs",
                                                                   compressed)),
                    work, "backup", fixture, budget, env)
    files, inventory = archive_inventory(destination, compressed)
    budget.check(preflight=True)
    try:
        fixture.create_target(distribution, graph, work)
        budget.check(preflight=True)
        fixture.set_mode(distribution, graph, "RESTORING", work)
        restore = launch(roundtrip.tools_command(distribution, graph,
                                                 *roundtrip.restore_args(destination, work / "restore-logs")),
                         work, "restore", fixture, budget, env)
        budget.check(preflight=True)
        fixture.set_mode(distribution, graph, "NONE", work)
        verify(fixture, graph, vertices, edges, budget)
        if archive_inventory(destination, compressed) != (files, inventory):
            raise RuntimeError("restore changed the source archive inventory")
    finally:
        cleanup(fixture.drop_target_rest, graph)

    budget.check()
    count = len(vertices) + len(edges)
    for result in (backup, restore):
        result["elements_per_second"] = count / result["wall_seconds"]
    return {"vertices": len(vertices), "edges": len(edges), **files, "backup": backup, "restore": restore}


def sha256(path):
    digest = hashlib.sha256()
    with path.open("rb") as source:
        for chunk in iter(lambda: source.read(MIB), b""):
            digest.update(chunk)
    return digest.hexdigest()


def distribution_identity(distribution, component):
    jars = list((distribution / "lib").glob(f"hugegraph-{component}-*.jar"))
    if len(jars) != 1:
        raise RuntimeError(f"expected one HugeGraph {component} JAR in the unpacked distribution")
    return {"name": jars[0].name, "sha256": sha256(jars[0])}


def publish(path, report):
    with tempfile.NamedTemporaryFile(dir=path.parent, mode="w", encoding="utf-8",
                                     prefix=".tools-benchmark-") as temporary:
        json.dump(report, temporary, indent=2)
        temporary.write("\n")
        temporary.flush()
        os.link(temporary.name, path)
    print(f"Tools benchmark report: {path.resolve()}")


def run(args):
    distribution = args.distribution.resolve(strict=True)
    loader = args.loader_distribution.resolve(strict=True)
    loader_launcher = loader / "bin/hugegraph-loader.sh"
    if not (distribution / "bin/hugegraph").is_file() or not loader_launcher.is_file():
        raise RuntimeError("supply the unpacked Tools and Loader distributions")
    if args.output.exists():
        raise RuntimeError("report destination already exists")
    fixture = roundtrip.Fixture(args.fixture_root)
    fixture.check_empty(SOURCE)
    env = cli_environment()
    with tempfile.TemporaryDirectory(prefix="hugegraph-tools-benchmark-") as path:
        work = Path(path)
        budget = Budget((work, distribution, loader, args.fixture_root, args.output.parent),
                        fixture, args)

        def run_setup_command(command, command_work, log):
            launch(command, command_work, log.stem, fixture, budget, env)

        fixture.command_runner = run_setup_command
        identity = {"tools": distribution_identity(distribution, "tools"),
                    "loader": distribution_identity(loader, "loader")}
        vertices, edges = seed_input(work, args.rows, args.seed)
        hashes = {name: sha256(work / name) for name in ("vertices.csv", "edges.jsonl")}
        seed_command = ["bash", str(loader_launcher), "-f", "mapping.json", "-s", "schema.groovy",
                        "-h", "127.0.0.1", "-p", "8080", "--username", "admin", "--password", "pa",
                        "--parser-threads", "1", "--batch-insert-threads", "1", "--batch-size", "128",
                        "--check-vertex", "true", "--print-progress", "false"]
        reports = {}
        try:
            launch(seed_command, work, "seed", fixture, budget, env)
            verify(fixture, SOURCE, vertices, edges, budget)
            for compressed in (False, True):
                mode = "zip" if compressed else "plain"
                samples = []
                for index in range(args.samples + 1):
                    with tempfile.TemporaryDirectory(dir=work, prefix=f"{mode}-{index}-") as sample_dir:
                        samples.append(sample(fixture, distribution, Path(sample_dir), compressed,
                                              vertices, edges, budget, env))
                measured = samples[1:]
                reports[mode] = {
                    "warmup": samples[0],
                    "samples": measured,
                    "median_seconds": {key: statistics.median(item[key]["wall_seconds"]
                                                              for item in measured)
                                       for key in ("backup", "restore")},
                }
            verify(fixture, SOURCE, vertices, edges, budget)
        finally:
            cleanup(fixture.clear_source)
        budget.check()
        java = str(Path(env["JAVA_HOME"]) / "bin/java") if env.get("JAVA_HOME") else "java"
        version = subprocess.run([java, "-version"], env=env, capture_output=True,
                                 check=True, text=True, timeout=5)
        jdk = (version.stderr + version.stdout).splitlines()[0]
        backend = next((line.partition("=")[2].strip() for line in
                        (fixture.identity[1] / "conf/graphs/hugegraph.properties").read_text().splitlines()
                        if line.startswith("backend=")), None)

        publish(args.output, {
            "completed_at_utc": datetime.now(timezone.utc).isoformat(),
            "mode": "baseline" if args.baseline else "smoke",
            "host": {"os": platform.platform(), "architecture": platform.machine(),
                     "logical_cpus": os.cpu_count()},
            "jdk": jdk,
            "distributions": identity,
            "server_versions": fixture.versions,
            "server_backend": backend,
            "tools_jvm_options": JAVA_OPTIONS,
            "limits": {"cgroup_cpu_quota": budget.cpu_quota,
                       "cgroup_memory_bytes": min(budget.limits.values(), default=None),
                       "disk_reserve_bytes": DISK_RESERVE,
                       "disk_growth_limit_bytes": budget.disk_growth_limit,
                       "sampled_peak_disk_growth_bytes": budget.peak_disk_growth,
                       "minimum_initial_disk_free_bytes": min(budget.initial_free.values()),
                       "outer_timeout_seconds": args.timeout},
            "workload": {"seed": args.seed, "input_sha256": hashes, "vertices": len(vertices),
                         "edges": len(edges), "backup_format": "json", "tools_threads": 2,
                         "loader_batch_size": 128},
            "results": reports,
        })


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--distribution", type=Path, required=True, help="unpacked Tools distribution")
    parser.add_argument("--loader-distribution", type=Path, required=True, help="unpacked Loader distribution")
    parser.add_argument("--fixture-root", type=Path, required=True, help="owned disposable Server root")
    parser.add_argument("--output", type=Path, required=True, help="new JSON report path")
    parser.add_argument("--baseline", action="store_true", help="require a dedicated, capped cgroup v2")
    parser.add_argument("--rows", type=int, default=8, help="vertices and edges per sample")
    parser.add_argument("--samples", type=int, default=2, help="measurements per format after one warmup")
    parser.add_argument("--seed", type=int, default=1729)
    parser.add_argument("--disk-growth-mib", type=int, default=DEFAULT_DISK_GROWTH_MIB,
                        help="sampled filesystem growth stop limit (default: 256 MiB)")
    parser.add_argument("--timeout", type=int, default=240, help="outer deadline in seconds")
    args = parser.parse_args()
    if not 2 <= args.rows <= (512 if args.baseline else 16):
        parser.error("--rows must be in [2, 16] for smoke or [2, 512] for a baseline")
    if not 2 <= args.samples <= (5 if args.baseline else 2):
        parser.error("--samples must be 2 for smoke or in [2, 5] for a baseline")
    if not 1 <= args.timeout <= 600:
        parser.error("--timeout must be in [1, 600]")
    max_growth = MAX_BASELINE_DISK_GROWTH_MIB if args.baseline else DEFAULT_DISK_GROWTH_MIB
    if not 1 <= args.disk_growth_mib <= max_growth:
        parser.error(f"--disk-growth-mib must be in [1, {max_growth}] for the selected mode")
    args.deadline = time.monotonic() + args.timeout

    def timed_out(_signal, _frame):
        raise TimeoutError("benchmark's outer deadline expired")

    signal.signal(signal.SIGTERM, lambda _signal, _frame: signal.raise_signal(signal.SIGINT))
    signal.signal(signal.SIGALRM, timed_out)
    signal.setitimer(signal.ITIMER_REAL, args.timeout)
    try:
        run(args)
    except KeyboardInterrupt:
        print("Tools benchmark interrupted", file=sys.stderr)
        return 130
    except (OSError, RuntimeError, ValueError, KeyError, subprocess.SubprocessError) as error:
        print(f"Tools benchmark stopped: {error}", file=sys.stderr)
        return 1
    finally:
        signal.setitimer(signal.ITIMER_REAL, 0)
    return 0


if __name__ == "__main__":
    sys.exit(main())
