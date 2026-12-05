#!/usr/bin/env python3
"""Freeze and exercise the ordinary Managed Campaign consumer against one installed package.

Every phase runs in a fresh JVM. This fixture owns only its new artifact directory and
uniquely scoped rows in each explicitly assigned loopback Campaign database.
It never creates, stops, truncates, or repairs PostgreSQL and never claims production qualification.
"""
import argparse
import hashlib
import json
import os
import re
from pathlib import Path
import shutil
import subprocess
import sys
import time
import uuid

ROOT = Path(__file__).resolve().parents[2]
SOURCE = ROOT / "examples/campaign-publish-consumer"
MAIN = "example.campaign.ManagedCampaignConsumer"
CASES = [
    ("exact", {}, ["init", "prepare", "approve"]),
    ("lost_ack", {}, ["init", "prepare", "approve-loss", "inspect-unknown",
                      "recover-query-revoked", "recover-untyped", "recover", "recover-replay"]),
    ("cancelled", {}, ["init", "prepare", "approve-loss", "cancel", "recover-cancel"]),
    ("revoke_target", {}, ["init", "prepare", "approve-revoked"]),
    ("revoke_dispatch", {}, ["init", "prepare", "approve-denied"]),
    ("stale_revision", {"initialRevision": 2, "expectedOutcome": "REJECTED"}, ["init", "prepare", "approve"]),
    ("digest_conflict", {"inputDigest": "0" * 64, "expectedOutcome": "REJECTED"}, ["init", "prepare", "approve"]),
    ("untyped", {}, ["init", "prepare", "approve-untyped", "recover-untyped", "recover", "recover-replay"]),
    ("tampered_original", {}, ["init", "prepare"]),
]


def digest(path):
    value = hashlib.sha256()
    with Path(path).open("rb") as source:
        for block in iter(lambda: source.read(1024 * 1024), b""):
            value.update(block)
    return value.hexdigest()

def source_manifest(root):
    return {str(path.relative_to(root)): digest(path)
            for base in ("src/main/java", "src/main/resources")
            for path in sorted((root / base).rglob("*")) if path.is_file()}


def changed_paths(before, after):
    return sorted(path for path in before.keys() | after.keys()
                  if before.get(path) != after.get(path))


def artifact_drift(expected):
    drift = []
    for name, original in expected.items():
        try:
            if digest(Path(name)) != original:
                drift.append(name)
        except OSError:
            drift.append(name)
    return sorted(drift)


def write_json(path, value):
    with Path(path).open("x", encoding="utf-8") as output:
        json.dump(value, output, ensure_ascii=False, indent=2)
        output.write("\n")

def require(condition, message):
    if not condition:
        raise AssertionError(message)

def note_secondary_failure(primary, message):
    """Diagnostic retention must not replace the primary failure on Python 3.9+."""
    try:
        add_note = getattr(primary, "add_note", None)
        if callable(add_note):
            add_note(message)
        else:
            primary.__notes__ = [*getattr(primary, "__notes__", ()), message]
    except BaseException:
        pass

def require_literal_classpath(paths):
    for path in paths:
        require(os.pathsep not in str(path),
                "Classpath entries must be literal paths without the platform separator")

def command_completed(record):
    """A late process exit is not completion within the original command deadline."""
    return (record.get("timeout") is False and record.get("aliveAfterCleanup") is False
            and record.get("exitCode") is not None and "failureType" not in record
            and "cleanupFailureType" not in record and not record.get("cleanupTimeout", False))

def stop_owned_process(process, record, timeout=10):
    deadline = time.monotonic() + timeout
    interruption = None
    while True:
        try:
            if process.poll() is not None:
                break
            process.kill()
            remaining = deadline - time.monotonic()
            if remaining <= 0:
                record["cleanupTimeout"] = True
                break
            process.wait(timeout=remaining)
            break
        except KeyboardInterrupt as failure:
            interruption = interruption or failure
            record["interruptedDuringCleanup"] = True
            if time.monotonic() >= deadline:
                record["cleanupTimeout"] = True
                break
        except subprocess.TimeoutExpired:
            record["cleanupTimeout"] = True
            break
        except OSError as failure:
            record["cleanupFailureType"] = type(failure).__name__
            break
    record["exitCode"] = process.returncode
    record["aliveAfterCleanup"] = process.returncode is None
    return interruption

