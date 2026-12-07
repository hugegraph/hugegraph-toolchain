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

import json
import os
from pathlib import Path
import shutil
import subprocess
import sys
import tempfile
import time
import unittest


SERVER = "com.baidu.hugegraph.dist.HugeGraphServer"
STUDIO = "com.baidu.hugegraph.studio.HugeGraphStudio"


class StopAllTest(unittest.TestCase):
    def setUp(self):
        folder = tempfile.TemporaryDirectory(prefix="tools-stop-")
        self.addCleanup(folder.cleanup)
        self.root = Path(folder.name).resolve()
        source = Path(__file__).resolve().parents[3] / "assembly" / "bin"
        self.bin = self.root / "tools bin"
        shutil.copytree(source, self.bin)
        self.install = self.root / "first install"
        self.other = self.root / "first install other"
        self.local_server = self.package(self.install, "hugegraph-0.10.4", "start-hugegraph.sh")
        self.local_studio = self.package(self.install, "hugegraph-studio-0.10.0", "hugegraph-studio.sh")
        self.remote_server = self.package(self.other, "hugegraph-0.10.4", "start-hugegraph.sh")
        self.fake_bin = self.root / "fixture-bin"
        self.fake_bin.mkdir()
        self.log = self.root / "signals.jsonl"
        self.settings = self.root / "processes.json"
        self.processes = {
            "61101": {"class": SERVER, "cwd": str(self.local_server)},
            "61102": {"class": STUDIO, "cwd": str(self.local_studio)},
            "61103": {"class": SERVER, "cwd": str(self.remote_server)},
            "61104": {"class": "example.HugeGraphServer", "cwd": str(self.local_server)},
        }
        self.settings.write_text(json.dumps(self.processes))
        launcher = self.fake_bin / "fixture"
        launcher.write_text("#!" + sys.executable + "\n" + FIXTURE)
        launcher.chmod(0o755)
        for name in ("jps", "ps", "lsof", "kill", "uname", "curl"):
            (self.fake_bin / name).symlink_to(launcher)
        disabled = self.root / "no-builtin-kill"
        disabled.write_text("enable -n kill\n")
        self.env = dict(os.environ, PATH=f"{self.fake_bin}:{os.environ['PATH']}", JAVA_HOME="",
                        BASH_ENV=str(disabled), TOOL_STOP_FIXTURE=str(self.root))

    @staticmethod
    def package(root, name, launcher):
        folder = root / name
        (folder / "bin").mkdir(parents=True)
        (folder / "bin" / launcher).touch()
        return folder

    def run_stop(self, *args, launcher="stop-all.sh", cwd=None):
        cli = ["stop-all"] if launcher == "hugegraph" else []
        self.settings.write_text(json.dumps(self.processes))
        return subprocess.run(["/bin/bash", str(self.bin / launcher), *cli, *args],
                              cwd=cwd or self.root, env=self.env,
                              capture_output=True, text=True, timeout=8, check=False)

    def signals(self):
        if not self.log.exists():
            return []
        return [json.loads(row) for row in self.log.read_text().splitlines()]

    def test_cli_scopes_both_classes_to_current_installation(self):
        result = self.run_stop("-p", str(self.install), launcher="hugegraph")
        self.assertEqual(result.returncode, 0, result.stderr)
        self.assertEqual(self.signals(), [["-TERM", "61101"], ["-TERM", "61102"]])

    def test_defaults_to_caller_directory(self):
        result = self.run_stop(cwd=self.install)
        self.assertEqual(result.returncode, 0, result.stderr)
        self.assertEqual(self.signals(), [["-TERM", "61101"], ["-TERM", "61102"]])

    def test_version_does_not_stop_other_components(self):
        extra = self.package(self.install, "hugegraph-0.9.2", "start-hugegraph.sh")
        self.processes["61105"] = {"class": SERVER, "cwd": str(extra)}
        result = self.run_stop("-p", str(self.install), "-v", "0.10")
        self.assertEqual(result.returncode, 0, result.stderr)
        self.assertEqual(self.signals(), [["-TERM", "61101"], ["-TERM", "61102"]])

    def test_foreign_symlink_is_not_an_installation_component(self):
        (self.install / "hugegraph-0.8.0").symlink_to(self.remote_server, target_is_directory=True)
        result = self.run_stop("-p", str(self.install))
        self.assertEqual(result.returncode, 0, result.stderr)
        self.assertEqual(self.signals(), [["-TERM", "61101"], ["-TERM", "61102"]])

    def test_link_to_component_inside_installation_can_be_stopped_by_version(self):
        target = self.install / "releases" / "server"
        target.parent.mkdir()
        self.local_server.rename(target)
        self.local_server.symlink_to(target.relative_to(self.install), target_is_directory=True)
        self.processes["61101"]["cwd"] = str(target)

        result = self.run_stop("-p", str(self.install), "-v", "0.10")

        self.assertEqual(result.returncode, 0, result.stderr)
        self.assertEqual(self.signals(), [["-TERM", "61101"], ["-TERM", "61102"]])

    def test_link_to_installation_root_does_not_make_it_a_component(self):
        root_bin = self.install / "bin"
        root_bin.mkdir()
        (root_bin / "start-hugegraph.sh").touch()
        (self.install / "hugegraph-0.8.0").symlink_to(".", target_is_directory=True)
        self.processes["61105"] = {"class": SERVER, "cwd": str(self.install)}

        result = self.run_stop("-p", str(self.install))

        self.assertEqual(result.returncode, 0, result.stderr)
        self.assertEqual(self.signals(), [["-TERM", "61101"], ["-TERM", "61102"]])

    def test_component_target_that_resolves_outside_before_signal_is_skipped(self):
        releases = self.install / "releases"
        releases.mkdir()
        target = releases / "server"
        self.local_server.rename(target)
        self.local_server.symlink_to(target.relative_to(self.install), target_is_directory=True)
        self.package(self.other, "server", "start-hugegraph.sh")
        self.processes["61101"]["cwd"] = str(target)

        changed = self.root / "component-target-changed"
        self.env.update(LINK_PARENT=str(releases), REPLACEMENT_PARENT=str(self.other), CHANGED=str(changed))
        with Path(self.env["BASH_ENV"]).open("a") as shell:
            # Replace a parent of the captured component just before revalidation.
            shell.write('''trap 'if [[ "$BASH_COMMAND" == active=* && ! -e "$CHANGED" ]]; then
    mv "$LINK_PARENT" "$LINK_PARENT.previous"
    ln -s "$REPLACEMENT_PARENT" "$LINK_PARENT"
    touch "$CHANGED"
fi' DEBUG
''')

        result = self.run_stop("-p", str(self.install), "-v", "0.10")

        self.assertTrue(changed.is_file())
        self.assertEqual(result.returncode, 0, result.stderr)
        self.assertIn("61101 exited or changed identity", result.stderr)
        self.assertEqual(self.signals(), [["-TERM", "61102"]])

    def test_apache_server_bootstrap_is_scoped(self):
        current_server = self.package(self.install, "apache-hugegraph-server-1.8.0", "start-hugegraph.sh")
        self.processes["61101"] = {
            "class": "org.apache.hugegraph.bootstrap.HugeGraphServerBootstrap",
            "cwd": str(current_server),
        }
        result = self.run_stop("-p", str(self.install))
        self.assertEqual(result.returncode, 0, result.stderr)
        self.assertEqual(self.signals(), [["-TERM", "61101"], ["-TERM", "61102"]])

    def test_start_trap_passes_installation_and_version_to_stop(self):
        for launcher in (self.local_server / "bin/start-hugegraph.sh",
                         self.local_studio / "bin/hugegraph-studio.sh"):
            launcher.write_text("#!/bin/bash\nexit 0\n")
            launcher.chmod(0o755)
        properties = self.local_studio / "conf/hugegraph-studio.properties"
        properties.parent.mkdir()
        properties.write_text("studio.server.host=127.0.0.1\nstudio.server.port=49191\n")
        stop_called = self.root / "stop-called.json"
        stop = self.bin / "stop-all.sh"
        stop.write_text(f"#!{sys.executable}\nimport json, sys\nfrom pathlib import Path\n"
                        f"Path({str(stop_called)!r}).write_text(json.dumps(sys.argv[1:]))\n")
        self.settings.write_text(json.dumps(self.processes))

        with subprocess.Popen(
            ["/bin/bash", str(self.bin / "hugegraph"), "start-all", "-v", "0.10", "-p", str(self.install)],
            cwd=self.root, env=self.env, stdout=subprocess.PIPE, stderr=subprocess.PIPE, text=True,
        ) as start:
            try:
                deadline = time.monotonic() + 5
                while start.poll() is None and not (self.root / "readiness").exists():
                    if time.monotonic() >= deadline:
                        self.fail("Start command did not reach the Studio readiness probe")
                    time.sleep(0.02)
                self.assertIsNone(start.poll())
                start.terminate()
                _, stderr = start.communicate(timeout=8)
                self.assertEqual(start.returncode, 0, stderr)
            finally:
                if start.poll() is None:
                    start.kill()
        self.assertEqual(json.loads(stop_called.read_text()), ["-p", str(self.install), "-v", "0.10"])

    def run_start_with_server_probe(self, version, missing_tool=None):
        launcher = self.local_server / "bin/start-hugegraph.sh"
        launcher.write_text('#!/bin/bash\nprintf "launched" > "$TOOL_STOP_FIXTURE/server-started"\nexit 7\n')
        launcher.chmod(0o755)
        if missing_tool:
            (self.fake_bin / missing_tool).unlink()
            # A restricted PATH must not find a system jps/lsof fallback.
            for name in ("dirname", "awk", "tr", "grep", "cat"):
                (self.fake_bin / name).symlink_to(shutil.which(name))
            self.env["PATH"] = str(self.fake_bin)
        return subprocess.run(["/bin/bash", self.bin / "start-all.sh", "-v", version,
                               "-p", str(self.install)], cwd=self.root, env=self.env,
                              capture_output=True, text=True, timeout=8, check=False)

    def test_start_rejects_partial_version_before_launching_server(self):
        result = self.run_start_with_server_probe("10")
        self.assertNotEqual(0, result.returncode)
        self.assertIn("Invalid version '10'", result.stdout + result.stderr)
        self.assertFalse((self.root / "server-started").exists())

    def test_start_accepts_full_version_with_prefix(self):
        result = self.run_start_with_server_probe("version-0.10")
        self.assertIn("Failed to start HugeGraphServer", result.stdout)
        self.assertTrue((self.root / "server-started").exists())

    def test_start_rejects_a_foreign_studio_link_before_launching_server(self):
        outside = self.other / self.local_studio.name
        self.local_studio.rename(outside)
        self.local_studio.symlink_to(outside, target_is_directory=True)

        result = self.run_start_with_server_probe("0.10")
        self.assertNotEqual(0, result.returncode)
        self.assertIn("outside the selected installation", result.stderr)
        self.assertFalse((self.root / "server-started").exists())

    def test_start_requires_jps_before_launching_server(self):
        result = self.run_start_with_server_probe("0.10", missing_tool="jps")
        self.assertNotEqual(0, result.returncode)
        self.assertIn("A JDK with jps is required", result.stderr)
        self.assertFalse((self.root / "server-started").exists())

    def test_start_rejects_platform_without_scoped_stop_before_launch(self):
        self.env["TOOL_STOP_PLATFORM"] = "CYGWIN_NT-10.0"
        result = self.run_start_with_server_probe("0.10")
        self.assertNotEqual(0, result.returncode)
        self.assertIn("start-all requires Linux or macOS", result.stderr)
        self.assertFalse((self.root / "server-started").exists())

    def test_start_requires_lsof_on_darwin_before_launching_server(self):
        result = self.run_start_with_server_probe("0.10", missing_tool="lsof")
        self.assertNotEqual(0, result.returncode)
        self.assertIn("Install lsof", result.stderr)
        self.assertFalse((self.root / "server-started").exists())

    def test_does_not_signal_reused_pid(self):
        self.processes["61101"]["reuse"] = True
        result = self.run_stop("-p", str(self.install))
        self.assertIn("61101 exited or changed identity", result.stderr)
        self.assertEqual(self.signals(), [["-TERM", "61102"]])

    def test_rechecks_identity_after_final_working_directory_lookup(self):
        self.processes["61101"]["reuse_during_cwd"] = True
        result = self.run_stop("-p", str(self.install))
        self.assertIn("61101 exited or changed identity", result.stderr)
        self.assertEqual(self.signals(), [["-TERM", "61102"]])

    def test_unknown_working_directory_is_reported_and_skipped(self):
        self.processes["61101"]["cwd"] = None
        result = self.run_stop("-p", str(self.install))
        self.assertNotEqual(result.returncode, 0)
        self.assertIn("Cannot verify the installation of pid 61101", result.stderr)
        self.assertEqual(self.signals(), [["-TERM", "61102"]])

    def test_no_jvms_in_scope_is_a_noop(self):
        self.processes = {pid: p for pid, p in self.processes.items() if p["cwd"] == str(self.remote_server)}
        result = self.run_stop("-p", str(self.install))
        self.assertEqual(result.returncode, 0, result.stderr)
        self.assertIn("No matching HugeGraph JVM", result.stdout)
        self.assertEqual(self.signals(), [])

    def test_failed_process_inventory_sends_no_signal(self):
        self.env["TOOL_STOP_JPS_FAIL"] = "1"
        result = self.run_stop("-p", str(self.install))
        self.assertNotEqual(result.returncode, 0)
        self.assertIn("Unable to list JVMs", result.stderr)
        self.assertEqual(self.signals(), [])

    def test_invalid_installation_and_version_are_rejected(self):
        self.assertNotEqual(self.run_stop("-p", str(self.root / "missing")).returncode, 0)
        self.assertNotEqual(self.run_stop("-p", str(self.install), "-v", "").returncode, 0)
        self.assertNotEqual(self.run_stop("-p", str(self.install), "-v", "0.999").returncode, 0)
        self.assertEqual(self.signals(), [])


