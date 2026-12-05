from __future__ import annotations

import unittest
import json
import subprocess
import tempfile
from unittest.mock import patch
from pathlib import Path

from polybench_evaluator import (
    EvaluationError,
    cleanup_container,
    classify_non_test_build_failure,
    has_non_test_build_failure,
    parse_test_xml,
    prepare_test_command,
    read_build_exit_code,
    SUREFIRE_REPORT_CLEANUP,
    SUREFIRE_REPORT_DISPLAY,
    remove_container_command,
    runtime_family,
)


class PolyBenchEvaluatorTest(unittest.TestCase):
    def test_unknown_create_reconciles_name_and_label_before_removing_exact_id(self) -> None:
        name = "compileflow-polybench-test"
        cid = "a" * 64
        def result(stdout="", code=0):
            return {"startError": None, "exitCode": code, "timedOut": False, "stdout": stdout}
        inspection = json.dumps([{"Id": cid, "Name": "/" + name,
            "Config": {"Labels": {"io.github.ohyusu.longo.boundary": "polybench-verifier"}}}])
        with patch("polybench_evaluator.run_process", side_effect=[result(inspection), result()]) as invoke:
            self.assertTrue(cleanup_container(Path("/fake/docker"), "docker", "", name,
                "polybench-verifier", True, {}, 5))
            self.assertEqual(["/fake/docker", "container", "inspect", name], invoke.call_args_list[0].args[0])
            self.assertEqual(cid, invoke.call_args_list[1].args[0][-1])
        for uncertain in [result("[]"), result("", 1), result("not-json")]:
            with patch("polybench_evaluator.run_process", return_value=uncertain) as invoke:
                self.assertFalse(cleanup_container(Path("/fake/docker"), "docker", "", name,
                    "polybench-verifier", True, {}, 5))
                self.assertEqual(1, invoke.call_count)
        with patch("polybench_evaluator.run_process") as invoke:
            self.assertTrue(cleanup_container(Path("/fake/docker"), "docker", "", name,
                "polybench-verifier", False, {}, 5))
            invoke.assert_not_called()

    def test_desktop_podman_remote_is_the_podman_runtime_family(self) -> None:
        self.assertEqual("podman", runtime_family("/opt/homebrew/bin/podman"))
        self.assertEqual(
            "podman", runtime_family("/opt/homebrew/Cellar/podman/bin/podman-remote")
        )

    def test_unknown_runtime_client_remains_rejected(self) -> None:
        with self.assertRaisesRegex(EvaluationError, "podman-remote"):
            runtime_family("/usr/local/bin/container-client")

    def test_podman_cleanup_skips_the_default_grace_period(self) -> None:
        self.assertEqual(
            [
                "/opt/homebrew/bin/podman",
                "rm",
                "--force",
                "--time=0",
                "--volumes",
                "abc123",
            ],
            remove_container_command(
                Path("/opt/homebrew/bin/podman"), "podman", "abc123"
            ),
        )

    def test_docker_cleanup_keeps_compatible_arguments(self) -> None:
        self.assertEqual(
            ["/usr/local/bin/docker", "rm", "--force", "--volumes", "abc123"],
            remove_container_command(
                Path("/usr/local/bin/docker"), "docker", "abc123"
            ),
        )

    def test_maven_build_failure_with_surefire_evidence_is_a_test_failure(self) -> None:
        output = """
        [ERROR] Tests run: 132, Failures: 0, Errors: 1, Skipped: 4
        [INFO] BUILD FAILURE
        [ERROR] Failed to execute goal maven-surefire-plugin:test
        """

        self.assertFalse(has_non_test_build_failure(output, parsed_xml_files=1))

    def test_generic_build_failure_without_test_evidence_is_a_build_failure(self) -> None:
        self.assertTrue(
            has_non_test_build_failure("[INFO] BUILD FAILURE", parsed_xml_files=0)
        )
        self.assertEqual(
            "generic-build-failure",
            classify_non_test_build_failure(
                "[INFO] BUILD FAILURE", parsed_xml_files=0
            ),
        )

    def test_compiler_failure_remains_fatal_when_stale_xml_exists(self) -> None:
        output = "[ERROR] COMPILATION ERROR\n[ERROR] cannot find symbol"

        self.assertTrue(has_non_test_build_failure(output, parsed_xml_files=3))
        self.assertEqual(
            "compilation-failure",
            classify_non_test_build_failure(output, parsed_xml_files=3),
        )

    def test_javac_output_owned_by_a_test_does_not_hide_a_separate_failure(self) -> None:
        line = "/Example.java:1: error: cannot find symbol"
        xml = ("<testsuite><testcase name='negative'><system-err>" + line +
               "</system-err></testcase></testsuite>").encode()
        captured: list[str] = []
        passed, failed, parsed = parse_test_xml([xml], testcase_output=captured)
        self.assertEqual((["negative"], [], 1), (passed, failed, parsed))
        self.assertEqual("none", classify_non_test_build_failure(line, parsed, captured, exit_code=0))
        for external in (line, "[ERROR] COMPILATION ERROR", "Other.java:2: 错误: 需要标识符"):
            for status in (0, 1, 7, None):
                with self.subTest(external=external, status=status):
                    self.assertEqual("compilation-failure", classify_non_test_build_failure(
                        line + "\n" + external, parsed, captured, exit_code=status))

    def test_xml_matching_compiler_output_with_nonzero_or_unknown_exit_is_ambiguous(self) -> None:
        line = "/Example.java:1: error: cannot find symbol"
        for log in (line, "[INFO] BUILD SUCCESS\n" + line):
            for status in (1, 7, None):
                with self.subTest(log=log, status=status):
                    self.assertEqual("ambiguous-compiler-output", classify_non_test_build_failure(
                        log, 1, [line], exit_code=status))
        self.assertEqual("ambiguous-compiler-output", classify_non_test_build_failure(line, 1, [line]))
        self.assertEqual("offline-dependency-closure", classify_non_test_build_failure(
            line + "\n[INFO] BUILD FAILURE\nCould not transfer artifact foo", 1, [line], exit_code=1))

    def test_unrelated_wrapper_status_without_compiler_output_keeps_test_authority(self) -> None:
        for log in ("", "[INFO] BUILD SUCCESS", "java.lang.AssertionError: expected true"):
            with self.subTest(log=log):
                self.assertEqual("none", classify_non_test_build_failure(log, 1, [], exit_code=7))

    def test_standard_display_runs_with_its_own_status_and_keeps_xml_out_of_build_output(self) -> None:
        with tempfile.TemporaryDirectory() as root:
            folder = Path(root)
            for build_exit in (0, 1, 7):
                with self.subTest(build_exit=build_exit):
                    build = ("mkdir -p target/surefire-reports; "
                             "echo '<testsuite/>' > target/surefire-reports/TEST-one.xml; "
                             "echo build-out; echo build-err >&2; "
                             f"cat() {{ printf shown > display-{build_exit}; command cat \"$@\"; }}; "
                             f"(exit {build_exit})")
                    command = SUREFIRE_REPORT_CLEANUP + build + "; " + SUREFIRE_REPORT_DISPLAY
                    prepared, receipt = prepare_test_command(command)
                    self.assertIsNotNone(receipt)
                    private_receipt = folder / Path(receipt).name
                    actual = subprocess.run(["bash", "-c", prepared.replace(receipt, str(private_receipt))
                                             .replace("/testbed", root)], cwd=root, capture_output=True, check=True)
                    self.assertEqual((b"build-out\n", b"build-err\n"), (actual.stdout, actual.stderr))
                    self.assertEqual(str(build_exit) + "\n", private_receipt.read_text())
                    self.assertEqual("shown", (folder / f"display-{build_exit}").read_text())

    def test_unrecognized_commands_and_an_early_exit_do_not_gain_a_build_receipt(self) -> None:
        for command in ("mvn -q test", "mvn test; " + SUREFIRE_REPORT_DISPLAY,
                        SUREFIRE_REPORT_CLEANUP + "mvn test; " + SUREFIRE_REPORT_DISPLAY + " || true",
                        SUREFIRE_REPORT_CLEANUP + "echo hi\nmvn test; " + SUREFIRE_REPORT_DISPLAY):
            self.assertEqual((command, None), prepare_test_command(command))
        with tempfile.TemporaryDirectory() as root:
            command = SUREFIRE_REPORT_CLEANUP + "exit 0; " + SUREFIRE_REPORT_DISPLAY
            prepared, receipt = prepare_test_command(command)
            self.assertIsNotNone(receipt)
            private_receipt = Path(root) / Path(receipt).name
            subprocess.run(["bash", "-c", prepared.replace(receipt, str(private_receipt)).replace("/testbed", root)],
                           check=True)
            self.assertFalse(private_receipt.exists())

    def test_build_exit_receipt_requires_one_complete_bounded_status(self) -> None:
        for raw, status in (("0\n", 0), ("1\n", 1), ("7\n", 7), ("255\n", 255),
                            ("256\n", None), ("-1\n", None), ("0", None), ("a\n0\n", None), ("", None)):
            with self.subTest(raw=raw), patch("polybench_evaluator.run_process", return_value={
                "startError": None, "exitCode": 0, "timedOut": False, "stdout": raw,
            }):
                self.assertEqual(status, read_build_exit_code(Path("docker"), "cid", "/tmp/test", {}, 5))

    def test_raw_javac_errors_are_recognized_without_english_symbol_text(self) -> None:
        for diagnostic in ("Bad.java:3: error: ';' expected", "坏.java:3: 错误: 非法的类型开始",
                           "例.java:3: エラー: 式の開始が不正です", "Bad.java:3:7: compiler.err.expected"):
            for parsed in (0, 1):
                with self.subTest(diagnostic=diagnostic, parsed=parsed):
                    self.assertEqual("compilation-failure", classify_non_test_build_failure(diagnostic, parsed))
        self.assertEqual("none", classify_non_test_build_failure("Bad.java:3: warning: deprecated", 0))

    def test_missing_frozen_plugin_closure_is_an_admission_failure(self) -> None:
        output = """
        [WARNING] Failed to retrieve plugin descriptor for org.apache.rat:apache-rat-plugin
        [INFO] BUILD FAILURE
        [ERROR] No plugin found for prefix 'surefire-report' in the current project
        """

        self.assertEqual(
            "offline-dependency-closure",
            classify_non_test_build_failure(output, parsed_xml_files=0),
        )

    def test_a_compiler_plugin_dependency_failure_is_still_offline_closure(self) -> None:
        output = ("[INFO] BUILD FAILURE\n"
                  "[ERROR] Failed to execute goal org.apache.maven.plugins:maven-compiler-plugin:3:compile "
                  "(default-compile): plugin dependencies could not be resolved; "
                  "the artifact has not been downloaded from it before.")
        self.assertEqual("offline-dependency-closure", classify_non_test_build_failure(output, 1))

    def test_compilation_failure_takes_priority_over_dependency_noise(self) -> None:
        output = """
        [WARNING] Could not transfer artifact example:plugin:pom:1
        [ERROR] COMPILATION ERROR
        [ERROR] cannot find symbol
        """

        self.assertEqual(
            "compilation-failure",
            classify_non_test_build_failure(output, parsed_xml_files=0),
        )

    def test_successful_test_phase_has_no_build_failure_kind(self) -> None:
        output = "[INFO] Tests run: 12, Failures: 0\n[INFO] BUILD SUCCESS"

        self.assertEqual(
            "none", classify_non_test_build_failure(output, parsed_xml_files=1)
        )

    def test_nonfatal_dependency_warning_does_not_override_successful_tests(self) -> None:
        output = """
        [WARNING] Failed to retrieve plugin descriptor for optional:report-plugin
        [INFO] Tests run: 12, Failures: 0
        [INFO] BUILD SUCCESS
        """

        self.assertEqual(
            "none", classify_non_test_build_failure(output, parsed_xml_files=1)
        )


if __name__ == "__main__":
    unittest.main()
