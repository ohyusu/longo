"""Run the paired synthetic input-guard test fixture."""
from __future__ import annotations

import argparse
import json
import os
import sys
import uuid
from pathlib import Path

import harnessbench as bench
import input_guard as ig

CONTRACT = "input-guard-pair-v1"
ARMS = ("baseline", "candidate")
ORACLE_CHECKS = ("fixtureTree", "verifierFile")
CONTROLLER_CHECKS = ("C01_POST_INPUT_INTEGRITY", "C02_RUNNER_RESULTS", "C03_ORACLE_RESULTS", "C04_PAIRING", "C05_EFFICIENCY_AND_ATTEMPTS")


def obs(value=None):
    return {"state": "OBSERVED" if value is not None else "UNAVAILABLE", "value": value}


def lane_lock(guard, arm):
    lock, b = guard.lock, guard.lock["binding"]
    ig.require(lock["contractId"] == CONTRACT and lock["armId"] == arm, "lane/arm lock identity")
    ig.require(b["allowedEnvironmentNames"] == [] and len(b["verificationArgv"]) == 1, "lane environment/verifier count")
    ig.require(set(lock["workspace"]["allowedNewFiles"]) == set(ig.RAW), "lane raw files")
    raw = lock["evidence"]["files"]
    expected = [(name, "WORKSPACE", path, 2*ig.MIB) for name, path in zip(ig.EVIDENCE_IDS, ig.RAW)]
    expected.append(("trajectory", "OUTPUT", "trajectory.jsonl", b["expectedComparisonInput"]["budgets"]["maxTrajectoryBytes"]))
    ig.require([(x["id"], x["base"], x["relativePath"], x["maxBytes"]) for x in raw] == expected, "lane evidence specifications")
    ig.require(lock["evidence"]["oracleOutput"] == {"id": "oracleResult", "base": "OUTPUT", "relativePath": "oracle-result.json", "maxBytes": ig.MIB}, "lane oracle output")
    by_id = guard.by_id
    shared_binding_ids = [b[k] for k in ("manifestInput", "promptInput", "fixtureInput", "oracleInput")] + b["protocolInputs"]
    ig.require(all(by_id[k]["scope"] == "COMMON" for k in shared_binding_ids), "lane protocol/fixture binding must be COMMON")
    fixture, oracle = by_id[b["fixtureInput"]], by_id[b["oracleInput"]]
    ig.require(fixture["maxFiles"] <= 64 and fixture["maxFileBytes"] <= ig.MIB and fixture["maxBytes"] <= 8*ig.MIB, "fixture limits")
    ig.require(by_id[b["promptInput"]]["maxBytes"] <= 262144 and by_id[b["manifestInput"]]["maxBytes"] <= ig.MIB, "manifest/prompt limits")
    shared_paths = {Path(x["path"]) for x in lock["inputs"] if x["scope"] == "COMMON" and x["kind"] == "FILE"}
    for required in (Path(__file__).resolve(), Path(ig.__file__).resolve(), Path(bench.__file__).resolve(), Path(bench.__file__).resolve().with_name("efficiency_metrics.py"), Path(bench.__file__).resolve().with_name("process_lifecycle.py"), Path(sys.executable).resolve()):
        ig.require(required in shared_paths, "controller/runner/helper/toolchain leaf missing: " + str(required))
    verify = b["verificationArgv"][0]
    expected_verify = ["{python}", "{fixture}/oracle.py", "--fixture", "{fixture}", "--workspace", "{workspace}",
                       "--trajectory", "{trajectory}", "--output", "{output}/oracle-result.json", "--expected-fixture-sha256", fixture["treeSha256"],
                       "--expected-oracle-sha256", oracle["sha256"]]
    ig.require(verify == expected_verify and Path(oracle["path"]).name == "oracle.py", "exact verifier argv binding")
    cp = os.pathsep.join(by_id[x]["path"] for x in b["classpathInputIds"])
    argv = b["adapterArgv"]
    cp_positions = [i for i, value in enumerate(argv) if value in ("-cp", "--class-path")]
    ig.require(len(cp_positions) == 1 and cp_positions[0]+1 < len(argv) and argv[cp_positions[0]+1] == cp
               and "*" not in cp and all(os.pathsep not in by_id[x]["path"] for x in b["classpathInputIds"])
               and not any(value in ("-jar", "-classpath", "--module-path", "-p") or value.startswith("--class-path=") for value in argv), "exact single classpath absent or overridden")
    ig.require(Path(argv[0]).is_absolute() and Path(argv[0]) in shared_paths, "adapter executable is not a shared locked leaf")
    jars = [by_id[x] for x in b["classpathInputIds"]]
    ig.require(all(x["kind"] == "FILE" and x["maxBytes"] <= 128*ig.MIB for x in jars) and sum(x["bytes"] for x in jars) <= 1024*ig.MIB, "classpath bounds")


