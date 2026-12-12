from __future__ import annotations

import argparse
import contextlib
import decimal
import io
import json
import os
import stat
import shutil
import subprocess
import sys
import tempfile
import unittest
from pathlib import Path
from unittest.mock import patch

import deepseek_pair as pair
from evaluation_fixtures import write_temporal_evidence


class DeepSeekPairTest(unittest.TestCase):
    def test_python_runtime_rejects_cli_before_argument_parsing(self) -> None:
        with patch.object(pair.sys, "version_info", (3, 9, 6)), patch.object(
            pair, "parse_arguments", side_effect=AssertionError("argument parsing reached before version admission"),
        ):
            with self.assertRaisesRegex(pair.PairError, r"requires Python >=3\.10.*3\.9\.6"):
                pair.main()

    def test_python_runtime_rejects_direct_paid_planning_before_side_effects(self) -> None:
        with tempfile.TemporaryDirectory() as directory:
            root = Path(directory)
            manifest = self.write_manifest(root, "development", ["offline-task"])
            arguments = self.arguments(manifest, "development")
            arguments.output = str(root / "paid-run")
            arguments.skip_product_build = False
            facts = pair.manifest_facts(manifest, "development", [])
            for entry in ("experiment_plan", "run_pair"):
                with self.subTest(entry=entry), patch.object(pair.sys, "version_info", (3, 9, 6)), patch.object(
                    pair, "run_process", side_effect=AssertionError("build reached before version admission"),
                ) as process, patch.object(
                    pair, "require_model_environment", side_effect=AssertionError("credential admission reached"),
                ) as credential, patch.object(
                    pair, "provider_meter_run", side_effect=AssertionError("Provider boundary reached"),
                ) as meter:
                    with self.assertRaisesRegex(pair.PairError, r"requires Python >=3\.10.*3\.9\.6"):
                        if entry == "experiment_plan":
                            pair.experiment_plan(arguments, facts)
                        else:
                            pair.run_pair(arguments)
                    process.assert_not_called()
                    credential.assert_not_called()
                    meter.assert_not_called()
                    self.assertFalse(Path(arguments.output).exists())

    def test_python_runtime_minimum_version_accepts_pair_plan(self) -> None:
        with tempfile.TemporaryDirectory() as directory:
            manifest = self.write_manifest(Path(directory), "development", ["offline-task"])
            arguments = self.arguments(manifest, "development")
            # This exercises the version-admission boundary, not another installed interpreter.
            for version in ((3, 10, 0), (3, 12, 13)):
                with self.subTest(version=version), patch.object(pair.sys, "version_info", version):
                    plan = pair.pair_plan(arguments)
                    self.assertEqual(["offline-task"], plan["manifest"]["tasks"])
                    self.assertEqual(arguments.model, plan["modelProfile"]["model"])

    def test_python_runtime_shell_gate_checks_controller_before_tests(self) -> None:
        with tempfile.TemporaryDirectory() as directory:
            root = Path(directory)
            calls = root / "python-argv.json"
            interpreter = root / "unsupported-python"
            controller = str(pair.ROOT / "evals/code/deepseek_pair.py")
            interpreter.write_text(
                f"#!{sys.executable}\n"
                "import json, pathlib, sys\n"
                f"pathlib.Path({str(calls)!r}).write_text(json.dumps(sys.argv[1:]))\n"
                f"if sys.argv[1:] == [{controller!r}, '--help']:\n"
                "    print('DeepSeek paired evaluation requires Python >=3.10; found 3.9.6', file=sys.stderr)\n"
                "    raise SystemExit(2)\n"
                "raise SystemExit(86)\n",
                encoding="utf-8",
            )
            interpreter.chmod(0o700)
            npx = root / "npx"
            npx.write_text("#!/bin/sh\nexit 87\n", encoding="utf-8")
            npx.chmod(0o700)
            completed = subprocess.run(
                ["/bin/sh", str(pair.ROOT / "scripts/verify-deepseek-pair.sh")],
                env={"PYTHON": str(interpreter), "PATH": str(root) + os.pathsep + os.defpath},
                capture_output=True, text=True, timeout=10, check=False,
            )
            self.assertEqual(2, completed.returncode, completed.stderr)
            self.assertEqual([controller, "--help"], json.loads(calls.read_text(encoding="utf-8")))
            self.assertIn("requires Python >=3.10; found 3.9.6", completed.stderr)

    def test_temporal_ledger_cli_keeps_synthetic_records_below_promotion(self) -> None:
        with tempfile.TemporaryDirectory() as directory:
            evidence = write_temporal_evidence(Path(directory))
            command = [sys.executable, str(pair.ROOT / "evals/code/deepseek_pair.py"),
                       "audit-temporal-held-out"]
            for path in evidence:
                command.extend(["--evidence", str(path)])
            completed = subprocess.run(
                command, cwd=pair.ROOT, capture_output=True, text=True, timeout=30,
                env={"PATH": os.defpath, "PYTHONDONTWRITEBYTECODE": "1"}, check=False,
            )
            self.assertEqual(0, completed.returncode, completed.stderr)
            observed = json.loads(completed.stdout)
            self.assertEqual(2, observed["summary"]["distinctPublicTemporalTasks"])
            self.assertEqual(0, observed["summary"]["privateHeldOutTasks"])
            self.assertEqual(3, observed["summary"]["additionalExplorationRecords"])
            self.assertIsNone(observed["overallSuccessRate"])
            self.assertFalse(observed["admission"]["defaultHarnessPromotionAllowed"])
            self.assertFalse(observed["admission"]["modelRankingAllowed"])
            self.assertTrue(all(task["taskId"].startswith("synthetic-temporal-")
                                for task in observed["tasks"]))

    def test_synthetic_temporal_ledger_preserves_public_evidence_limits(self) -> None:
        with tempfile.TemporaryDirectory() as directory:
            observed = pair.temporal_held_out_ledger(write_temporal_evidence(Path(directory)))

        self.assertEqual("public-temporal-dogfood", observed["evidenceClass"])
        self.assertEqual(2, observed["summary"]["distinctPublicTemporalTasks"])
        self.assertEqual(0, observed["summary"]["privateHeldOutTasks"])
        self.assertEqual(9, observed["summary"]["declaredModelRuns"])
        self.assertEqual(9, observed["summary"]["identifiedAttempts"])
        self.assertEqual(0, observed["summary"]["realModelRuns"])
        self.assertEqual(1, observed["summary"]["verifiedTaskSuccesses"])
        self.assertEqual(
            ["deepseek-v4-flash", "deepseek-v4-pro"],
            observed["summary"]["models"],
        )
        self.assertFalse(observed["summary"]["rawArtifactsRetainedInRepository"])
        self.assertFalse(observed["summary"]["recomputableFromRepository"])
        self.assertFalse(observed["admission"]["realDogfoodObserved"])
        self.assertFalse(observed["admission"]["privateHeldOutRequirementMet"])
        self.assertFalse(observed["admission"]["defaultHarnessPromotionAllowed"])
        self.assertFalse(observed["admission"]["modelRankingAllowed"])

    def test_temporal_ledger_checks_raw_attempt_count_and_unique_identity(self):
        with tempfile.TemporaryDirectory() as directory:
            paths = write_temporal_evidence(Path(directory))
            original = pair.load_json(paths[0])
            original["execution"]["realModelRuns"] = 100
            paths[0].write_bytes(pair.canonical(original))
            with self.assertRaisesRegex(pair.PairError, "attempt count"):
                pair.temporal_held_out_ledger(paths)
            original["execution"]["realModelRuns"] = 2
            original["attempts"][1]["trajectorySha256"] = original["attempts"][0]["trajectorySha256"]
            paths[0].write_bytes(pair.canonical(original))
            with self.assertRaisesRegex(pair.PairError, "duplicate trajectory"):
                pair.temporal_held_out_ledger(paths)

    def test_temporal_ledger_rejects_duplicate_tasks_and_false_success_aggregates(self) -> None:
        with tempfile.TemporaryDirectory() as directory:
            root = Path(directory)
            evidence = {
                "schemaVersion": 1,
                "kind": "compileflow.deepseek-temporal-held-out-dogfood-audit",
                "purpose": "held-out",
                "task": {
                    "id": "task-one",
                    "contamination": {"origin": "upstream-public-temporal"},
                },
                "execution": {
                    "realModelRuns": 1,
                    "verifiedTaskSuccesses": 1,
                    "sourceEvidenceRetention": "local-ephemeral",
                },
                "flash": {
                    "model": "deepseek-v4-flash",
                    "verifiedTaskSuccess": False,
                },
            }
            first = root / "first.json"
            second = root / "second.json"
            first.write_text(json.dumps(evidence), encoding="utf-8")
            second.write_text(json.dumps(evidence), encoding="utf-8")

            with self.assertRaisesRegex(pair.PairError, "verified-success aggregate"):
                pair.temporal_held_out_ledger([first])
            evidence["execution"]["verifiedTaskSuccesses"] = 0
            first.write_text(json.dumps(evidence), encoding="utf-8")
            second.write_text(json.dumps(evidence), encoding="utf-8")
            with self.assertRaisesRegex(pair.PairError, "duplicate temporal held-out task"):
                pair.temporal_held_out_ledger([first, second])

    def test_product_screen_cli_needs_no_unused_baseline_identity(self) -> None:
        parser = argparse.ArgumentParser()
        pair.add_polybench_arguments(parser, output=True, paired=False)

        arguments = parser.parse_args([
            "--materialized", "/tmp/materialized",
            "--task", "google__gson-2549",
            "--runtime", "/opt/homebrew/bin/podman",
            "--output", "/tmp/screen",
            "--offline-evidence", "/tmp/offline-envelope.json",
            "--provider-fingerprint", "deepseek-official-api-v1",
            "--toolchain-fingerprint", "jdk17-bun1.3.14",
            "--candidate-revision", "longo-product-screen-v1",
            "--cpus", "2", "--memory", "2g", "--pids", "256",
        ])

        self.assertEqual("not-executed-single-product-screen", arguments.baseline_revision)
        self.assertEqual("minimal-product", arguments.pair_kind)
        self.assertIsNone(arguments.experiment_variable)
        self.assertEqual({"cpus": "2", "memory": "2g", "pids": 256}, pair.polybench_resources(arguments))

    def test_product_screen_plan_is_diagnostic_single_arm_only(self) -> None:
        with tempfile.TemporaryDirectory() as directory:
            arguments = self.polybench_arguments(Path(directory))
            facts = {
                "corpusId": "polybench-development-v1",
                "purpose": "development",
                "materializedMetadataSha256": "a" * 64,
                "tasks": ["google__gson-2549"],
            }
            with patch.object(pair, "polybench_facts", return_value=facts):
                observed = pair.polybench_screen_plan(arguments)

            self.assertEqual("compileflow.deepseek-product-screen-plan", observed["kind"])
            self.assertEqual({"candidate"}, set(observed["arms"]))
            self.assertEqual({"candidate"}, set(observed["_adapterArgv"]))
            self.assertFalse(observed["execution"]["screen"]["pairedComparison"])
            self.assertFalse(observed["execution"]["screen"]["promotionEligible"])
            self.assertNotIn("armOrderByTask", observed["execution"])

    def test_reads_one_owner_private_credential_file_without_putting_the_secret_in_argv(self) -> None:
        with tempfile.TemporaryDirectory() as directory, patch.dict(os.environ, {}, clear=True):
            credential_file = Path(directory) / "deepseek.key"
            credential_file.write_text("test-only-secret\n", encoding="utf-8")
            credential_file.chmod(stat.S_IRUSR | stat.S_IWUSR)
            arguments = argparse.Namespace(
                credential_file=str(credential_file.resolve()),
                reasoning_effort="high",
                max_output_tokens=8192,
            )

            pair.require_model_environment(arguments)

            self.assertEqual("test-only-secret", os.environ["DEEPSEEK_API_KEY"])
            self.assertNotIn("test-only-secret", json.dumps(vars(arguments)))

    def test_reads_one_piped_credential_without_a_plaintext_file_or_argument(self) -> None:
        arguments = argparse.Namespace(
            credential_file=None,
            credential_stdin=True,
            reasoning_effort="high",
            max_output_tokens=8192,
        )
        pipe = io.TextIOWrapper(io.BytesIO(b"piped-test-only-secret\n"), encoding="utf-8")
        with patch.dict(os.environ, {}, clear=True), patch.object(sys, "stdin", pipe):
            pair.require_model_environment(arguments)

            self.assertEqual("piped-test-only-secret", os.environ["DEEPSEEK_API_KEY"])
            self.assertNotIn("piped-test-only-secret", json.dumps(vars(arguments)))

    def test_rejects_ambiguous_or_multiline_piped_credentials(self) -> None:
        arguments = argparse.Namespace(
            credential_file=None,
            credential_stdin=True,
            reasoning_effort="high",
            max_output_tokens=8192,
        )
        pipe = io.TextIOWrapper(io.BytesIO(b"first\nsecond\n"), encoding="utf-8")
        with patch.dict(os.environ, {}, clear=True), patch.object(sys, "stdin", pipe), self.assertRaisesRegex(
            pair.PairError, "one bounded credential line"
        ):
            pair.require_model_environment(arguments)

        pipe = io.TextIOWrapper(io.BytesIO(b"piped-test-only-secret\n"), encoding="utf-8")
        with patch.dict(os.environ, {"DEEPSEEK_API_KEY": "ambient"}, clear=True), patch.object(
            sys, "stdin", pipe
        ), self.assertRaisesRegex(pair.PairError, "exactly one"):
            pair.require_model_environment(arguments)

        with patch.object(sys.stdin, "isatty", return_value=True), self.assertRaisesRegex(
            pair.PairError, "non-interactive pipe"
        ):
            pair.credential_from_stdin()

    def test_rejects_an_invalid_pair_plan_before_reading_piped_credentials(self) -> None:
        with tempfile.TemporaryDirectory() as directory, patch.dict(os.environ, {}, clear=True):
            root = Path(directory)
            manifest = self.write_manifest(root, "development", ["task-one"])
            arguments = self.arguments(manifest, "held-out")
            arguments.output = str(root / "pair-output")
            arguments.credential_file = None
            arguments.credential_stdin = True
            arguments.skip_product_build = True
            raw = io.BytesIO(b"must-remain-unread\n")
            pipe = io.TextIOWrapper(raw, encoding="utf-8")

            with patch.object(sys, "stdin", pipe), self.assertRaisesRegex(pair.PairError, "manifest purpose"):
                pair.run_pair(arguments)

            self.assertEqual(0, raw.tell())

    def test_held_out_rejects_failed_or_missing_development_before_reading_credentials(self) -> None:
        with tempfile.TemporaryDirectory() as directory, patch.dict(os.environ, {}, clear=True):
            root = Path(directory)
            manifest = self.write_manifest(root, "held-out", ["task-one"])
            arguments = self.arguments(manifest, "held-out")
            arguments.output = str(root / "pair-output")
            arguments.credential_file = None
            arguments.credential_stdin = True
            arguments.skip_product_build = True
            arguments.development_evidence = None
            arguments.minimum_development_tasks = 5
            raw = io.BytesIO(b"must-remain-unread\n")
            pipe = io.TextIOWrapper(raw, encoding="utf-8")

            with patch.object(sys, "stdin", pipe), self.assertRaisesRegex(
                pair.PairError, "require --development-evidence"
            ):
                pair.run_pair(arguments)

            self.assertEqual(0, raw.tell())
            self.assertFalse((root / "pair-output").exists())

            failed = self.result("development", [f"dev-{index}" for index in range(5)])
            failed["comparison"]["candidate"]["unknownOperations"] = 1
            failed["comparisonSha256"] = pair.sha256_evidence(failed["comparison"])
            self.assertFalse(pair.pair_quality(failed, "development")["observedQualityPassed"])
            failed_path = root / "failed-development.json"
            failed_path.write_bytes(pair.canonical(failed) + b"\n")
            arguments.development_evidence = str(failed_path)
            raw.seek(0)
            with patch.object(sys, "stdin", pipe), self.assertRaisesRegex(
                pair.PairError, "development quality gate failed"
            ):
                pair.run_pair(arguments)
            self.assertEqual(0, raw.tell())

    def test_held_out_requires_budget_proof_even_for_a_frozen_winning_candidate(self) -> None:
        with tempfile.TemporaryDirectory() as directory:
            root = Path(directory)
            manifest = self.write_manifest(root, "held-out", ["task-one"])
            arguments = self.arguments(manifest, "held-out")
            arguments.minimum_development_tasks = 5
            development = self.result("development", [f"dev-{index}" for index in range(5)])
            held_out_plan = pair.pair_plan(arguments)
            development["plan"]["modelProfile"] = held_out_plan["modelProfile"]
            for key in ("seedLabel", "executionProfile", "networkPolicy", "toolchainFingerprint"):
                development["plan"]["execution"][key] = held_out_plan["execution"][key]
            for arm in ("baseline", "candidate"):
                development["plan"]["arms"][arm] = {
                    key: value
                    for key, value in held_out_plan["arms"][arm].items()
                    if key != "experiment"
                }
                for item in development["comparison"]["pairs"]:
                    item[f"{arm}Harness"] = {
                        "id": held_out_plan["arms"][arm]["harness"],
                        "revision": held_out_plan["arms"][arm]["revision"],
                        "variant": held_out_plan["arms"][arm]["variant"],
                    }
            development["planSha256"] = pair.sha256_evidence(development["plan"])
            development["comparisonSha256"] = pair.sha256_evidence(development["comparison"])
            development_path = root / "development.json"
            development_path.write_bytes(pair.canonical(development) + b"\n")
            arguments.development_evidence = str(development_path)

            quality = pair.pair_quality(development, "development")
            self.assertTrue(quality["observedQualityPassed"])
            self.assertFalse(quality["passed"])
            with self.assertRaisesRegex(pair.PairError, "cumulative Run budget comparability is unverified"):
                pair.development_admission_plan_facts(arguments, held_out_plan)

            development["comparison"]["candidate"]["unknownOperations"] = 1
            development["comparisonSha256"] = pair.sha256_evidence(development["comparison"])
            self.assertFalse(pair.pair_quality(development, "development")["observedQualityPassed"])
            development_path.write_bytes(pair.canonical(development) + b"\n")
            with self.assertRaisesRegex(pair.PairError, "development quality gate failed"):
                pair.development_admission_plan_facts(arguments, held_out_plan)

            development["comparison"]["candidate"]["unknownOperations"] = 0
            development["plan"]["arms"]["candidate"]["revision"] = "different-candidate"
            for item in development["comparison"]["pairs"]:
                item["candidateHarness"]["revision"] = "different-candidate"
            development["planSha256"] = pair.sha256_evidence(development["plan"])
            development["comparisonSha256"] = pair.sha256_evidence(development["comparison"])
            development_path.write_bytes(pair.canonical(development) + b"\n")
            with self.assertRaisesRegex(pair.PairError, "differs from the frozen"):
                pair.development_admission_plan_facts(arguments, held_out_plan)

    def test_private_held_out_requires_external_sealed_unseen_attestation(self) -> None:
        with tempfile.TemporaryDirectory() as directory:
            root = Path(directory)
            manifest = self.write_manifest(root, "held-out", ["task-one"])
            arguments = self.arguments(manifest, "held-out")
            plan = pair.pair_plan(arguments)

            with self.assertRaisesRegex(pair.PairError, "require --held-out-attestation"):
                pair.private_held_out_intake_facts(arguments, plan)

            attestation = self.write_held_out_attestation(manifest, ["task-one"])
            arguments.held_out_attestation = str(attestation)
            facts = pair.private_held_out_intake_facts(arguments, plan)
            self.assertTrue(facts["independentSource"])
            self.assertTrue(facts["privateSource"])
            self.assertTrue(facts["candidateUnseenBeforeFreeze"])
            self.assertTrue(facts["verifierSealedBeforeExecution"])
            self.assertEqual(1, facts["selectedTasks"])

            loaded, manifest_root = pair.load_manifest(manifest)
            prompt = manifest_root / loaded["tasks"][0]["promptFile"]
            prompt.write_text(prompt.read_text(encoding="utf-8") + "\nchanged", encoding="utf-8")
            with self.assertRaisesRegex(pair.PairError, "does not bind the selected sealed corpus"):
                pair.private_held_out_intake_facts(arguments, plan)

    def test_independent_owner_can_offline_seal_private_held_out_without_a_credential(self) -> None:
        with tempfile.TemporaryDirectory() as directory, patch.dict(os.environ, {}, clear=True):
            root = Path(directory)
            manifest = self.write_manifest(root, "held-out", ["task-one", "task-two"])
            attestation = root / "held-out-attestation.json"
            seal_arguments = argparse.Namespace(
                manifest=str(manifest), task=["task-two"], issuer="independent-eval-owner",
                output=str(attestation), confirm_independent_source=True,
                confirm_private_source=True, confirm_candidate_unseen_before_freeze=True,
                confirm_verifier_sealed_before_execution=True,
            )

            with contextlib.redirect_stdout(io.StringIO()) as output:
                self.assertEqual(0, pair.seal_private_held_out(seal_arguments))

            summary = json.loads(output.getvalue())
            self.assertFalse(summary["credentialRead"])
            self.assertFalse(summary["modelExecuted"])
            self.assertEqual(1, summary["selectedTasks"])
            self.assertEqual(0o600, stat.S_IMODE(attestation.stat().st_mode))

            arguments = self.arguments(manifest, "held-out")
            arguments.task = ["task-two"]
            plan = pair.pair_plan(arguments)
            arguments.held_out_attestation = str(attestation)
            facts = pair.private_held_out_intake_facts(arguments, plan)
            self.assertEqual(summary["corpusSealSha256"], facts["corpusSealSha256"])
            self.assertEqual(1, facts["selectedTasks"])

            with self.assertRaisesRegex(pair.PairError, "already exists"):
                pair.seal_private_held_out(seal_arguments)

    def test_offline_seal_requires_every_explicit_provenance_confirmation(self) -> None:
        with tempfile.TemporaryDirectory() as directory:
            root = Path(directory)
            manifest = self.write_manifest(root, "held-out", ["task-one"])
            arguments = argparse.Namespace(
                manifest=str(manifest), task=[], issuer="independent-eval-owner",
                output=str(root / "held-out-attestation.json"), confirm_independent_source=True,
                confirm_private_source=True, confirm_candidate_unseen_before_freeze=False,
                confirm_verifier_sealed_before_execution=True,
            )

            with self.assertRaisesRegex(pair.PairError, "all private held-out provenance"):
                pair.seal_private_held_out(arguments)
            self.assertFalse(Path(arguments.output).exists())

    def test_private_held_out_rejects_relabelled_public_temporal_tasks(self) -> None:
        with tempfile.TemporaryDirectory() as directory:
            root = Path(directory)
            manifest = self.write_manifest(root, "held-out", ["public-temporal-task"])
            value = json.loads(manifest.read_text(encoding="utf-8"))
            value["tasks"][0]["contamination"] = {
                "origin": "upstream",
                "trainingRisk": "low-not-zero-temporal-public",
                "benchmarkEligible": True,
            }
            manifest.write_text(json.dumps(value), encoding="utf-8")
            arguments = self.arguments(manifest, "held-out")
            plan = pair.pair_plan(arguments)
            attestation = self.write_held_out_attestation(manifest, ["public-temporal-task"])
            arguments.held_out_attestation = str(attestation)

            with self.assertRaisesRegex(pair.PairError, "derived from a private source"):
                pair.private_held_out_intake_facts(arguments, plan)

    def test_private_held_out_attestation_fails_before_output_or_credential_read(self) -> None:
        with tempfile.TemporaryDirectory() as directory, patch.dict(os.environ, {}, clear=True):
            root = Path(directory)
            manifest = self.write_manifest(root, "held-out", ["task-one"])
            development = self.result("development", [f"dev-{index}" for index in range(5)])
            development_path = root / "development.json"
            development_path.write_bytes(pair.canonical(development) + b"\n")
            arguments = self.arguments(manifest, "held-out")
            arguments.output = str(root / "pair-output")
            arguments.credential_file = None
            arguments.credential_stdin = True
            arguments.skip_product_build = True
            arguments.development_evidence = str(development_path)
            arguments.minimum_development_tasks = 5
            raw = io.BytesIO(b"must-remain-unread\n")
            pipe = io.TextIOWrapper(raw, encoding="utf-8")

            with patch.object(sys, "stdin", pipe), self.assertRaisesRegex(
                pair.PairError, "require --held-out-attestation"
            ):
                pair.private_held_out_intake_facts(arguments, pair.pair_plan(arguments))
            self.assertEqual(0, raw.tell())
            self.assertFalse((root / "pair-output").exists())

            with patch.object(sys, "stdin", pipe), self.assertRaisesRegex(
                pair.PairError, "cumulative Run budget comparability is unverified"
            ):
                pair.run_pair(arguments)

            self.assertEqual(0, raw.tell())
            self.assertFalse((root / "pair-output").exists())

    def test_rejects_credential_files_that_are_shared_symlinked_or_ambiguous(self) -> None:
        with tempfile.TemporaryDirectory() as directory:
            root = Path(directory)
            credential_file = root / "deepseek.key"
            credential_file.write_text("test-only-secret\n", encoding="utf-8")
            arguments = argparse.Namespace(
                credential_file=str(credential_file.resolve()),
                reasoning_effort="high",
                max_output_tokens=8192,
            )
            credential_file.chmod(stat.S_IRUSR | stat.S_IWUSR | stat.S_IRGRP)
            with patch.dict(os.environ, {}, clear=True), self.assertRaisesRegex(pair.PairError, "owner-private"):
                pair.require_model_environment(arguments)

            credential_file.chmod(stat.S_IRUSR | stat.S_IWUSR)
            symlink = root / "deepseek-link.key"
            symlink.symlink_to(credential_file)
            arguments.credential_file = str(symlink.absolute())
            with patch.dict(os.environ, {}, clear=True), self.assertRaisesRegex(pair.PairError, "owner-private"):
                pair.require_model_environment(arguments)

            arguments.credential_file = str(credential_file.resolve())
            with patch.dict(os.environ, {"DEEPSEEK_API_KEY": "ambient"}, clear=True), self.assertRaisesRegex(
                pair.PairError, "exactly one"
            ):
                pair.require_model_environment(arguments)

    def test_plan_is_flash_first_secret_free_and_profile_bound(self) -> None:
        with tempfile.TemporaryDirectory() as directory:
            manifest = self.write_manifest(Path(directory), "development", ["task-one"])
            plan = pair.pair_plan(self.arguments(manifest, "development"))

        public = {key: value for key, value in plan.items() if key != "_adapterArgv"}
        encoded = json.dumps(public, sort_keys=True)
        self.assertEqual("deepseek-v4-flash", public["modelProfile"]["model"])
        self.assertEqual("high", public["modelProfile"]["reasoningEffort"])
        self.assertNotIn("DEEPSEEK_API_KEY", encoded)
        self.assertNotIn("_adapterArgv", public)
        candidate = plan["_adapterArgv"]["candidate"]
        self.assertEqual("deepseek", candidate[candidate.index("--expected-provider") + 1])
        self.assertEqual("high", candidate[candidate.index("--expected-reasoning-effort") + 1])
        self.assertIn(":longo-product-host", candidate)
        self.assertIn("-Dexec.classpathScope=runtime", candidate)
        self.assertIn("-Dexec.cleanupDaemonThreads=false", candidate)
        self.assertNotIn(":longo-app-server", candidate)
        self.assertNotIn("-Dexec.classpathScope=test", candidate)

    def test_plan_rejects_wrong_purpose_and_unbound_candidate(self) -> None:
        with tempfile.TemporaryDirectory() as directory:
            manifest = self.write_manifest(Path(directory), "development", ["task-one"])
            wrong = self.arguments(manifest, "held-out")
            with self.assertRaisesRegex(pair.PairError, "manifest purpose"):
                pair.pair_plan(wrong)

            unbound = self.arguments(manifest, "development")
            unbound.candidate_adapter_argv = json.dumps([
                "bun", str(pair.PRODUCT_ADAPTER), "--runtime-command", "false",
            ])
            with self.assertRaisesRegex(pair.PairError, "must bind"):
                pair.pair_plan(unbound)

    def test_product_ablation_binds_one_variable_and_two_product_arms(self) -> None:
        with tempfile.TemporaryDirectory() as directory:
            manifest = self.write_manifest(Path(directory), "development", ["task-one"])
            arguments = self.arguments(manifest, "development")
            arguments.pair_kind = "product-ablation"
            arguments.experiment_id = "budget-aware-v1"
            arguments.experiment_variable = "context-projection"
            arguments.baseline_arm = "capacity-v1"
            arguments.candidate_arm = "budget-aware-v1"
            plan = pair.pair_plan(arguments)

        self.assertEqual("product-ablation", plan["pairKind"])
        for arm, expected in (
            ("baseline", "capacity-v1"),
            ("candidate", "budget-aware-v1"),
        ):
            self.assertEqual("longo-app-protocol", plan["arms"][arm]["harness"])
            self.assertEqual(expected, plan["arms"][arm]["experiment"]["arm"])
            argv = plan["_adapterArgv"][arm]
            self.assertEqual(expected, argv[argv.index("--context-projection-arm") + 1])

    def test_request_shape_ablation_binds_only_the_request_shape_arm(self) -> None:
        with tempfile.TemporaryDirectory() as directory:
            manifest = self.write_manifest(Path(directory), "development", ["task-one"])
            arguments = self.arguments(manifest, "development")
            arguments.pair_kind = "product-ablation"
            arguments.experiment_id = "stable-task-prefix-v1"
            arguments.experiment_variable = "request-shape"
            arguments.baseline_arm = "canonical-v1"
            arguments.candidate_arm = "stable-task-prefix-v1"
            plan = pair.pair_plan(arguments)

        for arm, expected in (
            ("baseline", "canonical-v1"),
            ("candidate", "stable-task-prefix-v1"),
        ):
            argv = plan["_adapterArgv"][arm]
            self.assertEqual(expected, argv[argv.index("--request-shape-arm") + 1])
            self.assertNotIn("--context-projection-arm", argv)

    def test_budget_aware_context_ablation_is_a_bound_product_arm(self) -> None:
        with tempfile.TemporaryDirectory() as directory:
            manifest = self.write_manifest(Path(directory), "development", ["task-one"])
            arguments = self.arguments(manifest, "development")
            arguments.pair_kind = "product-ablation"
            arguments.experiment_id = "budget-aware-v1"
            arguments.experiment_variable = "context-projection"
            arguments.baseline_arm = "capacity-v1"
            arguments.candidate_arm = "budget-aware-v1"
            plan = pair.pair_plan(arguments)

        candidate = plan["_adapterArgv"]["candidate"]
        self.assertEqual(
            "budget-aware-v1",
            candidate[candidate.index("--context-projection-arm") + 1],
        )

    def test_read_batch_ablation_binds_only_the_read_batch_arm(self) -> None:
        with tempfile.TemporaryDirectory() as directory:
            manifest = self.write_manifest(Path(directory), "development", ["task-one"])
            arguments = self.arguments(manifest, "development")
            arguments.pair_kind = "product-ablation"
            arguments.experiment_id = "parallel-read-batch-v1"
            arguments.experiment_variable = "read-batch"
            arguments.baseline_arm = "serial-v1"
            arguments.candidate_arm = "parallel-read-batch-v1"
            plan = pair.pair_plan(arguments)

        for arm, expected in (
            ("baseline", "serial-v1"),
            ("candidate", "parallel-read-batch-v1"),
        ):
            argv = plan["_adapterArgv"][arm]
            self.assertEqual(expected, argv[argv.index("--read-batch-arm") + 1])
            self.assertNotIn("--context-projection-arm", argv)
            self.assertNotIn("--request-shape-arm", argv)

    def test_verification_guidance_ablation_binds_only_the_guidance_arm(self) -> None:
        with tempfile.TemporaryDirectory() as directory:
            manifest = self.write_manifest(Path(directory), "development", ["task-one"])
            arguments = self.arguments(manifest, "development")
            arguments.pair_kind = "product-ablation"
            arguments.experiment_id = "verification-guidance-v1"
            arguments.experiment_variable = "verification-guidance"
            arguments.baseline_arm = "product-scope-v2"
            arguments.candidate_arm = "evidence-convergence-v4"
            plan = pair.pair_plan(arguments)

        for arm, expected in (
            ("baseline", "product-scope-v2"),
            ("candidate", "evidence-convergence-v4"),
        ):
            argv = plan["_adapterArgv"][arm]
            self.assertEqual(expected, argv[argv.index("--verification-guidance-arm") + 1])
            self.assertNotIn("--context-projection-arm", argv)
            self.assertNotIn("--request-shape-arm", argv)
            self.assertNotIn("--read-batch-arm", argv)

    def test_reasoning_effort_ablation_binds_one_exact_profile_per_arm(self) -> None:
        with tempfile.TemporaryDirectory() as directory:
            manifest = self.write_manifest(Path(directory), "development", ["task-one"])
            arguments = self.arguments(manifest, "development")
            arguments.pair_kind = "product-ablation"
            arguments.experiment_id = "reasoning-high-vs-max-v1"
            arguments.experiment_variable = "reasoning-effort"
            arguments.baseline_arm = "high"
            arguments.candidate_arm = "max"
            arguments.baseline_revision = "longo-product-v1"
            facts = {
                "corpusId": "polybench-development-v1",
                "purpose": "development",
                "materializedMetadataSha256": "a" * 64,
                "tasks": ["task-one"],
            }
            plan = pair.experiment_plan(arguments, facts)

        self.assertEqual("varied", plan["modelProfile"]["reasoningEffort"])
        self.assertEqual(
            {"baseline": "high", "candidate": "max"},
            plan["modelProfile"]["reasoningEffortByArm"],
        )
        self.assertIn("thinking-high-vs-max", plan["modelProfile"]["providerFingerprint"])
        for arm, expected in (("baseline", "high"), ("candidate", "max")):
            self.assertIn(
                f"thinking-{expected}",
                plan["modelProfile"]["providerFingerprintByArm"][arm],
            )
            argv = plan["_adapterArgv"][arm]
            self.assertEqual(
                expected,
                argv[argv.index("--expected-reasoning-effort") + 1],
            )
            self.assertNotIn("--context-projection-arm", argv)
            self.assertNotIn("--request-shape-arm", argv)
            self.assertNotIn("--read-batch-arm", argv)
            environment = pair.arm_model_environment(
                arguments, plan, arm, {"DEEPSEEK_API_KEY": "test-only-secret"},
            )
            self.assertEqual(
                expected,
                environment["LONGO_DEEPSEEK_REASONING_EFFORT"],
            )

        arguments.baseline_revision = "different-product-revision"
        with self.assertRaisesRegex(pair.PairError, "same Product revision"):
            pair.experiment_plan(arguments, facts)

        arguments.baseline_revision = arguments.candidate_revision
        with self.assertRaisesRegex(pair.PairError, "PolyBench envelope"):
            pair.experiment_plan(arguments, {
                key: value for key, value in facts.items()
                if key != "materializedMetadataSha256"
            })

    def test_reasoning_effort_ablation_rejects_an_ambient_profile_override(self) -> None:
        arguments = argparse.Namespace(
            credential_file=None,
            credential_stdin=False,
            reasoning_effort="high",
            experiment_variable="reasoning-effort",
            max_output_tokens=8192,
        )
        with patch.dict(os.environ, {
            "DEEPSEEK_API_KEY": "test-only-secret",
            "LONGO_DEEPSEEK_REASONING_EFFORT": "high",
        }, clear=True), self.assertRaisesRegex(pair.PairError, "per-arm paired plan"):
            pair.require_model_environment(arguments)

    def test_reasoning_effort_normalization_removes_only_the_bound_arm_identity(self) -> None:
        common = {
            "schemaVersion": 1,
            "taskId": "example__project-1",
            "model": "deepseek-v4-flash",
            "harness": "longo-app-protocol",
            "harnessRevision": "longo-product-v1",
            "variant": "java-authoritative-code-product",
            "adapterCommandTemplateSha256": "1" * 64,
            "adapterProgramSha256": "2" * 64,
            "adapterInputsSha256": "3" * 64,
        }
        baseline = {
            **common,
            "providerFingerprint": "provider:thinking-high:max-output-131072",
            "experiment": {
                "id": "reasoning-high-vs-max-v1",
                "variable": "reasoning-effort",
                "arm": "high",
            },
        }
        candidate = {
            **common,
            "providerFingerprint": "provider:thinking-max:max-output-131072",
            "experiment": {
                "id": "reasoning-high-vs-max-v1",
                "variable": "reasoning-effort",
                "arm": "max",
            },
        }

        baseline_normalized, baseline_digest = pair.normalized_polybench_input(baseline)
        candidate_normalized, candidate_digest = pair.normalized_polybench_input(candidate)

        self.assertEqual(baseline_digest, candidate_digest)
        self.assertEqual(baseline_normalized, candidate_normalized)
        self.assertEqual(
            "arm-specific-reasoning-effort",
            baseline_normalized["providerFingerprint"],
        )

    def test_candidate_first_fail_fast_is_one_task_product_only_and_seed_bound(self) -> None:
        with tempfile.TemporaryDirectory() as directory:
            root = Path(directory)
            manifest = self.write_manifest(root, "held-out", ["task-one"])
            arguments = self.arguments(manifest, "held-out")
            arguments.pair_kind = "product-ablation"
            arguments.experiment_id = "budget-aware-v1"
            arguments.experiment_variable = "context-projection"
            arguments.baseline_arm = "capacity-v1"
            arguments.candidate_arm = "budget-aware-v1"
            arguments.candidate_first_fail_fast = True

            facts = pair.manifest_facts(manifest, "held-out", [])
            arguments.seed = next(
                seed
                for seed in range(32)
                if pair.paired_arm_orders(seed, facts["corpusId"], ["task-one"])["task-one"][0]
                == "candidate"
            )
            admitted = pair.pair_plan(arguments)
            self.assertTrue(admitted["execution"]["candidateFailureStopsPair"])

            arguments.seed = next(
                seed
                for seed in range(32)
                if pair.paired_arm_orders(seed, admitted["manifest"]["corpusId"], ["task-one"])["task-one"][0]
                == "baseline"
            )
            with self.assertRaisesRegex(pair.PairError, "first arm is candidate"):
                pair.pair_plan(arguments)

            many = self.write_manifest(root / "many", "held-out", ["task-one", "task-two"])
            arguments.manifest = str(many)
            with self.assertRaisesRegex(pair.PairError, "one-task product-ablation"):
                pair.pair_plan(arguments)

    def test_candidate_first_failure_is_retained_without_running_baseline(self) -> None:
        with tempfile.TemporaryDirectory() as directory:
            root = Path(directory)
            manifest = self.write_manifest(root, "held-out", ["task-one"])
            arguments = self.arguments(manifest, "held-out")
            arguments.pair_kind = "product-ablation"
            arguments.experiment_id = "budget-aware-v1"
            arguments.experiment_variable = "context-projection"
            arguments.baseline_arm = "capacity-v1"
            arguments.candidate_arm = "budget-aware-v1"
            arguments.candidate_first_fail_fast = True
            arguments.seed = next(
                seed
                for seed in range(32)
                if pair.paired_arm_orders(seed, "private-held-out-v1", ["task-one"])["task-one"][0]
                == "candidate"
            )
            arguments.output = str(root / "output")
            arguments.credential_file = None
            arguments.credential_stdin = False
            arguments.skip_product_build = True
            arguments.development_evidence = None
            arguments.minimum_development_tasks = 5

            executed: list[list[str]] = []

            def fake_bundle(_arguments: argparse.Namespace, _output: Path) -> None:
                return None

            def fake_run(command: list[str], stdout: Path, **_kwargs: object) -> None:
                executed.append(command)
                stdout.write_text("{}\n", encoding="utf-8")
                run_output = Path(command[command.index("--output") + 1])
                run_output.mkdir(parents=True)
                (run_output / "result.json").write_text(
                    json.dumps({"verifiedTaskSuccess": False}), encoding="utf-8",
                )
                (run_output / "trajectory.jsonl").write_text(json.dumps({
                    "modelProfile": {
                        "provider": "deepseek",
                        "model": "deepseek-v4-flash",
                        "reasoningEffort": "high",
                    },
                }) + "\n", encoding="utf-8")

            with (
                patch.object(pair, "require_model_environment"),
                patch.object(pair, "preflight_development_admission"),
                patch.object(pair, "development_admission_plan_facts", return_value={
                    "evidence": "compileflow-development-before-held-out-v1",
                    "qualityGatePassed": True,
                }),
                patch.object(pair, "bundle_first_party_adapters", side_effect=fake_bundle),
                patch.object(pair, "require_exact_adapter_identities"),
                patch.object(pair, "verify_product_protocol_before_credential"),
                patch.object(pair, "run_process", side_effect=fake_run),
                contextlib.redirect_stdout(io.StringIO()),
            ):
                self.assertEqual(2, pair.run_pair(arguments))

            self.assertEqual(1, len(executed))
            self.assertEqual(
                "budget-aware-v1",
                executed[0][executed[0].index("--experiment-arm") + 1],
            )
            rejection = pair.load_json(root / "output" / "screening-rejection.json")
            self.assertFalse(rejection["pairCompleted"])
            self.assertFalse(rejection["rerunAllowedForSelection"])
            self.assertFalse((root / "output" / "baseline").exists())

    def test_cli_accepts_the_documented_request_shape_ablation(self) -> None:
        parser = argparse.ArgumentParser()
        pair.add_experiment_arguments(parser)

        arguments = parser.parse_args([
            "--pair-kind", "product-ablation",
            "--experiment-id", "stable-task-prefix-v1",
            "--experiment-variable", "request-shape",
            "--baseline-arm", "canonical-v1",
            "--candidate-arm", "stable-task-prefix-v1",
        ])

        self.assertEqual("request-shape", arguments.experiment_variable)

    def test_cli_accepts_the_read_batch_ablation(self) -> None:
        parser = argparse.ArgumentParser()
        pair.add_experiment_arguments(parser)

        arguments = parser.parse_args([
            "--pair-kind", "product-ablation",
            "--experiment-id", "parallel-read-batch-v1",
            "--experiment-variable", "read-batch",
            "--baseline-arm", "serial-v1",
            "--candidate-arm", "parallel-read-batch-v1",
        ])

        self.assertEqual("read-batch", arguments.experiment_variable)

    def test_cli_accepts_the_reasoning_effort_ablation(self) -> None:
        parser = argparse.ArgumentParser()
        pair.add_experiment_arguments(parser)

        arguments = parser.parse_args([
            "--pair-kind", "product-ablation",
            "--experiment-id", "reasoning-high-vs-max-v1",
            "--experiment-variable", "reasoning-effort",
            "--baseline-arm", "high",
            "--candidate-arm", "max",
        ])

        self.assertEqual("reasoning-effort", arguments.experiment_variable)

    def test_polybench_reuses_provider_neutral_efficiency_derivation(self) -> None:
        result = {
            "verifiedTaskSuccess": True,
            "productCompleted": True,
            "behaviorResolved": True,
            "agentDurationMs": 100,
            "agentDurationSource": "trajectory-runtime-terminal",
            "durationMs": 100,
            "metrics": {
                "modelCalls": 1,
                "toolCalls": 4,
                "toolCallsByName": {"read_files": 1, "apply_patch": 1, "run_command": 2},
                "failedToolCalls": 0,
                "unknownOperations": 0,
                "manualInterventions": 0,
                "usage": {
                    "inputTokens": 100,
                    "cachedInputTokens": 75,
                    "outputTokens": 20,
                    "reasoningTokens": 10,
                    "cost": "0.4",
                    "complete": True,
                    "inputTokensReported": True,
                    "cachedInputTokensReported": True,
                    "outputTokensReported": True,
                    "reasoningTokensReported": True,
                    "costReported": True,
                },
            },
            "candidate": {"paths": ["src/Main.java"]},
        }

        observed = pair.aggregate_polybench([result])

        self.assertEqual(1, observed["verifiedSuccesses"])
        self.assertEqual("75", observed["efficiency"]["cacheHitRatePercent"])
        self.assertEqual("120", observed["efficiency"]["totalTokensPerSolved"])
        self.assertEqual("0.4", observed["efficiency"]["costPerSolved"])

    def test_polybench_keeps_verified_behavior_separate_from_product_completion(self) -> None:
        result = {
            "verifiedTaskSuccess": False,
            "productCompleted": False,
            "behaviorResolved": True,
            "agentDurationMs": 100,
            "agentDurationSource": "trajectory-runtime-terminal",
            "durationMs": 100,
            "metrics": {
                "modelCalls": 1,
                "toolCalls": 1,
                "toolCallsByName": {"run_command": 1},
                "failedToolCalls": 0,
                "unknownOperations": 0,
                "manualInterventions": 0,
                "usage": {
                    "inputTokens": 10,
                    "cachedInputTokens": 0,
                    "outputTokens": 2,
                    "reasoningTokens": 0,
                    "cost": "0",
                    "complete": False,
                    "inputTokensReported": True,
                    "cachedInputTokensReported": False,
                    "outputTokensReported": True,
                    "reasoningTokensReported": False,
                    "costReported": False,
                },
            },
            "candidate": {"paths": ["src/Main.java"]},
        }

        observed = pair.aggregate_polybench([result])

        self.assertEqual(0, observed["verifiedSuccesses"])
        self.assertEqual(0, observed["productCompletedRuns"])
        self.assertEqual(1, observed["behaviorResolvedRuns"])
        self.assertEqual(1, observed["resolvedBehaviorWithoutProductCompletionRuns"])

    def test_provider_meter_is_explicit_counterbalanced_and_never_claims_missing_cost(self) -> None:
        with tempfile.TemporaryDirectory() as directory:
            root = Path(directory)
            manifest = self.write_manifest(root, "development", ["task-one", "task-two"])
            arguments = self.arguments(manifest, "development")
            arguments.provider_meter = True
            arguments.provider_upstream_base_url = "https://api.deepseek.com"
            plan = pair.pair_plan(arguments)
            orders = list(plan["execution"]["armOrderByTask"].values())
            self.assertTrue(all(sorted(order) == ["baseline", "candidate"] for order in orders))
            self.assertEqual(2, len({tuple(order) for order in orders}))
            self.assertTrue(plan["execution"]["providerBoundaryMeter"]["enabled"])
            self.assertIsNone(plan["execution"]["providerBoundaryMeter"]["pricing"])
            command = pair.bench_run_command(arguments, plan, "task-one", "baseline", root / "out")
            self.assertIn("LONGO_BASE_URL", command)

            for task in plan["manifest"]["tasks"]:
                for arm in ("baseline", "candidate"):
                    path = root / "provider-meter" / arm / f"{task}.json"
                    path.parent.mkdir(parents=True, exist_ok=True)
                    value = self.meter_evidence(100 if arm == "baseline" else 80)
                    path.write_bytes(pair.canonical(value) + b"\n")
            comparison = {
                "baseline": {
                    "runs": 2, "inputTokens": 200, "cachedInputTokens": 100,
                    "outputTokens": 40,
                    "inputTokensReportedRuns": 2, "outputTokensReportedRuns": 2,
                    "cachedInputTokensReportedRuns": 2,
                },
                "candidate": {
                    "runs": 2, "inputTokens": 160, "cachedInputTokens": 80,
                    "outputTokens": 40,
                    "inputTokensReportedRuns": 2, "outputTokensReportedRuns": 2,
                    "cachedInputTokensReportedRuns": 2,
                },
            }
            observed = pair.provider_meter_comparison(root, plan, comparison)
            comparison["baseline"]["cachedInputTokens"] = 99
            cache_mismatch = pair.provider_meter_comparison(root, plan, comparison)

        self.assertEqual(-40, observed["candidateMinusBaseline"]["promptTokens"])
        self.assertIsNone(observed["candidateMinusBaseline"]["cost"])
        self.assertEqual(0, observed["selfReportDivergence"]["baseline"]["inputTokensHarnessMinusMeter"])
        self.assertEqual(0, observed["selfReportDivergence"]["baseline"]
                         ["cachedInputTokensHarnessMinusMeter"])
        self.assertTrue(observed["admission"]["tokenEvidence"])
        self.assertTrue(observed["admission"]["cacheEvidence"])
        self.assertFalse(observed["admission"]["costEvidence"])
        self.assertFalse(observed["contentRetained"])
        self.assertTrue(cache_mismatch["admission"]["tokenEvidence"])
        self.assertFalse(cache_mismatch["admission"]["cacheEvidence"])
        self.assertEqual(-1, cache_mismatch["selfReportDivergence"]["baseline"]
                         ["cachedInputTokensHarnessMinusMeter"])

    def test_quality_requires_intact_evidence_usage_and_no_unknown(self) -> None:
        result = self.result("development", ["task-one", "task-two"])
        quality = pair.pair_quality(result, "development")
        self.assertTrue(quality["observedQualityPassed"])
        self.assertFalse(quality["passed"])
        self.assertEqual(1, quality["wins"])
        self.assertTrue(quality["inputTokensPerSolvedNonRegression"])
        self.assertTrue(quality["totalTokensPerSolvedNonRegression"])
        self.assertTrue(quality["toolCallsPerSolvedNonRegression"])
        self.assertTrue(quality["modelCallsPerSolvedNonRegression"])
        self.assertTrue(quality["wallClockMsPerSolvedNonRegression"])
        self.assertIsNone(quality["costPerSolvedNonRegression"])

        for metric in (
            "inputTokensPerSolved", "totalTokensPerSolved", "toolCallsPerSolved",
            "modelCallsPerSolved", "wallClockMsPerSolved",
        ):
            regressed = self.result("development", ["task-one", "task-two"])
            regressed["comparison"]["candidate"]["efficiency"][metric] = "1000000"
            regressed["comparisonSha256"] = pair.sha256_evidence(regressed["comparison"])
            self.assertFalse(pair.pair_quality(regressed, "development")["observedQualityPassed"])

        missing = self.result("development", ["task-one", "task-two"])
        del missing["comparison"]["candidate"]["efficiency"]["inputTokensPerSolved"]
        missing["comparisonSha256"] = pair.sha256_evidence(missing["comparison"])
        self.assertFalse(pair.pair_quality(missing, "development")["observedQualityPassed"])

        slower = self.result("development", ["task-one", "task-two"])
        slower["comparison"]["candidate"]["efficiency"]["wallClockMsPerSolved"] = "1000000"
        slower["comparisonSha256"] = pair.sha256_evidence(slower["comparison"])
        self.assertFalse(pair.pair_quality(slower, "development")["observedQualityPassed"])

        costlier = self.result("development", ["task-one", "task-two"])
        for arm, value in (("baseline", "1"), ("candidate", "2")):
            aggregate = costlier["comparison"][arm]
            aggregate["costReportedRuns"] = 2
            aggregate["efficiency"]["costPerSolved"] = value
        costlier["comparisonSha256"] = pair.sha256_evidence(costlier["comparison"])
        cost_quality = pair.pair_quality(costlier, "development")
        self.assertTrue(cost_quality["costUsageComplete"])
        self.assertFalse(cost_quality["costPerSolvedNonRegression"])
        self.assertFalse(cost_quality["observedQualityPassed"])

        asymmetric_cost = self.result("development", ["task-one", "task-two"])
        asymmetric_cost["comparison"]["candidate"]["costReportedRuns"] = 1
        asymmetric_cost["comparisonSha256"] = pair.sha256_evidence(asymmetric_cost["comparison"])
        self.assertFalse(pair.pair_quality(asymmetric_cost, "development")["observedQualityPassed"])

    def test_quality_allows_a_candidate_to_solve_when_the_minimal_baseline_solves_nothing(self) -> None:
        result = self.result("development", ["task-one", "task-two"])
        for item in result["comparison"]["pairs"]:
            item["baselineSuccess"] = False
        baseline = result["comparison"]["baseline"]
        baseline["verifiedSuccessRate"] = 0.0
        baseline["efficiency"] = pair.efficiency_metrics(
            runs=2, solved=0, input_tokens=200, cached_tokens=0, output_tokens=40,
            cost=decimal.Decimal(0), tool_calls=10, model_calls=4, wall_clock_ms=200,
            input_reported_runs=2,
            cached_reported_runs=0, output_reported_runs=2, cost_reported_runs=0,
        )
        result["comparisonSha256"] = pair.sha256_evidence(result["comparison"])

        quality = pair.pair_quality(result, "development")

        self.assertTrue(quality["observedQualityPassed"])
        self.assertFalse(quality["passed"])
        self.assertTrue(quality["inputTokensPerSolvedNonRegression"])
        self.assertTrue(quality["wallClockMsPerSolvedNonRegression"])

        result["comparison"]["candidate"]["unknownOperations"] = 1
        result["comparisonSha256"] = pair.sha256_evidence(result["comparison"])
        self.assertFalse(pair.pair_quality(result, "development")["observedQualityPassed"])

        result["comparison"]["candidate"]["unknownOperations"] = 0
        result["comparison"]["baseline"]["inputTokensReportedRuns"] = 1
        result["comparisonSha256"] = pair.sha256_evidence(result["comparison"])
        self.assertFalse(pair.pair_quality(result, "development")["observedQualityPassed"])

        result["comparison"]["baseline"]["inputTokensReportedRuns"] = 2
        result["comparison"]["pairs"][0]["candidateSuccess"] = False
        with self.assertRaisesRegex(pair.PairError, "comparison digest"):
            pair.pair_quality(result, "development")

    def test_disjoint_tasks_require_separate_identified_runs(self):
        dev = self.result("development", ["dev-1", "dev-2"])
        held = self.result("held-out", ["held-1", "held-2"])
        for status in ("DISJOINT", "OVERLAP", "UNVERIFIED"):
            row = held["comparison"]["pairs"][0]
            if status == "OVERLAP":
                row["baselineTrialSha256"] = dev["comparison"]["pairs"][1]["candidateTrialSha256"]
            elif status == "UNVERIFIED":
                del row["baselineTrialSha256"]
            quality = {"passed": True, "observedQualityPassed": True}
            pair.check_held_out_independence(dev, held, quality)
            self.assertEqual(status, quality["independence"])
            self.assertEqual(status == "DISJOINT", quality["observedQualityPassed"])
            self.assertEqual(status == "DISJOINT", quality["passed"])

    def test_admission_requires_same_profile_and_both_purposes(self) -> None:
        with tempfile.TemporaryDirectory() as directory:
            root = Path(directory)
            development = self.result("development", [f"dev-{index}" for index in range(5)])
            held_out = self.result("held-out", [f"held-{index}" for index in range(5)])
            development_path = root / "development.json"
            held_path = root / "held.json"
            development_path.write_bytes(pair.canonical(development) + b"\n")
            held_path.write_bytes(pair.canonical(held_out) + b"\n")
            arguments = argparse.Namespace(
                development=str(development_path),
                held_out=str(held_path),
                output=str(root / "admission.json"),
                minimum_development_tasks=5,
                minimum_held_out_tasks=5,
            )
            with contextlib.redirect_stdout(io.StringIO()):
                self.assertEqual(1, pair.adjudicate(arguments))
            verdict = pair.load_json(root / "admission.json")
            self.assertFalse(verdict["admitted"])
            for purpose in ("development", "heldOut"):
                self.assertTrue(verdict[purpose]["observedQualityPassed"])
                self.assertFalse(verdict[purpose]["passed"])
            self.assertIn("per-solved", verdict["rule"])

            held_out["plan"]["modelProfile"]["model"] = "deepseek-v4-pro"
            held_out["planSha256"] = pair.sha256_evidence(held_out["plan"])
            second = root / "held-mismatch.json"
            second.write_bytes(pair.canonical(held_out) + b"\n")
            arguments.held_out = str(second)
            arguments.output = str(root / "rejected.json")
            with self.assertRaisesRegex(pair.PairError, "model profiles differ"):
                pair.adjudicate(arguments)

            held_out = self.result("held-out", [f"held-{index}" for index in range(5)])
            held_out["plan"]["arms"]["candidate"]["revision"] = "drifted-candidate"
            for item in held_out["comparison"]["pairs"]:
                item["candidateHarness"]["revision"] = "drifted-candidate"
            held_out["planSha256"] = pair.sha256_evidence(held_out["plan"])
            held_out["comparisonSha256"] = pair.sha256_evidence(held_out["comparison"])
            drifted = root / "held-drifted.json"
            drifted.write_bytes(pair.canonical(held_out) + b"\n")
            arguments.held_out = str(drifted)
            arguments.output = str(root / "drifted-admission.json")
            with self.assertRaisesRegex(pair.PairError, "frozen candidates differ"):
                pair.adjudicate(arguments)

    def test_product_ablation_admission_requires_real_cost_and_no_quality_regression(self) -> None:
        with tempfile.TemporaryDirectory() as directory:
            root = Path(directory)
            development = self.ablation_result("development", [f"dev-{index}" for index in range(5)])
            held_out = self.ablation_result("held-out", [f"held-{index}" for index in range(5)])
            development_path = root / "development.json"
            held_path = root / "held.json"
            development_path.write_bytes(pair.canonical(development) + b"\n")
            held_path.write_bytes(pair.canonical(held_out) + b"\n")
            arguments = argparse.Namespace(
                development=str(development_path),
                held_out=str(held_path),
                output=str(root / "admission.json"),
                minimum_development_tasks=5,
                minimum_held_out_tasks=5,
            )
            with contextlib.redirect_stdout(io.StringIO()):
                self.assertEqual(1, pair.adjudicate_ablation(arguments))
            verdict = pair.load_json(root / "admission.json")
            self.assertFalse(verdict["admitted"])
            for purpose in ("development", "heldOut"):
                self.assertTrue(verdict[purpose]["observedQualityPassed"])
                self.assertFalse(verdict[purpose]["passed"])
            self.assertEqual("context-projection", verdict["experiment"]["variable"])

            held_candidate = held_out["comparison"]["providerBoundary"]["candidate"]
            held_candidate["cacheHitTokens"] = 0
            held_candidate["cacheMissTokens"] = 800
            held_candidate["cost"]["value"] = "0.001"
            held_out["comparisonSha256"] = pair.sha256_evidence(held_out["comparison"])
            regressed_path = root / "held-cost-regression.json"
            regressed_path.write_bytes(pair.canonical(held_out) + b"\n")
            arguments.held_out = str(regressed_path)
            arguments.output = str(root / "rejected.json")
            with contextlib.redirect_stdout(io.StringIO()):
                self.assertEqual(1, pair.adjudicate_ablation(arguments))
            rejected = pair.load_json(root / "rejected.json")
            self.assertFalse(rejected["heldOut"]["observedQualityPassed"])

    def test_read_batch_admission_requires_observed_parallel_savings_not_random_token_gain(self) -> None:
        evidence = self.ablation_result("development", [f"dev-{index}" for index in range(5)])
        plan = evidence["plan"]
        comparison = evidence["comparison"]
        for arm, mode in (("baseline", "serial-v1"), ("candidate", "parallel-read-batch-v1")):
            experiment = {
                "id": "parallel-read-batch-v1",
                "variable": "read-batch",
                "arm": mode,
            }
            plan["arms"][arm]["experiment"] = experiment
            for item in comparison["pairs"]:
                item[f"{arm}Harness"]["experiment"] = experiment

        def timing(maximum: int, benefit_runs: int, saved_ms: int) -> dict[str, object]:
            return {
                "scheme": "monotonic-agent-milestones-v1",
                "runs": 5,
                "clockCompleteRuns": 5,
                "toolTimingCompleteRuns": 5,
                "maxConcurrentToolsObserved": maximum,
                "parallelToolBenefitRuns": benefit_runs,
                "parallelToolSavedTotalMs": saved_ms,
            }

        comparison["baseline"]["contentFreeTiming"] = timing(1, 0, 0)
        comparison["candidate"]["contentFreeTiming"] = timing(4, 3, 240)

        # Scheduling cannot directly change Provider tokens. Equal boundary
        # usage must remain admissible when the causal timing effect is real.
        candidate_boundary = comparison["providerBoundary"]["candidate"]
        candidate_boundary.update({
            "promptTokens": 1000,
            "cacheHitTokens": 500,
            "cacheMissTokens": 500,
            "cost": {**candidate_boundary["cost"], "value": "0.00075"},
        })
        comparison["providerBoundary"]["selfReportDivergence"]["candidate"].update({
            "inputTokensHarnessMinusMeter": 0,
            "cachedInputTokensHarnessMinusMeter": 0,
        })
        evidence["planSha256"] = pair.sha256_evidence(plan)
        evidence["comparisonSha256"] = pair.sha256_evidence(comparison)

        quality = pair.product_ablation_quality(evidence, "development")

        self.assertTrue(quality["observedQualityPassed"])
        self.assertFalse(quality["passed"])
        self.assertTrue(quality["baselineSerialObserved"])
        self.assertTrue(quality["candidateParallelEffectObserved"])
        self.assertEqual(2, quality["minimumParallelToolBenefitRuns"])
        self.assertEqual(3, quality["candidateParallelToolBenefitRuns"])
        self.assertEqual(240, quality["candidateParallelToolSavedTotalMs"])
        self.assertFalse(quality["inputTokensImproved"])
        self.assertFalse(quality["costImproved"])
        self.assertFalse(quality["strictTokenOrCostReductionRequired"])

        comparison["candidate"]["contentFreeTiming"] = timing(1, 0, 0)
        evidence["comparisonSha256"] = pair.sha256_evidence(comparison)
        no_exposure = pair.product_ablation_quality(evidence, "development")
        self.assertFalse(no_exposure["candidateParallelEffectObserved"])
        self.assertFalse(no_exposure["observedQualityPassed"])

        comparison["candidate"]["contentFreeTiming"] = timing(4, 1, 240)
        evidence["comparisonSha256"] = pair.sha256_evidence(comparison)
        one_off_exposure = pair.product_ablation_quality(evidence, "development")
        self.assertFalse(one_off_exposure["candidateParallelEffectObserved"])
        self.assertFalse(one_off_exposure["observedQualityPassed"])

        comparison["candidate"]["contentFreeTiming"] = timing(4, 3, 240)
        comparison["providerBoundary"]["candidate"].update({
            "promptTokens": 3800,
            "cacheHitTokens": 0,
            "cacheMissTokens": 3800,
            "cost": {
                **comparison["providerBoundary"]["candidate"]["cost"],
                "value": "0.004",
            },
        })
        evidence["comparisonSha256"] = pair.sha256_evidence(comparison)
        cost_regression = pair.product_ablation_quality(evidence, "development")
        self.assertFalse(cost_regression["costPerSolvedNonRegression"])
        self.assertFalse(cost_regression["observedQualityPassed"])

    def test_reasoning_effort_uses_quality_per_solved_gate_without_fake_cost_requirement(self) -> None:
        result = self.result("development", [f"dev-{index}" for index in range(5)])
        plan = result["plan"]
        plan["pairKind"] = "product-ablation"
        plan["modelProfile"].update({
            "reasoningEffort": "varied",
            "reasoningEffortByArm": {"baseline": "high", "candidate": "max"},
            "providerFingerprintByArm": {
                "baseline": "provider:thinking-high:max-output-8192",
                "candidate": "provider:thinking-max:max-output-8192",
            },
        })
        for arm, effort in (("baseline", "high"), ("candidate", "max")):
            plan["arms"][arm].update({
                "harness": "longo-app-protocol",
                "revision": "longo-product-v1",
                "variant": "java-authoritative-code-product",
                "experiment": {
                    "id": "reasoning-high-vs-max-v1",
                    "variable": "reasoning-effort",
                    "arm": effort,
                },
            })
        for item in result["comparison"]["pairs"]:
            for arm in ("baseline", "candidate"):
                item[f"{arm}Harness"] = {
                    "id": plan["arms"][arm]["harness"],
                    "revision": plan["arms"][arm]["revision"],
                    "variant": plan["arms"][arm]["variant"],
                    "experiment": plan["arms"][arm]["experiment"],
                }
        result["planSha256"] = pair.sha256_evidence(plan)
        result["comparisonSha256"] = pair.sha256_evidence(result["comparison"])

        quality = pair.product_ablation_quality(result, "development")

        self.assertTrue(quality["observedQualityPassed"])
        self.assertFalse(quality["passed"])
        self.assertEqual("reasoning-effort", quality["experiment"]["variable"])
        self.assertFalse(quality["costKnown"])
        self.assertIsNone(quality["costDelta"])
        self.assertNotIn("providerBoundaryAdmission", quality)

        with tempfile.TemporaryDirectory() as directory:
            root = Path(directory)
            held_out = json.loads(json.dumps(result))
            held_out["purpose"] = "held-out"
            held_out["plan"]["manifest"]["purpose"] = "held-out"
            held_out["planSha256"] = pair.sha256_evidence(held_out["plan"])
            development_path = root / "development.json"
            held_out_path = root / "held-out.json"
            output = root / "admission.json"
            development_path.write_bytes(pair.canonical(result) + b"\n")
            held_out_path.write_bytes(pair.canonical(held_out) + b"\n")
            arguments = argparse.Namespace(
                development=str(development_path), held_out=str(held_out_path),
                output=str(output), minimum_development_tasks=5, minimum_held_out_tasks=5,
            )
            with contextlib.redirect_stdout(io.StringIO()):
                self.assertEqual(1, pair.adjudicate_ablation(arguments))
            verdict = pair.load_json(output)
            self.assertFalse(verdict["admitted"])
            self.assertTrue(verdict["development"]["observedQualityPassed"])
            self.assertFalse(verdict["heldOut"]["observedQualityPassed"])
            self.assertEqual("OVERLAP", verdict["heldOut"]["independence"])
            self.assertFalse(verdict["development"]["passed"])
            self.assertFalse(verdict["heldOut"]["passed"])
            self.assertFalse(verdict["development"]["costKnown"])
            self.assertFalse(verdict["heldOut"]["costKnown"])
            self.assertNotIn("lowers Provider-boundary prompt tokens and cost", verdict["rule"])

        tasks = plan["manifest"]["tasks"]
        plan["recovery"] = {
            "scheme": "complete-accepted-raw-trial-subset-v1",
            "sourcePlanSha256": "a" * 64,
            "sourcePlannedTasks": list(tasks),
            "selectedTasks": list(tasks),
            "rejectedOrIncompleteTasksNotReclassified": [],
        }
        result["planSha256"] = pair.sha256_evidence(plan)
        quality = pair.product_ablation_quality(result, "development")
        self.assertTrue(quality["observedQualityPassed"])
        self.assertFalse(quality["passed"])

        plan["recovery"]["sourcePlannedTasks"].append("excluded-regression")
        plan["recovery"]["rejectedOrIncompleteTasksNotReclassified"] = ["excluded-regression"]
        result["planSha256"] = pair.sha256_evidence(plan)
        with self.assertRaisesRegex(pair.PairError, "frozen task cohort"):
            pair.product_ablation_quality(result, "development")

        del plan["recovery"]
        result["planSha256"] = pair.sha256_evidence(plan)

        result["comparison"]["candidate"]["efficiency"]["wallClockMsPerSolved"] = "1000000"
        result["comparisonSha256"] = pair.sha256_evidence(result["comparison"])
        self.assertFalse(pair.product_ablation_quality(result, "development")["observedQualityPassed"])

    def test_reasoning_aggregation_recomputes_disjoint_raw_trials(self) -> None:
        with tempfile.TemporaryDirectory() as directory:
            root = Path(directory)
            sources: list[Path] = []
            trial_by_key: dict[tuple[str, str], dict[str, object]] = {}
            for index, task in enumerate(("task-one", "task-two")):
                source_root = root / f"source-{index}"
                result = self.result("development", [task])
                plan = result["plan"]
                plan["pairKind"] = "product-ablation"
                plan["modelProfile"].update({
                    "reasoningEffort": "varied",
                    "providerFingerprint": "provider:thinking-high-vs-max:max-output-8192",
                    "reasoningEffortByArm": {"baseline": "high", "candidate": "max"},
                    "providerFingerprintByArm": {
                        "baseline": "provider:thinking-high:max-output-8192",
                        "candidate": "provider:thinking-max:max-output-8192",
                    },
                })
                plan["execution"].update({
                    "seedLabel": index,
                    "armOrderByTask": {
                        task: ["candidate", "baseline"] if index == 0 else ["baseline", "candidate"],
                    },
                    "candidateFailureStopsPair": True,
                    "providerBoundaryMeter": {"enabled": False},
                    "offlineAdmission": {
                        "evidence": "longo-polybench-offline-admission-v2",
                        "modelResults": 0,
                        "admissionSha256": f"{index + 1}" * 64,
                        "admissionRevision": "a" * 64,
                        "runtimeSha256": "b" * 64,
                        "tasks": [{
                            "taskId": task,
                            "offlineEnvelopeSha256": "c" * 64,
                            "preparationSha256": "d" * 64,
                            "verificationSha256": "e" * 64,
                        }],
                    },
                })
                fingerprint = pair.sha256_json({"task": task})
                raw_sha: dict[str, str] = {}
                for arm, effort in (("baseline", "high"), ("candidate", "max")):
                    plan["arms"][arm].update({
                        "harness": "longo-app-protocol",
                        "revision": "longo-product-v1",
                        "variant": "java-authoritative-code-product",
                        "adapterArgvSha256": f"{index + 3}" * 64,
                        "adapterInputsSha256": f"{index + 5}" * 64,
                        "adapterExecutableSha256": "6" * 64,
                        "adapterBundleSha256": "7" * 64,
                        "experiment": {
                            "id": "reasoning-high-vs-max-v1",
                            "variable": "reasoning-effort",
                            "arm": effort,
                        },
                    })
                    trial_path = source_root / arm / task / "trial.json"
                    trial_path.parent.mkdir(parents=True, exist_ok=True)
                    trial_path.write_text(f'{{"arm":"{arm}","task":"{task}"}}\n', encoding="utf-8")
                    raw_sha[arm] = pair.sha256_file(trial_path)
                    trial_by_key[(task, arm)] = {
                        "verifiedTaskSuccess": True,
                        "productCompleted": True,
                        "behaviorResolved": True,
                        "agentDurationMs": 100 + index,
                        "agentDurationSource": "trajectory-runtime-terminal",
                        "durationMs": 100 + index,
                        "harness": {
                            "id": plan["arms"][arm]["harness"],
                            "revision": plan["arms"][arm]["revision"],
                            "variant": plan["arms"][arm]["variant"],
                            "experiment": plan["arms"][arm]["experiment"],
                        },
                        "metrics": {
                            "modelCalls": 1,
                            "toolCalls": 1,
                            "toolCallsByName": {"run_command": 1},
                            "failedToolCalls": 0,
                            "unknownOperations": 0,
                            "manualInterventions": 0,
                            "usage": {
                                "inputTokens": 100,
                                "cachedInputTokens": 50,
                                "outputTokens": 20,
                                "reasoningTokens": 10,
                                "cost": "0",
                                "complete": False,
                                "inputTokensReported": True,
                                "cachedInputTokensReported": True,
                                "outputTokensReported": True,
                                "reasoningTokensReported": True,
                                "costReported": False,
                            },
                        },
                        "candidate": {"paths": ["src/Main.java"]},
                    }
                result["comparison"]["pairs"] = [{
                    "comparisonFingerprint": fingerprint,
                    "taskId": task,
                    "baselineHarness": trial_by_key[(task, "baseline")]["harness"],
                    "candidateHarness": trial_by_key[(task, "candidate")]["harness"],
                    "baselineSuccess": True,
                    "candidateSuccess": True,
                    "baselineProductCompleted": True,
                    "candidateProductCompleted": True,
                    "baselineBehaviorResolved": True,
                    "candidateBehaviorResolved": True,
                    "baselineTrialSha256": raw_sha["baseline"],
                    "candidateTrialSha256": raw_sha["candidate"],
                }]
                result["planSha256"] = pair.sha256_evidence(plan)
                result["comparisonSha256"] = pair.sha256_evidence(result["comparison"])
                source_path = source_root / "pair-result.json"
                source_path.write_bytes(pair.canonical(result) + b"\n")
                sources.append(source_path)

            def validated(_path, _plan, _arguments, arm, task, **_kwargs):
                return trial_by_key[(task, arm)], pair.sha256_json({"task": task})

            output = root / "aggregate.json"
            arguments = argparse.Namespace(
                pair_result=[str(path) for path in sources],
                purpose="development",
                output=str(output),
            )
            with patch.object(pair, "validate_polybench_trial", side_effect=validated), \
                    contextlib.redirect_stdout(io.StringIO()):
                self.assertEqual(0, pair.aggregate_reasoning_polybench(arguments))
                replay = root / "aggregate-replay.json"
                arguments.output = str(replay)
                self.assertEqual(0, pair.aggregate_reasoning_polybench(arguments))

            self.assertEqual(output.read_bytes(), replay.read_bytes())

            observed = pair.load_json(output)
            self.assertEqual(["task-one", "task-two"], observed["plan"]["manifest"]["tasks"])
            self.assertEqual(2, observed["comparison"]["pairedRuns"])
            self.assertEqual(
                "raw-trial-recomputation-v1",
                observed["comparison"]["aggregation"]["scheme"],
            )
            self.assertNotIn("providerBoundary", observed["comparison"])
            self.assertNotIn("adapterArgvSha256", observed["plan"]["arms"]["baseline"])
            self.assertNotIn("adapterInputsSha256", observed["plan"]["arms"]["candidate"])
            self.assertEqual(
                "disjoint-paid-shards-v1",
                observed["plan"]["aggregation"]["scheme"],
            )
            self.assertEqual([0, 1], observed["plan"]["aggregation"]["sourceSeedLabels"])
            self.assertNotIn("seedLabel", observed["plan"]["execution"])

            duplicate_arguments = argparse.Namespace(
                pair_result=[str(sources[0]), str(sources[0])],
                purpose="development",
                output=str(root / "duplicate.json"),
            )
            with patch.object(pair, "validate_polybench_trial", side_effect=validated), \
                    self.assertRaisesRegex(pair.PairError, "duplicate reasoning aggregation task"):
                pair.aggregate_reasoning_polybench(duplicate_arguments)

            tampered_trial = sources[0].parent / "baseline" / "task-one" / "trial.json"
            tampered_trial.write_text('{"tampered":true}\n', encoding="utf-8")
            tampered_arguments = argparse.Namespace(
                pair_result=[str(path) for path in sources],
                purpose="development",
                output=str(root / "tampered.json"),
            )
            with patch.object(pair, "validate_polybench_trial", side_effect=validated), \
                    self.assertRaisesRegex(pair.PairError, "summary differs from raw trial evidence"):
                pair.aggregate_reasoning_polybench(tampered_arguments)

    def test_product_build_environment_excludes_provider_credentials(self) -> None:
        with patch.dict(os.environ, {
            "DEEPSEEK_API_KEY": "must-not-leak",
            "LONGO_BASE_URL": "https://provider.invalid",
            "PATH": "/usr/bin:/bin",
        }, clear=True):
            environment = pair.build_environment()
        self.assertEqual("/usr/bin:/bin", environment["PATH"])
        self.assertNotIn("DEEPSEEK_API_KEY", environment)
        self.assertNotIn("LONGO_BASE_URL", environment)





    def test_run_bundles_each_first_party_adapter_into_one_hashed_artifact(self) -> None:
        with tempfile.TemporaryDirectory() as directory:
            root = Path(directory)
            arguments = self.polybench_arguments(root)

            def bundle(command: list[str], stdout: Path, **_: object) -> None:
                self.assertEqual(["bun", "build"], command[:2])
                output = Path(command[command.index("--outfile") + 1])
                output.write_text("// self-contained test bundle\n", encoding="utf-8")
                stdout.write_text("bundled\n", encoding="utf-8")

            with patch.object(pair, "run_process", side_effect=bundle):
                pair.bundle_first_party_adapters(arguments, root)

            self.assertEqual(
                (root / "adapters/minimal-shell-adapter.js").resolve(),
                arguments._minimal_adapter,
            )
            self.assertEqual(
                (root / "adapters/app-protocol-adapter.js").resolve(),
                arguments._product_adapter,
            )
            plan = pair.experiment_plan(arguments, {
                "corpusId": "polybench-development-v1",
                "purpose": "development",
                "materializedMetadataSha256": "a" * 64,
                "tasks": ["example__project-1"],
            })
            self.assertIn(str(arguments._minimal_adapter), plan["_adapterArgv"]["baseline"])
            self.assertIn(str(arguments._product_adapter), plan["_adapterArgv"]["candidate"])
            self.assertEqual(
                pair.sha256_file(arguments._minimal_adapter),
                plan["arms"]["baseline"]["adapterBundleSha256"],
            )
            self.assertEqual(
                pair.sha256_file(arguments._product_adapter),
                plan["arms"]["candidate"]["adapterBundleSha256"],
            )

    def test_run_rejects_custom_unbundled_adapter_graphs(self) -> None:
        with tempfile.TemporaryDirectory() as directory:
            arguments = self.polybench_arguments(Path(directory))
            arguments.baseline_adapter_argv = '["bun","custom.ts"]'
            with self.assertRaisesRegex(pair.PairError, "bundled first-party adapters"):
                pair.bundle_first_party_adapters(arguments, Path(directory))

    def test_polybench_trials_bind_same_oci_environment_and_real_model_evidence(self) -> None:
        with tempfile.TemporaryDirectory() as directory, patch.dict(os.environ, {
            "DEEPSEEK_API_KEY": "test-only",
            "LONGO_DEEPSEEK_REASONING_EFFORT": "high",
            "LONGO_MAX_OUTPUT_TOKENS": "8192",
        }, clear=True):
            root = Path(directory)
            arguments = self.polybench_arguments(root)
            plan = pair.experiment_plan(arguments, {
                "corpusId": "polybench-development-v1",
                "purpose": "development",
                "materializedMetadataSha256": "a" * 64,
                "tasks": ["example__project-1"],
            })
            fingerprints = []
            for arm in ("baseline", "candidate"):
                trial_root = root / arm / "example__project-1"
                trial_root.mkdir(parents=True)
                (trial_root / "trajectory.jsonl").write_text(json.dumps({
                    "modelProfile": {
                        "provider": "deepseek",
                        "model": "deepseek-v4-flash",
                        "reasoningEffort": "high",
                    },
                }) + '\n{"type":"run.completed"}\n', encoding="utf-8")
                trial = self.polybench_trial(plan, arm, trial_root)
                trial_path = trial_root / "trial.json"
                trial_path.write_bytes(pair.canonical(trial) + b"\n")
                _, fingerprint = pair.validate_polybench_trial(
                    trial_path, plan, arguments, arm, "example__project-1",
                )
                fingerprints.append(fingerprint)
            self.assertEqual(fingerprints[0], fingerprints[1])

            without_resources = json.loads(json.dumps(plan))
            without_resources["execution"].pop("resources")
            with self.assertRaisesRegex(pair.PairError, "resource limits"):
                pair.validate_polybench_trial(
                    trial_path, without_resources, arguments, "candidate", "example__project-1",
                )

            candidate_path = root / "candidate" / "example__project-1" / "trial.json"
            candidate = pair.load_json(candidate_path)
            for key, value in (("cpus", "2"), ("memory", "2g"), ("pids", 256)):
                with self.subTest(resource=key):
                    tampered = pair.load_json(candidate_path)
                    tampered["comparisonInput"]["budgets"][key] = value
                    tampered["comparisonFingerprint"] = pair.sha256_json(tampered["comparisonInput"])
                    candidate_path.write_bytes(pair.canonical(tampered) + b"\n")
                    with self.assertRaisesRegex(pair.PairError, "resource limits"):
                        pair.validate_polybench_trial(
                            candidate_path, plan, arguments, "candidate", "example__project-1",
                        )
                    candidate_path.write_bytes(pair.canonical(candidate) + b"\n")
            for invalid_receipt in (None, {"status": "UNVERIFIED"},
                                    {"status": "APPLIED", "resources": {"cpus": "2", "memory": "2g", "pids": 256}, "receiptSha256": "1" * 64}):
                tampered = json.loads(json.dumps(candidate))
                tampered["agentResourceReceipt"] = invalid_receipt
                candidate_path.write_bytes(pair.canonical(tampered) + b"\n")
                with self.assertRaisesRegex(pair.PairError, "agent resource limits"):
                    pair.validate_polybench_trial(candidate_path, plan, arguments, "candidate", "example__project-1")
            candidate_path.write_bytes(pair.canonical(candidate) + b"\n")
            resource_path = candidate_path.parent / "preparation" / "agent-artifacts" / "execution-control" / "oci-resource-profile.json"
            original_resource_bytes = resource_path.read_bytes()
            resource_path.unlink()
            with self.assertRaisesRegex(pair.PairError, "retained executor evidence"):
                pair.validate_polybench_trial(candidate_path, plan, arguments, "candidate", "example__project-1")
            resource_path.write_bytes(original_resource_bytes)
            wrong_arguments = json.loads(original_resource_bytes)
            wrong_arguments["ociArguments"][-1] = "--cpus=2"
            resource_path.write_bytes(pair.canonical(wrong_arguments) + b"\n")
            with self.assertRaisesRegex(pair.PairError, "retained executor evidence"):
                pair.validate_polybench_trial(candidate_path, plan, arguments, "candidate", "example__project-1")
            resource_path.write_bytes(original_resource_bytes + b" ")
            with self.assertRaisesRegex(pair.PairError, "differ from retained executor evidence"):
                pair.validate_polybench_trial(candidate_path, plan, arguments, "candidate", "example__project-1")
            resource_path.write_bytes(original_resource_bytes)
            missing_first_output = json.loads(json.dumps(candidate))
            missing_first_output["metrics"]["contentFreeTiming"]["firstModelOutputMs"] = None
            candidate_path.write_bytes(pair.canonical(missing_first_output) + b"\n")
            with self.assertRaisesRegex(pair.PairError, "authoritative monotonic runtime timing"):
                pair.validate_polybench_trial(
                    candidate_path, plan, arguments, "candidate", "example__project-1",
                )
            candidate_path.write_bytes(pair.canonical(candidate) + b"\n")
            candidate["metrics"].pop("contentFreeTiming")
            candidate_path.write_bytes(pair.canonical(candidate) + b"\n")
            with self.assertRaisesRegex(pair.PairError, "authoritative monotonic runtime timing"):
                pair.validate_polybench_trial(
                    candidate_path, plan, arguments, "candidate", "example__project-1",
                )
            candidate["modelResults"] = 0
            candidate["model"]["evidenceAccepted"] = False
            candidate["productCompleted"] = False
            candidate["behaviorResolved"] = False
            candidate["verifiedTaskSuccess"] = False
            candidate["metrics"]["usage"]["inputTokensReported"] = False
            candidate["metrics"]["usage"]["outputTokensReported"] = False
            candidate_path.write_bytes(pair.canonical(candidate) + b"\n")
            with self.assertRaisesRegex(pair.PairError, "real-model evidence"):
                pair.validate_polybench_trial(
                    candidate_path, plan, arguments, "candidate", "example__project-1",
                )
            rejected, _ = pair.validate_polybench_trial(
                candidate_path, plan, arguments, "candidate", "example__project-1",
                accept_rejected_model=True,
            )
            self.assertEqual(0, rejected["modelResults"])
            self.assertFalse(rejected["verifiedTaskSuccess"])

    def test_polybench_command_is_model_declared_networkless_and_resource_fixed(self) -> None:
        with tempfile.TemporaryDirectory() as directory:
            root = Path(directory)
            arguments = self.polybench_arguments(root)
            plan = pair.experiment_plan(arguments, {
                "corpusId": "polybench-development-v1",
                "purpose": "development",
                "materializedMetadataSha256": "a" * 64,
                "tasks": ["example__project-1"],
            })
            command = pair.polybench_trial_command(
                arguments, plan, "example__project-1", "baseline", root / "out",
            )
        self.assertIn("--model-executed", command)
        self.assertEqual("none", command[command.index("--network-policy") + 1])
        self.assertEqual("4", command[command.index("--cpus") + 1])
        self.assertEqual("12g", command[command.index("--memory") + 1])
        self.assertNotIn("test-only", json.dumps(command))

    def test_polybench_resources_are_frozen_for_both_arms(self) -> None:
        with tempfile.TemporaryDirectory() as directory:
            root = Path(directory)
            arguments = self.polybench_arguments(root)
            arguments.cpus, arguments.memory, arguments.pids = "2", "2g", 256
            plan = pair.experiment_plan(arguments, {
                "corpusId": "polybench-development-v1", "purpose": "development",
                "materializedMetadataSha256": "a" * 64, "tasks": ["example__project-1"],
            })
            self.assertEqual(
                {"cpus": "2", "memory": "2g", "pids": 256},
                plan["execution"]["resources"],
            )
            altered = json.loads(json.dumps(plan))
            altered["execution"]["resources"]["memory"] = "12g"
            self.assertNotEqual(
                pair.frozen_candidate_signature(plan), pair.frozen_candidate_signature(altered),
            )
            arguments.cpus, arguments.memory, arguments.pids = "8", "16g", 4096
            for arm in ("baseline", "candidate"):
                command = pair.polybench_trial_command(
                    arguments, plan, "example__project-1", arm, root / arm,
                )
                for flag, value in (("--cpus", "2"), ("--memory", "2g"), ("--pids", "256")):
                    self.assertEqual(value, command[command.index(flag) + 1])

    def test_polybench_plan_rejects_invalid_resources_before_execution(self) -> None:
        with tempfile.TemporaryDirectory() as directory:
            for key, value in (("cpus", "0"), ("memory", "0g"), ("pids", 0)):
                with self.subTest(key=key):
                    arguments = self.polybench_arguments(Path(directory))
                    setattr(arguments, key, value)
                    with self.assertRaisesRegex(pair.PairError, "resource"):
                        pair.experiment_plan(arguments, {
                            "corpusId": "polybench-development-v1", "purpose": "development",
                            "materializedMetadataSha256": "a" * 64,
                            "tasks": ["example__project-1"],
                        })

    def test_reasoning_aggregation_keeps_resource_identity(self) -> None:
        with tempfile.TemporaryDirectory() as directory:
            arguments = self.polybench_arguments(Path(directory))
            arguments.pair_kind = "product-ablation"
            arguments.experiment_id = "reasoning-resources"
            arguments.experiment_variable = "reasoning-effort"
            arguments.baseline_arm, arguments.candidate_arm = "high", "max"
            arguments.baseline_revision = arguments.candidate_revision
            plan = pair.experiment_plan(arguments, {
                "corpusId": "polybench-development-v1", "purpose": "development",
                "materializedMetadataSha256": "a" * 64, "tasks": ["example__project-1"],
            })
            altered = json.loads(json.dumps(plan))
            altered["execution"]["resources"]["memory"] = "2g"
            self.assertNotEqual(
                pair.reasoning_aggregation_signature(plan), pair.reasoning_aggregation_signature(altered),
            )

    def test_polybench_command_uses_the_paid_admission_hydration_mapping(self) -> None:
        with tempfile.TemporaryDirectory() as directory:
            root = Path(directory)
            arguments = self.polybench_arguments(root)
            hydration = root / "hydration"
            hydration.mkdir()
            arguments._hydrated_maven_cache_by_task = {
                "example__project-1": hydration
            }
            plan = pair.experiment_plan(arguments, {
                "corpusId": "polybench-development-v1",
                "purpose": "development",
                "materializedMetadataSha256": "a" * 64,
                "tasks": ["example__project-1"],
            })

            command = pair.polybench_trial_command(
                arguments, plan, "example__project-1", "baseline", root / "out",
            )

        self.assertEqual(
            str(hydration),
            command[command.index("--hydrated-maven-cache") + 1],
        )

    def test_hydration_mapping_rejects_duplicate_task_paths(self) -> None:
        with tempfile.TemporaryDirectory() as directory:
            root = Path(directory)
            hydration = root / "hydration"
            hydration.mkdir()
            arguments = argparse.Namespace(hydrated_maven_cache=[
                f"example__project-1={hydration}",
                f"example__project-1={hydration}",
            ])

            with self.assertRaisesRegex(pair.PairError, "unique directories"):
                pair.hydrated_maven_cache_paths(arguments)

    def test_polybench_ablation_preserves_experiment_identity_but_pairs_distinct_arms(self) -> None:
        with tempfile.TemporaryDirectory() as directory:
            root = Path(directory)
            arguments = self.polybench_arguments(root)
            arguments.pair_kind = "product-ablation"
            arguments.experiment_id = "budget-aware-v1"
            arguments.experiment_variable = "context-projection"
            arguments.baseline_arm = "capacity-v1"
            arguments.candidate_arm = "budget-aware-v1"
            plan = pair.experiment_plan(arguments, {
                "corpusId": "polybench-development-v1",
                "purpose": "development",
                "materializedMetadataSha256": "a" * 64,
                "tasks": ["example__project-1"],
            })
            normalized = []
            for arm in ("baseline", "candidate"):
                trial_root = root / arm
                trial_root.mkdir()
                (trial_root / "trajectory.jsonl").write_text(json.dumps({
                    "modelProfile": {
                        "provider": "deepseek",
                        "model": "deepseek-v4-flash",
                        "reasoningEffort": "high",
                    },
                }) + '\n{"type":"run.completed"}\n', encoding="utf-8")
                trial = self.polybench_trial(plan, arm, trial_root)
                trial_path = trial_root / "trial.json"
                trial_path.write_bytes(pair.canonical(trial) + b"\n")
                _, fingerprint = pair.validate_polybench_trial(
                    trial_path, plan, arguments, arm, "example__project-1",
                )
                normalized.append(fingerprint)
                command = pair.polybench_trial_command(
                    arguments, plan, "example__project-1", arm, trial_root / "out",
                )
                self.assertEqual(
                    plan["arms"][arm]["experiment"]["arm"],
                    command[command.index("--experiment-arm") + 1],
                )
            self.assertEqual(normalized[0], normalized[1])

    def test_polybench_command_preserves_explicit_runtime_launcher_name(self) -> None:
        with tempfile.TemporaryDirectory() as directory:
            root = Path(directory)
            runtime_target = root / "podman-remote"
            runtime_target.write_text("", encoding="utf-8")
            runtime = root / "podman"
            runtime.symlink_to(runtime_target)
            arguments = self.polybench_arguments(root)
            arguments.runtime = str(runtime)
            plan = pair.experiment_plan(arguments, {
                "corpusId": "polybench-development-v1",
                "purpose": "development",
                "materializedMetadataSha256": "a" * 64,
                "tasks": ["example__project-1"],
            })
            command = pair.polybench_trial_command(
                arguments, plan, "example__project-1", "baseline", root / "out",
            )

        self.assertEqual(str(runtime), command[command.index("--runtime") + 1])
        self.assertNotEqual(str(runtime_target), command[command.index("--runtime") + 1])

    def test_paid_polybench_plan_requires_exact_reverified_offline_tasks(self) -> None:
        with tempfile.TemporaryDirectory() as directory:
            root = Path(directory)
            runtime = root / "podman"
            runtime.write_bytes(b"reviewed-runtime")
            plan = pair.experiment_plan(self.polybench_arguments(root), {
                "corpusId": "polybench-development-v1",
                "purpose": "development",
                "materializedMetadataSha256": "a" * 64,
                "tasks": ["example__project-1"],
            })
            admission = self.offline_admission(runtime)
            facts = pair.offline_admission_plan_facts(admission, plan, str(runtime))
            self.assertEqual(["example__project-1"], [item["taskId"] for item in facts["tasks"]])
            self.assertEqual(plan["execution"]["resources"], facts["tasks"][0]["resourceLimits"])
            self.assertEqual(0, facts["modelResults"])

            admission["tasks"][0]["taskId"] = "unselected-task"
            with self.assertRaisesRegex(pair.PairError, "exactly the selected"):
                pair.offline_admission_plan_facts(admission, plan, str(runtime))

    def test_paid_polybench_rejects_offline_limits_that_differ_from_the_plan(self) -> None:
        with tempfile.TemporaryDirectory() as directory:
            root = Path(directory)
            runtime = root / "podman"
            runtime.write_bytes(b"reviewed-runtime")
            plan = pair.experiment_plan(self.polybench_arguments(root), {
                "corpusId": "polybench-development-v1",
                "purpose": "development",
                "materializedMetadataSha256": "a" * 64,
                "tasks": ["example__project-1"],
            })
            admission = self.offline_admission(runtime)
            task = admission["tasks"][0]
            expected = plan["execution"]["resources"]
            for field, other in (("cpus", "2"), ("memory", "1536m"), ("pids", 256)):
                for limits in ({**expected, field: other}, {k: v for k, v in expected.items() if k != field}):
                    with self.subTest(limits=limits), self.assertRaises(pair.PairError):
                        task["resourceLimits"] = limits
                        pair.offline_admission_plan_facts(admission, plan, str(runtime))
            del task["resourceLimits"]
            with self.assertRaises(pair.PairError):
                pair.offline_admission_plan_facts(admission, plan, str(runtime))

    def test_paid_polybench_plan_rejects_non_aligned_prompt_verifier_contract(self) -> None:
        with tempfile.TemporaryDirectory() as directory:
            root = Path(directory)
            runtime = root / "podman"
            runtime.write_bytes(b"reviewed-runtime")
            plan = pair.experiment_plan(self.polybench_arguments(root), {
                "corpusId": "polybench-development-v1",
                "purpose": "development",
                "materializedMetadataSha256": "a" * 64,
                "tasks": ["example__project-1"],
            })
            admission = self.offline_admission(runtime)
            admission["allPromptVerifierContractsAligned"] = False
            admission["allModelTrialEligible"] = False
            admission["counts"]["admittedTasks"] = 0
            admission["counts"]["officialImagesEligibleForModelTrial"] = 0
            admission["tasks"][0]["modelTrialEligible"] = False
            admission["tasks"][0]["promptVerifierContract"] = {
                "disposition": "CONTRADICTORY",
                "reviewReady": True,
                "modelTrialEligible": False,
            }

            with self.assertRaisesRegex(pair.PairError, "offline admission is incomplete"):
                pair.offline_admission_plan_facts(admission, plan, str(runtime))

    def test_polybench_candidate_first_fail_fast_is_candidate_ordered_single_ablation(self) -> None:
        with tempfile.TemporaryDirectory() as directory:
            root = Path(directory)
            arguments = self.polybench_arguments(root)
            arguments.pair_kind = "product-ablation"
            arguments.experiment_id = "parallel-read-batch-v1-development"
            arguments.experiment_variable = "read-batch"
            arguments.baseline_arm = "serial-v1"
            arguments.candidate_arm = "parallel-read-batch-v1"
            arguments.candidate_first_fail_fast = True
            facts = {
                "corpusId": "polybench-development-v1",
                "purpose": "development",
                "materializedMetadataSha256": "a" * 64,
                "tasks": ["example__project-1"],
            }
            arguments.seed = next(
                seed for seed in range(32)
                if pair.paired_arm_orders(seed, facts["corpusId"], facts["tasks"])
                ["example__project-1"][0] == "candidate"
            )
            with patch.object(pair, "polybench_facts", return_value=facts):
                admitted = pair.polybench_plan(arguments)

            self.assertTrue(admitted["execution"]["candidateFailureStopsPair"])
            self.assertEqual(
                "candidate",
                admitted["execution"]["armOrderByTask"]["example__project-1"][0],
            )

            arguments.seed = next(
                seed for seed in range(32)
                if pair.paired_arm_orders(seed, facts["corpusId"], facts["tasks"])
                ["example__project-1"][0] == "baseline"
            )
            with (
                patch.object(pair, "polybench_facts", return_value=facts),
                self.assertRaisesRegex(pair.PairError, "first arm is candidate"),
            ):
                pair.polybench_plan(arguments)

    def test_polybench_candidate_failure_is_retained_without_running_baseline(self) -> None:
        with tempfile.TemporaryDirectory() as directory:
            root = Path(directory)
            materialized = root / "materialized"
            materialized.mkdir()
            arguments = self.polybench_arguments(root)
            arguments.materialized = str(materialized)
            arguments.output = str(root / "paid-output")
            arguments.candidate_first_fail_fast = True
            facts = {
                "corpusId": "polybench-development-v1",
                "purpose": "development",
                "materializedMetadataSha256": "a" * 64,
                "tasks": ["example__project-1"],
            }
            arguments.pair_kind = "product-ablation"
            arguments.experiment_id = "parallel-read-batch-v1-development"
            arguments.experiment_variable = "read-batch"
            arguments.baseline_arm = "serial-v1"
            arguments.candidate_arm = "parallel-read-batch-v1"
            arguments.seed = next(
                seed for seed in range(32)
                if pair.paired_arm_orders(seed, facts["corpusId"], facts["tasks"])
                ["example__project-1"][0] == "candidate"
            )
            plan = pair.admit_candidate_first_fail_fast(
                arguments, pair.experiment_plan(arguments, facts),
            )
            executed: list[list[str]] = []

            def execute(command: list[str], stdout: Path, **_kwargs: object) -> None:
                executed.append(command)
                stdout.write_text("{}\n", encoding="utf-8")
                trial_output = Path(command[command.index("--output") + 1])
                trial_output.mkdir(parents=True)
                (trial_output / "trial.json").write_text(
                    json.dumps({"verifiedTaskSuccess": False}), encoding="utf-8",
                )
                (trial_output / "trajectory.jsonl").write_text(
                    json.dumps({"type": "run.failed"}) + "\n", encoding="utf-8",
                )

            with (
                patch.object(pair, "polybench_plan", return_value=plan),
                patch.object(pair, "verified_offline_admission", return_value={"evidence": "offline"}),
                patch.object(pair, "bundle_first_party_adapters"),
                patch.object(pair, "require_exact_adapter_identities"),
                patch.object(pair, "verify_product_protocol_before_credential"),
                patch.object(pair, "require_model_environment"),
                patch.object(pair, "run_process", side_effect=execute),
                patch.object(
                    pair,
                    "validate_polybench_trial",
                    return_value=({
                        "modelResults": 1,
                        "productCompleted": False,
                        "behaviorResolved": False,
                        "verifiedTaskSuccess": False,
                    }, "fingerprint"),
                ),
                contextlib.redirect_stdout(io.StringIO()),
            ):
                self.assertEqual(2, pair.run_polybench_pair(arguments))

            self.assertEqual(1, len(executed))
            rejection = pair.load_json(root / "paid-output" / "screening-rejection.json")
            self.assertFalse(rejection["pairCompleted"])
            self.assertFalse(rejection["rerunAllowedForSelection"])
            self.assertFalse(rejection["recordedAfterRun"])
            self.assertEqual(1, rejection["modelResults"])
            self.assertFalse((root / "paid-output" / "baseline").exists())

    def test_provider_admission_status_requires_structured_terminal_401_or_403(self) -> None:
        with tempfile.TemporaryDirectory() as directory:
            trajectory = Path(directory) / "trajectory.jsonl"
            for terminal, expected in (
                ({"type": "run.failed", "providerHttpStatus": 401}, 401),
                ({"type": "run.failed", "providerHttpStatus": 403}, 403),
                ({"type": "run.failed", "providerHttpStatus": 429}, None),
                ({"type": "run.failed", "providerHttpStatus": 500}, None),
                ({"type": "run.failed", "runtimeReasonCode": "DEEPSEEK_HTTP_401"}, None),
                ({"type": "run.failed", "explanation": "Provider request failed with HTTP 401"}, None),
                ({"type": "run.failed", "reasonCode": "operation.unknown"}, None),
                ({"type": "run.completed", "providerHttpStatus": 401}, None),
            ):
                with self.subTest(terminal=terminal):
                    trajectory.write_text(json.dumps(terminal) + "\n", encoding="utf-8")
                    self.assertEqual(expected, pair.provider_admission_http_status(trajectory))

    def test_provider_admission_rejection_stops_before_second_pair_arm(self) -> None:
        with tempfile.TemporaryDirectory() as directory:
            root = Path(directory)
            materialized = root / "materialized"
            materialized.mkdir()
            arguments = self.polybench_arguments(root)
            arguments.materialized = str(materialized)
            arguments.output = str(root / "paid-output")
            facts = {
                "corpusId": "polybench-development-v1",
                "purpose": "development",
                "materializedMetadataSha256": "a" * 64,
                "tasks": ["example__project-1"],
            }
            plan = pair.experiment_plan(arguments, facts)
            first_arm = plan["execution"]["armOrderByTask"]["example__project-1"][0]
            second_arm = "candidate" if first_arm == "baseline" else "baseline"
            executed: list[list[str]] = []

            def execute(command: list[str], stdout: Path, **_kwargs: object) -> None:
                executed.append(command)
                stdout.write_text("{}\n", encoding="utf-8")
                trial_output = Path(command[command.index("--output") + 1])
                trial_output.mkdir(parents=True)
                (trial_output / "trial.json").write_text("{}\n", encoding="utf-8")
                (trial_output / "trajectory.jsonl").write_text(
                    json.dumps({
                        "type": "run.failed",
                        "providerHttpStatus": 401,
                    }) + "\n",
                    encoding="utf-8",
                )

            rejected_trial = {
                "modelResults": 0,
                "productCompleted": False,
                "behaviorResolved": False,
                "verifiedTaskSuccess": False,
            }
            with (
                patch.object(pair, "polybench_plan", return_value=plan),
                patch.object(pair, "verified_offline_admission", return_value={"evidence": "offline"}),
                patch.object(pair, "bundle_first_party_adapters"),
                patch.object(pair, "require_exact_adapter_identities"),
                patch.object(pair, "verify_product_protocol_before_credential"),
                patch.object(pair, "require_model_environment"),
                patch.object(pair, "run_process", side_effect=execute),
                patch.object(
                    pair,
                    "validate_polybench_trial",
                    return_value=(rejected_trial, "fingerprint"),
                ),
                contextlib.redirect_stdout(io.StringIO()),
            ):
                self.assertEqual(2, pair.run_polybench_pair(arguments))

            self.assertEqual(1, len(executed))
            rejection = pair.load_json(
                root / "paid-output" / "provider-admission-rejection.json"
            )
            self.assertEqual(first_arm, rejection["rejectedArm"])
            self.assertEqual(1, rejection["armPosition"])
            self.assertEqual(401, rejection["providerHttpStatus"])
            self.assertFalse(rejection["pairCompleted"])
            self.assertFalse(rejection["qualityEvidenceAdmissible"])
            self.assertTrue(rejection["credentialReviewRequired"])
            self.assertFalse((root / "paid-output" / second_arm).exists())

    def test_provider_rate_limit_does_not_skip_second_pair_arm(self) -> None:
        with tempfile.TemporaryDirectory() as directory:
            root = Path(directory)
            materialized = root / "materialized"
            materialized.mkdir()
            arguments = self.polybench_arguments(root)
            arguments.materialized = str(materialized)
            arguments.output = str(root / "paid-output")
            plan = pair.experiment_plan(arguments, {
                "corpusId": "polybench-development-v1",
                "purpose": "development",
                "materializedMetadataSha256": "a" * 64,
                "tasks": ["example__project-1"],
            })
            executed: list[list[str]] = []

            def execute(command: list[str], stdout: Path, **_kwargs: object) -> None:
                executed.append(command)
                if len(executed) == 2:
                    raise pair.PairError("second arm reached")
                stdout.write_text("{}\n", encoding="utf-8")
                trial_output = Path(command[command.index("--output") + 1])
                trial_output.mkdir(parents=True)
                (trial_output / "trial.json").write_text("{}\n", encoding="utf-8")
                (trial_output / "trajectory.jsonl").write_text(
                    json.dumps({
                        "type": "run.failed",
                        "providerHttpStatus": 429,
                    }) + "\n",
                    encoding="utf-8",
                )

            with (
                patch.object(pair, "polybench_plan", return_value=plan),
                patch.object(pair, "verified_offline_admission", return_value={"evidence": "offline"}),
                patch.object(pair, "bundle_first_party_adapters"),
                patch.object(pair, "require_exact_adapter_identities"),
                patch.object(pair, "verify_product_protocol_before_credential"),
                patch.object(pair, "require_model_environment"),
                patch.object(pair, "run_process", side_effect=execute),
                patch.object(
                    pair,
                    "validate_polybench_trial",
                    return_value=({"modelResults": 0}, "fingerprint"),
                ),
                self.assertRaisesRegex(pair.PairError, "second arm reached"),
            ):
                pair.run_polybench_pair(arguments)

            self.assertEqual(2, len(executed))
            self.assertFalse((root / "paid-output" / "provider-admission-rejection.json").exists())

    def test_paid_polybench_plan_rejects_runtime_drift_before_model_admission(self) -> None:
        with tempfile.TemporaryDirectory() as directory:
            root = Path(directory)
            runtime = root / "podman"
            runtime.write_bytes(b"current-runtime")
            plan = pair.experiment_plan(self.polybench_arguments(root), {
                "corpusId": "polybench-development-v1",
                "purpose": "development",
                "materializedMetadataSha256": "a" * 64,
                "tasks": ["example__project-1"],
            })
            admission = self.offline_admission(runtime)
            admission["tasks"][0]["runtime"]["clientSha256"] = "0" * 64
            with self.assertRaisesRegex(pair.PairError, "selected runtime"):
                pair.offline_admission_plan_facts(admission, plan, str(runtime))

    def test_paid_polybench_fails_offline_before_reading_model_environment(self) -> None:
        with tempfile.TemporaryDirectory() as directory:
            root = Path(directory)
            materialized = root / "materialized"
            materialized.mkdir()
            arguments = self.polybench_arguments(root)
            arguments.materialized = str(materialized)
            arguments.output = str(root / "paid-output")
            plan = pair.experiment_plan(arguments, {
                "corpusId": "polybench-development-v1",
                "purpose": "development",
                "materializedMetadataSha256": "a" * 64,
                "tasks": ["example__project-1"],
            })
            with (
                patch.object(pair, "polybench_plan", return_value=plan),
                patch.object(
                    pair,
                    "verified_offline_admission",
                    side_effect=pair.PairError("offline evidence rejected"),
                ),
                patch.object(pair, "require_model_environment") as credential,
            ):
                with self.assertRaisesRegex(pair.PairError, "offline evidence rejected"):
                    pair.run_polybench_pair(arguments)
            credential.assert_not_called()
            self.assertFalse((root / "paid-output").exists())

    def test_paid_polybench_fails_cross_language_before_reading_model_environment(self) -> None:
        with tempfile.TemporaryDirectory() as directory:
            root = Path(directory)
            materialized = root / "materialized"
            materialized.mkdir()
            arguments = self.polybench_arguments(root)
            arguments.materialized = str(materialized)
            arguments.output = str(root / "paid-output")
            plan = pair.experiment_plan(arguments, {
                "corpusId": "polybench-development-v1",
                "purpose": "development",
                "materializedMetadataSha256": "a" * 64,
                "tasks": ["example__project-1"],
            })
            with (
                patch.object(pair, "polybench_plan", return_value=plan),
                patch.object(pair, "verified_offline_admission", return_value={"evidence": "offline"}),
                patch.object(pair, "bundle_first_party_adapters"),
                patch.object(pair, "require_exact_adapter_identities"),
                patch.object(
                    pair,
                    "verify_product_protocol_before_credential",
                    side_effect=pair.PairError("cross-language protocol rejected"),
                ),
                patch.object(pair, "require_model_environment") as credential,
            ):
                with self.assertRaisesRegex(pair.PairError, "cross-language protocol rejected"):
                    pair.run_polybench_pair(arguments)
            credential.assert_not_called()

    def test_paid_polybench_replans_after_bundle_before_reading_credential(self) -> None:
        with tempfile.TemporaryDirectory() as directory:
            root = Path(directory)
            materialized = root / "materialized"
            materialized.mkdir()
            arguments = self.polybench_arguments(root)
            arguments.materialized = str(materialized)
            arguments.output = str(root / "paid-output")
            bun = root / "bun"
            bun.write_text("#!/bin/sh\n", encoding="utf-8")
            bun.chmod(0o700)
            facts = {
                "corpusId": "polybench-development-v1",
                "purpose": "development",
                "materializedMetadataSha256": "a" * 64,
                "tasks": ["example__project-1"],
            }
            arguments.seed = next(
                seed for seed in range(32)
                if pair.paired_arm_orders(seed, facts["corpusId"], facts["tasks"])
                ["example__project-1"][0] == "candidate"
            )
            events: list[str] = []

            def bundle(namespace: argparse.Namespace, output: Path) -> None:
                events.append("bundle")
                adapters = output / "adapters"
                adapters.mkdir()
                namespace._minimal_adapter = adapters / "minimal.js"
                namespace._product_adapter = adapters / "product.js"
                namespace._minimal_adapter.write_text("minimal bundle", encoding="utf-8")
                namespace._product_adapter.write_text("product bundle", encoding="utf-8")

            def credential(_namespace: argparse.Namespace) -> None:
                events.append("credential")

            def execute(command: list[str], _stdout: Path, **_kwargs: object) -> None:
                events.append("trial")
                adapter = json.loads(command[command.index("--adapter-argv") + 1])
                self.assertEqual(str(arguments._product_adapter), adapter[1])
                raise pair.PairError("stop after exact command inspection")

            with (
                patch.object(pair, "polybench_plan", side_effect=lambda value: pair.experiment_plan(value, facts)),
                patch.object(pair.shutil, "which", return_value=str(bun)),
                patch.object(pair, "verified_offline_admission", return_value={"evidence": "offline"}),
                patch.object(pair, "bundle_first_party_adapters", side_effect=bundle),
                patch.object(
                    pair,
                    "verify_product_protocol_before_credential",
                    side_effect=lambda _output: events.append("protocol"),
                ),
                patch.object(pair, "require_model_environment", side_effect=credential),
                patch.object(pair, "run_process", side_effect=execute),
            ):
                with self.assertRaisesRegex(pair.PairError, "exact command inspection"):
                    pair.run_polybench_pair(arguments)

            self.assertEqual(["bundle", "protocol", "credential", "trial"], events)
            plan = pair.load_json(Path(arguments.output) / "plan.json")
            self.assertEqual(
                pair.sha256_file(arguments._product_adapter),
                plan["arms"]["candidate"]["adapterBundleSha256"],
            )

    @staticmethod
    def polybench_arguments(root: Path) -> argparse.Namespace:
        return argparse.Namespace(
            materialized=str(root / "materialized"), task=[],
            runtime="/opt/homebrew/bin/podman", output=str(root / "pair"),
            model="deepseek-v4-flash", reasoning_effort="high",
            max_output_tokens=8192, provider_fingerprint="deepseek-official-api-v1",
            seed=0, execution_profile="polybench-unattended", network_policy="none",
            toolchain_fingerprint="jdk17-bun1.3.14",
            baseline_revision="minimal-shell-v1", candidate_revision="longo-product-v1",
            baseline_adapter_argv=None, candidate_adapter_argv=None,
            wall_clock_seconds=1800, test_timeout_seconds=1800, engine_timeout=300,
            pull=False, skip_product_build=True, offline_evidence=[],
        )

    @staticmethod
    def offline_admission(runtime: Path) -> dict[str, object]:
        digest = pair.sha256_file(runtime)
        return {
            "schemaVersion": 1,
            "evidence": "longo-polybench-offline-admission-v2",
            "admissionRevision": "f" * 64,
            "corpus": {
                "id": "polybench-development-v1",
                "metadataSha256": "a" * 64,
            },
            "tasks": [{
                "taskId": "example__project-1",
                "offlineEnvelopeSha256": "1" * 64,
                "preparationSha256": "2" * 64,
                "verificationSha256": "3" * 64,
                "resourceLimits": {"cpus": "4", "memory": "12g", "pids": 2048},
                "preparationReady": True,
                "offlineEnvelopeReady": True,
                "contractReviewReady": True,
                "modelTrialEligible": True,
                "taskSuccessEvaluated": False,
                "modelResults": 0,
                "promptVerifierContract": {
                    "disposition": "ALIGNED",
                    "reviewReady": True,
                    "modelTrialEligible": True,
                },
                "runtime": {"clientSha256": digest},
            }],
            "counts": {
                "admittedTasks": 1,
                "officialImagesEligibleForModelTrial": 1,
            },
            "allInputsFullyReverified": True,
            "allOfflineEnvelopeReady": True,
            "allPromptVerifierContractsAligned": True,
            "allModelTrialEligible": True,
            "taskSuccessEvaluated": False,
            "modelResults": 0,
        }

    @staticmethod
    def polybench_trial(plan: dict[str, object], arm: str, trial_root: Path) -> dict[str, object]:
        arm_facts = plan["arms"][arm]
        experiment = arm_facts.get("experiment")
        comparison_input = {
            "schemaVersion": 1,
            "corpusId": "polybench-development-v1",
            "taskId": "example__project-1",
            "metadataSha256": "a" * 64,
            "taskContractSha256": "b" * 64,
            "promptSha256": "c" * 64,
            "image": "example.invalid/task@sha256:" + "d" * 64,
            "platform": "linux/amd64",
            "containerWorkspacePath": "/testbed",
            "model": "deepseek-v4-flash",
            "providerFingerprint": plan["modelProfile"]["providerFingerprint"],
            "seed": 0,
            "harness": arm_facts["harness"],
            "harnessRevision": arm_facts["revision"],
            "variant": arm_facts["variant"],
            "executionProfile": "polybench-unattended",
            "networkPolicy": "none",
            "modelExecutionDeclared": True,
            "allowedEnvironmentNames": sorted(pair.allowed_provider_environment()),
            "adapterCommandTemplateSha256": arm_facts["adapterArgvSha256"],
            "adapterProgramSha256": arm_facts["adapterExecutableSha256"],
            "adapterInputsSha256": arm_facts["adapterInputsSha256"],
            "runtimeSha256": "e" * 64,
            "engineVersionSha256": "f" * 64,
            "commandHomeSha256": "0" * 64,
            "budgets": {"cpus": "4", "memory": "12g", "pids": 2048},
            "host": {"system": "Darwin", "machine": "arm64"},
            **({} if experiment is None else {"experiment": experiment}),
        }
        usage = {
            "inputTokens": 100, "cachedInputTokens": 0,
            "outputTokens": 20, "reasoningTokens": 10, "cost": "0",
            "inputTokensReported": True, "cachedInputTokensReported": False,
            "outputTokensReported": True, "reasoningTokensReported": True,
            "costReported": False, "complete": False,
        }
        resources = comparison_input["budgets"]
        resource_path = trial_root / "preparation" / "agent-artifacts" / "execution-control" / "oci-resource-profile.json"
        resource_path.parent.mkdir(parents=True)
        resource_path.write_bytes(pair.canonical({
            "schemaVersion": 1,
            "containerId": "a" * 64,
            "resources": resources,
            "ociArguments": [f"--pids-limit={resources['pids']}", f"--memory={resources['memory']}", f"--cpus={resources['cpus']}"],
        }) + b"\n")
        return {
            "schemaVersion": 1,
            "trial": "longo-polybench-product-v1",
            "taskId": "example__project-1",
            "settled": True,
            "infrastructureFailure": "",
            "modelResults": 1,
            "agentDurationMs": 900,
            "agentDurationSource": "trajectory-runtime-terminal",
            "durationMs": 1000,
            "productCompleted": arm == "candidate",
            "behaviorResolved": arm == "candidate",
            "verifiedTaskSuccess": arm == "candidate",
            "harness": {
                "id": arm_facts["harness"],
                "revision": arm_facts["revision"],
                "variant": arm_facts["variant"],
                **({} if experiment is None else {"experiment": experiment}),
            },
            "model": {
                "id": "deepseek-v4-flash",
                "providerFingerprint": plan["modelProfile"]["providerFingerprint"],
                "evidenceAccepted": True,
            },
            "allowedEnvironmentNames": sorted(pair.allowed_provider_environment()),
            "agentResourceReceipt": {"status": "APPLIED", "resources": comparison_input["budgets"],
                                     "receiptSha256": pair.sha256_file(resource_path)},
            "comparisonInput": comparison_input,
            "comparisonFingerprint": pair.sha256_json(comparison_input),
            "metrics": {
                "usage": usage, "modelCalls": 1, "toolCalls": 2,
                "toolCallsByName": {"apply_patch": 1, "run_command": 1},
                "failedToolCalls": 0,
                "unknownOperations": 0, "manualInterventions": 0,
                "contentFreeTiming": {
                    "scheme": "monotonic-agent-milestones-v1",
                    "clockComplete": True,
                    "firstModelOutputMs": 40,
                    "firstModelResponseMs": 100,
                    "firstSuccessfulMutationMs": 400,
                    "admittedVerificationMs": 800,
                    "runtimeTerminalMs": 900,
                    "postAdmissionWasteMs": 100,
                },
                "providerPerformance": {
                    "reported": True,
                    "retryAttempts": 0,
                    "retryScheduledAttempts": 0,
                    "retryBackoffMs": 0,
                    "retryFailureCodes": [],
                    "firstEventP95Ms": 120,
                    "completionP95Ms": 700,
                },
            },
            "candidate": {"paths": ["src/main/java/Main.java"], "pathPolicyPassed": True, "hiddenTestOverlap": []},
            "verification": {"resolved": arm == "candidate"},
            "adapter": {"exitCode": 0, "startError": None, "timedOut": False},
        }

    @staticmethod
    def write_manifest(root: Path, purpose: str, tasks: list[str]) -> Path:
        source = pair.ROOT / "evals" / "code" / "corpus" / "smoke-v1"
        suite = root / "suite"
        shutil.copytree(source, suite)
        path = suite / "manifest.json"
        manifest = json.loads(path.read_text(encoding="utf-8"))
        manifest["corpusId"] = f"private-{purpose}-v1"
        manifest["purpose"] = purpose
        template = manifest["tasks"][0]
        manifest["tasks"] = []
        for task in tasks:
            candidate = json.loads(json.dumps(template))
            candidate["id"] = task
            candidate["contamination"] = {
                "origin": "derived",
                "trainingRisk": "private-reviewed-fixture",
                "benchmarkEligible": True,
            }
            manifest["tasks"].append(candidate)
        path.write_text(json.dumps(manifest), encoding="utf-8")
        return path

    @staticmethod
    def write_held_out_attestation(manifest_path: Path, tasks: list[str]) -> Path:
        manifest, manifest_root = pair.load_manifest(manifest_path)
        selected = set(tasks)
        sealed_tasks = []
        for task in manifest["tasks"]:
            if task["id"] not in selected:
                continue
            sealed_tasks.append({
                "id": task["id"],
                "promptSha256": pair.sha256_file((manifest_root / task["promptFile"]).resolve()),
                "repositoryTreeSha256": task["repository"]["treeSha256"],
            })
        attestation = {
            "schemaVersion": 1,
            "kind": "compileflow.private-held-out-attestation",
            "issuer": "independent-eval-owner",
            "issuedAt": "2026-08-27T00:00:00Z",
            "corpusId": manifest["corpusId"],
            "manifestSha256": pair.sha256_file(manifest_path),
            "corpusSealSha256": pair.sha256_json({
                "manifestSha256": pair.sha256_file(manifest_path),
                "tasks": sealed_tasks,
            }),
            "assertions": {
                "independentSource": True,
                "privateSource": True,
                "candidateUnseenBeforeFreeze": True,
                "verifierSealedBeforeExecution": True,
            },
        }
        path = manifest_path.parent / "held-out-attestation.json"
        path.write_bytes(pair.canonical(attestation) + b"\n")
        return path

    @staticmethod
    def arguments(manifest: Path, purpose: str) -> argparse.Namespace:
        return argparse.Namespace(
            manifest=str(manifest), purpose=purpose, task=[],
            model="deepseek-v4-flash", reasoning_effort="high",
            max_output_tokens=8192, provider_fingerprint="deepseek-official-api-v1",
            seed=0, execution_profile="harnessbench-workspace-auto-approve",
            network_policy="provider-host-only", toolchain_fingerprint="jdk17-bun1.3.14",
            baseline_revision="minimal-shell-v1", candidate_revision="longo-product-v1",
            baseline_adapter_argv=None, candidate_adapter_argv=None,
        )

    @staticmethod
    def result(purpose: str, tasks: list[str]) -> dict[str, object]:
        plan: dict[str, object] = {
            "schemaVersion": 1,
            "kind": "compileflow.deepseek-pair-plan",
            "generatedAt": "2026-08-23T00:00:00Z",
            "manifest": {
                "corpusId": f"private-{purpose}-v1",
                "purpose": purpose,
                "manifestSha256": "0" * 64,
                "tasks": tasks,
            },
            "modelProfile": {
                "provider": "deepseek", "model": "deepseek-v4-flash",
                "reasoningEffort": "high", "maxOutputTokens": 8192,
                "providerFingerprint": "deepseek-official-api-v1:thinking-high:max-output-8192",
                "providerSeedSupported": False,
            },
            "execution": {
                "seedLabel": 0, "executionProfile": "harnessbench-workspace-auto-approve",
                "networkPolicy": "provider-host-only", "toolchainFingerprint": "jdk17-bun1.3.14",
            },
            "arms": {
                "baseline": {
                    "harness": "minimal-shell", "revision": "minimal-shell-v1",
                    "variant": "unrestricted-shell-one-tool", "adapterArgvSha256": "1" * 64,
                },
                "candidate": {
                    "harness": "longo-app-protocol", "revision": "longo-product-v1",
                    "variant": "java-authoritative-code-product", "adapterArgvSha256": "2" * 64,
                },
            },
        }
        baseline_success = [True, *([False] * (len(tasks) - 1))]
        candidate_success = [True] * len(tasks)
        def aggregate(success: list[bool]) -> dict[str, object]:
            solved = sum(success)
            candidate = solved == len(tasks)
            input_tokens = 80 * solved if candidate else 100 * solved
            output_tokens = 20 * solved
            tool_calls = 4 * solved if candidate else 5 * solved
            return {
                "runs": len(tasks), "verifiedSuccessRate": sum(success) / len(tasks),
                "inputTokensReportedRuns": len(tasks), "outputTokensReportedRuns": len(tasks),
                "costReportedRuns": 0, "unknownOperations": 0, "manualInterventions": 0,
                "efficiency": pair.efficiency_metrics(
                    runs=len(tasks), solved=solved, input_tokens=input_tokens, cached_tokens=0,
                    output_tokens=output_tokens, cost=decimal.Decimal(0), tool_calls=tool_calls,
                    model_calls=solved, wall_clock_ms=100 * len(tasks),
                    input_reported_runs=len(tasks), cached_reported_runs=0,
                    output_reported_runs=len(tasks), cost_reported_runs=0,
                ),
            }
        comparison: dict[str, object] = {
            "schemaVersion": 1,
            "pairedRuns": len(tasks),
            "baseline": aggregate(baseline_success),
            "candidate": aggregate(candidate_success),
            "pairs": [{
                "comparisonFingerprint": str(index).zfill(64),
                "baselineTrialSha256": pair.sha256_json(["baseline", task]),
                "candidateTrialSha256": pair.sha256_json(["candidate", task]),
                "taskId": task,
                "baselineHarness": {
                    "id": "minimal-shell", "revision": "minimal-shell-v1",
                    "variant": "unrestricted-shell-one-tool",
                },
                "candidateHarness": {
                    "id": "longo-app-protocol", "revision": "longo-product-v1",
                    "variant": "java-authoritative-code-product",
                },
                "baselineSuccess": baseline_success[index],
                "candidateSuccess": candidate_success[index],
            } for index, task in enumerate(tasks)],
        }
        return {
            "schemaVersion": 1,
            "kind": "compileflow.deepseek-pair-result",
            "generatedAt": "2026-08-23T01:00:00Z",
            "purpose": purpose,
            "planSha256": pair.sha256_evidence(plan),
            "comparisonSha256": pair.sha256_evidence(comparison),
            "plan": plan,
            "comparison": comparison,
        }

    @staticmethod
    def meter_evidence(prompt_tokens: int) -> dict[str, object]:
        return {
            "schemaVersion": 4,
            "kind": "compileflow.provider-boundary-meter",
            "upstreamOrigin": "https://api.deepseek.com",
            "startedAt": "2026-08-24T00:00:00Z",
            "finishedAt": "2026-08-24T00:00:01Z",
            "requests": 1,
            "responsesWithUsage": 1,
            "responsesWithFinalUsage": 1,
            "usageComplete": True,
            "responsesWithoutUsage": 0,
            "transportFailures": 0,
            "requestsSettled": True,
            "promptTokens": prompt_tokens,
            "outputTokens": 20,
            "cacheHitTokens": prompt_tokens // 2,
            "cacheMissTokens": prompt_tokens - prompt_tokens // 2,
            "cacheSplitReported": True,
            "reasoningTokens": 10,
            "reasoningTokensReported": True,
            "firstRequestCacheHitTokens": prompt_tokens // 2,
            "firstRequestCacheMissTokens": prompt_tokens - prompt_tokens // 2,
            "requestBodyBytes": 1024,
            "requestShape": {
                "measurement": "normalized-json-item-bytes",
                "tokenEstimate": False,
                "analyzedRequests": 1,
                "unanalyzedRequests": 0,
                "messages": 4,
                "toolDefinitions": 5,
                "systemMessageBytes": 200,
                "userMessageBytes": 100,
                "assistantMessageBytes": 300,
                "toolResultMessageBytes": 250,
                "otherMessageBytes": 0,
                "toolDefinitionBytes": 150,
                "largestMessageBytes": 200,
            },
            "latencyMs": {
                "upstreamHeadersP95": 10,
                "firstByteP95": 20,
                "completeP95": 30,
            },
            "transport": {
                "implementation": "python-stdlib-urllib",
                "upstreamHttpVersion": "http/1.1",
                "connectionReuse": False,
                "absoluteLatencyAdmissible": False,
                "latencyPurpose": "meter-path-diagnostics-only",
            },
            "cost": {
                "reported": False,
                "value": None,
                "currency": None,
                "pricesPerMillion": None,
            },
            "contentRetained": False,
        }

    @staticmethod
    def ablation_result(purpose: str, tasks: list[str]) -> dict[str, object]:
        result = DeepSeekPairTest.result(purpose, tasks)
        plan = result["plan"]
        plan["pairKind"] = "product-ablation"
        plan["execution"]["providerBoundaryMeter"] = {
            "enabled": True,
            "upstreamOrigin": "https://api.deepseek.com",
            "pricing": {
                "uncachedInputPerMillion": "1",
                "cacheHitPerMillion": "0.1",
                "outputPerMillion": "2",
                "currency": "USD",
                "source": "https://api-docs.deepseek.com/quick_start/pricing",
                "schedule": "fixture-off-peak",
            },
        }
        plan["arms"]["baseline"] = {
            "harness": "longo-app-protocol",
            "revision": "longo-product-capacity-v1",
            "variant": "java-authoritative-code-product",
            "adapterArgvSha256": "1" * 64,
            "experiment": {
                "id": "stable-tool-results-v1",
                "variable": "context-projection",
                "arm": "capacity-v1",
            },
        }
        plan["arms"]["candidate"]["experiment"] = {
            "id": "stable-tool-results-v1",
            "variable": "context-projection",
            "arm": "stable-tool-results-v1",
        }
        comparison = result["comparison"]
        comparison["baseline"].update({
            "inputTokens": 1000,
            "outputTokens": 100,
            "cost": "0",
            "toolCalls": 10,
        })
        comparison["candidate"].update({
            "inputTokens": 800,
            "outputTokens": 100,
            "cost": "0",
            "toolCalls": 9,
        })
        for item in comparison["pairs"]:
            item["baselineHarness"] = {
                "id": "longo-app-protocol",
                "revision": "longo-product-capacity-v1",
                "variant": "java-authoritative-code-product",
                "experiment": plan["arms"]["baseline"]["experiment"],
            }
            item["candidateHarness"]["experiment"] = plan["arms"]["candidate"]["experiment"]
        def boundary_aggregate(prompt: int, cost: str) -> dict[str, object]:
            return {
                "promptTokens": prompt,
                "outputTokens": 100,
                "cacheHitTokens": prompt // 2,
                "cacheMissTokens": prompt - prompt // 2,
                "cacheSplitReported": True,
                "firstRequestCacheSplitReported": True,
                "cost": {
                    "reported": True,
                    "value": cost,
                    "currency": "USD",
                    "source": "https://api-docs.deepseek.com/quick_start/pricing",
                    "schedule": "fixture-off-peak",
                },
            }
        comparison["providerBoundary"] = {
            "schemaVersion": 1,
            "kind": "compileflow.provider-boundary-comparison",
            "baseline": boundary_aggregate(1000, "0.00075"),
            "candidate": boundary_aggregate(800, "0.00064"),
            "admission": {
                "tokenEvidence": True,
                "cacheEvidence": True,
                "costEvidence": True,
            },
            "executionOrderBalanced": True,
            "selfReportDivergence": {
                "baseline": {
                    "comparable": True,
                    "cacheComparable": True,
                    "inputTokensHarnessMinusMeter": 0,
                    "outputTokensHarnessMinusMeter": 0,
                    "cachedInputTokensHarnessMinusMeter": 0,
                },
                "candidate": {
                    "comparable": True,
                    "cacheComparable": True,
                    "inputTokensHarnessMinusMeter": 0,
                    "outputTokensHarnessMinusMeter": 0,
                    "cachedInputTokensHarnessMinusMeter": 0,
                },
            },
            "contentRetained": False,
        }
        result["planSha256"] = pair.sha256_evidence(plan)
        result["comparisonSha256"] = pair.sha256_evidence(comparison)
        return result


