#!/usr/bin/env python3
"""Run the deterministic Coding + Cost + Causal + Chaos baseline.

The runner deliberately composes existing authoritative checks instead of
reimplementing their oracles. It emits one machine-readable report that binds
the exact manifests, commands, repository revision and outcomes used for the
decision.
"""

from __future__ import annotations

import argparse
import hashlib
import json
import os
from pathlib import Path
import subprocess
import sys
import tempfile
import time
import uuid
from typing import Any
from xml.etree.ElementTree import ParseError

ROOT = Path(__file__).resolve().parents[1]
sys.path.insert(0, str(ROOT / "evals"))
sys.path.insert(0, str(ROOT / "evals" / "code"))
from reliability.verify_reports import verify_evidence
from process_lifecycle import (
    ProcessLifecycleError, await_process_completion, require_process_groups, source_revision,
)

DEFAULT_MANIFEST = ROOT / "evals" / "baseline-v1.json"
DEFAULT_REPORT = ROOT / "target" / "evaluation-baseline-report.json"
LANES = frozenset({"coding", "cost", "causal", "chaos"})


class BaselineError(RuntimeError):
    """The baseline declaration or one of its frozen inputs is invalid."""


def sha256_bytes(value: bytes) -> str:
    return hashlib.sha256(value).hexdigest()


def require_object(value: Any, name: str) -> dict[str, Any]:
    if not isinstance(value, dict) or not all(isinstance(key, str) for key in value):
        raise BaselineError(f"{name} must be a JSON object")
    return value


def require_text(value: Any, name: str) -> str:
    if not isinstance(value, str) or not value:
        raise BaselineError(f"{name} must be a non-empty string")
    return value


def pointer(value: Any, path: str) -> Any:
    if not path.startswith("/"):
        raise BaselineError(f"JSON pointer must start with '/': {path}")
    current = value
    for raw in path[1:].split("/"):
        name = raw.replace("~1", "/").replace("~0", "~")
        if not isinstance(current, dict) or name not in current:
            raise BaselineError(f"frozen assertion path is missing: {path}")
        current = current[name]
    return current


def repository_identity() -> dict[str, Any]:
    revision = subprocess.run(
        ["git", "rev-parse", "HEAD"], cwd=ROOT, check=True, capture_output=True, text=True,
    ).stdout.strip()
    dirty = bool(subprocess.run(
        ["git", "status", "--porcelain"], cwd=ROOT, check=True, capture_output=True, text=True,
    ).stdout)
    return {"revision": revision, "dirty": dirty}