def runner_argv(guard, output):
    b, c = guard.lock["binding"], guard.lock["binding"]["expectedComparisonInput"]
    return [str(Path(sys.executable).resolve()), str(Path(bench.__file__).resolve()), "run",
            "--manifest", guard.by_id[b["manifestInput"]]["path"], "--task", c["taskId"], "--output", str(output),
            "--harness", b["harness"]["id"], "--harness-revision", b["harness"]["revision"], "--variant", b["harness"]["variant"],
            "--model", c["modelId"], "--provider-fingerprint", c["providerFingerprint"], "--seed", str(c["seed"]),
            "--execution-profile", c["executionProfile"], "--network-policy", c["networkPolicy"], "--toolchain-fingerprint", c["toolchainFingerprint"],
            "--adapter-argv", json.dumps(b["adapterArgv"]), "--input-guard-lock", str(guard.path),
            "--expected-input-guard-sha256", guard.record["expectedLockSha256"]]


def record_integrity(guard, result):
    ig.require(type(result) is dict, "runner result must be an object")
    r = result.get("inputGuard")
    ig.closed(r, ("schemaVersion", "contractId", "armId", "lockPath", "expectedLockSha256", "actualLockSha256", "checkpoints", "passed"))
    ig.require(type(r["schemaVersion"]) is int and r["schemaVersion"] == 1 and r["contractId"] == CONTRACT and r["armId"] == guard.lock["armId"] and r["lockPath"] == str(guard.path), "guard identity mismatch")
    ig.require(r["expectedLockSha256"] == r["actualLockSha256"] == guard.lock_fact["sha256"] and r["passed"] is True and ig.guarded_success(r), "guard missing/failed/skipped")
    wanted = {"@lock": guard.lock_fact, **{x["id"]: ig.expected(x) for x in guard.lock["inputs"]},
              "@workspace": ig.expected(guard.by_id[guard.lock["binding"]["fixtureInput"]])}
    evidence = guard.lock["evidence"]["files"]
    evidence_ids = {"@evidence:" + x["id"] for x in evidence}
    oracle_id = "@evidence:" + guard.lock["evidence"]["oracleOutput"]["id"]
    all_ids = set(wanted) | evidence_ids | {oracle_id, "@evidence:@result"}
    captured = {}
    for index, checkpoint in enumerate(r["checkpoints"]):
        ig.closed(checkpoint, ("stage", "status", "blockedBy", "observations", "errors"))
        ig.require(type(checkpoint["errors"]) is list and checkpoint["errors"] == [], "guard checkpoint errors must be an empty array")
        seen = {x["objectId"] for x in checkpoint["observations"]}
        ig.require(seen == all_ids and len(checkpoint["observations"]) == len(all_ids), "guard observation set incomplete/duplicate")
        for item in checkpoint["observations"]:
            ig.closed(item, ("objectId", "mode", "expected", "actual", "status"))
            name = item["objectId"]
            for fact in (item["expected"], item["actual"]):
                if fact is not None:
                    ig.closed(fact, ("algorithm", "sha256", "bytes", "fileCount"))
                    ig.require(ig.digest(fact["sha256"]) and ig.number(fact["bytes"], 0, 2*1024*ig.MIB) and ig.number(fact["fileCount"], 0, 8192), "invalid digest fact")
            if name in wanted:
                ig.require(item["mode"] == "COMPARE_LOCK" and item["expected"] == item["actual"] == wanted[name], "guard source facts mismatch")
            elif index == 0 or name == "@evidence:@result" or index == 1 and name == oracle_id:
                ig.require(item["mode"] == "ABSENT" and item["expected"] is None and item["actual"] is None, "guard absence not observed")
            elif index == 1:
                ig.require(item["mode"] == "CAPTURE" and item["expected"] is None and item["actual"] is not None, "missing pre-verifier capture")
                captured[name] = item["actual"]
            elif name in evidence_ids:
                ig.require(item["mode"] == "COMPARE_PRE_VERIFIER" and item["expected"] == item["actual"] == captured[name], "raw evidence continuity mismatch")
            else:
                ig.require(item["mode"] == "CAPTURE" and item["actual"] is not None and item["expected"] is None, "oracle result capture missing")
                captured[name] = item["actual"]
    for spec in [*evidence, guard.lock["evidence"]["oracleOutput"]]:
        fact, _, _ = ig.regular(guard.evidence_path(spec), spec["maxBytes"])
        ig.require(fact == captured["@evidence:"+spec["id"]], "post-run evidence differs from runner")
    return True


