#!/usr/bin/env python3
"""Verify the deadline contract and PostgreSQL admission boundary."""
import base64
import hashlib
import json
import os
from pathlib import Path
import secrets
import subprocess
import uuid

root = Path(__file__).resolve().parent


def source_files(directory):
    files = [directory / name for name in ("pom.xml", "README.md", "verify.py", "verify-deadline.py")]
    files += [path for path in (directory / "src").rglob("*") if path.is_file()]
    return {str(path.relative_to(directory)): hashlib.sha256(path.read_bytes()).hexdigest() for path in files}


environment = dict(os.environ)
for name in ("ASYNC_EXAMPLE_JDBC_URL", "ASYNC_EXAMPLE_JDBC_USER"):
    if not environment.get(name):
        raise SystemExit("Missing required setting: " + name)
environment.setdefault("ASYNC_EXAMPLE_KEY_BASE64", base64.b64encode(secrets.token_bytes(32)).decode("ascii"))
java = str(Path(environment["JAVA_HOME"]) / "bin" / "java") if environment.get("JAVA_HOME") else "java"
batch = str(uuid.uuid4())
destination = root / "target" / "deadline-evidence" / batch
destination.mkdir(parents=True)
records = {}

classpath = str(root / "target" / "classes") + os.pathsep + (root / "target" / "classpath.txt").read_text().strip()
for phase in ("contract", "native"):
    process = subprocess.Popen([java, "-cp", classpath, "example.DeadlineContractGate", phase, batch],
                               cwd=root, env=environment, stdout=subprocess.PIPE, stderr=subprocess.STDOUT, text=True)
    try:
        output, _ = process.communicate(timeout=240)
    except subprocess.TimeoutExpired:
        process.kill()
        output, _ = process.communicate()
        (destination / (phase + ".log")).write_text(output)
        raise SystemExit("Deadline gate timed out; it did not satisfy the expected result")
    (destination / (phase + ".log")).write_text(output)
    evidence_lines = [line[len("DEADLINE_EVIDENCE "):] for line in output.splitlines()
                      if line.startswith("DEADLINE_EVIDENCE ")]
    if process.returncode != 0 or len(evidence_lines) != 1:
        raise SystemExit("Unexpected " + phase + " result; inspect its raw log")
    evidence = json.loads(evidence_lines[0])
    if (evidence.get("phase") != phase or evidence.get("batch") != batch
            or evidence.get("jvm_pid") != process.pid or evidence.get("passed") is not True):
        raise SystemExit("Evidence does not match the actual child process/result")
    records[phase] = {"exit_code": process.returncode, "evidence": evidence}

contract = records["contract"]["evidence"]
if ([row["name"] for row in contract["valid"]] != ["minimum", "maximum", "epoch"]
        or [row["name"] for row in contract["invalid"]] != [
            "lower_minus_ms", "upper_plus_ms", "sub_millisecond", "null", "instant_min", "instant_max"
        ]
        or not all(row["public_validator_rejection"] is True for row in contract["invalid"])):
    raise SystemExit("Deadline contract vectors or rejection evidence are incomplete")

native = records["native"]["evidence"]
if (native.get("invalid_upper_rejected_before_admission") is not True
        or native.get("invalid_native_run_absent") is not True
        or native.get("invalid_ledger_absent") is not True
        or [row["name"] for row in native["positive"]] != ["minimum", "maximum"]
        or [row["dispatch_count"] for row in native["positive"]] != [0, 1]):
    raise SystemExit("Native deadline or pre-admission observations are incomplete")
for legal, persisted in zip(contract["valid"], native["positive"]):
    for field in ("name", "run_id", "deadline", "request_digest", "canonical_request_bytes"):
        if legal[field] != persisted[field]:
            raise SystemExit("The native request differs from its contract vector: " + field)

summary = {
    "passed": True, "batch": batch, "jvm_processes": 2,
    "public_validator": "DurableScheduleTime.requireWaitDeadlineAt",
    "source_hashes": source_files(root), "real_postgresql": True,
    "real_external_saas_side_effects": False, "records": records,
}
(destination / "summary.json").write_text(json.dumps(summary, indent=2, sort_keys=True) + "\n")
print("PASS: deadline contract and PostgreSQL admission")
print("Evidence: " + str(destination / "summary.json"))
