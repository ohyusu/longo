#!/usr/bin/env python3
"""Run the independently packaged Managed campaign consumer against an owned PostgreSQL cluster.

No provider credentials or pre-existing database are used. Every phase is a fresh JVM.
Original logs/results are retained; an unsuccessful phase is never reclassified as a pass.
"""
from __future__ import annotations

import argparse
import hashlib
import json
import os
from pathlib import Path
import secrets
import signal
import socket
import subprocess
import sys

CASES = {
    "normal": ["init", "prepare", "approve"],
    "ack_loss": ["init", "prepare", "approve-loss", "inspect-unknown", "recover", "recover-replay"],
    "cancelled": ["init", "prepare", "approve-loss", "cancel", "recover-cancel"],
    "revoked": ["init", "prepare", "approve-revoked"],
    "denied": ["init", "prepare", "approve-denied"],
    "stale": ["init", "prepare", "approve"],
    "digest": ["init", "prepare", "approve"],
    "stale_ack_loss": ["init", "prepare", "approve-loss", "inspect-unknown", "recover", "recover-replay"],
    "digest_ack_loss": ["init", "prepare", "approve-loss", "inspect-unknown", "recover", "recover-replay"],
    "stale_cancelled": ["init", "prepare", "approve-loss", "cancel", "recover-cancel"],
    "digest_cancelled": ["init", "prepare", "approve-loss", "cancel", "recover-cancel"],
    "stale_untyped": ["init", "prepare", "approve-untyped", "recover-untyped", "recover"],
    "stale_query_revoked": ["init", "prepare", "approve-loss", "recover-query-revoked", "recover"],
    "untyped": ["init", "prepare", "approve-untyped", "recover-untyped", "recover"],
    "query_revoked": ["init", "prepare", "approve-loss", "recover-query-revoked", "recover"],
}


def digest(path: Path) -> str:
    return hashlib.sha256(path.read_bytes()).hexdigest()


