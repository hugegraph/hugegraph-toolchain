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
"""Run one bounded Client benchmark on Linux or macOS."""

import argparse
import hashlib
import json
import os
import platform
import re
import shutil
import signal
import socket
import subprocess
import sys
import tempfile
import time
from datetime import datetime, timezone
from pathlib import Path


MIB = 1024 ** 2
GIB = 1024 ** 3
DISK_RESERVE = 8 * GIB
MEMORY_RESERVE = 2 * GIB
FIXTURE_PORTS = (8080, 8443, 8182, 8282, 8091, 8092)
CPU_COUNT = 2
BASELINE_CPU_LIMIT = 4
BASELINE_MEMORY_LIMIT = 5 * GIB
CGROUP_MEMORY_RESERVE = 512 * MIB
SERVER_JVM = "-Xms128m -Xmx768m -XX:MaxDirectMemorySize=256m"
CLIENT_JVM = "-Xms64m -Xmx512m -XX:MaxDirectMemorySize=128m"

# This shell becomes the leader of a new process group before it runs a fixture.
# Maven starts only after the authenticated fixture launcher succeeds and both
# REST listeners are confirmed to belong to the new group.
RUN_GROUP = r"""
set -euo pipefail
ulimit -t "$1"
ulimit -f 524288
if [[ -n "$2" ]]; then
    JAVA_HOME="$3" JAVA_TOOL_OPTIONS="$JAVA_OPTIONS" bash "$4" "$2"
    for port in 8080 8443; do
        listeners=$("$5" -nP -t -a "-iTCP:$port" -sTCP:LISTEN)
        for pid in $listeners; do
            group=$(ps -o pgid= -p "$pid")
            if [[ "${group//[[:space:]]/}" != "$$" ]]; then
                echo "Fixture listener on port $port is outside this benchmark group" >&2
                exit 1
            fi
        done
    done
fi
shift 5
exec "$@"
"""


def bounded_int(maximum):
    def validate(value):
        value = int(value)
        if not 1 <= value <= maximum:
            raise argparse.ArgumentTypeError(f"expected a value between 1 and {maximum}")
        return value
    return validate


def parse_args():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("mode", choices=("loopback", "server"))
    parser.add_argument("--batch-size", type=bounded_int(100), default=2)
    parser.add_argument("--warmup", type=bounded_int(100), default=1)
    parser.add_argument("--samples", type=bounded_int(500), default=3)
    parser.add_argument("--baseline", action="store_true",
                        help="record a baseline inside a CPU- and memory-limited Linux cgroup")
    parser.add_argument("--timeout", type=bounded_int(300), default=180,
                        help="wall-clock seconds including fixture startup and Maven (default: 180)")
    parser.add_argument("--maven-repo", type=Path,
                        help="existing Maven cache for the offline build")
    parser.add_argument("--archive", type=Path,
                        help="trusted Server distribution archive for server mode")
    parser.add_argument("--archive-sha256", help="archive digest from trusted fixture provenance")
    parser.add_argument("--server-java-home", type=Path,
                        help="Server JDK, if different from JAVA_HOME")
    args = parser.parse_args()
    if args.mode == "server":
        if not args.archive or not re.fullmatch(r"[a-fA-F0-9]{64}", args.archive_sha256 or ""):
            parser.error("server requires --archive and --archive-sha256")
    elif args.archive or args.archive_sha256 or args.server_java_home:
        parser.error("archive and Server JDK options apply only to server mode")
    if not args.baseline and (args.batch_size > 2 or args.warmup > 1 or args.samples > 3):
        parser.error("use --baseline with hard limits for workloads above the smoke size")
    return args


def output(*command):
    return subprocess.run(command, text=True, stdout=subprocess.PIPE, check=True,
                          timeout=3, env={**os.environ, "LC_ALL": "C"}).stdout


def available_memory():
    if sys.platform == "linux":
        info = Path("/proc/meminfo").read_text()
        match = re.search(r"^MemAvailable:\s+(\d+) kB$", info, re.MULTILINE)
        if match:
            return int(match[1]) * 1024
    elif sys.platform == "darwin":
        info = output("memory_pressure", "-Q")
        match = re.search(r"System-wide memory free percentage:\s+(\d+)%", info)
        if match:
            return int(output("sysctl", "-n", "hw.memsize")) * int(match[1]) // 100
    raise RuntimeError("cannot measure available memory on this host")


