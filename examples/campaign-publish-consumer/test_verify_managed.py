#!/usr/bin/env python3
"""Focused driver regressions with controlled child handles; no JVM or database is started."""
import contextlib
import importlib.util
import io
import json
from pathlib import Path
import subprocess
import tempfile
import unittest
from unittest import mock

SPEC = importlib.util.spec_from_file_location("campaign_verify_managed", Path(__file__).with_name("verify-managed.py"))
VERIFY = importlib.util.module_from_spec(SPEC)
SPEC.loader.exec_module(VERIFY)

class Child:
    pid = 47001

    def __init__(self, waits, kills=()):
        self.waits = iter(waits)
        self.kills = iter(kills)
        self.returncode = None
        self.timeouts = []
        self.kill_calls = 0

    def wait(self, timeout=None):
        if timeout is None:
            raise AssertionError("Owned cleanup must never wait without its original bound")
        self.timeouts.append(timeout)
        result = next(self.waits)
        if isinstance(result, BaseException):
            raise result
        self.returncode = result
        return result

    def poll(self):
        return self.returncode

    def kill(self):
        self.kill_calls += 1
        result = next(self.kills, None)
        if isinstance(result, BaseException):
            raise result

class ManagedCommandTest(unittest.TestCase):
    def run_child(self, child, logs, commands):
        with mock.patch.object(VERIFY.subprocess, "Popen", return_value=child):
            return VERIFY.run_command("controlled", ["owned-child"], logs, commands, {}, timeout=3)

    def test_classpath_separator_is_rejected_before_outputs_or_children(self):
        for malformed in ("installed-jar", "consumer-jar"):
            with self.subTest(malformed=malformed), tempfile.TemporaryDirectory() as temporary:
                root = Path(temporary).resolve()
                package = root / "package"
                lib = package / "lib"
                lib.mkdir(parents=True)
                name = "dependency" + (VERIFY.os.pathsep + "redirect" if malformed == "installed-jar" else "") + ".jar"
                (lib / name).write_bytes(b"controlled installed artifact")
                (package / "classpath.list").write_text("lib/" + name + "\n", encoding="utf-8")
                out = root / "target" / ("output" + (VERIFY.os.pathsep + "redirect" if malformed == "consumer-jar" else ""))
                argv = ["verify-managed.py", "--package", str(package), "--output", str(out),
                        "--database-map", str(root / "not-read.json"),
                        "--compiler-home", str(root / "jdk"), "--java-home", str(root / "jdk")]
                with mock.patch.object(VERIFY, "ROOT", root), mock.patch.object(VERIFY.sys, "argv", argv), \
                        mock.patch.object(VERIFY.subprocess, "Popen") as start_child:
                    with self.assertRaisesRegex(AssertionError, "Classpath entries must be literal"):
                        VERIFY.main()
                start_child.assert_not_called()
                self.assertFalse(out.exists(), "Preflight rejects before creating the output directory")

    def test_classpath_validator_preserves_paths_that_do_not_split(self):
        paths = [Path("installed package") / "lib" / "dependency.jar",
                 Path("owned output") / "managed-campaign-consumer.jar"]
        VERIFY.require_literal_classpath(paths)

    def test_timeout_then_late_zero_exit_never_counts_as_completed(self):
        child = Child([subprocess.TimeoutExpired("owned-child", 3), 0])
        with tempfile.TemporaryDirectory() as root:
            commands = []
            record = self.run_child(child, Path(root), commands)
            self.assertEqual(0, record["exitCode"])
            self.assertTrue(record["timeout"])
            self.assertFalse(record["aliveAfterCleanup"])
            self.assertFalse(VERIFY.command_completed(record))
            self.assertFalse(all(VERIFY.command_completed(item) for item in commands))
            self.assertTrue((Path(root) / "controlled.command.json").is_file())

    def test_completed_nonzero_is_distinct_from_timed_out_expected_failure(self):
        with tempfile.TemporaryDirectory() as root:
            completed = self.run_child(Child([23]), Path(root), [])
            self.assertTrue(VERIFY.command_completed(completed))
            self.assertEqual(23, completed["exitCode"])
        with tempfile.TemporaryDirectory() as root:
            timed_out = self.run_child(Child([subprocess.TimeoutExpired("owned-child", 3), 23]),
                                       Path(root), [])
            self.assertFalse(VERIFY.command_completed(timed_out))

    def test_original_interruption_survives_repeated_cleanup_interruptions(self):
        original = KeyboardInterrupt("original command interruption")
        child = Child([original, KeyboardInterrupt("cleanup wait"), -9],
                      [KeyboardInterrupt("cleanup kill"), None, None])
        with tempfile.TemporaryDirectory() as root:
            commands = []
            with self.assertRaises(KeyboardInterrupt) as raised:
                self.run_child(child, Path(root), commands)
            self.assertIs(original, raised.exception)
            self.assertEqual(3, child.kill_calls)
            self.assertFalse(commands[0]["aliveAfterCleanup"])
            self.assertEqual("KeyboardInterrupt", commands[0]["failureType"])
            self.assertTrue(commands[0]["interruptedDuringCleanup"])
            self.assertFalse(VERIFY.command_completed(commands[0]))
            self.assertTrue((Path(root) / "controlled.command.json").is_file())

    def test_cleanup_interruptions_keep_one_deadline_and_record_unreaped_child(self):
        original = KeyboardInterrupt("original")
        child = Child([original], [KeyboardInterrupt(), KeyboardInterrupt(), KeyboardInterrupt()])
        with tempfile.TemporaryDirectory() as root:
            commands = []
            with mock.patch.object(VERIFY.time, "monotonic", side_effect=[0, 0, 1, 2, 11, 12]):
                with self.assertRaises(KeyboardInterrupt) as raised:
                    self.run_child(child, Path(root), commands)
            self.assertIs(original, raised.exception)
            self.assertEqual(3, child.kill_calls)
            self.assertTrue(commands[0]["aliveAfterCleanup"])
            self.assertTrue(commands[0]["cleanupTimeout"])
            self.assertFalse(VERIFY.command_completed(commands[0]))

    def test_unreaped_timeout_has_bounded_wait_and_cannot_complete(self):
        child = Child([subprocess.TimeoutExpired("owned-child", 3),
                       subprocess.TimeoutExpired("owned-child", 10)])
        with tempfile.TemporaryDirectory() as root:
            record = self.run_child(child, Path(root), [])
            self.assertTrue(record["timeout"])
            self.assertTrue(record["cleanupTimeout"])
            self.assertTrue(record["aliveAfterCleanup"])
            self.assertFalse(VERIFY.command_completed(record))
            self.assertEqual(2, len(child.timeouts))
            self.assertTrue(0 < child.timeouts[1] <= 10)

