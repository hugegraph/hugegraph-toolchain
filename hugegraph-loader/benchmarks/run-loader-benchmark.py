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

"""Measure CSV vertices and JSON Lines edges through the packaged Loader."""

import argparse
import base64
import csv
import gzip
import hashlib
import http.client
import io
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
from datetime import datetime, timezone
from pathlib import Path
from urllib.parse import urlencode


MIB = 2 ** 20
MEMORY_RESERVE = 2 * 1024 * MIB
DISK_RESERVE = 8 * 1024 * MIB
LOADER_BUDGET = 1024 * MIB
CGROUP_RESERVE = 512 * MIB
MAX_DISK_GROWTH = 512 * MIB
CLEANUP_TIMEOUT = 10
JVM_OPTS = "-Xms64m -Xmx512m -XX:MaxDirectMemorySize=128m -XX:ActiveProcessorCount=2"
HOST = "127.0.0.1"
PORT = 8080
MAX_RESPONSE = 256 * 1024
VERTEX_LABEL = "bench_loader_vertex"
EDGE_LABEL = "bench_loader_edge"
SCHEMA_KEYS = ("propertykeys", "vertexlabels", "edgelabels", "indexlabels")


class LoaderShutdownError(RuntimeError):
    """A Loader process group could still be writing to the fixture."""


def command_output(*args, optional=False):
    result = subprocess.run(args, capture_output=True, text=True,
                            env={**os.environ, "LC_ALL": "C"}, timeout=5)
    if result.returncode and not optional:
        raise RuntimeError(f"{args[0]} exited with status {result.returncode}")
    return result.stdout + result.stderr if result.returncode == 0 else ""


def cgroup_path(pid):
    membership = Path(f"/proc/{pid}/cgroup").read_text().splitlines()
    path = next((line[3:] for line in membership if line.startswith("0::")), None)
    if path is None:
        raise RuntimeError("Linux requires a readable cgroup v2 hierarchy")
    return Path("/sys/fs/cgroup") / path.lstrip("/")


def process_stat(pid):
    text = Path(f"/proc/{pid}/stat").read_text()
    # The command name is parenthesized and can contain spaces and parentheses.
    fields = text.rsplit(")", 1)[1].split()
    return int(fields[1]), int(fields[2]), int(fields[19])


def process_lineage():
    lineage = {}
    pid = os.getpid()
    while pid > 0:
        parent, _, started = process_stat(pid)
        lineage[pid] = started
        pid = parent
    return lineage