def cgroup_limits(baseline):
    if sys.platform != "linux":
        if baseline:
            raise RuntimeError("run a formal baseline in a resource-limited Linux container or machine")
        return {}, []
    mount = Path("/sys/fs/cgroup")
    membership = next((line[3:] for line in Path("/proc/self/cgroup").read_text().splitlines()
                       if line.startswith("0::")), None)
    if membership is None:
        raise RuntimeError("the Linux benchmark runner requires cgroup v2")
    current = mount / membership.lstrip("/")
    if not current.is_dir():
        raise RuntimeError("cannot locate this process's cgroup v2 limits")
    if baseline:
        processes = set((current / "cgroup.procs").read_text().split())
        if processes != {str(os.getpid())} or any(path.is_dir() for path in current.iterdir()):
            raise RuntimeError("run the benchmark as the only initial process in a dedicated cgroup")

    cpus = []
    memories = []
    for group in (current, *current.parents):
        if group != mount and mount not in group.parents:
            break
        cpu_limit = group / "cpu.max"
        if cpu_limit.is_file():
            quota, period = cpu_limit.read_text().split()
            if quota != "max":
                cpus.append(int(quota) / int(period))
        memory_limit = group / "memory.max"
        if memory_limit.is_file():
            value = memory_limit.read_text().strip()
            if value != "max":
                memories.append((group, int(value)))
    memory_limit = min((limit for _, limit in memories), default=float("inf"))
    if not baseline:
        return {}, memories
    if not cpus or min(cpus) > BASELINE_CPU_LIMIT or memory_limit > BASELINE_MEMORY_LIMIT:
        raise RuntimeError("formal baselines require a hard quota of at most 4 CPUs and 5 GiB RAM")
    return {"cgroup_cpu_quota": min(cpus), "cgroup_memory_limit_bytes": memory_limit}, memories


def guard_cgroup_memory(groups, required):
    for group, limit in groups:
        current = int((group / "memory.current").read_text())
        if limit - current < required:
            raise RuntimeError(f"cgroup memory headroom fell below {required // MIB} MiB")


def free_by_filesystem(paths):
    free = {}
    for path in paths:
        device = path.stat().st_dev
        if device not in free:
            free[device] = shutil.disk_usage(path).free
    return free


def group_rss(group):
    sizes = []
    for row in output("ps", "-axo", "pgid=,rss=,state=").splitlines():
        pgid, rss, state = row.split()
        if int(pgid) == group and not state.startswith("Z"):
            sizes.append(int(rss) * 1024)
    return sizes


def guard_host(paths, initial_free, disk_budget):
    if available_memory() < MEMORY_RESERVE:
        raise RuntimeError("host memory reserve fell below 2 GiB")
    free = free_by_filesystem(paths)
    if min(free.values()) < DISK_RESERVE:
        raise RuntimeError("host disk reserve fell below 8 GiB")
    used = sum(max(0, initial_free[device] - current) for device, current in free.items())
    if used > disk_budget:
        raise RuntimeError(f"filesystem growth exceeded {disk_budget // MIB} MiB")


def stop_group(process):
    try:
        os.killpg(process.pid, signal.SIGTERM)
    except ProcessLookupError:
        process.wait()
        return
    drained = False
    try:
        deadline = time.monotonic() + 3
        while time.monotonic() < deadline:
            process.poll()
            if not group_rss(process.pid):
                drained = True
                break
            time.sleep(0.1)
    finally:
        if not drained:
            try:
                os.killpg(process.pid, signal.SIGKILL)
            except ProcessLookupError:
                pass
        process.wait(timeout=5)
    deadline = time.monotonic() + 3
    while group_rss(process.pid):
        if time.monotonic() >= deadline:
            raise RuntimeError("benchmark group still has active processes after termination")
        time.sleep(0.1)


def supervise(command, root, env, timeout, paths, initial_free, disk_budget, rss_limit, memory_groups):
    process = subprocess.Popen(command, cwd=root, env=env, start_new_session=True)
    deadline = time.monotonic() + timeout
    peak_rss = 0
    try:
        while process.poll() is None:
            if time.monotonic() >= deadline:
                raise RuntimeError(f"wall-clock limit reached ({timeout}s)")
            peak_rss = max(peak_rss, sum(group_rss(process.pid)))
            if peak_rss > rss_limit:
                raise RuntimeError(f"process group RSS exceeded {rss_limit // MIB} MiB")
            guard_host(paths, initial_free, disk_budget)
            guard_cgroup_memory(memory_groups, CGROUP_MEMORY_RESERVE)
            time.sleep(0.5)
        guard_host(paths, initial_free, disk_budget)
        return process.returncode, peak_rss
    finally:
        stop_group(process)
        print(f"Sampled peak process group RSS: {peak_rss // MIB} MiB", file=sys.stderr)