class ManagedArtifactFenceTest(unittest.TestCase):
    """Exercise the whole CLI with file mutations and no real child process."""

    def candidate(self, mutation=None, corrupt_snapshot=False,
                  command_failure=None, result_write_failure=None, db_cases=None, compile_only=False):
        with tempfile.TemporaryDirectory() as temporary:
            root = Path(temporary).resolve()
            source = root / "example"
            original = source / "src/main/java/Original.java"
            original.parent.mkdir(parents=True)
            original.write_text("class Original {}\n", encoding="utf-8")
            resource = source / "src/main/resources/original.txt"
            resource.parent.mkdir(parents=True)
            resource.write_text("original resource\n", encoding="utf-8")
            package = root / "package"
            lib = package / "lib"
            lib.mkdir(parents=True)
            dependency = lib / "runtime.jar"
            dependency.write_bytes(b"original installed dependency")
            (package / "classpath.list").write_text("lib/runtime.jar\n", encoding="utf-8")
            java_home = root / "jdk"
            (java_home / "bin").mkdir(parents=True)
            for name in ("java", "javac", "jar"):
                (java_home / "bin" / name).write_bytes(b"controlled tool; never executed")
            assignments = root / "assignments.json"
            if not compile_only:
                if db_cases is None:
                    db_cases = {"exact": {"url": "jdbc:postgresql://127.0.0.1:5432/longo_campaign_exact",
                                          "user": "campaign_fixture"}}
                assignments.write_text(json.dumps({"schema": "example.managed-campaign-databases/1",
                                                   "cases": db_cases}), encoding="utf-8")
            (root / "target").mkdir()
            output = root / "target/evidence"
            consumer = output / "managed-campaign-consumer.jar"
            invoked = []

            def controlled_command(name, argv, logs, commands, env, timeout=240):
                invoked.append(name)
                record = {"name": name, "exitCode": 0, "timeout": False, "aliveAfterCleanup": False}
                commands.append(record)
                if name == "runtime-version":
                    (logs / "runtime-version.stderr.log").write_text('openjdk version "25.0.1"\n', encoding="utf-8")
                elif name == "jar":
                    consumer.write_bytes(b"original independent consumer")
                elif name.startswith("exact-"):
                    if name.endswith("-approve") and command_failure is not None:
                        raise command_failure
                    Path(argv[-1]).write_text(json.dumps({"passed": True}), encoding="utf-8")
                    if name.endswith("-init") and mutation in ("consumer-change", "consumer-delete"):
                        if mutation == "consumer-change":
                            consumer.write_bytes(b"replacement independent consumer")
                        else:
                            consumer.unlink()
                    if name.endswith("-approve"):
                        if mutation == "source-add":
                            original.with_name("Added.java").write_text("class Added {}\n", encoding="utf-8")
                        elif mutation == "source-delete":
                            original.unlink()
                        elif mutation == "source-change":
                            original.write_text("class Original { int changed; }\n", encoding="utf-8")
                        elif mutation == "resource-add":
                            resource.with_name("added.txt").write_text("new resource\n", encoding="utf-8")
                        elif mutation == "dependency-change":
                            dependency.write_bytes(b"replacement installed dependency")
                return record

            original_copy = VERIFY.shutil.copy2
            original_write_json = VERIFY.write_json

            def write_evidence(path, value):
                if Path(path) == output / "result.json" and result_write_failure is not None:
                    raise result_write_failure
                return original_write_json(path, value)

            def copy_source(src, dst, *args, **kwargs):
                value = original_copy(src, dst, *args, **kwargs)
                if corrupt_snapshot and Path(dst) == output / "source/src/main/java/Original.java":
                    Path(dst).write_text("class Corrupted {}\n", encoding="utf-8")
                return value

            argv = ["verify-managed.py", "--package", str(package), "--output", str(output),
                    "--database-map", str(assignments), "--java-home", str(java_home),
                    "--compiler-home", str(java_home), "--case", "exact"]
            if compile_only:
                argv.remove("--database-map")
                argv.remove(str(assignments))
                argv.append("--compile-only")
            failure = None
            with mock.patch.object(VERIFY, "ROOT", root), mock.patch.object(VERIFY, "SOURCE", source), \
                    mock.patch.object(VERIFY.sys, "argv", argv), \
                    mock.patch.object(VERIFY, "run_command", side_effect=controlled_command), \
                    mock.patch.object(VERIFY, "write_json", side_effect=write_evidence), \
                    mock.patch.object(VERIFY.shutil, "copy2", side_effect=copy_source), \
                    mock.patch.object(VERIFY.subprocess, "Popen") as start_child:
                try:
                    VERIFY.main()
                except BaseException as problem:
                    failure = problem
                start_child.assert_not_called()
            report = output / "result.json"
            summary = json.loads(report.read_text()) if report.is_file() else None
            return summary, failure, invoked, str(consumer), str(dependency)

    def test_compile_only_needs_no_database(self):
        summary, failure, invoked, _, _ = self.candidate(compile_only=True)
        self.assertIsNone(failure)
        self.assertTrue(summary["compiled"])
        self.assertFalse(summary["executed"])
        self.assertNotIn("exact-01-init", invoked)

    def test_database_assignments_are_local_and_separate_before_starting_children(self):
        valid = {"url": "jdbc:postgresql://127.0.0.1:5432/longo_campaign_exact", "user": "campaign_fixture"}
        for cases in ({}, {"exact": valid, "lost_ack": valid},
                      {"exact": {**valid, "user": "app_owner"}},
                      {"exact": {**valid, "url": valid["url"].replace("127.0.0.1", "external.invalid")}},
                      {"exact": {**valid, "url": valid["url"].replace("5432", "65536")}},
                      {"exact": {**valid, "url": valid["url"].replace("longo_campaign_exact", "postgres")}}):
            with self.subTest(cases=cases):
                summary, failure, invoked, _, _ = self.candidate(db_cases=cases)
                self.assertIsInstance(failure, AssertionError)
                self.assertIsNone(summary)
                self.assertFalse(invoked)

    def test_final_evidence_failure_keeps_original_command_failure(self):
        original = OSError("original controlled command failure")
        secondary = PermissionError("controlled final evidence write failure")
        captured_err = io.StringIO()
        with self.subTest("original command and final evidence both fail"), contextlib.redirect_stderr(captured_err):
            summary, failure, invoked, _, _ = self.candidate(
                command_failure=original, result_write_failure=secondary)
            self.assertIs(failure, original, "Final persistence must not replace the original command failure")
            self.assertIsNone(summary, "A failed final write must not fabricate a successful result")
            self.assertIn("exact-03-approve", invoked)
            notes = getattr(original, "__notes__", ())
            self.assertTrue(any(type(secondary).__name__ in note and str(secondary) in note for note in notes),
                            "The independent persistence failure must remain attached to the original error")
            self.assertIn(type(secondary).__name__, captured_err.getvalue())
            self.assertIn(str(secondary), captured_err.getvalue())
        with self.subTest("final evidence alone fails"):
            summary, failure, invoked, _, _ = self.candidate(result_write_failure=secondary)
            self.assertIs(failure, secondary, "A final write failure without an earlier error must still fail")
            self.assertIsNone(summary)
            self.assertIn("exact-03-approve", invoked)

    def test_unchanged_independent_candidate_passes(self):
        summary, failure, invoked, _, _ = self.candidate()
        self.assertIsNone(failure)
        self.assertTrue(summary["passed"])
        self.assertEqual([], summary["sourceDrift"])
        self.assertEqual([], summary["runtimeDrift"])
        self.assertIn("exact-03-approve", invoked)

    def test_consumer_replacement_or_deletion_invalidates_original_candidate(self):
        for mutation in ("consumer-change", "consumer-delete"):
            with self.subTest(mutation=mutation):
                summary, failure, _, consumer, _ = self.candidate(mutation)
                self.assertIsInstance(failure, AssertionError)
                self.assertFalse(summary["passed"])
                self.assertEqual([consumer], summary["runtimeDrift"])

    def test_source_inventory_and_content_changes_are_all_retained(self):
        expected = {"source-add": "src/main/java/Added.java", "source-delete": "src/main/java/Original.java",
                    "source-change": "src/main/java/Original.java", "resource-add": "src/main/resources/added.txt"}
        for mutation, path in expected.items():
            with self.subTest(mutation=mutation):
                summary, failure, _, _, _ = self.candidate(mutation)
                self.assertIsInstance(failure, AssertionError)
                self.assertIsNotNone(summary, "A deleted source must still produce the unsuccessful evidence summary")
                self.assertFalse(summary["passed"])
                self.assertEqual([path], summary["sourceDrift"])

    def test_installed_dependency_drift_still_invalidates_candidate(self):
        summary, failure, _, _, dependency = self.candidate("dependency-change")
        self.assertIsInstance(failure, AssertionError)
        self.assertFalse(summary["passed"])
        self.assertEqual([dependency], summary["runtimeDrift"])

    def test_corrupted_copy_is_refused_before_compile(self):
        summary, failure, invoked, _, _ = self.candidate(corrupt_snapshot=True)
        self.assertIsInstance(failure, AssertionError)
        self.assertIn("source freeze", str(failure))
        self.assertNotIn("compile", invoked)
        self.assertIsNone(summary)


if __name__ == "__main__":
    unittest.main()