class ResourceBudget:

    def __init__(self, baseline, fixture, paths, deadline):
        self.deadline = deadline
        self.filesystems = {path.stat().st_dev: path for path in paths}
        self.initial_free = {key: shutil.disk_usage(path).free
                             for key, path in self.filesystems.items()}
        if min(self.initial_free.values()) < DISK_RESERVE + MAX_DISK_GROWTH:
            raise RuntimeError("reserve another 512 MiB beyond the 8 GiB free disk floor")
        if (os.cpu_count() or 1) - os.getloadavg()[0] < 2:
            raise RuntimeError("benchmark requires at least two approximately idle CPUs")
        self.groups = {}
        self.cpu_limit = None
        self.dedicated = None
        if platform.system() == "Linux":
            mount = Path("/sys/fs/cgroup")
            current = cgroup_path("self")
            if not current.is_dir():
                raise RuntimeError("cannot locate the benchmark's cgroup v2")
            if baseline:
                self.dedicated = current
                self.fixture_pids = {int(pid) for pid in fixture.server_pids()}
                if any(cgroup_path(pid) != current for pid in self.fixture_pids):
                    raise RuntimeError("formal runs require the Loader and fixture in one bounded cgroup")
                self.allowed = process_lineage()
                self.allowed.update({pid: process_stat(pid)[2] for pid in self.fixture_pids})
                quota, period = (current / "cpu.max").read_text().split()
                memory = (current / "memory.max").read_text().strip()
                if (quota == "max" or int(quota) / int(period) > 4
                        or memory == "max" or int(memory) > 5 * 1024 * MIB):
                    raise RuntimeError("formal runs require a dedicated cgroup capped at 4 CPUs and 5 GiB RAM")
            for group in (current, *current.parents):
                if group != mount and mount not in group.parents:
                    break
                memory = group / "memory.max"
                if memory.is_file() and (limit := memory.read_text().strip()) != "max":
                    self.groups[group] = int(limit)
                cpu = group / "cpu.max"
                if cpu.is_file():
                    quota, period = cpu.read_text().split()
                    if quota != "max":
                        value = int(quota) / int(period)
                        self.cpu_limit = min(self.cpu_limit or value, value)
        if baseline and (not self.groups or min(self.groups.values()) > 5 * 1024 * MIB
                         or self.cpu_limit is None or self.cpu_limit > 4):
            raise RuntimeError("formal runs require a Linux cgroup v2 capped at 4 CPUs and 5 GiB RAM")
        self.check(preflight=True)

    def check_dedicated(self, loader_group):
        if any(path.is_dir() for path in self.dedicated.iterdir()):
            raise RuntimeError("the benchmark cgroup must not contain child cgroups")
        members = {int(pid) for pid in (self.dedicated / "cgroup.procs").read_text().split()}
        if not self.fixture_pids.issubset(members):
            raise RuntimeError("a verified Server left the benchmark cgroup")
        for pid in members:
            try:
                _, group, started = process_stat(pid)
            except FileNotFoundError:
                if pid in self.fixture_pids:
                    raise RuntimeError("a verified Server exited during the benchmark") from None
                continue
            if self.allowed.get(pid) == started:
                continue
            if loader_group is not None and group == loader_group and pid not in self.allowed:
                continue
            raise RuntimeError(f"benchmark cgroup has an unrelated process (PID {pid})")

    def check(self, preflight=False, loader_group=None):
        if time.monotonic() >= self.deadline:
            raise RuntimeError("outer benchmark deadline expired")
        if self.dedicated is not None:
            self.check_dedicated(loader_group)
        if platform.system() == "Linux":
            memory = re.search(r"^MemAvailable:\s+(\d+) kB$", Path("/proc/meminfo").read_text(), re.M)
            available = int(memory[1]) * 1024 if memory else 0
        elif platform.system() == "Darwin":
            pressure = command_output("memory_pressure", "-Q")
            percent = re.search(r"System-wide memory free percentage:\s+(\d+)%", pressure)
            available = (int(command_output("sysctl", "-n", "hw.memsize")) * int(percent[1]) // 100
                         if percent else 0)
        else:
            raise RuntimeError("benchmark requires Linux or macOS")
        if available < MEMORY_RESERVE + (LOADER_BUDGET if preflight else 0):
            raise RuntimeError("insufficient headroom above the 2 GiB host memory floor")
        for group, limit in self.groups.items():
            remaining = limit - int((group / "memory.current").read_text())
            if remaining < CGROUP_RESERVE + (LOADER_BUDGET if preflight else 0):
                raise RuntimeError("insufficient headroom above the 512 MiB cgroup memory floor")
        for key, path in self.filesystems.items():
            free = shutil.disk_usage(path).free
            if free < DISK_RESERVE or self.initial_free[key] - free > MAX_DISK_GROWTH:
                raise RuntimeError("crossed the host disk floor or benchmark growth budget")