def oracle_result(guard, result, value):
    ig.require(type(result) is dict, "runner result must be an object")
    ig.closed(value, ("schemaVersion", "contractId", "trialRunId", "armId", "verdict", "checks", "evidenceSha256", "oracleSha256", "fixtureTreeSha256"))
    ig.require(type(value["schemaVersion"]) is int and value["schemaVersion"] == 1 and value["contractId"] == CONTRACT and value["armId"] == guard.lock["armId"]
               and value["trialRunId"] == result["runId"] and value["verdict"] == "PASS", "oracle identity/verdict")
    checks = value["checks"]
    ig.require(isinstance(checks, list) and len(checks) == len(ORACLE_CHECKS) and all(type(x) is dict for x in checks)
               and {x.get("id") for x in checks} == set(ORACLE_CHECKS), "oracle must contain every required check exactly once")
    for x in checks:
        ig.closed(x, ("id", "status", "detail"))
        ig.require(x["status"] == "PASS" and isinstance(x["detail"], str), "oracle check not PASS")
    ig.closed(value["evidenceSha256"], ig.EVIDENCE_IDS)
    for spec in guard.lock["evidence"]["files"]:
        fact, _, _ = ig.regular(guard.evidence_path(spec), spec["maxBytes"])
        ig.require(value["evidenceSha256"][spec["id"]] == fact["sha256"], "oracle raw evidence SHA mismatch")
    b = guard.lock["binding"]
    ig.require(value["fixtureTreeSha256"] == guard.by_id[b["fixtureInput"]]["treeSha256"] and value["oracleSha256"] == guard.by_id[b["oracleInput"]]["sha256"], "oracle source binding")


def observed_counts(guard):
    counts = {"modelEntered": 0, "modelResponded": 0, "modelFailed": 0, "toolEntered": 0, "toolFinished": 0}
    mapping = {"MODEL_REQUEST": "modelEntered", "MODEL_RESPONSE": "modelResponded", "MODEL_FAILURE": "modelFailed",
               "TOOL_STARTED": "toolEntered", "TOOL_FINISHED": "toolFinished"}
    for spec in guard.lock["evidence"]["files"][:2]:
        _, data, _ = ig.regular(guard.evidence_path(spec), spec["maxBytes"], keep=True)
        lines = data.splitlines()
        ig.require(len(lines) <= 128 and all(len(x) <= 262144 for x in lines), "count artifact line bounds")
        for line in lines:
            value = ig.decode(line)
            ig.require(isinstance(value, dict) and value.get("event") in mapping, "unavailable observed call count")
            counts[mapping[value["event"]]] += 1
    return counts


