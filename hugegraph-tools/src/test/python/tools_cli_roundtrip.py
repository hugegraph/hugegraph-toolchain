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

"""Verify cross-component backup and recovery through the packaged Java CLIs."""

import argparse
import base64
import gzip
import hashlib
import http.client
import io
import json
import os
import re
import shutil
import signal
import subprocess
import tempfile
import time
import uuid
from pathlib import Path
from urllib.parse import urlencode


HOST = "127.0.0.1"
PORT = 8080
AUTH = "Basic " + base64.b64encode(b"admin:pa").decode("ascii")
DATA = Path(__file__).resolve().parents[1] / "resources" / "cli_roundtrip"
SCHEMA_FIELDS = {
    "propertykeys": ("name", "data_type", "cardinality"),
    "vertexlabels": ("name", "id_strategy", "properties", "primary_keys"),
    "edgelabels": ("name", "source_label", "target_label", "frequency", "properties"),
    "indexlabels": ("name", "base_type", "base_value", "index_type", "fields"),
}
EMPTY = {name: [] for name in (*SCHEMA_FIELDS, "vertices", "edges")}
JVM_OPTS = "-Xms64m -Xmx384m -XX:ActiveProcessorCount=2"
HISTORY_SHA512 = ("c9ccdda2e37bfd3728a8d953a7c2ce87feb018c80da745c2b9287fcd35dd8d4ef015"
                  "c69a566a9d7443937cd427c6ff3d8856bf3d9f2b9b8a02e49a662477e78b")
HISTORY_MEMBER = ("apache-hugegraph-toolchain-incubating-1.7.0/"
                  "apache-hugegraph-tools-incubating-1.7.0")


def equal(expected, actual, action):
    if json.dumps(expected, sort_keys=True) != json.dumps(actual, sort_keys=True):
        raise AssertionError(f"{action}: expected {expected!r}, got {actual!r}")


def tools_command(distribution, graph, *args):
    return ["bash", str(distribution / "bin/hugegraph"), "--url", f"http://{HOST}:{PORT}",
            "--graph", graph, "--user", "admin", "--password", "pa", *args]


def backup_args(directory, logs, compressed):
    return ["backup", "--directory", str(directory), "--log", str(logs), "--thread-num", "2",
            "--format", "json", "--compress", str(compressed).lower()]


def restore_args(directory, logs):
    return ["restore", "--directory", str(directory), "--log", str(logs), "--thread-num", "2"]


def run_command(command, work, log, expected=0, java_home=None):
    env = {key: value for key, value in os.environ.items()
           if key not in {"JAVA_TOOL_OPTIONS", "_JAVA_OPTIONS", "JDK_JAVA_OPTIONS", "CLASSPATH"}}
    env.update(JAVA_OPTIONS=JVM_OPTS, JVM_OPTS=JVM_OPTS)
    if java_home:
        env["JAVA_HOME"] = str(java_home)
    with log.open("wb") as output:
        with subprocess.Popen(command, cwd=work, env=env, stdout=output, stderr=subprocess.STDOUT,
                              stdin=subprocess.DEVNULL, start_new_session=True) as proc:
            try:
                return_code = proc.wait(timeout=45)
            except BaseException:
                try:
                    os.killpg(proc.pid, signal.SIGKILL)
                except ProcessLookupError:
                    pass
                proc.wait(timeout=5)
                raise
    diagnostic = log.read_text(errors="replace")[-6000:]
    equal(expected, return_code, f"{log.name} exit code\n{diagnostic}")
    return diagnostic