def verified_archive(args):
    path = args.archive.resolve(strict=True)
    if not path.is_file() or path.stat().st_size > GIB:
        raise RuntimeError("Server archive must be a regular file of at most 1 GiB")
    digest = hashlib.sha256()
    with path.open("rb") as stream:
        for chunk in iter(lambda: stream.read(MIB), b""):
            digest.update(chunk)
    if digest.hexdigest() != args.archive_sha256.lower():
        raise RuntimeError("Server archive SHA-256 mismatch")
    print(f"Server archive SHA-256: {digest.hexdigest()}", flush=True)
    return path


def check_fixture_ports():
    for port in FIXTURE_PORTS:
        with socket.socket() as sock:
            sock.setsockopt(socket.SOL_SOCKET, socket.SO_REUSEADDR, 1)
            try:
                sock.bind(("127.0.0.1", port))
            except OSError as error:
                raise RuntimeError(f"fixture port {port} is unavailable") from error


def publish_report(source, destination, args, peak_rss, rss_limit, disk_budget, hard_limits):
    reports = list(source.glob(f"client-batch-{args.mode}-*.json"))
    if len(reports) != 1:
        raise RuntimeError(f"expected one benchmark report, got {len(reports)}")
    report = json.loads(reports[0].read_text(encoding="utf-8"))
    if (not isinstance(report, dict) or report.get("mode") != args.mode
            or report.get("batch_size") != args.batch_size or report.get("samples") != args.samples
            or report.get("warmup_requests") != args.warmup):
        raise RuntimeError("benchmark report does not match the requested settings")
    latencies = report.get("latency_ns")
    if (not isinstance(latencies, list) or len(latencies) != args.samples
            or any(type(sample) is not int or sample <= 0 for sample in latencies)):
        raise RuntimeError("benchmark report has invalid latency samples")
    report["run"] = {
        "completed_at_utc": datetime.now(timezone.utc).isoformat(),
        "os": platform.system(),
        "architecture": platform.machine(),
        "baseline": args.baseline,
        "loopback_tcp_nodelay": args.mode == "loopback",
        "archive_sha256": args.archive_sha256.lower() if args.archive_sha256 else None,
        "sampled_peak_group_rss_bytes": peak_rss,
        "sampled_rss_stop_bytes": rss_limit,
        "sampled_filesystem_growth_stop_bytes": disk_budget,
        "timeout_seconds": args.timeout,
        **hard_limits,
    }
    report_text = json.dumps(report, indent=2) + "\n"
    with tempfile.NamedTemporaryFile(prefix=f".client-batch-{args.mode}-", suffix=".json",
                                     dir=destination, mode="w", encoding="utf-8") as file:
        file.write(report_text)
        file.flush()
        path = destination / Path(file.name).name[1:]
        os.link(file.name, path)
    print(f"Client batch benchmark report: {path}", flush=True)