@unittest.skipUnless(os.environ.get("TOOLS_STOP_LIVE"), "set TOOLS_STOP_LIVE=1 to use a JDK")
class LiveStopAllTest(unittest.TestCase):
    def test_stops_only_selected_installation(self):
        java = Path(os.environ["JAVA_HOME"]) / "bin"
        cli = Path(__file__).resolve().parents[3] / "assembly" / "bin" / "hugegraph"
        with tempfile.TemporaryDirectory(prefix="tools-stop-live-") as directory:
            root = Path(directory).resolve()
            sources = []
            for main in (SERVER, STUDIO):
                package, name = main.rsplit(".", 1)
                source = root / f"{name}.java"
                source.write_text(f"package {package};\npublic class {name} {{\n"
                                  '  public static void main(String[] args) throws Exception {\n'
                                  '    java.nio.file.Files.createFile(java.nio.file.Path.of("ready"));\n'
                                  '    Thread.sleep(60000);\n  }\n}\n')
                sources.append(str(source))
            subprocess.run([java / "javac", "-d", root, *sources], check=True, timeout=20)

            selected, neighbor = root / "first install", root / "first install neighbor"
            processes = []
            try:
                for installation in (selected, neighbor):
                    for name, launcher, main in (
                        ("hugegraph-0.10.4", "start-hugegraph.sh", SERVER),
                        ("hugegraph-studio-0.10.0", "hugegraph-studio.sh", STUDIO),
                    ):
                        cwd = StopAllTest.package(installation, name, launcher)
                        process = subprocess.Popen([java / "java", "-Xmx32m", "-cp", root, main], cwd=cwd)
                        processes.append(process)
                        deadline = time.monotonic() + 8
                        while not (cwd / "ready").exists():
                            self.assertIsNone(process.poll())
                            if time.monotonic() >= deadline:
                                self.fail(f"{main} did not start in {cwd}")
                            time.sleep(0.02)
                stop = subprocess.run(["bash", cli, "stop-all", "-p", selected],
                                      capture_output=True, text=True, timeout=20)
                self.assertEqual(stop.returncode, 0, stop.stdout + stop.stderr)
                for process in processes[:2]:
                    self.assertNotEqual(process.wait(timeout=4), 0)
                for process in processes[2:]:
                    self.assertIsNone(process.poll())
            finally:
                for process in processes:
                    if process.poll() is None:
                        process.kill()
                    process.wait(timeout=5)