class Fixture:
    def __init__(self, fixture_root):
        self.fixture_root = Path(fixture_root).resolve(strict=True)
        self.identity = self.listener()
        self.versions = self.request("/versions")["versions"]
        core = tuple(map(int, self.versions["core"].split(".")[:2]))
        self.collection = ("/graphspaces/DEFAULT" if core >= (1, 8) else "") + "/graphs"
        self.targets = set()
        self.pending_creates = set()
        self.source_checked = False
        self.command_runner = run_command

    def listener(self):
        pids = subprocess.check_output(
            ["lsof", "-nP", "-t", "-iTCP:8080", "-sTCP:LISTEN"], text=True, timeout=5
        ).split()
        if len(set(pids)) != 1:
            raise RuntimeError("expected one disposable Server listener on port 8080")
        pid = pids[0]
        cwd = subprocess.check_output(
            ["lsof", "-a", "-p", pid, "-d", "cwd", "-Fn"], text=True, timeout=5
        )
        directory = Path(next(line[1:] for line in cwd.splitlines() if line.startswith("n"))).resolve()
        fixture = next((parent for parent in directory.parents
                        if parent.name.startswith("hugegraph-servers.")), None)
        command = subprocess.check_output(["ps", "-o", "comm=", "-p", pid], text=True, timeout=5)
        if (fixture is None or fixture.parent != self.fixture_root or Path(command.strip()).name != "java"
                or not (directory / "conf/rest-server.properties").is_file()):
            raise RuntimeError("port 8080 does not belong to the supplied disposable fixture")
        started = subprocess.check_output(["ps", "-o", "lstart=", "-p", pid], text=True, timeout=5)
        return pid, directory, started

    def assert_owned(self):
        if self.listener() != self.identity:
            raise RuntimeError("disposable Server identity changed")

    def request(self, path, method="GET", body=None):
        connection = http.client.HTTPConnection(HOST, PORT, timeout=12)
        headers = {"Authorization": AUTH}
        if body is not None:
            body = json.dumps(body)
            headers["Content-Type"] = "application/json"
        try:
            connection.connect()
            if method != "GET":
                self.assert_owned()
            connection.request(method, path, body=body, headers=headers)
            response = connection.getresponse()
            data = response.read(1_048_577)
            if len(data) > 1_048_576:
                raise RuntimeError("unexpected oversized fixture response")
            if response.getheader("Content-Encoding") == "gzip":
                with gzip.GzipFile(fileobj=io.BytesIO(data)) as stream:
                    data = stream.read(1_048_577)
            if len(data) > 1_048_576:
                raise RuntimeError("unexpected oversized fixture response")
            if not 200 <= response.status < 300:
                raise RuntimeError(f"{method} {path}: HTTP {response.status} {data[:400]!r}")
            return json.loads(data) if data else None
        finally:
            connection.close()

    def check_empty(self, graph):
        equal(EMPTY, self.snapshot(graph), f"{graph} before test")
        if graph == "hugegraph":
            self.source_checked = True

    def snapshot(self, graph):
        base = f"{self.collection}/{graph}"
        schema = self.request(base + "/schema?format=json")
        result = {}
        for kind, fields in SCHEMA_FIELDS.items():
            result[kind] = sorted([[record[field] for field in fields] for record in schema[kind]],
                                  key=lambda record: record[0])
        vertices = list(self.elements(base, "vertices"))
        edges = list(self.elements(base, "edges"))
        for kind, records in (("vertices", vertices), ("edges", edges)):
            if len(records) != len({record["id"] for record in records}):
                raise AssertionError(f"duplicate {kind} IDs in {graph}")
        result["vertices"] = sorted([[item["id"], item["label"], item["properties"]] for item in vertices])
        result["edges"] = sorted([[item["outV"], item["inV"], item["label"], item["properties"]]
                                  for item in edges])
        return result

    def elements(self, base, kind):
        page = ""
        seen = set()
        while True:
            query = urlencode({"page": page, "limit": 100})
            payload = self.request(f"{base}/graph/{kind}?{query}")
            yield from payload[kind]
            page = payload.get("page")
            if not page:
                break
            if page in seen or len(seen) >= 500:
                raise AssertionError(f"unexpected pagination loop or read limit for {kind}")
            seen.add(page)

    def edge_ids(self, graph):
        return sorted(item["id"] for item in self.elements(f"{self.collection}/{graph}", "edges"))

    def create_target(self, distribution, graph, work):
        if not re.fullmatch(r"(roundtrip|bench)_[a-z0-9_]{1,40}", graph):
            raise ValueError("use a scoped test target name")
        config = work / f"{graph}.json"
        config.write_text(json.dumps({
            "gremlin.graph": "org.apache.hugegraph.auth.HugeFactoryAuthProxy",
            "backend": "rocksdb", "serializer": "binary", "store": graph,
            "rocksdb.data_path": graph + "_data", "rocksdb.wal_path": graph + "_wal",
        }))
        self.assert_owned()
        if graph in self.request(self.collection)["graphs"]:
            raise RuntimeError("refusing to use a target graph that already exists")
        self.targets.add(graph)
        self.pending_creates.add(graph)
        self.command_runner(tools_command(distribution, "hugegraph", "graph-create", "--name", graph,
                                          "--file", str(config)), work, work / f"{graph}-create.log")
        self.pending_creates.remove(graph)
        self.check_empty(graph)

    def set_mode(self, distribution, graph, mode, work):
        if graph not in self.targets:
            raise RuntimeError("refusing to change the mode of a graph this run did not create")
        self.assert_owned()
        self.command_runner(tools_command(distribution, graph, "graph-mode-set", "--graph-mode", mode),
                            work, work / f"{graph}-mode-{mode}.log")
        equal(mode, self.request(f"{self.collection}/{graph}/mode")["mode"], f"{graph} graph mode")

    def drop_target_rest(self, graph):
        if graph not in self.targets:
            return
        # A canceled create may have already reached the Server.
        pending = graph in self.pending_creates
        for attempt in range(9 if pending else 1):
            self.assert_owned()
            if graph in self.request(self.collection)["graphs"]:
                query = urlencode({"confirm_message": "I'm sure to drop the graph"})
                self.request(f"{self.collection}/{graph}?{query}", "DELETE")
                self.pending_creates.discard(graph)
                self.targets.remove(graph)
                return
            if pending and attempt < 8:
                time.sleep(0.25)
        if pending:
            raise RuntimeError(f"creation outcome for {graph} is unknown; stop the owned disposable fixture")
        self.targets.remove(graph)

    def clear_source(self):
        if not self.source_checked:
            raise RuntimeError("refusing to clear an unverified source graph")
        query = urlencode({"confirm_message": "I'm sure to delete all data"})
        self.request(f"{self.collection}/hugegraph/clear?{query}", "DELETE")