class TrajectoryReadBoundaryTest(unittest.TestCase):
    """Exercise the retained-byte boundary with real, bounded file fixtures."""

    LIMIT = 4 * 1024 * 1024
    PROFILE = {"provider": "deepseek", "model": "deepseek-v4-flash", "reasoningEffort": "high"}
    CONSUMERS = ("profile", "terminal", "receipt")

    def setUp(self) -> None:
        self.directory = tempfile.TemporaryDirectory()
        self.addCleanup(self.directory.cleanup)
        self.root = Path(self.directory.name)
        self.trajectory = self.root / "trajectory.jsonl"

    @classmethod
    def payload(cls) -> bytes:
        return pair.canonical({"modelProfile": cls.PROFILE, "note": "真实 UTF-8"}) + b"\n" + pair.canonical({"type": "run.completed"})

    def write_fixture(self, name: str, data: bytes) -> None:
        self.trajectory.write_bytes(data)

    def consume(self, consumer: str) -> object:
        if consumer == "profile":
            return pair.trajectory_profile(self.trajectory)
        if consumer == "terminal":
            return pair.trajectory_terminal_event(self.trajectory)
        return pair.retained_run_limits_receipt(self.trajectory, {}, {})

    def check_value(self, consumer: str, value: object) -> None:
        if consumer == "profile":
            self.assertEqual(self.PROFILE, value)
        elif consumer == "terminal":
            self.assertEqual({"type": "run.completed"}, value)
        else:
            self.assertIsNone(value)  # Missing historical receipts remain unverified.

    def test_preserves_regular_utf8_line_formats_and_historical_receipts(self) -> None:
        raw = self.payload()
        fixtures = {
            "no_final_newline": raw,
            "lf": raw + b"\n",
            "crlf": raw.replace(b"\n", b"\r\n") + b"\r\n",
        }
        for name, data in fixtures.items():
            self.write_fixture(name, data)
            for consumer in self.CONSUMERS:
                with self.subTest(case=name, consumer=consumer):
                    self.check_value(consumer, self.consume(consumer))

    def test_exact_byte_limit_accepts_and_oversize_rejects_before_json(self) -> None:
        raw = self.payload()
        self.write_fixture("exact_byte_limit", raw + b" " * (self.LIMIT - len(raw)))
        for consumer in self.CONSUMERS:
            with self.subTest(case="exact_byte_limit", consumer=consumer):
                self.check_value(consumer, self.consume(consumer))
        header, terminal = raw.split(b"\n")
        oversized = {
            "oversized_tail": raw + b" " * (self.LIMIT + 1 - len(raw)),
            "oversized_first_line": header + b" " * (self.LIMIT + 1 - len(raw)) + b"\n" + terminal,
        }
        for name, data in oversized.items():
            self.write_fixture(name, data)
            for consumer in self.CONSUMERS:
                with self.subTest(case=name, consumer=consumer):
                    with patch.object(pair.json, "loads", side_effect=AssertionError("oversized bytes reached JSON parsing")):
                        with self.assertRaises(pair.PairError):
                            self.consume(consumer)

    def test_keeps_invalid_utf8_duplicate_and_framing_rejection(self) -> None:
        for consumer in self.CONSUMERS:
            self.write_fixture("invalid_utf8_tail", self.payload() + b"\xff")
            with self.subTest(case="invalid_utf8_tail", consumer=consumer):
                with self.assertRaises(pair.PairError):
                    self.consume(consumer)
        fixtures = (
            ("duplicate_profile", "profile", b'{"modelProfile":{},"modelProfile":{}}'),
            ("duplicate_terminal", "terminal", b'{"type":"run.completed","type":"run.failed"}'),
            ("duplicate_receipt_input", "receipt", b'{"modelProfile":{},"modelProfile":{}}'),
            ("missing_profile", "profile", b'{}'),
            ("nonterminal", "terminal", b'{"type":"run.started"}'),
            ("empty_profile", "profile", b""),
            ("empty_terminal", "terminal", b""),
        )
        for name, consumer, raw in fixtures:
            self.write_fixture(name, raw)
            with self.subTest(case=name, consumer=consumer):
                with self.assertRaises(pair.PairError):
                    self.consume(consumer)

    def test_final_symlinks_and_directories_are_not_trajectory_evidence(self) -> None:
        target = self.root / "target.jsonl"
        target.write_bytes(self.payload())
        for kind in ("symlink", "directory"):
            if kind == "symlink":
                self.trajectory.symlink_to(target)
            else:
                self.trajectory.mkdir()
            try:
                for consumer in self.CONSUMERS:
                    with self.subTest(case=kind, consumer=consumer):
                        with self.assertRaises((pair.PairError, OSError)):
                            self.consume(consumer)
            finally:
                if kind == "symlink":
                    self.trajectory.unlink()
                else:
                    self.trajectory.rmdir()

    def test_real_short_reads_preserve_every_consumer(self) -> None:
        original_read = os.read
        original_open = os.open
        for consumer in self.CONSUMERS:
            self.write_fixture("short_read", self.payload())
            descriptors = []
            reads = []

            def open_file(path, flags, *args, **kwargs):
                descriptor = original_open(path, flags, *args, **kwargs)
                if Path(path) == self.trajectory:
                    descriptors.append(descriptor)
                return descriptor

            def read_file(descriptor, requested):
                part = original_read(descriptor, min(requested, 7))
                if descriptor in descriptors:
                    reads.append((requested, len(part)))
                return part

            with self.subTest(case="short_read", consumer=consumer):
                with patch.object(os, "open", open_file), patch.object(os, "read", read_file):
                    self.check_value(consumer, self.consume(consumer))
                if descriptors:
                    self.assertGreater(len(reads), 1)
                    self.assertEqual(len(self.payload()), sum(size for _, size in reads))
                    self.assertTrue(all(0 < requested <= 65536 for requested, _ in reads))
                for descriptor in descriptors:
                    with self.assertRaises(OSError):
                        os.fstat(descriptor)

    def test_actual_growth_is_bounded_before_decode_for_every_consumer(self) -> None:
        original_path_open, original_read, original_open = Path.open, os.read, os.open
        raw = self.payload()
        growth = b" " * (self.LIMIT + 1 - len(raw))
        for consumer in self.CONSUMERS:
            self.write_fixture("grows_after_metadata", raw)
            descriptors, reads, legacy_streams = [], [], []
            grew = False

            def grow():
                nonlocal grew
                if not grew:
                    with original_path_open(self.trajectory, "ab") as destination:
                        destination.write(growth)
                    grew = True

            def open_file(path, flags, *args, **kwargs):
                descriptor = original_open(path, flags, *args, **kwargs)
                if Path(path) == self.trajectory:
                    descriptors.append(descriptor)
                return descriptor

            def read_file(descriptor, requested):
                if descriptor in descriptors:
                    grow()
                part = original_read(descriptor, requested)
                if descriptor in descriptors:
                    reads.append((requested, len(part)))
                return part

            @contextlib.contextmanager
            def growing_legacy_open(path, *args, **kwargs):
                with original_path_open(path, *args, **kwargs) as source:
                    if path != self.trajectory:
                        yield source
                        return
                    legacy_streams.append(source)

                    class GrowingReader:
                        def read(self, *read_args, **read_kwargs):
                            grow()
                            return source.read(*read_args, **read_kwargs)

                    yield GrowingReader()

            with self.subTest(case="grows_after_metadata", consumer=consumer):
                with patch.object(Path, "open", growing_legacy_open), patch.object(os, "open", open_file), patch.object(os, "read", read_file):
                    with self.assertRaises(pair.PairError):
                        self.consume(consumer)
                self.assertTrue(grew)
                self.assertEqual(self.LIMIT + 1, self.trajectory.stat().st_size)
                self.assertEqual(self.LIMIT + 1, sum(size for _, size in reads))
                self.assertTrue(all(0 < requested <= 65536 for requested, _ in reads))
                self.assertTrue(all(stream.closed for stream in legacy_streams))
                for descriptor in descriptors:
                    with self.assertRaises(OSError):
                        os.fstat(descriptor)

    @unittest.skipUnless(os.name == "posix" and hasattr(os, "O_NONBLOCK") and hasattr(os, "mkfifo"), "requires POSIX FIFO/nonblocking open")
    def test_regular_path_replaced_by_fifo_cannot_block_open(self) -> None:
        self.write_fixture("replaced_by_fifo", self.payload())
        original_open = os.open
        descriptors = []

        def replace_before_open(path, flags, *args, **kwargs):
            if Path(path) == self.trajectory:
                self.assertTrue(flags & os.O_NONBLOCK)
                self.trajectory.unlink()
                os.mkfifo(self.trajectory)
            descriptor = original_open(path, flags, *args, **kwargs)
            descriptors.append(descriptor)
            return descriptor

        with patch.object(os, "open", replace_before_open):
            with self.assertRaises(pair.PairError):
                pair.trajectory_profile(self.trajectory)
        for descriptor in descriptors:
            with self.assertRaises(OSError):
                os.fstat(descriptor)

    def test_actual_read_failure_closes_descriptor(self) -> None:
        self.write_fixture("read_failure", self.payload())
        original_open = os.open
        descriptors = []

        def open_file(path, flags, *args, **kwargs):
            descriptor = original_open(path, flags, *args, **kwargs)
            descriptors.append(descriptor)
            return descriptor

        with patch.object(os, "open", open_file), patch.object(os, "read", side_effect=OSError("fixture read failure")):
            with self.assertRaises(pair.PairError):
                pair.trajectory_profile(self.trajectory)
        for descriptor in descriptors:
            with self.assertRaises(OSError):
                os.fstat(descriptor)

    def test_real_polybench_validation_rejects_profile_before_receipt(self) -> None:
        with patch.dict(os.environ, {
            "DEEPSEEK_API_KEY": "test-only",
            "LONGO_DEEPSEEK_REASONING_EFFORT": "high",
            "LONGO_MAX_OUTPUT_TOKENS": "8192",
        }, clear=True):
            arguments = DeepSeekPairTest.polybench_arguments(self.root)
            plan = pair.experiment_plan(arguments, {
                "corpusId": "polybench-development-v1",
                "purpose": "development",
                "materializedMetadataSha256": "a" * 64,
                "tasks": ["example__project-1"],
            })
            for arm in ("baseline", "candidate"):
                trial_root = self.root / arm / "example__project-1"
                trial_root.mkdir(parents=True)
                self.trajectory = trial_root / "trajectory.jsonl"
                self.write_fixture("real_trial_normal_" + arm, self.payload())
                trial = DeepSeekPairTest.polybench_trial(plan, arm, trial_root)
                trial_path = trial_root / "trial.json"
                trial_path.write_bytes(pair.canonical(trial) + b"\n")
                with self.subTest(case="real_trial_normal", consumer=arm):
                    pair.validate_polybench_trial(trial_path, plan, arguments, arm, "example__project-1")
                self.write_fixture("real_trial_oversize_" + arm, self.payload() + b" " * (self.LIMIT + 1 - len(self.payload())))
                with self.subTest(case="real_trial_oversize", consumer=arm):
                    with patch.object(pair, "retained_run_limits_receipt", wraps=pair.retained_run_limits_receipt) as receipt:
                        with self.assertRaises(pair.PairError):
                            pair.validate_polybench_trial(trial_path, plan, arguments, arm, "example__project-1")
                    receipt.assert_not_called()


if __name__ == "__main__":
    unittest.main()