class Fixture:

    def __init__(self, root):
        self.root = root.resolve(strict=True)
        if not self.root.is_dir() or self.root == self.root.parent or not shutil.which("lsof"):
            raise RuntimeError("a dedicated fixture root and lsof are required")
        self.pid, self.cwd, self.started = self.identity()
        self.versions = self.request("GET", "/versions")["versions"]
        candidates = ("/graphspaces/DEFAULT/graphs/hugegraph", "/graphs/hugegraph")
        for graph in candidates:
            if self.request("GET", f"{graph}/schema?format=json", missing=True) is not None:
                self.graph = graph
                return
        raise RuntimeError("fixture does not expose the default hugegraph graph")

    def identity(self, port=PORT, optional=False):
        listening = command_output("lsof", "-t", "-nP", "-a", f"-iTCP:{port}", "-sTCP:LISTEN",
                                   optional=True)
        pids = set(listening.split())
        if not pids and optional:
            return None
        if len(pids) != 1 or not next(iter(pids)).isdecimal():
            raise RuntimeError(f"expected exactly one listener for fixture port {port}")
        pid = next(iter(pids))
        cwd_fields = command_output("lsof", "-a", "-p", pid, "-d", "cwd", "-Fn").splitlines()
        cwd = next((Path(field[1:]).resolve() for field in cwd_fields if field.startswith("n")), None)
        relative = cwd.relative_to(self.root).parts if cwd is not None and self.root in cwd.parents else ()
        if (len(relative) < 2 or not relative[0].startswith("hugegraph-servers.")
                or not (cwd / "conf/graphs/hugegraph.properties").is_file()):
            raise RuntimeError("listener does not belong to the supplied temporary Server fixture root")
        started = command_output("ps", "-p", pid, "-o", "lstart=").strip()
        executable = command_output("ps", "-p", pid, "-o", "comm=").strip()
        if not started or Path(executable).name != "java":
            raise RuntimeError("fixture listener is not a live Java process")
        return pid, cwd, started

    def server_pids(self):
        self.check_identity()
        https = self.identity(port=8443, optional=True)
        if https is None:
            return (self.pid,)
        pid, cwd, _ = https
        staging = self.root / self.cwd.relative_to(self.root).parts[0]
        if pid == self.pid or cwd != staging / "hugegraph_https":
            raise RuntimeError("fixture HTTPS Server does not belong to the HTTP Server's staging directory")
        return self.pid, pid

    def check_identity(self):
        if self.identity() != (self.pid, self.cwd, self.started):
            raise RuntimeError("fixture listener changed during the benchmark")

    def request(self, method, path, missing=False):
        connection = http.client.HTTPConnection(HOST, PORT, timeout=4)
        auth = base64.b64encode(b"admin:pa").decode("ascii")
        try:
            if method == "DELETE":
                # Check the listener after connecting, before writing on this socket.
                connection.connect()
                self.check_identity()
            connection.request(method, path, headers={"Authorization": f"Basic {auth}"})
            response = connection.getresponse()
            body = response.read(MAX_RESPONSE + 1)
        finally:
            connection.close()
        if response.status == 404 and missing:
            return None
        if response.status not in (200, 202, 204) or len(body) > MAX_RESPONSE:
            raise RuntimeError(f"fixture {method} returned status {response.status} or oversized data")
        if method != "GET" or not body:
            return {}
        if response.getheader("Content-Encoding", "").lower() == "gzip":
            with gzip.GzipFile(fileobj=io.BytesIO(body)) as decoded:
                body = decoded.read(MAX_RESPONSE + 1)
            if len(body) > MAX_RESPONSE:
                raise RuntimeError("fixture returned oversized decompressed data")
        return json.loads(body)

    def check_empty(self):
        self.check_identity()
        schema = self.request("GET", f"{self.graph}/schema?format=json")
        if any(schema.get(key) != [] for key in SCHEMA_KEYS):
            raise RuntimeError("benchmark requires an empty fixture schema")
        for kind in ("vertices", "edges"):
            rows = self.request("GET", f"{self.graph}/graph/{kind}?limit=1")[kind]
            if rows:
                raise RuntimeError("benchmark requires an empty fixture graph")

    def clear(self):
        def timed_out(_signal, _frame):
            raise TimeoutError("fixture cleanup deadline expired")

        previous_handler = signal.signal(signal.SIGALRM, timed_out)
        signal.setitimer(signal.ITIMER_REAL, CLEANUP_TIMEOUT)
        try:
            query = urlencode({"confirm_message": "I'm sure to delete all data"})
            self.request("DELETE", f"{self.graph}/clear?{query}")
            self.check_empty()
        except (KeyboardInterrupt, OSError, RuntimeError, ValueError, KeyError,
                subprocess.SubprocessError) as error:
            raise RuntimeError("fixture cleanup could not be verified. Stop and restart the owned "
                               f"Server before retrying: {error}") from error
        finally:
            signal.setitimer(signal.ITIMER_REAL, 0)
            signal.signal(signal.SIGALRM, previous_handler)

    def rows(self, kind, expected_count, budget):
        page = ""
        pages = set()
        count = 0
        while page is not None:
            budget.check()
            if page in pages or len(pages) > expected_count + 1:
                raise RuntimeError(f"non-terminating {kind} cursor")
            pages.add(page)
            query = urlencode({"page": page, "limit": 128})
            result = self.request("GET", f"{self.graph}/graph/{kind}?{query}")
            page = result.get("page")
            for row in result[kind]:
                count += 1
                if count > expected_count:
                    raise RuntimeError(f"fixture returned too many {kind}")
                yield row


