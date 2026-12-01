#!/usr/bin/env python3
# Licensed to the Apache Software Foundation (ASF) under one or more
# contributor license agreements. See the NOTICE file distributed with
# this work for additional information regarding copyright ownership.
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

import argparse
import base64
import gzip
import hashlib
import http.client
import json
import os
import shutil
import signal
import subprocess
import tempfile
import threading
from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer
from pathlib import Path
from urllib.parse import urlencode, urlsplit
from zlib import crc32


HOST = "127.0.0.1"
PORT = 8080
AUTH = "Basic " + base64.b64encode(b"admin:pa").decode("ascii")
DATA = Path(__file__).resolve().parents[1] / "resources" / "cli_recovery"
HOP_HEADERS = {"connection", "transfer-encoding", "content-length", "host", "keep-alive"}


def equal(expected, actual, context):
    if json.dumps(expected, sort_keys=True) != json.dumps(actual, sort_keys=True):
        raise AssertionError(f"{context}: expected {expected!r}, got {actual!r}")


def listener(fixture_root):
    pids = subprocess.check_output(
        ["lsof", "-nP", "-t", "-iTCP:8080", "-sTCP:LISTEN"], text=True, timeout=5
    ).split()
    if len(set(pids)) != 1:
        raise RuntimeError("expected exactly one Server process listening on port 8080")
    cwd = subprocess.check_output(
        ["lsof", "-a", "-p", pids[0], "-d", "cwd", "-Fn"], text=True, timeout=5
    )
    directory = Path(next(line[1:] for line in cwd.splitlines() if line.startswith("n"))).resolve()
    fixture = next((parent for parent in directory.parents
                    if parent.name.startswith("hugegraph-servers.")), None)
    executable = subprocess.check_output(["ps", "-o", "comm=", "-p", pids[0]], text=True, timeout=5)
    if (fixture is None or fixture.parent != fixture_root or Path(executable.strip()).name != "java"
            or not (directory / "conf/rest-server.properties").is_file()):
        raise RuntimeError("port 8080 does not belong to the supplied disposable fixture")
    started = subprocess.check_output(["ps", "-o", "lstart=", "-p", pids[0]], text=True, timeout=5)
    return pids[0], directory, started


def rest(path, method="GET"):
    conn = http.client.HTTPConnection(HOST, PORT, timeout=10)
    try:
        conn.request(method, path, headers={"Authorization": AUTH})
        response = conn.getresponse()
        body = response.read()
        if response.getheader("Content-Encoding") == "gzip":
            body = gzip.decompress(body)
        if not 200 <= response.status < 300:
            raise RuntimeError(f"{method} {path} returned {response.status}: {body[:400]!r}")
        return json.loads(body) if body else None
    finally:
        conn.close()


class BatchObserver(BaseHTTPRequestHandler):
    timeout = 15

    def log_message(self, *_args):
        return

    def read_body(self):
        if self.headers.get("Transfer-Encoding") != "chunked":
            length = int(self.headers.get("Content-Length", "0"))
            if not 0 <= length <= 64 * 1024:
                raise ValueError("unexpected Loader test request size")
            return self.rfile.read(length)
        body = bytearray()
        while True:
            size = int(self.rfile.readline(128).split(b";", 1)[0].strip(), 16)
            if size == 0:
                if self.rfile.readline(128) != b"\r\n":
                    raise ValueError("unexpected chunk trailer")
                return bytes(body)
            if not 0 < size <= 64 * 1024 - len(body):
                raise ValueError("unexpected Loader test chunk size")
            body.extend(self.rfile.read(size))
            if self.rfile.read(2) != b"\r\n":
                raise ValueError("invalid chunk boundary")

    def forward(self):
        body = self.read_body()
        path = urlsplit(self.path).path
        if self.command == "POST" and path.endswith(("/graph/vertices/batch", "/graph/edges/batch")):
            data = gzip.decompress(body) if self.headers.get("Content-Encoding") == "gzip" else body
            for item in json.loads(data):
                if path.endswith("/graph/vertices/batch"):
                    self.server.writes.append(["vertex", item["id"]])
                else:
                    self.server.writes.append(["edge", item["outV"], item["inV"]])
        elif self.command != "GET":
            element = path.partition("/graph/")[2].split("/", 1)[0]
            if element in {"vertices", "edges"}:
                self.server.writes.append(["unexpected write", self.command, path])

        headers = {key: value for key, value in self.headers.items() if key.lower() not in HOP_HEADERS}
        conn = http.client.HTTPConnection(HOST, PORT, timeout=15)
        try:
            conn.request(self.command, self.path, body=body or None, headers=headers)
            response = conn.getresponse()
            payload = response.read()
            self.send_response(response.status)
            for key, value in response.getheaders():
                if key.lower() not in HOP_HEADERS:
                    self.send_header(key, value)
            self.send_header("Content-Length", str(len(payload)))
            self.end_headers()
            self.wfile.write(payload)
        finally:
            conn.close()

    do_GET = do_POST = do_PUT = do_DELETE = forward