def integrity_checkpoint(stage, guards, capture_paths=None, previous=None):
    observations, errors = [], []
    for arm, guard in guards.items():
        rows, failures = guard.sources()
        for row in rows:
            observations.append({**row, "objectId": arm + ":" + row["objectId"]})
        errors.extend({**x, "objectId": arm + ":" + x["objectId"]} for x in failures)
    captures = {}
    for key, (path, cap) in (capture_paths or {}).items():
        actual = None
        try:
            actual, _, _ = ig.regular(path, cap)
            if previous is not None:
                ig.require(key in previous and actual == previous[key], "controller output continuity mismatch", "DIGEST_MISMATCH")
            status = "PASS"
            captures[key] = actual
        except (OSError, ig.GuardError) as error:
            status = "FAIL"
            errors.append(ig.error_record(error, key))
        observations.append({"objectId": key, "mode": "CAPTURE" if previous is None else "COMPARE_PRE_VERIFIER",
                             "expected": None if previous is None else previous.get(key), "actual": actual, "status": status})
    return {"stage": stage, "status": "FAIL" if errors else "PASS", "blockedBy": None, "observations": observations, "errors": ig.bounded_errors(errors)}, captures


def main_run(args):
    output = Path(args.output).resolve()
    output.mkdir(parents=True, exist_ok=False)
    pair_id = str(uuid.uuid4())
    locks = {arm: {"path": str(Path(getattr(args, arm+"_lock")).absolute()),
                   "expectedSha256": getattr(args, "expected_"+arm+"_lock_sha256")} for arm in ARMS}
    report = {"schemaVersion": 1, "contractId": CONTRACT, "pairId": pair_id, "locks": locks, "checkpoints": [],
              "runnerProcesses": {x: ig.skipped([], output, "C_PRE_ARMS") for x in ARMS}, "compareProcess": ig.skipped([], output, "C_PRE_ARMS")}
    arms = {arm: {"trialRunId": obs(), "runnerResultSha256": obs(), "oracleResultSha256": obs(), "observedCallCounts": obs()} for arm in ARMS}
    verdict = {"schemaVersion": 1, "contractId": CONTRACT, "pairId": pair_id, "verdict": "FAIL", "checks": [], "arms": arms, "comparisonSha256": obs()}
    reasons = {x: [] for x in CONTROLLER_CHECKS}
    guards, results, evidence_paths = {}, {}, {}
    try:
        for arm in ARMS:
            guard = ig.Guard(locks[arm]["path"], locks[arm]["expectedSha256"], output / "arms" / arm)
            lane_lock(guard, arm)
            guards[arm] = guard
        left, right = [guards[x].lock for x in ARMS]
        ig.require(left["binding"]["expectedComparisonInput"] == right["binding"]["expectedComparisonInput"]
                   and ig.projection(left["inputs"], "COMMON") == ig.projection(right["inputs"], "COMMON")
                   and left["binding"]["verificationArgv"] == right["binding"]["verificationArgv"], "shared pairing differs")
        cp, _ = integrity_checkpoint("C_PRE_ARMS", guards)
        report["checkpoints"].append(cp)
        ig.require(cp["status"] == "PASS", "controller pre-input guard failed")
        for arm, guard in guards.items():
            argv = runner_argv(guard, guard.output)
            duration = guard.lock["binding"]["expectedComparisonInput"]["budgets"]["wallClockSeconds"] + 3600 + 60
            report["runnerProcesses"][arm] = bench.run_process(argv, Path(bench.__file__).resolve().parent, dict(os.environ), duration, ig.MIB, output, "runner-"+arm)
            for spec in guard.lock["evidence"]["files"] + [guard.lock["evidence"]["oracleOutput"]]:
                evidence_paths[arm+":"+spec["id"]] = (guard.evidence_path(spec), spec["maxBytes"])
            evidence_paths[arm+":result"] = (guard.output / "result.json", 16*ig.MIB)
            try:
                fact, data, _ = ig.regular(guard.output / "result.json", 16*ig.MIB, keep=True)
                arms[arm]["runnerResultSha256"] = obs(fact["sha256"])
                result = ig.decode(data)
                ig.require(type(result) is dict, "runner result must be an object")
                results[arm] = result
                arms[arm]["trialRunId"] = obs(result.get("runId"))
                record_integrity(guard, result)
            except (OSError, ig.GuardError, KeyError, TypeError, ValueError) as error:
                reasons[CONTROLLER_CHECKS[0]].append(arm+": "+str(error))
            try:
                result = results[arm]
                ig.require(ig.process_ok(report["runnerProcesses"][arm]) and result["verifiedTaskSuccess"] is True and ig.process_ok(result["adapter"])
                           and result["verification"]["passed"] is True and len(result["verification"]["commands"]) == 1 and ig.process_ok(result["verification"]["commands"][0])
                           and result["change"]["pathPolicy"]["passed"] is True and result["trajectory"]["valid"] is True, "runner/process not successful")
                expected_argv = runner_argv(guard, guard.output)
                ig.require(report["runnerProcesses"][arm]["argv"] == expected_argv, "actual runner argv differs")
                values = {"fixture": guard.by_id[guard.lock["binding"]["fixtureInput"]]["path"], "workspace": str(guard.output/"workspace"),
                          "output": str(guard.output), "scratch": str(guard.output/"scratch"), "prompt": guard.by_id[guard.lock["binding"]["promptInput"]]["path"], "trajectory": str(guard.output/"trajectory.jsonl")}
                ig.require(result["adapter"]["argv"] == bench.expand_argv(guard.lock["binding"]["adapterArgv"], values)
                           and result["verification"]["commands"][0]["argv"] == bench.expand_argv(guard.lock["binding"]["verificationArgv"][0], values), "actual child argv differs")
            except (KeyError, TypeError, ig.GuardError) as error:
                reasons[CONTROLLER_CHECKS[1]].append(arm+": "+str(error))
            try:
                fact, data, _ = ig.regular(guard.output / "oracle-result.json", ig.MIB, keep=True)
                value = ig.decode(data)
                arms[arm]["oracleResultSha256"] = obs(fact["sha256"])
                oracle_result(guard, results[arm], value)
            except (OSError, ig.GuardError, KeyError, TypeError, ValueError) as error:
                reasons[CONTROLLER_CHECKS[2]].append(arm+": "+str(error))
            try:
                counts = observed_counts(guard)
                arms[arm]["observedCallCounts"] = obs(counts)
                ig.require(counts == {"modelEntered": 8, "modelResponded": 8, "modelFailed": 0, "toolEntered": 4, "toolFinished": 4}, "fixed count facts differ")
                usage = results[arm]["metrics"]["usage"]
                ig.require(usage["complete"] is False and all(usage[k] is False for k in ("inputTokensReported", "outputTokensReported", "cachedInputTokensReported", "reasoningTokensReported", "costReported")), "unknown usage was promoted")
                ig.require(results[arm]["metrics"]["modelCalls"] == counts["modelResponded"], "modelCalls differs from the observed response count")
            except (OSError, ig.GuardError, KeyError, TypeError, ValueError) as error:
                reasons[CONTROLLER_CHECKS[4]].append(arm+": "+str(error))
        # Recheck the first arm after the second arm: captures are not a new expected baseline.
        for arm, guard in guards.items():
            try:
                record_integrity(guard, results[arm])
                fact, _, _ = ig.regular(guard.output / "result.json", 16*ig.MIB)
                ig.require(fact["sha256"] == arms[arm]["runnerResultSha256"]["value"], "runner result changed after first capture")
            except (OSError, ig.GuardError, KeyError, TypeError, ValueError) as error:
                reasons[CONTROLLER_CHECKS[0]].append(arm+": final arm closure: "+str(error))
        cp, captured = integrity_checkpoint("C_POST_ARMS_PRE_COMPARE", guards, evidence_paths)
        report["checkpoints"].append(cp)
        if cp["status"] != "PASS":
            reasons[CONTROLLER_CHECKS[0]].append("controller post-arm continuity failed")
        argv = [str(Path(sys.executable).resolve()), str(Path(bench.__file__).resolve()), "compare", "--baseline", str(guards["baseline"].output),
                "--candidate", str(guards["candidate"].output), "--output", str(output/"comparison.json")]
        if all(arm in results and type(results[arm]) is dict and isinstance(results[arm].get("comparisonInput"), dict) and ig.digest(results[arm].get("comparisonFingerprint")) for arm in ARMS):
            report["compareProcess"] = bench.run_process(argv, Path(bench.__file__).resolve().parent, dict(os.environ), 60, ig.MIB, output, "compare")
        else:
            report["compareProcess"] = ig.skipped(argv, output, "UNPAIRABLE_RESULT")
        cp, _ = integrity_checkpoint("C_POST_COMPARE", guards, evidence_paths, captured)
        report["checkpoints"].append(cp)
        if cp["status"] != "PASS":
            reasons[CONTROLLER_CHECKS[0]].append("controller post-compare continuity failed")
        try:
            fact, data, _ = ig.regular(output/"comparison.json", 16*ig.MIB, keep=True)
            comparison = ig.decode(data)
            verdict["comparisonSha256"] = obs(fact["sha256"])
            ig.require(ig.process_ok(report["compareProcess"]) and comparison["pairedRuns"] == 1 and len(comparison["pairs"]) == 1, "compare not successful/paired")
            pair = comparison["pairs"][0]
            expected_fp = ig.sha(ig.canonical(left["binding"]["expectedComparisonInput"]))
            ig.require(all(results[arm]["comparisonInput"] == guards[arm].lock["binding"]["expectedComparisonInput"] and results[arm]["comparisonFingerprint"] == expected_fp for arm in ARMS)
                       and pair["comparisonFingerprint"] == expected_fp and pair["baselineSuccess"] is True and pair["candidateSuccess"] is True, "pair input/outcome mismatch")
            for label in ("baseline", "candidate"):
                efficiency = comparison[label]["efficiency"]
                ig.require(all(efficiency[k] is None for k in ("cacheHitRatePercent", "inputTokensPerSolved", "outputTokensPerSolved", "totalTokensPerSolved", "costPerSolved")), "unknown efficiency promoted")
        except (OSError, ig.GuardError, KeyError, TypeError, ValueError) as error:
            reasons[CONTROLLER_CHECKS[3]].append(str(error))
            reasons[CONTROLLER_CHECKS[4]].append("comparison efficiency unavailable or invalid")
    except (OSError, ig.GuardError, KeyError, TypeError, ValueError) as error:
        for key in CONTROLLER_CHECKS:
            reasons[key].append("preparation: "+str(error))
    existing = {x["stage"] for x in report["checkpoints"]}
    for stage in ("C_PRE_ARMS", "C_POST_ARMS_PRE_COMPARE", "C_POST_COMPARE"):
        if stage not in existing:
            report["checkpoints"].append({"stage": stage, "status": "SKIPPED", "blockedBy": "C_PRE_ARMS", "observations": [], "errors": []})
    if any(x["status"] != "PASS" for x in report["checkpoints"]):
        reasons[CONTROLLER_CHECKS[0]].append("controller required stage did not pass")
    ig.atomic_exclusive_json(output/"controller-integrity.json", report)
    report_sha = ig.regular(output/"controller-integrity.json", 16*ig.MIB)[0]["sha256"]
    for key in CONTROLLER_CHECKS:
        detail = "; ".join(reasons[key])[:8192] if reasons[key] else "Bounded infrastructure closure passed; current attempt retained."
        if key == CONTROLLER_CHECKS[0]:
            detail += " controller-integrity.json sha256="+report_sha
        verdict["checks"].append({"id": key, "status": "FAIL" if reasons[key] else "PASS", "detail": detail})
    verdict["verdict"] = "PASS" if len(verdict["checks"]) == 5 and all(x["status"] == "PASS" for x in verdict["checks"]) else "FAIL"
    ig.atomic_exclusive_json(output/"pair-verdict.json", verdict)
    print(json.dumps(verdict, ensure_ascii=False, indent=2))
    return 0 if verdict["verdict"] == "PASS" else 1


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    for arm in ARMS:
        parser.add_argument("--"+arm+"-lock", required=True)
        parser.add_argument("--expected-"+arm+"-lock-sha256", required=True)
    parser.add_argument("--output", required=True)
    return main_run(parser.parse_args())


if __name__ == "__main__":
    try:
        raise SystemExit(main())
    except (OSError, ig.GuardError) as error:
        print(type(error).__name__+": "+str(error), file=sys.stderr)
        raise SystemExit(2)