def main() -> int:
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--java", type=Path, required=True, help="Explicit JDK 21+ java executable")
    parser.add_argument("--pg-bin", type=Path, required=True, help="PostgreSQL initdb/pg_ctl/createdb directory")
    parser.add_argument("--consumer-jar", type=Path, required=True)
    parser.add_argument("--runtime-classpath-file", type=Path, required=True,
                        help="Maven runtime classpath, using this platform's path separator")
    parser.add_argument("--evidence-dir", type=Path, required=True, help="A new, non-existing directory")
    parser.add_argument("--cases", nargs="+", choices=tuple(CASES), default=list(CASES))
    parser.add_argument("--phase-timeout", type=int, default=180)
    args = parser.parse_args()
    if args.phase_timeout < 30 or args.phase_timeout > 600:
        parser.error("--phase-timeout must be between 30 and 600 seconds")
    os.umask(0o077)
    java, pg = args.java.resolve(strict=True), args.pg_bin.resolve(strict=True)
    classpath = [args.consumer_jar.resolve(strict=True)]
    classpath += [Path(item).resolve(strict=True) for item in
                  args.runtime_classpath_file.read_text().strip().split(os.pathsep) if item]
    if (len(set(classpath)) != len(classpath)
            or any(not path.is_file() or path.suffix != ".jar" or os.pathsep in str(path) for path in classpath)):
        parser.error("Use explicit ordered JAR files without duplicate paths or classpath separators")
    work = args.evidence_dir.resolve()
    work.mkdir(parents=True, exist_ok=False)
    (work / "tmp").mkdir()
    environment = {
        "PATH": os.pathsep.join([str(java.parent), str(pg), "/usr/bin", "/bin", "/usr/sbin", "/sbin"]),
        "JAVA_HOME": str(java.parent.parent), "LANG": "C", "LC_ALL": "C",
        "TZ": "UTC", "TMPDIR": str(work / "tmp"),
    }
    result = {
        "schema": "example.managed-campaign-acceptance/1",
        "plannedCases": args.cases, "plannedPhases": sum(len(CASES[name]) for name in args.cases),
        "scope": "INTEGRATION_TEST_ONLY", "enterpriseProductionQualified": False,
        "providerRequests": 0, "phases": [], "passed": False,
        "driverSha256": digest(Path(__file__)), "runtimeJars": {str(path): digest(path) for path in classpath},
    }
    output = work / "result.json"

    def save() -> None:
        output.write_text(json.dumps(result, indent=2) + "\n")

    def run(name: str, argv: list[object], env: dict[str, str], timeout: int) -> int:
        process = None
        with (work / (name + ".log")).open("w") as log:
            try:
                process = subprocess.Popen([str(value) for value in argv], cwd=work, env=env,
                                           stdout=log, stderr=subprocess.STDOUT)
                return process.wait(timeout=timeout)
            finally:
                if process is not None and process.poll() is None:
                    process.terminate()
                    try:
                        process.wait(timeout=5)
                    except subprocess.TimeoutExpired:
                        process.kill()
                        process.wait(timeout=5)

    def interrupted(signum: int, frame: object) -> None:
        raise InterruptedError("Owned acceptance interrupted")

    signal.signal(signal.SIGTERM, interrupted)
    signal.signal(signal.SIGINT, interrupted)
    password = secrets.token_hex(24)
    password_file = work / "owned-postgres-password"
    password_file.write_text(password)
    data = work / "postgres-data"
    save()
    try:
        if run("initdb", [pg / "initdb", "-D", data, "-U", "campaign_fixture",
                         "--auth-local=reject", "--auth-host=scram-sha-256",
                         "--pwfile=" + str(password_file), "--no-locale", "--encoding=UTF8"],
               environment, 45):
            raise RuntimeError("Owned initdb failed; see original log")
        with socket.socket() as reservation:
            reservation.bind(("127.0.0.1", 0))
            port = reservation.getsockname()[1]
        # synchronous_commit=off deliberately exercises the CF transaction-local strengthening.
        if run("postgres-start", [pg / "pg_ctl", "-D", data, "-l", work / "postgres.log", "-o",
                                  "-h 127.0.0.1 -p " + str(port)
                                  + " -c unix_socket_directories='' -c synchronous_commit=off",
                                  "-w", "-t", "15", "start"], environment, 25):
            raise RuntimeError("Owned PostgreSQL start failed")
        for name in args.cases:
            database_name = "longo_campaign_" + name
            if run("create-" + name, [pg / "createdb", "-h", "127.0.0.1", "-p", port,
                                     "-U", "campaign_fixture", database_name],
                   {**environment, "PGPASSWORD": password}, 30):
                raise RuntimeError("Owned database creation failed: " + name)
            case = work / name
            case.mkdir()
            content = "Original owned campaign draft"
            campaign = "launch-" + name
            configuration = {
                "scope": "campaign_" + name, "campaignId": campaign, "businessKey": "publish-" + name,
                "content": content, "initialRevision": 2 if name.startswith("stale") else 1,
                "input": json.dumps({"campaignId": campaign, "expectedRevision": 1,
                                     "contentDigest": ("0" * 64 if name.startswith("digest")
                                                       else hashlib.sha256(content.encode()).hexdigest())},
                                    separators=(",", ":")),
                "managedRoot": str(case / "retained"),
            }
            if name.startswith(("stale", "digest")):
                configuration["expectedOutcome"] = "REJECTED"
            (case / "case.json").write_text(json.dumps(configuration, indent=2) + "\n")
            java_environment = {
                **environment, "CAMPAIGN_TEST_DB_URL": "jdbc:postgresql://127.0.0.1:"
                + str(port) + "/" + database_name,
                "CAMPAIGN_TEST_DB_USER": "campaign_fixture", "CAMPAIGN_TEST_DB_PASSWORD": password,
            }
            for phase in CASES[name]:
                report = case / (phase + ".json")
                arguments = [java, "-Xmx768m", "-Duser.language=en", "-Duser.country=US"]
                arguments += ["-cp", os.pathsep.join(map(str, classpath)), "example.campaign.ManagedCampaignConsumer",
                              phase, case / "case.json", case / "state.json", report]
                code = run(name + "-" + phase, arguments, java_environment, args.phase_timeout)
                facts = json.loads(report.read_text()) if report.exists() else {}
                result["phases"].append({"case": name, "phase": phase, "exitCode": code,
                                         "report": str(report), "facts": facts})
                save()
                print(json.dumps({"case": name, "phase": phase, "exitCode": code,
                                  "passed": facts.get("passed"), "report": str(report)}), flush=True)
                if code or facts.get("passed") is not True:
                    raise RuntimeError("Managed phase unsuccessful: " + name + "/" + phase)
                if not facts.get("independentBusinessState", {}).get("exactDraftAndPublicationVerified"):
                    raise RuntimeError("Independent committed SQL assertions missing: " + name + "/" + phase)
        result["passed"] = True
    except BaseException as failure:
        result["failure"] = {"type": type(failure).__name__, "message": str(failure)}
        result["passed"] = False
    finally:
        try:
            if (data / "postmaster.pid").exists():
                code = run("postgres-stop", [pg / "pg_ctl", "-D", data, "-m", "fast",
                                              "-w", "-t", "15", "stop"], environment, 25)
                result["privateServerStopped"] = code == 0 and not (data / "postmaster.pid").exists()
            else:
                result["privateServerStopped"] = True
        except BaseException as failure:
            result["privateServerStopped"] = False
            result["cleanupFailure"] = type(failure).__name__
            result.setdefault("finalizationFailures", []).append(
                {"stage": "postgres-stop", "type": type(failure).__name__, "message": str(failure)})
        try:
            password_file.unlink(missing_ok=True)
        except BaseException as failure:
            result["passed"] = False
            result.setdefault("finalizationFailures", []).append(
                {"stage": "password-remove", "type": type(failure).__name__, "message": str(failure)})
        try:
            result["runtimeDrift"] = [str(path) for path in classpath
                                      if not path.is_file() or digest(path) != result["runtimeJars"][str(path)]]
        except BaseException as failure:
            result["passed"] = False
            result["runtimeDrift"] = None
            result.setdefault("finalizationFailures", []).append(
                {"stage": "runtime-drift", "type": type(failure).__name__, "message": str(failure)})
        result["passed"] = result["passed"] and result["privateServerStopped"] and not result["runtimeDrift"]
        try:
            save()
        except BaseException as failure:
            result["passed"] = False
            result.setdefault("finalizationFailures", []).append(
                {"stage": "evidence-write", "type": type(failure).__name__, "message": str(failure)})
        if result.get("finalizationFailures"):
            try:
                print(json.dumps({"result": str(output), "passed": False, "failure": result.get("failure"),
                                  "finalizationFailures": result["finalizationFailures"]}),
                      file=sys.stderr, flush=True)
            except BaseException:
                pass
    print(json.dumps({"result": str(output), "passed": result["passed"],
                      "privateServerStopped": result["privateServerStopped"],
                      "completedPhases": len(result["phases"]), "plannedPhases": result["plannedPhases"]}), flush=True)
    return 0 if result["passed"] else 1


if __name__ == "__main__":
    sys.exit(main())