def run_command(name, argv, logs, commands, env, timeout=240):
    record = {"name": name, "argv": [str(a) for a in argv], "cwd": str(ROOT),
              "startedAtEpochMillis": int(time.time() * 1000),
              "exitCode": None, "timeout": False, "aliveAfterCleanup": False}
    stdout, stderr = logs / (name + ".stdout.log"), logs / (name + ".stderr.log")
    start = time.monotonic()
    process, failure = None, None
    try:
        with stdout.open("xb") as sout, stderr.open("xb") as serr:
            try:
                process = subprocess.Popen(record["argv"], cwd=ROOT, env=env, stdout=sout, stderr=serr)
                record["pid"] = process.pid
                record["exitCode"] = process.wait(timeout=timeout)
            except subprocess.TimeoutExpired:
                record["timeout"] = True
            except BaseException as problem:
                failure = problem
            finally:
                if process is not None:
                    try:
                        interrupted = stop_owned_process(process, record)
                        failure = failure or interrupted
                    except BaseException as problem:
                        record["cleanupFailureType"] = type(problem).__name__
                        record["aliveAfterCleanup"] = process.returncode is None
                        failure = failure or problem
    except BaseException as problem:
        failure = failure or problem
    if failure is not None:
        record["failureType"] = type(failure).__name__
    record["durationSeconds"] = round(time.monotonic() - start, 3)
    record["stdout"], record["stderr"] = str(stdout), str(stderr)
    commands.append(record)
    try:
        write_json(logs / (name + ".command.json"), record)
    except BaseException as problem:
        record["evidenceWriteFailureType"] = type(problem).__name__
        if failure is None:
            failure = problem
        else:
            note_secondary_failure(failure, "Command evidence write also failed: " + type(problem).__name__)
    if failure is not None:
        raise failure
    print(json.dumps({"step": name, "exitCode": record["exitCode"], "timeout": record["timeout"],
                      "durationSeconds": record["durationSeconds"]}), flush=True)
    return record