def make_dataset(directory, count, seed):
    random_values = random.Random(seed)
    vertices = {}
    edges = {}
    vertex_path = directory / "vertices.csv"
    edge_path = directory / "edges.jsonl"
    with vertex_path.open("w", newline="", encoding="utf-8") as vertex_file, \
            edge_path.open("w", encoding="utf-8") as edge_file:
        writer = csv.writer(vertex_file, lineterminator="\n")
        writer.writerow(("vid", "value"))
        for index in range(count):
            source = f"v{index:06d}"
            target = f"v{(index + 1) % count:06d}"
            vertices[source] = random_values.randint(1, 100000)
            edges[(source, target)] = random_values.getrandbits(24) / 2 ** 20
            writer.writerow((source, vertices[source]))
            json.dump({"source": source, "target": target, "weight": edges[(source, target)]},
                      edge_file)
            edge_file.write("\n")
    return vertices, edges


def sha256(path):
    digest = hashlib.sha256()
    with path.open("rb") as source:
        for chunk in iter(lambda: source.read(MIB), b""):
            digest.update(chunk)
    return digest.hexdigest()


def write_config(directory, data):
    def input_object(name, file_format):
        return {"type": "file", "path": str(data / name),
                "format": file_format, "charset": "UTF-8"}

    mapping = {
        "vertices": [{"label": VERTEX_LABEL, "id": "vid",
                      "input": input_object("vertices.csv", "CSV")}],
        "edges": [{"label": EDGE_LABEL, "source": ["source"], "target": ["target"],
                   "input": input_object("edges.jsonl", "JSON")}],
    }
    (directory / "mapping.json").write_text(json.dumps(mapping), encoding="utf-8")
    schema = f"""schema.propertyKey("value").asInt().create();
schema.propertyKey("weight").asDouble().create();
schema.vertexLabel("{VERTEX_LABEL}").useCustomizeStringId().properties("value").create();
schema.edgeLabel("{EDGE_LABEL}").sourceLabel("{VERTEX_LABEL}").targetLabel("{VERTEX_LABEL}")
      .properties("weight").create();
"""
    (directory / "schema.groovy").write_text(schema, encoding="utf-8")


def verify_graph(fixture, vertices, edges, budget):
    fixture.check_identity()
    seen = set()
    for row in fixture.rows("vertices", len(vertices), budget):
        identity = row["id"]
        value = row["properties"]["value"]
        if row["label"] != VERTEX_LABEL or identity in seen or type(value) is not int \
                or vertices.get(identity) != value:
            raise RuntimeError(f"unexpected, mistyped or repeated vertex {identity!r}")
        seen.add(identity)
    if seen != vertices.keys():
        raise RuntimeError("fixture returned fewer vertices than expected")
    seen = set()
    for row in fixture.rows("edges", len(edges), budget):
        endpoints = (row["outV"], row["inV"])
        weight = row["properties"]["weight"]
        if row["label"] != EDGE_LABEL or endpoints in seen or type(weight) is not float \
                or edges.get(endpoints) != weight:
            raise RuntimeError(f"unexpected, mistyped or repeated edge at {endpoints!r}")
        seen.add(endpoints)
    if seen != edges.keys():
        raise RuntimeError("fixture returned fewer edges than expected")


def stop_loader(process):
    try:
        os.killpg(process.pid, signal.SIGKILL)
    except ProcessLookupError:
        pass
    process.wait(timeout=5)
    rows = command_output("ps", "-axo", "pgid=,stat=").splitlines()
    if any(int(group) == process.pid and not status.startswith("Z")
           for group, status in (row.split() for row in rows)):
        raise RuntimeError("a Loader process is still running")


def guard_loader_rss(group):
    rows = command_output("ps", "-axo", "pgid=,rss=").splitlines()
    rss = sum(int(size) * 1024 for process_group, size in (row.split() for row in rows)
              if int(process_group) == group)
    if rss > LOADER_BUDGET:
        raise RuntimeError("the Loader process group exceeded its 1 GiB RSS budget")