def load_source(loader, fixture, work):
    fixture.check_empty("hugegraph")
    mapping = json.loads((DATA / "struct.json").read_bytes())
    for struct in mapping["structs"]:
        struct["input"]["path"] = str(DATA / struct["input"]["path"])
    target = work / "mapping.json"
    target.write_text(json.dumps(mapping))
    fixture.assert_owned()
    run_command(["bash", str(loader / "bin/hugegraph-loader.sh"), "-f", str(target),
                 "-s", str(DATA / "schema.groovy"), "-h", HOST, "-p", str(PORT),
                 "-g", "hugegraph", "--username", "admin", "--password", "pa",
                 "--check-vertex", "true", "--parser-threads", "1", "--batch-insert-threads", "1"],
                work, work / "loader.log")


def restore_case(tools, fixture, directory, work, expected, edge_ids, corrupt=False):
    graph = "roundtrip_" + uuid.uuid4().hex[:10]
    try:
        fixture.create_target(tools, graph, work)
        fixture.set_mode(tools, graph, "RESTORING", work)
        diagnostic = run_command(
            tools_command(tools, graph, *restore_args(directory, work / f"{graph}-logs")),
            work, work / f"{graph}-restore.log", 255 if corrupt else 0,
        )
        fixture.set_mode(tools, graph, "NONE", work)
        if corrupt and "When restoring edges in file" not in diagnostic:
            raise AssertionError("bad edge backup did not report its failing file")
        equal(expected, fixture.snapshot(graph), f"{directory.name} restored graph")
        equal(edge_ids, fixture.edge_ids(graph), f"{directory.name} restored edge IDs")
    finally:
        fixture.drop_target_rest(graph)


def make_backup(tools, fixture, destination, work, compressed, java_home=None):
    fixture.assert_owned()
    run_command(tools_command(tools, "hugegraph", *backup_args(destination, work / "backup-logs", compressed)),
                work, work / f"{destination.name}-backup.log", java_home=java_home)
    files = [path for path in destination.iterdir() if path.is_file()]
    if not files or any((path.suffix == ".zip") != compressed for path in files):
        raise AssertionError(f"wrong backup files for {destination.name}: {files}")


def pack_history(directory, output):
    manifest = {"tools_version": "1.7.0", "server_version": "1.7.0",
                "archive_sha512": HISTORY_SHA512, "formats": {}}
    for name in ("plain", "zip"):
        files = {}
        for path in sorted((directory / name).iterdir()):
            data = path.read_bytes()
            entry = {"sha256": hashlib.sha256(data).hexdigest()}
            if name == "plain":
                entry["text"] = data.decode("utf-8")
            else:
                entry["base64"] = base64.b64encode(data).decode("ascii")
            files[path.name] = entry
        manifest["formats"][name] = files
    with output.open("x") as stream:
        json.dump(manifest, stream, indent=2)
        stream.write("\n")