def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--package", required=True, type=Path)
    parser.add_argument("--output", required=True, type=Path)
    parser.add_argument("--database-map", type=Path, help="Local fixture database assignments for execution")
    parser.add_argument("--java-home", type=Path, required=True, help="JDK 21+ runtime")
    parser.add_argument("--compiler-home", type=Path, required=True, help="JDK 17 compiler and jar tools")
    parser.add_argument("--retained-root", type=Path,
                        help="Existing owned retained content directory shared across candidate fixtures")
    parser.add_argument("--compile-only", action="store_true")
    parser.add_argument("--case", action="append", choices=[case[0] for case in CASES])
    args = parser.parse_args()
    package, out = args.package.resolve(), args.output.resolve()
    consumer = out / "managed-campaign-consumer.jar"
    retained_root = args.retained_root.resolve() if args.retained_root else out / "shared-retained"
    require(retained_root.is_relative_to(ROOT / "target"), "Retained fixture content must remain in owned target")
    require(out.is_relative_to(ROOT / "target"), "Evidence must remain inside this git project's target")
    require(not out.exists(), "A fresh evidence directory is required")
    require(package.is_dir(), "One existing installed Managed package is required")
    classpath = [(package / line).resolve() for line in
                 (package / "classpath.list").read_text().splitlines() if line.strip()]
    require(len(classpath) == len(set(classpath)) and all(p.is_file() and p.suffix == ".jar" for p in classpath),
            "Complete unique installed JAR closure required")
    require(all(p.is_relative_to(package / "lib") for p in classpath), "Package classpath must remain in lib")
    require(all("test" not in p.name and "classes" not in p.parts for p in classpath),
            "No test or loose class overlay is permitted")
    require_literal_classpath([*classpath, consumer])
    assignments = {}
    if not args.compile_only:
        require(args.database_map is not None, "--database-map is required to execute campaign cases")
        database_map = json.loads(args.database_map.read_text())
        require(database_map.get("schema") == "example.managed-campaign-databases/1"
                and isinstance(database_map.get("cases"), dict), "Expected campaign fixture assignments")
        assignments = database_map["cases"]
        assigned_urls = set()
        for assignment in assignments.values():
            require(isinstance(assignment, dict) and set(assignment) == {"url", "user"}
                    and assignment["user"] == "campaign_fixture" and isinstance(assignment["url"], str),
                    "Expected a dedicated campaign_fixture database")
            url = assignment["url"]
            match = re.fullmatch(r"jdbc:postgresql://127\.0\.0\.1:([1-9][0-9]{0,4})/longo_campaign_[a-z0-9_]+", url)
            require(match and int(match[1]) <= 65535, "Expected a dedicated loopback campaign database")
            require(url not in assigned_urls, "Each campaign case requires a separate database")
            assigned_urls.add(url)
        required_cases = args.case or [case[0] for case in CASES]
        require(all(name in assignments for name in required_cases), "Each selected case requires an assignment")
    env = {name: value for name, value in os.environ.items() if not name.startswith("CAMPAIGN_TEST_DB_")}
    env["LC_ALL"] = "C"
    env["LANG"] = "C"
    out.mkdir()
    logs, snapshot, classes = out / "logs", out / "source", out / "classes"
    logs.mkdir(); snapshot.mkdir(); classes.mkdir()
    shutil.copy2(Path(__file__), out / "verify-managed.py")
    if not args.compile_only:
        write_json(out / "database-assignments.json", database_map)
    commands, scenarios = [], []

    def command(name, argv, timeout=240):
        return run_command(name, argv, logs, commands, env, timeout)

    def successful(record):
        return command_completed(record) and record["exitCode"] == 0

    java, javac, jar = args.java_home / "bin/java", args.compiler_home / "bin/javac", args.compiler_home / "bin/jar"
    require(all(p.is_file() for p in (java, javac, jar)), "Use existing explicit JDK tools")
    require(successful(command("runtime-version", [java, "-version"])), "Runtime available within command deadline")
    require(successful(command("compiler-version", [javac, "-version"])), "Compiler available within command deadline")
    runtime_version = (logs / "runtime-version.stderr.log").read_text()
    require(any('version "' + str(version) + '.' in runtime_version for version in range(21, 100)),
            "Managed consumer runtime must be Java 21 or newer")
    source_hashes = source_manifest(SOURCE)
    for relative in source_hashes:
        destination = snapshot / relative
        destination.parent.mkdir(parents=True, exist_ok=True)
        shutil.copy2(SOURCE / relative, destination)
    require(source_hashes == source_manifest(snapshot) == source_manifest(SOURCE),
            "Consumer changed during the source freeze")
    write_json(out / "source-hashes.json", source_hashes)
    runtime_hashes = {str(p): digest(p) for p in classpath}
    write_json(out / "runtime-hashes.json", runtime_hashes)
    compile_argv = [javac, "--release", "17", "-encoding", "UTF-8", "-cp", os.pathsep.join(map(str, classpath)),
                    "-d", classes, *sorted((snapshot / "src/main/java").rglob("*.java"))]
    require(successful(command("compile", compile_argv)), "Frozen consumer source must compile against the installed package within its deadline")
    shutil.copytree(snapshot / "src/main/resources", classes, dirs_exist_ok=True)
    require(successful(command("jar", [jar, "--create", "--file", consumer, "-C", classes, "."])),
            "Consumer must be independently packaged")
    write_json(out / "consumer-artifact.json", {"path": str(consumer), "sha256": digest(consumer)})
    cp = os.pathsep.join(map(str, [consumer, *classpath]))
    java_prefix = [java, "-Xmx512m", "-cp", cp, MAIN]
    build = {"schema": "example.managed-campaign-build/1", "package": str(package),
             "java": str(java), "javac": str(javac), "runtimeVersion": runtime_version,
             "consumerArtifact": str(consumer), "consumerSha256": digest(consumer),
             "orderedRuntimeClasspath": [str(p) for p in [consumer, *classpath]],
             "qualification": "INTEGRATION_TEST_ONLY_NOT_PRODUCTION"}
    write_json(out / "build.json", build)
    execution_hashes = {str(consumer): build["consumerSha256"], **runtime_hashes}
    if args.compile_only:
        write_json(out / "result.json", {**build, "compiled": True, "executed": False})
        return

    env["CAMPAIGN_TEST_DB_PASSWORD"] = os.environ.get("CAMPAIGN_TEST_DB_PASSWORD", "")
    serial = uuid.uuid4().hex[:10]
    cases = CASES
    if args.case:
        cases = [case for case in cases if case[0] in args.case]

    scenario_failure = None
    try:
        for name, options, phases in cases:
            assignment = assignments[name]
            env["CAMPAIGN_TEST_DB_URL"] = assignment["url"]
            env["CAMPAIGN_TEST_DB_USER"] = assignment["user"]
            case_dir = out / "cases" / name
            case_dir.mkdir(parents=True)
            scope = "campaign_" + serial + "_" + name
            campaign = "campaign-" + serial + "-" + name
            content = "Reviewed campaign: 星河 🚀\n" + name
            raw_input = " \n" + json.dumps({"campaignId": campaign, "expectedRevision": 1,
                          "contentDigest": options.get("inputDigest", hashlib.sha256(content.encode()).hexdigest())},
                          ensure_ascii=False, separators=(",", ":")) + "\t "
            config = {"managedRoot": str(case_dir / "managed"), "retainedRoot": str(retained_root),
                      "scope": scope, "campaignId": campaign, "businessKey": " campaign-key-星河-" + name + " ",
                      "content": content, "input": raw_input, "initialRevision": options.get("initialRevision", 1)}
            if "expectedOutcome" in options:
                config["expectedOutcome"] = options["expectedOutcome"]
            config_file, state = case_dir / "case.json", case_dir / "state.json"
            write_json(config_file, config)
            result = {"case": name, "businessScope": scope, "configuration": str(config_file),
                      "database": assignment, "phases": [], "passed": False}
            scenarios.append(result)

            def phase(phase_name, alternate=None, expected_failure=None):
                output = case_dir / (str(len(result["phases"]) + 1).zfill(2) + "-" + phase_name + ".json")
                invocation = command(name + "-" + output.stem,
                                     [*java_prefix, phase_name, alternate or config_file, state, output])
                value = json.loads(output.read_text()) if output.is_file() else {}
                result["phases"].append({"phase": phase_name, "report": str(output),
                                         "exitCode": invocation["exitCode"], "timeout": invocation["timeout"]})
                if expected_failure is not None:
                    require(command_completed(invocation) and invocation["exitCode"] != 0 and value.get("passed") is False
                            and value.get("failureMessage") == expected_failure,
                            "Expected exact original-version refusal, not an unrelated process failure")
                else:
                    require(successful(invocation) and value.get("passed") is True,
                            "Managed phase failed: " + name + "/" + phase_name + "; logs: " + str(logs))
                if "publicViewFile" in value:
                    print(json.dumps({"publicViewFile": value["publicViewFile"],
                                      "preparedViewRequestFile": value.get("preparedViewRequestFile")}), flush=True)
                return value

            for item in phases:
                phase(item)
            if name == "tampered_original":
                for field in ("input", "campaignId", "businessKey"):
                    changed = dict(config)
                    changed[field] = (raw_input + " " if field == "input" else config[field] + "-changed")
                    modified = case_dir / ("changed-" + field + ".json")
                    write_json(modified, changed)
                    phase("approve", modified, "Original fixed campaign definition required")
                oracle = phase("oracle")
                require(oracle["targetOracle"]["publications"] == 0 and not oracle["targetOracle"]["receiptPresent"],
                        "Rejected replacement inputs must leave the original target untouched")
            result["passed"] = True
            write_json(case_dir / "scenario-result.json", result)
            print(json.dumps({"scenario": name, "passed": True}), flush=True)
    except BaseException as failure:
        scenario_failure = failure
        raise
    finally:
        try:
            live = source_manifest(SOURCE)
            summary = {**build, "scenarios": scenarios, "commands": commands,
                       "sourceDrift": changed_paths(source_hashes, live),
                       "runtimeDrift": artifact_drift(execution_hashes),
                       "passed": all(s["passed"] for s in scenarios) and len(scenarios) == len(cases)}
            summary["passed"] = (scenario_failure is None and summary["passed"]
                                 and all(command_completed(item) for item in commands)
                                 and not summary["sourceDrift"] and not summary["runtimeDrift"])
            write_json(out / "result.json", summary)
        except BaseException as failure:
            if scenario_failure is None:
                raise
            try:
                message = "Final evidence failed: " + type(failure).__name__ + ": " + str(failure)
                note_secondary_failure(scenario_failure, message)
                print(message, file=sys.stderr, flush=True)
            except BaseException:
                pass
    require(summary["passed"], "All scenarios and original artifact fences must pass")
    print(json.dumps({"result": str(out / "result.json"), "scenarios": len(scenarios), "passed": True}), flush=True)

if __name__ == "__main__":
    main()
