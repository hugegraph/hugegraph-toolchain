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

import gzip
import hashlib
import io
import json
from pathlib import Path
import subprocess
import sys
import tempfile
from types import SimpleNamespace
import unittest
from unittest.mock import patch
import xml.etree.ElementTree as ET

from verify import Acceptance, FLINK_URL, GRAPHS, SKIPPED_CHILD_LABEL, SKIPPED_DATABASE, SKIPPED_EDGE_LABEL, SKIPPED_TABLE, \
    SKIPPED_USER, SKIPPED_VERTEX_LABEL, cdc_mapping, normalize, redact, request, set_property, \
    validate_candidate_sdk, validate_jdbc_driver


class AcceptanceHelpersTest(unittest.TestCase):
    def test_identity_api_probe_uses_owned_graph_port_and_isolated_repository(self):
        with tempfile.TemporaryDirectory() as directory:
            args = SimpleNamespace(work_root=directory, evidence=directory + "/evidence",
                                   server_sha="server", toolchain_sha="toolchain", maven_repo=directory + "/m2")
            acceptance = Acceptance(args)
            suite = ET.Element("testsuite", tests="1", failures="0", errors="0", skipped="0")
            ET.SubElement(suite, "testcase", name="testIdentityChangesDeletesAndReplay")
            with patch.object(acceptance, "run", return_value="probe output") as run, \
                    patch("verify.ET.parse", return_value=ET.ElementTree(suite)) as report:
                acceptance.verify_identity_api()
            command = run.call_args.args[0]
            self.assertEqual(command[:3], ["mvn", "-o", "test"])
            self.assertEqual(command[command.index("-pl") + 1], "hugegraph-client,hugegraph-loader")
            self.assertIn("-Dtest=HugeGraphIdentityIntegrationTest", command)
            self.assertIn("-Dmaven.repo.local=" + str(Path(args.maven_repo).resolve()), command)
            self.assertIn("-Dflink.identity.integration=true", command)
            self.assertIn("-Dflink.identity.port=38080", command)
            self.assertIn("-Dflink.identity.graph=" + GRAPHS[0], command)
            self.assertIn(acceptance.prefix + "-identity.xml", str(report.call_args.args[0]))
            self.assertEqual(acceptance.report["phases"]["identity_api_probe"]["counts"]["skipped"], 0)

    def test_identity_api_probe_rejects_skipped_missing_or_failed_test(self):
        with tempfile.TemporaryDirectory() as directory:
            args = SimpleNamespace(work_root=directory, evidence=directory + "/evidence",
                                   server_sha="server", toolchain_sha="toolchain", maven_repo=directory + "/m2")
            acceptance = Acceptance(args)
            for counts, name in (({"tests": "1", "skipped": "1"}, "testIdentityChangesDeletesAndReplay"),
                                 ({"tests": "0"}, "other"),
                                 ({"tests": "1", "failures": "1"}, "testIdentityChangesDeletesAndReplay"),
                                 ({"tests": "1", "errors": "1"}, "testIdentityChangesDeletesAndReplay"),
                                 ({"tests": "1"}, "other")):
                with self.subTest(counts=counts, name=name):
                    suite = ET.Element("testsuite", **counts)
                    ET.SubElement(suite, "testcase", name=name)
                    with patch.object(acceptance, "run", return_value="probe output"), \
                            patch("verify.ET.parse", return_value=ET.ElementTree(suite)), \
                            self.assertRaisesRegex(AssertionError, "without failures or skips"):
                        acceptance.verify_identity_api()
            self.assertNotIn("identity_api_probe", acceptance.report["phases"])

    def test_identity_api_failure_stops_before_starting_flink_mysql(self):
        with tempfile.TemporaryDirectory() as directory:
            archive = Path(directory) / "server.tar.gz"
            archive.write_bytes(b"test-only-archive")
            manifest = Path(directory) / "candidate-sdk.json"
            manifest.write_text(json.dumps({"commit": "server"}))
            args = SimpleNamespace(work_root=directory, evidence=directory + "/evidence",
                                   server_sha="server", toolchain_sha="toolchain", sdk_manifest=str(manifest),
                                   server_archive=str(archive), jdbc_driver="driver",
                                   server_archive_sha256=hashlib.sha256(archive.read_bytes()).hexdigest())
            acceptance = Acceptance(args)
            with patch("verify.validate_jdbc_driver", return_value={}), patch("verify.socket.socket"), \
                    patch.object(acceptance, "start_server") as server, \
                    patch.object(acceptance, "verify_identity_api", side_effect=RuntimeError("API probe failed")), \
                    patch.object(acceptance, "start_flink_mysql") as engine, \
                    self.assertRaisesRegex(RuntimeError, "API probe failed"):
                acceptance.verify()
            server.assert_called_once_with()
            engine.assert_not_called()

    def test_null_removal_is_distinct_from_literal_null_and_stale_value(self):
        source = normalize([{"id": 2, "name": "two", "age": 22, "city": None}])
        empty = normalize([{"id": 2, "properties": {"name": "two", "age": 22}}], graph=True)
        self.assertEqual(source, empty)
        for value in ("null", "old-city"):
            stale = normalize([{"id": 2, "properties": {"name": "two", "age": 22, "city": value}}], graph=True)
            self.assertNotEqual(source, stale)

    def test_duplicate_ids_are_not_hidden_by_dictionary_conversion(self):
        with self.assertRaises(AssertionError):
            normalize([{"id": 1}, {"id": 1}])

    def test_graph_id_type_and_unexpected_properties_fail(self):
        with self.assertRaises(AssertionError):
            normalize([{"id": "1", "properties": {}}], graph=True)
        with self.assertRaises(AssertionError):
            normalize([{"id": 1, "properties": {"extra": "unexpected"}}], graph=True)

    def test_decodes_compressed_graph_api_response(self):
        response = io.BytesIO(gzip.compress(b'{"vertices": []}'))
        response.headers = {"Content-Encoding": "gzip"}
        with patch("verify.urllib.request.urlopen", return_value=response):
            self.assertEqual(request("http://fixture/vertices"), {"vertices": []})

    def test_redacts_credential_fields(self):
        self.assertNotIn("fake-value", redact('password=fake-value token:fake-value "token":"fake-value"'))

    def test_property_replacement_does_not_create_multiple_active_values(self):
        with tempfile.TemporaryDirectory() as directory:
            path = Path(directory) / "server.properties"
            path.write_text("#store=example\nstore=old\n")
            set_property(path, "store", "new")
            set_property(path, "port", "38080")
            self.assertEqual(path.read_text().count("store=new"), 1)
            self.assertNotIn("store=old", path.read_text())
            self.assertIn("port=38080", path.read_text())

    def test_rejects_wrong_external_driver_before_runtime_start(self):
        with tempfile.TemporaryDirectory() as directory:
            path = Path(directory) / "driver.jar"
            path.write_bytes(b"wrong-driver")
            with self.assertRaisesRegex(AssertionError, "pinned mysql:mysql-connector-java:8.0.28"):
                validate_jdbc_driver(path)

    def test_rejects_sdk_manifest_from_another_server_source(self):
        with tempfile.TemporaryDirectory() as directory:
            path = Path(directory) / "candidate-sdk.json"
            selected = "a" * 40
            path.write_text(json.dumps({"commit": "b" * 40}))
            with self.assertRaisesRegex(AssertionError, "selected server source"):
                validate_candidate_sdk(path, selected)
            path.write_text(json.dumps({"commit": selected}))
            self.assertEqual(validate_candidate_sdk(path, selected)["commit"], selected)

    def test_default_mode_does_not_start_or_require_docker(self):
        script = Path(__file__).with_name("verify.py")
        output = subprocess.check_output([sys.executable, str(script)], env={"PATH": ""}, text=True)
        self.assertEqual(json.loads(output)["mode"], "plan")