def historical_distribution(archive, work):
    digest = hashlib.sha512()
    with archive.open("rb") as source:
        for chunk in iter(lambda: source.read(1_048_576), b""):
            digest.update(chunk)
    equal(HISTORY_SHA512, digest.hexdigest(), "official Toolchain 1.7.0 archive SHA-512")
    extracted = work / "historical-tools"
    extracted.mkdir()
    subprocess.run(["tar", "-xzf", str(archive), "-C", str(extracted), f"./{HISTORY_MEMBER}/"],
                   check=True, timeout=120)
    return extracted / HISTORY_MEMBER


def unpack_history(directory):
    manifest = json.loads((DATA / "history-1.7.0.json").read_bytes())
    equal(HISTORY_SHA512, manifest["archive_sha512"], "official historical Tools archive")
    for name in ("plain", "zip"):
        target = directory / name
        target.mkdir(parents=True)
        for filename, entry in manifest["formats"][name].items():
            if not re.fullmatch(r"[a-z]+[0-9]*(\.zip)?", filename):
                raise ValueError("unexpected historical backup file name")
            if name == "plain":
                data = entry["text"].encode("utf-8")
            else:
                data = base64.b64decode(entry["base64"], validate=True)
            equal(entry["sha256"], hashlib.sha256(data).hexdigest(), filename + " SHA-256")
            (target / filename).write_bytes(data)


def run(args, work):
    old_tools = (historical_distribution(args.historical_archive, work)
                 if args.generate_history else None)
    fixture = Fixture(args.fixture_root)
    expected = json.loads((DATA / "expected.json").read_bytes())
    edge_ids = expected.pop("edge_ids")
    try:
        load_source(args.loader, fixture, work)
        equal(expected, fixture.snapshot("hugegraph"), "Loader result before backup")
        equal(edge_ids, fixture.edge_ids("hugegraph"), "Loader source edge IDs")
        if args.generate_history:
            equal("1.7.0", fixture.versions["core"], "historical Server version")
            directory = work / "history-generation"
            directory.mkdir()
            for name, compressed in (("plain", False), ("zip", True)):
                make_backup(old_tools, fixture, directory / name,
                            work, compressed, args.historical_java_home)
            pack_history(directory, args.generate_history)
            return
        history = work / "history"
        unpack_history(history)
        for name, compressed in (("plain", False), ("zip", True)):
            directory = work / name
            make_backup(args.tools, fixture, directory, work, compressed)
            restore_case(args.tools, fixture, directory, work, expected, edge_ids)
            restore_case(args.tools, fixture, history / name, work, expected, edge_ids)

        broken = work / "broken"
        shutil.copytree(work / "plain", broken)
        edge_file = next(path for path in broken.iterdir() if path.name.startswith("edges"))
        edge_file.write_text("invalid edge JSON\n")
        partial = {**expected, "edges": []}
        restore_case(args.tools, fixture, broken, work, partial, [], corrupt=True)
        equal("invalid edge JSON\n", edge_file.read_text(), "corrupt backup retained")
        equal(expected, fixture.snapshot("hugegraph"), "Loader source graph after restore")
        print(f"Packaged Loader and Tools round trip verified on HugeGraph {fixture.versions['core']}")
    finally:
        if fixture.source_checked:
            fixture.clear_source()


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    for option in ("tools", "loader", "fixture-root"):
        parser.add_argument(f"--{option}", required=True, type=lambda path: Path(path).resolve(strict=True))
    parser.add_argument("--work-dir", type=Path, help="keep local logs in this new directory")
    parser.add_argument("--generate-history", type=Path, help="new JSON file for historical fixture generation")
    parser.add_argument("--historical-archive", type=lambda path: Path(path).resolve(strict=True))
    parser.add_argument("--historical-java-home", type=lambda path: Path(path).resolve(strict=True))
    args = parser.parse_args()
    if bool(args.generate_history) != bool(args.historical_archive):
        parser.error("historical fixture generation requires --generate-history and --historical-archive")
    signal.signal(signal.SIGTERM, lambda _signal, _frame: signal.raise_signal(signal.SIGINT))
    if args.work_dir:
        work = args.work_dir.resolve()
        work.mkdir()
        run(args, work)
    else:
        with tempfile.TemporaryDirectory(prefix="tools-cli-roundtrip-") as work:
            run(args, Path(work))


if __name__ == "__main__":
    main()