def run_loader(stage, distribution, work, port, options):
    command = [
        "bash", str(distribution / "bin/hugegraph-loader.sh"),
        "-f", str(work / "struct.json"), "-g", "hugegraph", "-h", HOST,
        "-p", str(port), "--username", "admin", "--password", "pa",
        "--batch-size", "1", "--parser-threads", "1", "--batch-insert-threads", "1",
        "--check-vertex", "true", "--max-parse-errors", "1",
        "--batch-failure-fallback", "false", "--retry-times", "1", "--print-progress", "false",
        *options,
    ]
    log = work / f"{stage}.log"
    env = {key: value for key, value in os.environ.items()
           if key not in {"JAVA_TOOL_OPTIONS", "_JAVA_OPTIONS", "JDK_JAVA_OPTIONS", "CLASSPATH"}}
    env["JVM_OPTS"] = "-Xms64m -Xmx384m -XX:ActiveProcessorCount=2"
    with log.open("wb") as output:
        with subprocess.Popen(command, cwd=work, env=env, stdout=output,
                              stderr=subprocess.STDOUT, start_new_session=True) as proc:
            try:
                code = proc.wait(timeout=60)
            except BaseException as error:
                try:
                    os.killpg(proc.pid, signal.SIGKILL)
                except ProcessLookupError:
                    pass
                proc.wait(timeout=5)
                if isinstance(error, subprocess.TimeoutExpired):
                    raise RuntimeError(f"{stage}: Loader launcher timed out") from error
                raise
    return code, log.read_text(errors="replace")[-6500:]


def graph_records(path):
    vertices = rest(path + "/vertices?limit=20")["vertices"]
    edges = rest(path + "/edges?limit=20")["edges"]
    return (
        sorted([[item["id"], item["label"], item["properties"]] for item in vertices]),
        sorted([[item["outV"], item["inV"], item["label"], item["properties"]] for item in edges]),
    )


def progress(work, stage, totals, offsets, edge_offset=None, source="people"):
    files = sorted((work / "struct").glob("load-progress*"))
    if not files:
        raise AssertionError(f"{stage}: no persisted Loader progress")
    document = json.loads(files[-1].read_bytes())
    equal(list(totals), [document["vertex_progress"], document["edge_progress"]], stage + " totals")
    inputs = document["input_progress"]
    equal(["edges", "people"] if edge_offset is not None else ["people"],
          sorted(inputs), stage + " progress inputs")
    people = inputs["people"]
    equal("FILE", people["type"], stage + " source type")
    actual = {}
    for status in ("loaded_items", "loading_items"):
        for item in people[status].values():
            name = item["name"]
            path = work / source / name
            equal(path.stat().st_mtime_ns // 1_000_000, item["last_modified"],
                  f"{stage} {name} file mtime")
            equal(str(crc32(path.read_bytes())), item["checksum"], f"{stage} {name} file CRC32")
            if name in actual:
                raise AssertionError(f"{stage}: duplicate progress for {name}")
            actual[name] = [status, item["offset"]]
    equal(offsets, actual, stage + " confirmed file offsets")
    if edge_offset is not None:
        edge = inputs["edges"]
        equal({}, edge["loading_items"], stage + " pending edge files")
        equal([["edges.jsonl", edge_offset]],
              [[item["name"], item["offset"]] for item in edge["loaded_items"].values()],
              stage + " confirmed edge offset")
    return {item["name"]: (item["last_modified"], item["checksum"])
            for status in ("loaded_items", "loading_items") for item in people[status].values()}