def validate_manifest(path: Path) -> tuple[dict[str, Any], list[dict[str, Any]], str]:
    try:
        encoded = path.read_bytes()
        manifest = require_object(json.loads(encoded), "baseline manifest")
    except (OSError, json.JSONDecodeError) as cause:
        raise BaselineError(f"could not read baseline manifest: {path}") from cause
    if manifest.get("schemaVersion") != 1:
        raise BaselineError("baseline schemaVersion must be 1")
    require_text(manifest.get("suite"), "baseline suite")
    lanes = manifest.get("lanes")
    if not isinstance(lanes, list) or set(lanes) != LANES or len(lanes) != len(LANES):
        raise BaselineError("baseline lanes must contain coding, cost, causal and chaos exactly once")

    artifact_results: list[dict[str, Any]] = []
    artifact_ids: set[str] = set()
    artifacts = manifest.get("artifacts")
    if not isinstance(artifacts, list) or not artifacts:
        raise BaselineError("baseline artifacts must be a non-empty list")
    for index, raw in enumerate(artifacts):
        artifact = require_object(raw, f"artifacts[{index}]")
        artifact_id = require_text(artifact.get("id"), f"artifacts[{index}].id")
        if artifact_id in artifact_ids:
            raise BaselineError(f"duplicate baseline artifact: {artifact_id}")
        artifact_ids.add(artifact_id)
        relative = Path(require_text(artifact.get("path"), f"artifacts[{index}].path"))
        if relative.is_absolute() or ".." in relative.parts:
            raise BaselineError(f"baseline artifact path must remain repository-relative: {relative}")
        exact_path = ROOT / relative
        try:
            artifact_bytes = exact_path.read_bytes()
            artifact_json = json.loads(artifact_bytes)
        except (OSError, json.JSONDecodeError) as cause:
            raise BaselineError(f"could not read frozen artifact: {relative}") from cause
        actual_digest = sha256_bytes(artifact_bytes)
        expected_digest = require_text(artifact.get("sha256"), f"artifacts[{index}].sha256")
        if actual_digest != expected_digest:
            raise BaselineError(
                f"frozen artifact digest drifted: {relative} expected={expected_digest} actual={actual_digest}"
            )
        assertions = require_object(artifact.get("assertions"), f"artifacts[{index}].assertions")
        for assertion_path, expected in assertions.items():
            actual = pointer(artifact_json, assertion_path)
            if type(actual) is not type(expected) or actual != expected:
                raise BaselineError(
                    f"frozen assertion drifted: {relative}{assertion_path} expected={expected!r} actual={actual!r}"
                )
        expected_counts = artifact.get("scenarioCounts")
        counts: dict[str, int] | None = None
        if expected_counts is not None:
            expected_count_object = require_object(expected_counts, f"artifacts[{index}].scenarioCounts")
            scenarios = artifact_json.get("scenarios")
            if not isinstance(scenarios, list):
                raise BaselineError(f"scenario-count artifact has no scenarios list: {relative}")
            counts = {}
            for scenario in scenarios:
                status = require_text(require_object(scenario, "scenario").get("status"), "scenario.status")
                counts[status] = counts.get(status, 0) + 1
            if counts != expected_count_object:
                raise BaselineError(
                    f"scenario counts drifted: {relative} expected={expected_count_object!r} actual={counts!r}"
                )
        artifact_results.append({
            "id": artifact_id,
            "path": relative.as_posix(),
            "sha256": actual_digest,
            "assertions": len(assertions),
            **({"scenarioCounts": counts, "openExternalScenarios": [
                require_text(scenario.get("id"), "scenario.id") for scenario in scenarios
                if scenario["status"] == "OPEN_EXTERNAL"
            ]} if counts is not None else {}),
        })

    checks = manifest.get("checks")
    if not isinstance(checks, list) or not checks:
        raise BaselineError("baseline checks must be a non-empty list")
    check_ids: set[str] = set()
    covered_lanes: set[str] = set()
    for index, raw in enumerate(checks):
        check = require_object(raw, f"checks[{index}]")
        check_id = require_text(check.get("id"), f"checks[{index}].id")
        if check_id in check_ids:
            raise BaselineError(f"duplicate baseline check: {check_id}")
        check_ids.add(check_id)
        check_lanes = check.get("lanes")
        if not isinstance(check_lanes, list) or not check_lanes or not set(check_lanes) <= LANES:
            raise BaselineError(f"check has invalid lanes: {check_id}")
        covered_lanes.update(check_lanes)
        argv = check.get("argv")
        if not isinstance(argv, list) or not argv or not all(isinstance(item, str) and item for item in argv):
            raise BaselineError(f"check argv must be a non-empty string list: {check_id}")
        if "surefireEvidence" in check:
            entries = check["surefireEvidence"]
            if not isinstance(entries, list) or not entries:
                raise BaselineError(f"check requires nonempty Surefire evidence: {check_id}")
            for expected in entries:
                expected = require_object(expected, "surefireEvidence entry")
                for name in ("module", "test"):
                    require_text(expected.get(name), name)
                methods = expected.get("methods")
                if not isinstance(methods, list) or not methods or not all(isinstance(m, str) and m for m in methods):
                    raise BaselineError(f"check requires exact Surefire methods: {check_id}")
        timeout = check.get("timeoutSeconds")
        if type(timeout) is not int or timeout < 1 or timeout > 3_600:
            raise BaselineError(f"check timeout is invalid: {check_id}")
    if covered_lanes != LANES:
        raise BaselineError(f"baseline checks do not cover every lane: {sorted(LANES - covered_lanes)}")
    return manifest, artifact_results, sha256_bytes(encoded)