FIXTURE = """
import json
import os
from pathlib import Path
import sys

root = Path(os.environ["TOOL_STOP_FIXTURE"])
processes = json.loads((root / "processes.json").read_text())
name = Path(sys.argv[0]).name
args = sys.argv[1:]

if name == "uname":
    print(os.environ.get("TOOL_STOP_PLATFORM", "Darwin"))
elif name == "curl":
    (root / "readiness").touch()
    print("000")
elif name == "jps":
    if os.getenv("TOOL_STOP_JPS_FAIL") or args != ["-l"]:
        sys.exit(1)
    for pid, process in processes.items():
        print(pid, process["class"])
elif name == "ps":
    pid = args[args.index("-p") + 1]
    if (root / ("signaled-" + pid)).exists():
        sys.exit(1)
    process = processes[pid]
    counter = root / ("ps-" + pid)
    observed = int(counter.read_text()) if counter.exists() else 0
    counter.write_text(str(observed + 1))
    reused = (process.get("reuse") and observed) or (root / ("reused-" + pid)).exists()
    hour = "20:15:00" if reused else "19:15:00"
    print("Sun Dec  7 " + hour + " 2026 java " + process["class"])
elif name == "lsof":
    pid = args[args.index("-p") + 1]
    process = processes[pid]
    visited = root / ("cwd-checked-" + pid)
    if visited.exists() and process.get("reuse_during_cwd"):
        (root / ("reused-" + pid)).touch()
    visited.touch()
    cwd = process["cwd"]
    if cwd is not None:
        print("p" + pid + chr(0) + chr(10) + "fcwd" + chr(0) + "n" + cwd + chr(0), end="")
elif name == "kill":
    if len(args) != 2 or args[0] != "-TERM" or args[1] not in processes:
        raise AssertionError("unexpected invocation: " + repr(args))
    (root / ("signaled-" + args[1])).touch()
    with (root / "signals.jsonl").open("a") as log:
        print(json.dumps(args), file=log)
"""


if __name__ == "__main__":
    unittest.main()