class SkippedInputEvidenceTest(unittest.TestCase):
    def setUp(self):
        directory = self.enterContext(tempfile.TemporaryDirectory())
        self.acceptance = Acceptance(SimpleNamespace(work_root=directory, evidence=directory + "/evidence",
                                                     server_sha="server", toolchain_sha="toolchain"))
        self.baseline = {"connections": 1, "table_queries": 1}

    def test_mapping_marks_the_second_input_skipped_with_distinct_credentials_and_labels(self):
        enabled, skipped = cdc_mapping()["structs"]
        self.assertFalse(enabled.get("skip", False))
        self.assertEqual(enabled["vertices"][0]["label"], "cdc_person")
        self.assertEqual(enabled["vertices"][1], {"label": SKIPPED_CHILD_LABEL, "id": "id", "skip": True})
        self.assertTrue(skipped["skip"])
        self.assertNotEqual(skipped["input"]["database"], enabled["input"]["database"])
        self.assertEqual(skipped["input"]["database"], SKIPPED_DATABASE)
        self.assertEqual(skipped["input"]["table"], SKIPPED_TABLE)
        self.assertEqual(skipped["input"]["username"], SKIPPED_USER)
        self.assertEqual(skipped["vertices"][0]["label"], SKIPPED_VERTEX_LABEL)
        self.assertEqual(skipped["edges"][0]["label"], SKIPPED_EDGE_LABEL)
        self.assertEqual(cdc_mapping(only_skipped=True)["structs"], [skipped])

    def test_all_skipped_cli_reuses_packaged_launcher_and_accepts_empty_output(self):
        self.acceptance.jm = "fixture-jobmanager"
        graph = GRAPHS[0]
        prior_job = "a" * 32
        inventory = {"jobs": [{"jid": prior_job, "state": "FINISHED"}]}
        observed = {"mysql": self.baseline, "graph_rows": {SKIPPED_VERTEX_LABEL: [], SKIPPED_EDGE_LABEL: [],
                                                           SKIPPED_CHILD_LABEL: []}}
        with patch("verify.request", side_effect=[inventory, inventory]) as request, \
                patch.object(self.acceptance, "run", return_value="") as run, \
                patch.object(self.acceptance, "assert_skipped_input", return_value=observed) as skipped, \
                patch.object(self.acceptance, "graph_rows", return_value={}) as graph_rows:
            self.acceptance.verify_all_skipped(graph)
        command = run.call_args.args[0]
        self.assertEqual(command[:5], ["docker", "exec", "fixture-jobmanager", "bash",
                                     "/job/bin/hugegraph-flinkcdc-loader.sh"])
        self.assertEqual(command[command.index("--file") + 1], "/job/all-skipped.json")
        self.assertEqual(command[command.index("--graph") + 1], graph)
        self.assertIn("-d", command)
        self.assertEqual([call.args[0] for call in request.call_args_list], [FLINK_URL + "/jobs/overview"] * 2)
        skipped.assert_called_once_with(graph)
        graph_rows.assert_called_once_with(graph)
        result = self.acceptance.report["phases"]["all_skipped_cli"]
        self.assertEqual((result["exit_code"], result["job_ids_before"], result["job_ids_after"]),
                         (0, [prior_job], [prior_job]))
        self.assertEqual(result["skipped_input"]["graph_rows"]["cdc_person"], {})

    def test_all_skipped_cli_rejects_nonzero_exit(self):
        with patch("verify.request", return_value={"jobs": []}) as request, \
                patch.object(self.acceptance, "run_loader", side_effect=RuntimeError("docker exited 1")), \
                patch.object(self.acceptance, "assert_skipped_input") as skipped, \
                self.assertRaisesRegex(RuntimeError, "docker exited 1"):
            self.acceptance.verify_all_skipped(GRAPHS[0])
        request.assert_called_once_with(FLINK_URL + "/jobs/overview")
        skipped.assert_not_called()
        self.assertNotIn("all_skipped_cli", self.acceptance.report["phases"])

    def test_all_skipped_cli_rejects_new_jobs_or_enabled_rows(self):
        for jobs, rows, message in (([{"jid": "b" * 32, "state": "FINISHED"}], {}, "changed Flink job inventory"),
                                    ([], {"1": {"name": "one"}}, "wrote to the enabled vertex label")):
            with self.subTest(jobs=jobs, rows=rows), \
                    patch("verify.request", side_effect=[{"jobs": []}, {"jobs": jobs}]), \
                    patch.object(self.acceptance, "run_loader", return_value=""), \
                    patch.object(self.acceptance, "assert_skipped_input",
                                 return_value={"mysql": self.baseline, "graph_rows": {}}), \
                    patch.object(self.acceptance, "graph_rows", return_value=rows), \
                    self.assertRaisesRegex(AssertionError, message):
                self.acceptance.verify_all_skipped(GRAPHS[0])
        self.assertNotIn("all_skipped_cli", self.acceptance.report["phases"])

    def test_audit_counts_distinct_signals_without_referring_to_skipped_table_itself(self):
        with patch.object(self.acceptance, "mysql", return_value="3\t5\n") as mysql:
            self.assertEqual(self.acceptance.skipped_mysql_activity(),
                             {"connections": 3, "table_queries": 5})
        sql = mysql.call_args.args[0]
        self.assertIn("command_type = 'Connect'", sql)
        self.assertIn("mysql.general_log", sql)
        self.assertNotIn(SKIPPED_TABLE, sql)

    def test_denied_select_proves_audit_sensitivity(self):
        before = {"connections": 0, "table_queries": 0}
        with patch.object(self.acceptance, "skipped_mysql_activity", side_effect=[before, self.baseline]), \
                patch.object(self.acceptance, "mysql",
                             side_effect=["", RuntimeError("ERROR 1142: SELECT denied")]) as mysql:
            self.acceptance.prepare_skipped_input()
        self.assertIn("INSERT INTO " + SKIPPED_DATABASE + "." + SKIPPED_TABLE, mysql.call_args_list[0].args[0])
        self.assertEqual(mysql.call_args.kwargs, {"username": SKIPPED_USER})
        self.assertEqual(self.acceptance.report["phases"]["skipped_input_control"]["mysql"], self.baseline)

    def test_control_rejects_access_or_an_audit_missing_either_signal(self):
        before = {"connections": 0, "table_queries": 0}
        for read, after, message in (
                ("901", self.baseline, "unexpectedly has SELECT access"),
                (RuntimeError("ERROR 1142: SELECT denied"), {"connections": 1, "table_queries": 0},
                 "missed the skipped-input control"),
                (RuntimeError("ERROR 1142: SELECT denied"), {"connections": 0, "table_queries": 1},
                 "missed the skipped-input control")):
            with self.subTest(after=after, message=message), \
                    patch.object(self.acceptance, "skipped_mysql_activity", side_effect=[before, after]), \
                    patch.object(self.acceptance, "mysql", side_effect=["", read]), \
                    self.assertRaisesRegex(AssertionError, message):
                self.acceptance.prepare_skipped_input()

    def test_successful_row_comparison_checks_both_skipped_graph_labels(self):
        self.acceptance.skipped_activity_baseline = self.baseline
        graph = GRAPHS[0]
        rows = {"1": {"name": "one", "age": 21, "city": "a"}}
        with patch.object(self.acceptance, "source_rows", return_value=rows), \
                patch.object(self.acceptance, "graph_rows", return_value=rows), \
                patch.object(self.acceptance, "skipped_mysql_activity", return_value=self.baseline), \
                patch("verify.request", side_effect=[{"state": "RUNNING"}, {"vertices": []}, {"edges": []},
                                                     {"vertices": []}]) as request:
            self.acceptance.compare("snapshot", graph, "job")
        base = self.acceptance.graph_url(graph) + "/graph/"
        self.assertEqual([call.args[0] for call in request.call_args_list[1:]],
                         [base + "vertices?label=" + SKIPPED_VERTEX_LABEL + "&limit=1",
                          base + "edges?label=" + SKIPPED_EDGE_LABEL + "&limit=1",
                          base + "vertices?label=" + SKIPPED_CHILD_LABEL + "&limit=1"])
        self.assertEqual(self.acceptance.report["phases"]["snapshot"]["skipped_input"],
                         {"mysql": self.baseline, "graph_rows": {SKIPPED_VERTEX_LABEL: [], SKIPPED_EDGE_LABEL: [],
                                                                SKIPPED_CHILD_LABEL: []}})

    def test_skipped_input_rejects_connections_table_queries_vertices_or_edges(self):
        self.acceptance.skipped_activity_baseline = self.baseline
        for activity, vertices, edges, child_vertices in (
                ({"connections": 2, "table_queries": 1}, [], [], []),
                ({"connections": 1, "table_queries": 2}, [], [], []),
                (self.baseline, [{"id": 901}], [], []),
                (self.baseline, [], [{"id": "skipped-edge"}], []),
                (self.baseline, [], [], [{"id": 2}])):
            with self.subTest(activity=activity, vertices=vertices, edges=edges, child_vertices=child_vertices), \
                    patch.object(self.acceptance, "skipped_mysql_activity", return_value=activity), \
                    patch("verify.request", side_effect=[{"vertices": vertices}, {"edges": edges},
                                                         {"vertices": child_vertices}]), \
                    self.assertRaisesRegex(AssertionError, "accessed or materialized"):
                self.acceptance.assert_skipped_input(GRAPHS[0])


if __name__ == "__main__":
    unittest.main()
