#!/usr/bin/env python3
"""Preserve the 30-check baseline and verify four real native Effect crash/restart pairs on PostgreSQL."""
import base64
import json
import os
from pathlib import Path
import secrets
import subprocess
import sys
import uuid

root = Path(__file__).resolve().parent
classpath_file = root / "target" / "classpath.txt"
if not classpath_file.is_file():
    raise SystemExit("Build this independent consumer and target/classpath.txt first; see README.md")
environment = dict(os.environ)
for required in ("ASYNC_EXAMPLE_JDBC_URL", "ASYNC_EXAMPLE_JDBC_USER"):
    if not environment.get(required):
        raise SystemExit("Missing required setting: " + required)
# Test harness key persists across every child JVM. Applications must supply their stable protected key.
environment.setdefault("ASYNC_EXAMPLE_KEY_BASE64", base64.b64encode(secrets.token_bytes(32)).decode("ascii"))
classpath = str(root / "target" / "classes") + os.pathsep + classpath_file.read_text().strip()
java = str(Path(environment["JAVA_HOME"]) / "bin" / "java") if environment.get("JAVA_HOME") else "java"
batch = str(uuid.uuid4())
destination = root / "target" / "async-evidence" / batch
destination.mkdir(parents=True)
required_checks = {
    "migrate": {"real_postgresql_migrations", "unicode_identity_exact",
                "malformed_unicode_and_nul_rejected_before_dispatch",
                "infrastructure_failure_not_counted_as_rejection", "concurrent_prepare_single_original_winner"},
    "prepare": {
        "wait_committed_before_dispatch", "pending_is_native_waiting",
        "native_outbox_response_loss_replayed_once", "same_callback_idempotent", "wrong_run_rejected",
        "wrong_request_rejected", "conflicting_callback_rejected", "unknown_operation_rejected",
        "fabricated_effect_rejected", "completion_committed_before_deadline", "adoption_not_executed_early",
        "receipt_retained_before_native_completion",
    },
    "resume": {
        "fresh_jvm_recovered_original_run", "completed_callback_replay_after_deadline",
        "late_completion_committed_timed_out", "late_recovery_adopts_original_receipt",
        "late_business_fact_retained_without_adoption", "restart_does_not_redispatch",
        "exact_run_request_operation_result_binding", "native_process_output_matches_retained_adoption",
        "receipt_without_native_ack_cannot_promote_timeout", "ledger_adoption_replay_identity_verified",
    },
    "boundary": {"already_due_wait_times_out_without_dispatch", "deadline_never_regenerated",
                 "first_notification_after_deadline_cannot_dispatch", "late_notification_preserves_native_timeout"},
}
def run_java(main, arguments, log_name, expected_exit=0):
    process = subprocess.Popen(
        [java, "-cp", classpath, main] + arguments, cwd=root, env=environment,
        stdout=subprocess.PIPE, stderr=subprocess.STDOUT, text=True,
    )
    try:
        output, _ = process.communicate(timeout=300)
    except subprocess.TimeoutExpired:
        process.kill()
        output, _ = process.communicate()
        (destination / (log_name + ".log")).write_text(output)
        raise SystemExit("Phase " + log_name + " timed out; it did not pass")
    (destination / (log_name + ".log")).write_text(output)
    if process.returncode != expected_exit:
        print("\n".join(output.splitlines()[-70:]), file=sys.stderr)
        raise SystemExit("Phase " + log_name + " exited " + str(process.returncode)
                         + "; expected " + str(expected_exit))
    return output, process.pid


def record(output, prefix):
    records = [line[len(prefix):] for line in output.splitlines() if line.startswith(prefix)]
    if len(records) != 1:
        raise SystemExit("Expected exactly one " + prefix.strip() + " record")
    return json.loads(records[0])


def validated_evidence(output, phase, expected):
    evidence = record(output, "ASYNC_EVIDENCE ")
    if (evidence.get("phase") != phase or evidence.get("passed") is not True
            or evidence.get("real_postgresql") is not True
            or evidence.get("external_service") != "local_durable_business_fixture"
            or set(evidence.get("checks", [])) != expected
            or len(evidence.get("checks", [])) != len(expected)):
        raise SystemExit("Incomplete or mismatched evidence for phase " + phase)
    print(json.dumps(evidence, sort_keys=True), flush=True)
    return evidence


phases = []
for phase, expected in required_checks.items():
    output, _ = run_java("example.AsyncOperationMain", [phase, batch], phase)
    phases.append(validated_evidence(output, phase, expected))

crash_phases = []
for case, exit_code in (("prepare-ledger", 71), ("adopt-ledger", 72),
                        ("prepare-native", 73), ("adopt-native", 74)):
    output, crash_pid = run_java("example.EffectCrashProbe", ["crash", batch, case], case + "-crash", exit_code)
    marker = record(output, "ASYNC_CRASH ")
    native_accepted = case.endswith("-native")
    if (marker.get("phase") != case or marker.get("expected_exit") != exit_code
            or marker.get("pid") != crash_pid or marker.get("element") != case.split("-")[0]
            or marker.get("native_accepted") is not native_accepted
            or "ASYNC_EVIDENCE " in output):
        raise SystemExit("The expected real crash boundary was not observed: " + case)
    output, recovery_pid = run_java("example.EffectCrashProbe", ["recover", batch, case], case + "-recover")
    prefix = case.replace("-", "_") + "_"
    expected = {prefix + suffix for suffix in (
        "real_jvm_crash_boundary",
        "canonical_result_without_action_reentry" if native_accepted else "same_effect_native_retry",
        "original_input_output_deadline_preserved", "single_wait_and_business_acceptance",
        "native_scope_wrong_run_and_effect_rejected",
    )}
    if not native_accepted:
        expected.add(prefix + "conflicting_ledger_replay_rejected")
    evidence = validated_evidence(output, case, expected)
    if (evidence.get("run_id") != marker.get("run_id") or evidence.get("crash_pid") != crash_pid
            or evidence.get("recovery_pid") != recovery_pid or crash_pid == recovery_pid
            or evidence.get("crash_exit") != exit_code
            or evidence.get("native_before", {}).get("effectId") != evidence.get("native_after", {}).get("effectId")
            or evidence.get("business_dispatch_count") != 1):
        raise SystemExit("Crash/restart evidence does not bind the original child processes and identities: " + case)
    crash_phases.append(evidence)

summary = {
    "batch": batch, "passed": True, "jvm_processes": 12,
    "baseline_check_count": sum(len(phase["checks"]) for phase in phases) - 1,
    "ledger_concurrency_check_count": 1,
    "effect_crash_check_count": sum(len(phase["checks"]) for phase in crash_phases),
    "effect_crash_restart_pairs": 4,
    "check_count": sum(len(phase["checks"]) for phase in phases + crash_phases),
    "real_postgresql": True, "native_cf_effect_wait_outbox": True,
    "real_external_saas_side_effects": False,
    "external_service": "local_durable_business_fixture", "phases": phases, "effect_crash_phases": crash_phases,
}
if summary["baseline_check_count"] != 30 or summary["effect_crash_check_count"] != 22:
    raise SystemExit("Required baseline or native crash coverage is incomplete")
(destination / "summary.json").write_text(json.dumps(summary, indent=2, sort_keys=True) + "\n")
print("PASS: " + str(summary["check_count"]) + " checks (30 baseline + 1 ledger concurrency + 22 native crash) across 12 independent JVMs")
print("Evidence: " + str(destination / "summary.json"))