def run(args, temporary):
    root = Path(__file__).resolve().parents[2]
    is_server = args.mode == "server"
    disk_budget = (4 * GIB) if is_server else (512 * MIB)
    rss_limit = (4 * GIB) if is_server else (1536 * MIB)
    required_cpus = 4 if is_server else 2
    hard_limits, memory_groups = cgroup_limits(args.baseline)
    guard_cgroup_memory(memory_groups, rss_limit + CGROUP_MEMORY_RESERVE)
    if available_memory() < MEMORY_RESERVE + rss_limit:
        raise RuntimeError(f"benchmark requires {(MEMORY_RESERVE + rss_limit) // MIB} MiB available memory")
    cpus = os.cpu_count() or 1
    if cpus - os.getloadavg()[0] < required_cpus:
        raise RuntimeError(f"benchmark requires approximately {required_cpus} idle CPUs")
    paths = [root, temporary]
    maven = shutil.which("mvn")
    if not maven:
        raise RuntimeError("mvn is required on PATH")
    test = "disposableServer" if is_server else "loopback"
    cpu_option = f"-XX:ActiveProcessorCount={CPU_COUNT}"
    client_jvm = f"{CLIENT_JVM} {cpu_option}"
    test_jvm = client_jvm
    if not is_server:
        # The tiny HTTP response otherwise measures delayed ACKs in the JDK fixture.
        test_jvm += " -Dsun.net.httpserver.nodelay=true"
    report_dir = temporary / "reports"
    report_dir.mkdir()
    maven_args = [
        maven, "-B", "-o", "-ntp", "-pl", "hugegraph-client",
        f"-Dtest=ClientBatchBenchmark#{test}",
        f"-DargLine={test_jvm}",
        f"-Dhugegraph.bench.reportDir={report_dir}",
        f"-Dhugegraph.bench.batchSize={args.batch_size}",
        f"-Dhugegraph.bench.warmup={args.warmup}",
        f"-Dhugegraph.bench.samples={args.samples}", "test",
    ]
    if args.maven_repo:
        repo = args.maven_repo.resolve(strict=True)
        if not repo.is_dir():
            raise RuntimeError("Maven cache must be a directory")
        paths.append(repo)
        maven_args.insert(-1, f"-Dmaven.repo.local={repo}")
    initial_free = free_by_filesystem(paths)
    if min(initial_free.values()) < DISK_RESERVE + disk_budget:
        raise RuntimeError(f"benchmark requires {(DISK_RESERVE + disk_budget) // MIB} MiB available disk")

    archive = ""
    server_java = ""
    lsof = ""
    if is_server:
        lsof = shutil.which("lsof")
        if not lsof:
            raise RuntimeError("server mode needs lsof to check listener ownership")
        archive = str(verified_archive(args))
        server_java = str(args.server_java_home or os.environ.get("JAVA_HOME", ""))
        env_java = Path(server_java) / "bin/java"
        if not server_java or not env_java.is_file() or not os.access(env_java, os.X_OK):
            raise RuntimeError("set JAVA_HOME or pass --server-java-home to a Server JDK")
        server_java = str(Path(server_java).resolve())
        check_fixture_ports()
        maven_args.insert(-1, "-Dhugegraph.bench.disposable=true")

    env = os.environ.copy()
    for key in ("GITHUB_ENV", "HUGEGRAPH_TEST_TRUST_STORE_PATH_FILE", "JAVA_TOOL_OPTIONS",
                "JDK_JAVA_OPTIONS", "_JAVA_OPTIONS", "MAVEN_ARGS"):
        env.pop(key, None)
    env.update(RUNNER_TEMP=str(temporary), TMPDIR=str(temporary), MAVEN_OPTS=client_jvm,
               JAVA_OPTIONS=f"{SERVER_JVM} {cpu_option}", SERVICE_READY_TIMEOUT="30")
    fixture = root / "hugegraph-client/assembly/travis/start-hugegraph-servers.sh"
    command = ["bash", "-c", RUN_GROUP, "run-client-benchmark",
               str(args.timeout), archive, server_java, str(fixture), lsof, *maven_args]
    print(f"Limits: {args.timeout}s wall clock, {rss_limit // MIB} MiB sampled group RSS, "
          f"{disk_budget // MIB} MiB sampled filesystem growth", flush=True)
    status, peak_rss = supervise(command, root, env, args.timeout, paths, initial_free, disk_budget,
                                 rss_limit, memory_groups)
    if status == 0:
        publish_report(report_dir, root / "hugegraph-client/target", args, peak_rss, rss_limit,
                       disk_budget, hard_limits)
    elif status < 0:
        raise RuntimeError(f"benchmark command stopped by signal {-status}")
    return status


def interrupted(_signal, _frame):
    raise KeyboardInterrupt


def main():
    args = parse_args()
    signal.signal(signal.SIGTERM, interrupted)
    try:
        with tempfile.TemporaryDirectory(prefix="hugegraph-client-bench-") as directory:
            return run(args, Path(directory))
    except KeyboardInterrupt:
        print("Client benchmark interrupted", file=sys.stderr)
        return 130
    except (OSError, RuntimeError, ValueError, subprocess.SubprocessError) as error:
        print(f"Client benchmark stopped: {error}", file=sys.stderr)
        return 1


if __name__ == "__main__":
    sys.exit(main())