def measure_loader(launcher, directory, args, budget, env):
    def child_limits():
        resource.setrlimit(resource.RLIMIT_FSIZE, (16 * MIB, 16 * MIB))
        resource.setrlimit(resource.RLIMIT_CPU, (args.timeout, args.timeout))

    command = ["bash", str(launcher), "-f", "mapping.json", "-s", "schema.groovy",
               "-h", HOST, "-p", str(PORT), "--username", "admin", "--password", "pa",
               "--parser-threads", "1", "--batch-insert-threads", "1", "--single-insert-threads", "1",
               "--batch-size", str(args.batch_size), "--check-vertex", "true",
               "--timeout", "10", "--print-progress", "false"]
    budget.check()
    started = time.monotonic()
    with (directory / "loader.log").open("wb") as log:
        process = None
        failure = None
        try:
            process = subprocess.Popen(command, cwd=directory, env=env, stdout=log,
                                       stderr=subprocess.STDOUT, start_new_session=True,
                                       preexec_fn=child_limits)
            next_check = started
            while True:
                waited, status, usage = os.wait4(process.pid, os.WNOHANG)
                if waited:
                    process.returncode = os.waitstatus_to_exitcode(status)
                    elapsed = time.monotonic() - started
                    break
                now = time.monotonic()
                if now >= budget.deadline:
                    raise RuntimeError("outer benchmark deadline expired")
                if now >= next_check:
                    budget.check(loader_group=process.pid)
                    guard_loader_rss(process.pid)
                    next_check = now + 0.5
                time.sleep(0.05)
        except BaseException as error:
            failure = error
            if process is None and isinstance(error, KeyboardInterrupt):
                raise LoaderShutdownError("Loader launch was interrupted before its process group "
                                          "could be verified. Stop any owned Loader processes and "
                                          "restart the owned Server before retrying.") from error
            raise
        finally:
            if process is not None:
                try:
                    stop_loader(process)
                except (KeyboardInterrupt, OSError, RuntimeError, subprocess.SubprocessError) as error:
                    message = ("Loader shutdown could not be verified. Check for remaining owned "
                               f"Loader processes in group {process.pid} and restart the owned "
                               f"Server before retrying: {error}")
                    if failure is not None:
                        raise LoaderShutdownError(f"{failure}\n{message}") from failure
                    raise LoaderShutdownError(message) from error
    if process.returncode != 0:
        raise RuntimeError(f"Loader exited with status {process.returncode}")
    peak_rss = usage.ru_maxrss * (1024 if platform.system() == "Linux" else 1)
    if not 0 < peak_rss <= LOADER_BUDGET:
        raise RuntimeError("the Loader peak RSS is invalid or exceeded its 1 GiB budget")
    return elapsed, peak_rss