def verify_recovery(distribution, fixture_root, work):
    identity = listener(fixture_root)
    version = rest("/versions")["versions"]["core"]
    scoped = tuple(map(int, version.split(".")[:2])) >= (1, 8)
    collection = ("/graphspaces/DEFAULT" if scoped else "") + "/graphs"
    graph = collection + "/hugegraph"
    path = graph + "/graph"
    equal(([], []), graph_records(path), "disposable graph before test")
    schema = rest(graph + "/schema?format=json")
    empty_schema = {name: [] for name in ("propertykeys", "vertexlabels", "edgelabels", "indexlabels")}
    equal(empty_schema, {name: schema[name] for name in empty_schema}, "disposable schema before test")

    shutil.copytree(DATA, work, dirs_exist_ok=True)
    mapping = work / "struct.json"
    config = json.loads(mapping.read_bytes())
    for item in config["structs"]:
        suffix = item["input"]["path"].removeprefix("${fixture}/")
        item["input"]["path"] = str(work / suffix)
    mapping.write_text(json.dumps(config))
    original = {file.name: (file.stat().st_mtime_ns, hashlib.sha256(file.read_bytes()).hexdigest())
                for file in [*(work / "people").glob("*.csv"), work / "edges.jsonl"]}
    expected_vertices = [["a", "cli_person", {"age": 20}], ["b", "cli_person", {"age": 21}]]
    expected_edge = ["b", "c", "cli_knows", {"weight": 1.25}]

    with ThreadingHTTPServer((HOST, 0), BatchObserver) as observer:
        observer.writes = []
        thread = threading.Thread(target=observer.serve_forever, daemon=True)
        thread.start()

        def stage(name, options, exit_code, writes, vertices, edges):
            if listener(fixture_root) != identity:
                raise RuntimeError("disposable Server identity changed")
            observer.writes.clear()
            code, diagnostic = run_loader(name, distribution, work, observer.server_port, options)
            equal(exit_code, code, name + " exit code\n" + diagnostic)
            equal((vertices, edges), graph_records(path), name + " actual persisted graph")
            equal(sorted(writes), sorted(observer.writes), name + " attempted REST writes")

        try:
            stage("failed", ["-s", str(work / "schema.groovy")], 1,
                  [["vertex", "a"], ["vertex", "b"]], expected_vertices, [])
            initial = progress(work, "failure", (2, 0), {
                "01-complete.csv": ["loaded_items", 2],
                "02-partial.csv": ["loading_items", 3],
            })
            bad_file = work / "struct/failure-data/people.error"
            header = bad_file.with_suffix(".header")
            failure_bytes = bad_file.read_bytes()
            header_bytes = header.read_bytes()
            original_failure = failure_bytes.decode("utf-8").splitlines()
            equal(2, len(original_failure), "failed-row diagnostics and data")
            equal("repair,bad", original_failure[1], "record written to failure-data")
            equal(["id", "age"], json.loads(header_bytes), "failed-row header")

            expected_vertices.append(["c", "cli_person", {"age": 22}])
            stage("resumed", ["--incremental-mode", "true"], 0,
                  [["vertex", "c"], ["edge", "b", "c"]], expected_vertices, [expected_edge])
            resumed = progress(work, "resume", (1, 1), {
                "01-complete.csv": ["loaded_items", 2],
                "02-partial.csv": ["loaded_items", 4],
            }, edge_offset=1)
            equal(initial, resumed, "file identities at the checkpoint and after resume")

            if bad_file.read_bytes() != failure_bytes or header.read_bytes() != header_bytes:
                raise AssertionError("resume modified the pending failure record or its header")
            bad_file.write_text(original_failure[0] + "\nrepair,23\n")
            expected_vertices.append(["repair", "cli_person", {"age": 23}])
            stage("replayed", ["--failure-mode", "true"], 0,
                  [["vertex", "repair"]], expected_vertices, [expected_edge])
            progress(work, "replay", (1, 0), {"people.error": ["loaded_items", 2]},
                     source="struct/failure-data")
            equal(original, {file.name: (file.stat().st_mtime_ns, hashlib.sha256(file.read_bytes()).hexdigest())
                             for file in [*(work / "people").glob("*.csv"), work / "edges.jsonl"]},
                  "source files unchanged")
            print(f"Loader CLI failure, resume and replay verified on HugeGraph {version}")
        finally:
            observer.shutdown()
            thread.join(timeout=5)
            if listener(fixture_root) == identity:
                query = urlencode({"confirm_message": "I'm sure to delete all data"})
                rest(graph + "/clear?" + query, "DELETE")
            else:
                raise RuntimeError("disposable Server identity changed before cleanup")


def main():
    parser = argparse.ArgumentParser(description="Verify CLI recovery on a disposable Loader test fixture")
    parser.add_argument("--distribution", type=Path, required=True)
    parser.add_argument("--fixture-root", type=Path, required=True)
    parser.add_argument("--work-dir", type=Path, help="retain artifacts in this new directory")
    args = parser.parse_args()
    signal.signal(signal.SIGTERM, lambda _signal, _frame: signal.raise_signal(signal.SIGINT))
    distribution = args.distribution.resolve(strict=True)
    root = args.fixture_root.resolve(strict=True)
    if args.work_dir:
        work = args.work_dir.resolve()
        work.mkdir()
        verify_recovery(distribution, root, work)
    else:
        with tempfile.TemporaryDirectory(prefix="loader-cli-recovery-") as temporary:
            verify_recovery(distribution, root, Path(temporary))


if __name__ == "__main__":
    main()
