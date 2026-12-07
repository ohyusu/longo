#!/usr/bin/env python3
"""Six independent JVMs; controlled callback response failures, with normal resource closure and exit."""
import base64
from datetime import datetime
import hashlib
import json
import os
from pathlib import Path
import secrets
import subprocess
import uuid

root = Path(__file__).resolve().parent
environment = dict(os.environ)
for name in ("ASYNC_EXAMPLE_JDBC_URL", "ASYNC_EXAMPLE_JDBC_USER"):
    if not environment.get(name):
        raise RuntimeError("Missing required setting: " + name)
environment.setdefault("ASYNC_EXAMPLE_KEY_BASE64", base64.b64encode(secrets.token_bytes(32)).decode("ascii"))
java = str(Path(environment["JAVA_HOME"]) / "bin" / "java") if environment.get("JAVA_HOME") else "java"
classpath = str(root / "target/classes") + os.pathsep + (root / "target/classpath.txt").read_text().strip()
batch = str(uuid.uuid4())
destination = root / "target/callback-ack-evidence" / batch
destination.mkdir(parents=True)


def source_hashes():
    paths = [root / name for name in ("pom.xml", "README.md", "verify.py", "verify-deadline.py", "verify-callback-ack.py")]
    paths += sorted(path for path in (root / "src").rglob("*") if path.is_file())
    return {str(path.relative_to(root)): hashlib.sha256(path.read_bytes()).hexdigest() for path in paths}


def require(condition, message):
    if not condition:
        raise RuntimeError(message)


def envelope_payload(wait):
    stored = base64.b64decode(wait["resultEnvelopeBase64"], validate=True)
    require(hashlib.sha256(stored).hexdigest() == wait["resultEnvelopeSha256"], "Stored canonical Wait bytes do not match their SHA")
    return json.loads(base64.b64decode(wait["resultPayloadBase64"], validate=True))