def run_check(check: dict[str, Any], python: str) -> dict[str, Any]:
    argv = [python if item == "{python}" else item for item in check["argv"]]
    started = time.monotonic_ns()
    environment = os.environ.copy()
    environment["PYTHONDONTWRITEBYTECODE"] = "1"
    execution_id = uuid.uuid4().hex
    environment["LONGO_RELIABILITY_EXECUTION"] = execution_id
    reliability = check["id"] == "adversarial-reliability"
    if reliability:
        manifest_bytes = (ROOT / "evals/reliability/scenarios-v1.json").read_bytes()
        scenarios = json.loads(manifest_bytes)["scenarios"]
        entries = [entry for scenario in scenarios if scenario["status"] == "AUTOMATED"
                   for entry in scenario["evidence"]]
    not_before = time.time()
    try:
        require_process_groups()
        with tempfile.TemporaryFile() as output, tempfile.TemporaryFile() as errors:
            process = subprocess.Popen(
                argv, cwd=ROOT, env=environment, stdin=subprocess.DEVNULL,
                stdout=output, stderr=errors, start_new_session=True,
            )
            exit_code, timed_out = await_process_completion(
                process, (), check["timeoutSeconds"],
            )
            output.seek(0)
            errors.seek(0)
            stdout, stderr = output.read(), errors.read()
    except ProcessLifecycleError as error:
        raise BaselineError(str(error)) from error
    duration_millis = max(0, (time.monotonic_ns() - started) // 1_000_000)
    if stdout:
        sys.stdout.buffer.write(stdout)
        sys.stdout.buffer.flush()
    if stderr:
        sys.stderr.buffer.write(stderr)
        sys.stderr.buffer.flush()
    passed = exit_code == 0 and not timed_out
    evidence = {}
    if passed and (reliability or "surefireEvidence" in check):
        try:
            if reliability:
                evidence["executionId"] = execution_id
                evidence["scenariosSha256"] = sha256_bytes(manifest_bytes)
                evidence["surefireReports"] = verify_evidence(ROOT, entries, not_before, execution_id=execution_id)
            else:
                evidence["surefireReports"] = verify_evidence(ROOT, check["surefireEvidence"], not_before)
        except (OSError, ValueError, ParseError) as error:
            passed = False
            evidence["evidenceError"] = str(error)
            print(f"Required test evidence missing or invalid for {check['id']}: {error}", file=sys.stderr)
    return {
        "id": check["id"],
        "lanes": check["lanes"],
        "argv": argv,
        "argvSha256": sha256_bytes("\0".join(argv).encode("utf-8")),
        "timeoutSeconds": check["timeoutSeconds"],
        "timedOut": timed_out,
        "exitCode": exit_code,
        "passed": passed,
        **evidence,
        "durationMillis": duration_millis,
        "stdoutSha256": sha256_bytes(stdout),
        "stderrSha256": sha256_bytes(stderr),
    }


def write_report(path: Path, report: dict[str, Any]) -> None:
    path.parent.mkdir(parents=True, exist_ok=True)
    output = tempfile.NamedTemporaryFile(dir=path.parent, delete=False, mode="w", encoding="utf-8")
    temporary = Path(output.name)
    try:
        with output:
            output.write(json.dumps(report, indent=2, sort_keys=True) + "\n")
        temporary.replace(path)
    finally:
        temporary.unlink(missing_ok=True)


def parse_arguments(argv: list[str]) -> argparse.Namespace:
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--manifest", type=Path, default=DEFAULT_MANIFEST)
    parser.add_argument("--report", type=Path)
    mode = parser.add_mutually_exclusive_group()
    mode.add_argument("--validate-only", action="store_true")
    mode.add_argument("--check", metavar="ID", help="Execute one declared check")
    return parser.parse_args(argv)


def main(argv: list[str] | None = None) -> int:
    arguments = parse_arguments(sys.argv[1:] if argv is None else argv)
    try:
        manifest, artifacts, manifest_sha256 = validate_manifest(arguments.manifest.resolve())
        selected = manifest["checks"]
        if arguments.check is not None:
            selected = [check for check in selected if check["id"] == arguments.check]
            if not selected:
                raise BaselineError(f"unknown baseline check: {arguments.check}")
        full_run = not arguments.validate_only and arguments.check is None
        checks = [] if arguments.validate_only else [
            run_check(check, sys.executable) for check in selected
        ]
        lane_results = {
            lane: {
                "passed": None if not full_run else all(
                    item["passed"] for item in checks if lane in item["lanes"]
                ),
                "checks": [item["id"] for item in checks if lane in item["lanes"]],
            }
            for lane in sorted(LANES)
        }
        failed_checks = [item["id"] for item in checks if not item["passed"]]
        overall = not failed_checks if full_run else None
        mode = "execute" if full_run else "validate-only" if arguments.validate_only else "check"
        default = DEFAULT_REPORT if full_run else DEFAULT_REPORT.with_name(f"evaluation-baseline-{mode}-report.json")
        report_path = (arguments.report or default).resolve()
        report = {
            "schemaVersion": 1,
            "suite": manifest["suite"],
            "mode": mode,
            "repository": repository_identity(),
            "runnerRevision": source_revision(Path(__file__)),
            "manifest": {
                "path": arguments.manifest.resolve().relative_to(ROOT).as_posix(),
                "sha256": manifest_sha256,
            },
            "artifacts": artifacts,
            "checks": checks,
            "failedChecks": failed_checks,
            "lanes": lane_results,
            "overallPassed": overall,
        }
        write_report(report_path, report)
        if arguments.validate_only:
            print(f"Validated evaluation manifest without running checks. Report written to {report_path}")
            return 0
        print(f"Executed {len(checks)} evaluation checks with {len(failed_checks)} failures. Report written to {report_path}")
        for check_id in failed_checks:
            print(f"Rerun check with --check {check_id}", file=sys.stderr)
        return 1 if failed_checks else 0
    except (BaselineError, OSError, subprocess.SubprocessError) as cause:
        print(f"Evaluation baseline failed: {cause}", file=sys.stderr)
        return 1


if __name__ == "__main__":
    raise SystemExit(main())
