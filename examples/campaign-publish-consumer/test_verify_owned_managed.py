#!/usr/bin/env python3
"""Owned campaign CLI preflight: reject ambiguous runtime paths before database work."""
from __future__ import annotations

import contextlib
import importlib.util
import io
import json
import os
from pathlib import Path
import signal
import sys
import tempfile
import unittest
from unittest import mock

SOURCE = Path(__file__).with_name("verify-owned-managed.py")
spec = importlib.util.spec_from_file_location("campaign_owned_verifier", SOURCE)
verifier = importlib.util.module_from_spec(spec)
spec.loader.exec_module(verifier)


class OwnedClasspathPreflightTest(unittest.TestCase):
    def invoke(self, variant, command_failure=None, result_write_failure=None,
               password_unlink_failure=None, runtime_digest_failure=None):
        with tempfile.TemporaryDirectory() as directory:
            root = Path(directory).resolve()
            java, pg = root / "java", root / "pg"
            java.touch()
            pg.mkdir()
            dependency = root / "dependency.jar"
            dependency.write_bytes(b"controlled-preflight-input")
            consumer = root / ("consumer" + os.pathsep + "split.jar" if variant == "consumer" else "consumer.jar")
            if variant == "directory":
                consumer.mkdir()
            else:
                consumer.write_bytes(b"controlled-preflight-input")
            classpath = root / "classpath.txt"
            classpath.write_text(str(dependency))
            evidence = root / "evidence"
            argv = ["verify-owned-managed.py", "--java", str(java), "--pg-bin", str(pg),
                    "--consumer-jar", str(consumer), "--runtime-classpath-file", str(classpath),
                    "--evidence-dir", str(evidence), "--cases", "normal"]
            if variant == "duplicate":
                classpath.write_text(str(dependency) + os.pathsep + str(dependency))
            original_command = command_failure if command_failure is not None else RuntimeError("Controlled preflight boundary")
            original_write_text, original_unlink = Path.write_text, Path.unlink
            original_digest = verifier.digest
            evidence_writes, finalization_attempts = [], []
            dependency_digest_reads = 0
            captured_out, captured_err = io.StringIO(), io.StringIO()

            def persist(path, data, *args, **kwargs):
                if path == evidence / "result.json":
                    evidence_writes.append(json.loads(data))
                    if len(evidence_writes) > 1:
                        finalization_attempts.append("result-save")
                        if result_write_failure is not None:
                            raise result_write_failure
                return original_write_text(path, data, *args, **kwargs)

            def remove_password(path, *args, **kwargs):
                if path == evidence / "owned-postgres-password":
                    finalization_attempts.append("password-unlink")
                    if password_unlink_failure is not None:
                        raise password_unlink_failure
                return original_unlink(path, *args, **kwargs)

            def inspect_digest(path):
                nonlocal dependency_digest_reads
                if path == dependency:
                    dependency_digest_reads += 1
                    if dependency_digest_reads > 1:
                        finalization_attempts.append("runtime-digest")
                        if runtime_digest_failure is not None:
                            raise runtime_digest_failure
                return original_digest(path)

            old_mask = os.umask(0o077)
            handlers = {number: signal.getsignal(number) for number in (signal.SIGTERM, signal.SIGINT)}
            try:
                with mock.patch.object(sys, "argv", argv), mock.patch.object(
                        verifier.subprocess, "Popen", side_effect=original_command) as start, \
                        mock.patch.object(Path, "write_text", autospec=True, side_effect=persist), \
                        mock.patch.object(Path, "unlink", autospec=True, side_effect=remove_password), \
                        mock.patch.object(verifier, "digest", side_effect=inspect_digest), \
                        contextlib.redirect_stdout(captured_out), contextlib.redirect_stderr(captured_err):
                    raised = None
                    try:
                        code = verifier.main()
                    except SystemExit as failure:
                        code = failure.code
                    except BaseException as failure:
                        raised, code = failure, None
                    self.assertIsNone(raised, "Final evidence failure must preserve the driver's unsuccessful return contract")
                    if variant == "valid":
                        self.assertEqual(code, 1)
                        start.assert_called_once()
                        self.assertTrue((evidence / "result.json").is_file())
                        if result_write_failure is not None:
                            self.assertFalse(evidence_writes[-1]["passed"])
                            self.assertEqual(evidence_writes[-1]["failure"],
                                             {"type": type(original_command).__name__, "message": str(original_command)})
                            self.assertEqual(["password-unlink", "runtime-digest", "result-save"], finalization_attempts)
                            self.assertEqual(2, len(evidence_writes))
                            self.assertIn(str(original_command), captured_err.getvalue())
                            for secondary in (password_unlink_failure, runtime_digest_failure, result_write_failure):
                                self.assertIn(type(secondary).__name__, captured_err.getvalue())
                                self.assertIn(str(secondary), captured_err.getvalue())
                            self.assertFalse(json.loads((evidence / "result.json").read_text())["passed"])
                            self.assertFalse(json.loads(captured_out.getvalue())["passed"])
                    else:
                        self.assertEqual(code, 2)
                        start.assert_not_called()
                        self.assertFalse(evidence.exists())
            finally:
                os.umask(old_mask)
                for number, handler in handlers.items():
                    signal.signal(number, handler)

    def test_final_persistence_failure_keeps_original_command_and_exit_one(self):
        self.invoke("valid", command_failure=OSError("original owned command unavailable"),
                    password_unlink_failure=PermissionError("owned password removal unavailable"),
                    runtime_digest_failure=OSError("owned final runtime digest unavailable"),
                    result_write_failure=PermissionError("owned final evidence write unavailable"))

    def test_consumer_separator_is_rejected_before_database_work(self):
        self.invoke("consumer")

    def test_duplicate_runtime_jar_is_rejected_before_database_work(self):
        self.invoke("duplicate")

    def test_directory_with_jar_suffix_is_rejected_before_database_work(self):
        self.invoke("directory")

    def test_literal_files_reach_the_controlled_process_boundary(self):
        self.invoke("valid")


if __name__ == "__main__":
    unittest.main()