before_sources = source_hashes()
records = {}
for scenario in ("before-native", "after-native"):
    for phase in ("setup", "fault", "recover"):
        label = scenario + "-" + phase
        command = [java, "-cp", classpath, "example.CallbackAckGate", phase, batch, scenario]
        log_path = destination / (label + ".log")
        with log_path.open("w") as log:
            process = subprocess.Popen(command, cwd=root, env=environment, stdout=log, stderr=subprocess.STDOUT)
            try:
                code = process.wait(timeout=180)
            except subprocess.TimeoutExpired:
                # No forced termination: preserve the still-running PID and stop before starting another phase.
                (destination / (label + "-unresolved.json")).write_text(json.dumps({
                    "passed": False, "jvm_pid": process.pid, "command": command,
                    "still_running": process.poll() is None, "forceful_termination_requested": False,
                }, indent=2) + "\n")
                raise RuntimeError("Bound exceeded; inspect the unresolved JVM receipt before further execution")
        receipt = {"command": command, "exit_code": code, "jvm_pid": process.pid, "jvm_exit_observed": True}
        (destination / (label + "-process.json")).write_text(json.dumps(receipt, indent=2) + "\n")
        lines = [line[len("CALLBACK_ACK_EVIDENCE "):] for line in log_path.read_text().splitlines()
                 if line.startswith("CALLBACK_ACK_EVIDENCE ")]
        require(code == 0 and len(lines) == 1, "Phase did not exit normally with exactly one evidence record: " + label)
        evidence = json.loads(lines[0])
        require(evidence.get("passed") is True and evidence.get("jvm_pid") == process.pid
                and evidence.get("phase") == phase and evidence.get("case") == scenario and evidence.get("batch") == batch
                and evidence.get("forceful_process_death") is False and evidence.get("engine_resources_closed") is True,
                "Evidence does not belong to this normally exited JVM: " + label)
        records[label] = {"process": receipt, "evidence": evidence}
        print("Completed " + label + " with normal JVM exit", flush=True)

    setup, fault, recover = [records[scenario + "-" + phase]["evidence"] for phase in ("setup", "fault", "recover")]
    after_native = scenario == "after-native"
    require(setup["prepared"] == fault["prepared"] == recover["prepared"]
            and setup["run_id"] == fault["run_id"] == recover["run_id"]
            and setup["request_digest"] == fault["request_digest"] == recover["request_digest"],
            "Original Run, Request, preparation, or frozen deadline changed across JVMs")
    for field in ("waitId", "tokenDigest", "eventId", "dueAt"):
        require(setup["wait"][field] == fault["wait"][field] == recover["wait"][field], "Original native Wait identity changed: " + field)
    require(setup["prepare_effect"] == fault["prepare_effect"] == recover["prepare_effect"],
            "Original prepare Effect or canonical result changed")
    require(fault["fault"] == "simulated_callback_response_failure" and fault["workers_started"] is False
            and fault["delegate_calls"] == (1 if after_native else 0)
            and fault["delegate_successfully_returned"] is after_native and fault["callback_successfully_returned"] is False,
            "Fault did not cross the declared real native boundary")
    due = datetime.fromisoformat(setup["wait"]["dueAt"].replace("Z", "+00:00"))
    require(datetime.fromisoformat(fault["fault_observed_db_time"].replace("Z", "+00:00")) < due
            and datetime.fromisoformat(recover["replay_db_time"].replace("Z", "+00:00")) >= due,
            "Fault and replay did not straddle the unchanged database deadline")
    require(fault["wait"] == recover["wait_before_workers"]
            and fault["business"] == recover["business_before_workers"], "Normal JVM restart changed the original callback facts")
    for field in ("operationId", "requestDigest", "receiptDigest", "receiptResult", "dispatchCount"):
        require(fault["business"][field] == recover["business"][field], "Recovery changed original business evidence: " + field)
    require(recover["prepare_action_entries"] == 0 and recover["adopt_action_entries"] == 1
            and recover["adopt_effect"]["dispatchAttempts"] == 1 and recover["business"]["dispatchCount"] == 1
            and recover["native_calls_during_application_rejections"] == 0 and recover["replay_native_calls"] == 1,
            "Recovery repeated an Action/business acceptance or bypassed the application identity gate")
    if after_native:
        require(fault["wait"] == recover["wait"] and recover["replay_error"] is None
                and recover["outcome"]["waitOutcome"] == "COMPLETED"
                and envelope_payload(fault["wait"]) == {"receiptDigest": fault["business"]["receiptDigest"]}
                and envelope_payload(recover["wait"]) == {"receiptDigest": fault["business"]["receiptDigest"]},
                "Post-commit response failure did not replay the exact original native completion payload")
    else:
        require(fault["wait"]["status"] == "ACTIVE" and fault["wait"]["resultEnvelopeBase64"] is None
                and recover["replay_error"] == "INVALID_WAIT_TOKEN" and recover["outcome"]["waitOutcome"] == "TIMED_OUT"
                and recover["outcome"]["receiptDigest"] == "" and recover["outcome"]["result"] == ""
                and envelope_payload(recover["wait"]) == {}, "Receipt-only recovery promoted a late native completion")

require(len({record["process"]["jvm_pid"] for record in records.values()}) == 6, "Phases did not use six different JVMs")
require(before_sources == source_hashes(), "Source changed during the gate")
summary = {
    "passed": True, "batch": batch, "jvm_processes": 6, "all_exit_codes": [0] * 6,
    "fault": "simulated_callback_response_failure", "forceful_process_death": False,
    "real_network_or_jdbc_commit_failure_injected": False, "real_postgresql": True,
    "real_external_saas_side_effects": False, "frozen_business_budget_seconds": 30,
    "same_run_and_wait_across_jvms": True, "canonical_wait_payloads_verified": True,
    "replay_scope": "original completed Run/Wait facts still queryable; no permanent completion receipt",
    "application_identity_rejections_do_not_cover_native_mismatch_branch": True,
    "original_53_checks_rerun": False, "deadline_gate_rerun": False,
    "source_hashes": before_sources, "records": records,
}
(destination / "summary.json").write_text(json.dumps(summary, indent=2, sort_keys=True) + "\n")
print("PASS: before/after native completion response failure and late replay across six normally exiting JVMs")
print("Evidence: " + str(destination / "summary.json"))