def run(args):
    distribution = args.distribution.resolve(strict=True)
    launcher = distribution / "bin" / "hugegraph-loader.sh"
    jars = list((distribution / "lib").glob("hugegraph-loader-*.jar"))
    if not launcher.is_file() or len(jars) != 1:
        raise RuntimeError("--distribution must name the unpacked Loader release")
    if args.output.exists():
        raise RuntimeError("report destination already exists")
    fixture = Fixture(args.fixture_root)
    fixture.check_empty()
    deadline = time.monotonic() + args.timeout
    measured = []
    warmup = None
    env = {key: value for key, value in os.environ.items()
           if key not in {"JAVA_TOOL_OPTIONS", "JDK_JAVA_OPTIONS", "_JAVA_OPTIONS", "CLASSPATH"}}
    env["JVM_OPTS"] = JVM_OPTS
    java = Path(env["JAVA_HOME"]) / "bin/java" if env.get("JAVA_HOME") else "java"
    with tempfile.TemporaryDirectory(prefix="hugegraph-loader-benchmark-") as temporary:
        work = Path(temporary)
        budget = ResourceBudget(args.baseline, fixture, (work, distribution, fixture.cwd), deadline)
        vertices, edges = make_dataset(work, args.rows, args.seed)
        input_digests = {name: sha256(work / name) for name in ("vertices.csv", "edges.jsonl")}
        distribution_digest = sha256(jars[0])
        jdk = subprocess.run([java, "-version"], env=env, check=True, capture_output=True,
                             text=True, timeout=5).stderr.splitlines()[0]
        for index in range(args.samples + 1):
            directory = work / f"run-{index}"
            directory.mkdir()
            write_config(directory, work)
            fixture.check_empty()
            failure = None
            try:
                elapsed, peak_rss = measure_loader(launcher, directory, args, budget, env)
                verify_graph(fixture, vertices, edges, budget)
            except BaseException as error:
                failure = error
                raise
            finally:
                if not isinstance(failure, LoaderShutdownError):
                    try:
                        fixture.clear()
                    except RuntimeError as cleanup_error:
                        if failure is None:
                            raise
                        print(cleanup_error, file=sys.stderr)
            budget.check()
            sample = {"wall_seconds": elapsed, "loader_peak_rss_bytes": peak_rss,
                      "vertices": len(vertices), "edges": len(edges),
                      "elements_per_second": (len(vertices) + len(edges)) / elapsed}
            if index == 0:
                warmup = sample
            else:
                measured.append(sample)

    rates = [sample["elements_per_second"] for sample in measured]
    memory_limit = min(budget.groups.values(), default=None)
    backend_file = fixture.cwd / "conf/graphs/hugegraph.properties"
    backend = next((line.partition("=")[2].strip() for line in backend_file.read_text().splitlines()
                    if line.startswith("backend=")), None)
    report = {
        "completed_at_utc": datetime.now(timezone.utc).isoformat(),
        "mode": "baseline" if args.baseline else "smoke",
        "host": {"os": platform.platform(), "architecture": platform.machine(),
                 "logical_cpus": os.cpu_count()},
        "loader_jar_sha256": distribution_digest,
        "jdk": jdk,
        "loader_jvm_options": JVM_OPTS,
        "server_versions": fixture.versions,
        "server_backend": backend,
        "limits": {"cgroup_cpu_quota": budget.cpu_limit, "cgroup_memory_bytes": memory_limit,
                   "outer_timeout_seconds": args.timeout},
        "workload": {"seed": args.seed, "input_sha256": input_digests, "batch_size": args.batch_size,
                     "parser_threads": 1, "batch_insert_threads": 1, "vertices": args.rows,
                     "edges": args.rows, "input_compression": "none", "http_batch_encoding": "gzip",
                     "write_target": "HTTP loopback"},
        "warmup": warmup,
        "samples": measured,
        "summary": {"median_elements_per_second": statistics.median(rates),
                    "min_elements_per_second": min(rates), "max_elements_per_second": max(rates)},
    }
    with tempfile.NamedTemporaryFile(dir=args.output.parent, prefix=".loader-benchmark-",
                                     mode="w", encoding="utf-8") as output:
        json.dump(report, output, indent=2)
        output.write("\n")
        output.flush()
        os.link(output.name, args.output)
    print(f"Loader benchmark report: {args.output.resolve()}")


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--distribution", type=Path, required=True, help="unpacked Loader release")
    parser.add_argument("--fixture-root", type=Path, required=True, help="owned temporary Server fixture root")
    parser.add_argument("--output", type=Path, required=True, help="new JSON report path")
    parser.add_argument("--baseline", action="store_true", help="require a capped Linux cgroup v2")
    parser.add_argument("--rows", type=int, default=64, help="count per element type")
    parser.add_argument("--samples", type=int, default=2, help="measurements after one warmup")
    parser.add_argument("--seed", type=int, default=1729)
    parser.add_argument("--batch-size", type=int, default=128)
    parser.add_argument("--timeout", type=int, default=180, help="outer deadline in seconds")
    args = parser.parse_args()
    if not 2 <= args.rows <= (20000 if args.baseline else 64):
        parser.error("--rows must be in [2, 64] for smoke or [2, 20000] for a baseline")
    if not 2 <= args.samples <= (5 if args.baseline else 2):
        parser.error("--samples must be 2 for smoke or in [2, 5] for a baseline")
    if not 1 <= args.batch_size <= 500 or not 1 <= args.timeout <= 600:
        parser.error("--batch-size must be in [1, 500] and --timeout in [1, 600]")
    signal.signal(signal.SIGTERM, lambda _signal, _frame: signal.raise_signal(signal.SIGINT))
    try:
        run(args)
    except KeyboardInterrupt:
        print("Loader benchmark interrupted", file=sys.stderr)
        return 130
    except (OSError, RuntimeError, ValueError, KeyError, subprocess.SubprocessError) as error:
        print(f"Loader benchmark stopped: {error}", file=sys.stderr)
        return 1
    return 0


if __name__ == "__main__":
    sys.exit(main())
