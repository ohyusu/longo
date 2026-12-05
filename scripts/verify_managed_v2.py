#!/usr/bin/env python3
"""Run the Managed V2 consumer matrix against an owned, disposable PostgreSQL cluster.

No existing database or service is touched. Retained evidence is local; it is not a
production/profile certificate. Requires installed PostgreSQL binaries, Maven and a
prepared local CF dependency. All subprocess arguments are passed without a shell.
The default consumer methods share a routine fixture. The restore drill instead
requires its own isolated source database and runs separately.
"""
from __future__ import annotations

import argparse
import hashlib
import json
import os
from pathlib import Path
import secrets
import shutil
import signal
import socket
import subprocess
import sys
import tarfile
import tempfile
import time
import xml.etree.ElementTree as ET
from datetime import datetime, timezone

from verify_managed_package import libpq_environment

ROOT = Path(__file__).resolve().parents[1]
MODULE = Path("testing/conformance/longo-durable-conformance")
DATABASES = {
    "LONGO_MANAGED_V2_TEST_URL": "normal",
    "LONGO_MANAGED_V2_ACK_TEST_URL": "ack",
    "LONGO_MANAGED_V2_REJECT_TEST_URL": "reject",
    "LONGO_MANAGED_V2_RACE_TEST_URL": "race",
    "LONGO_MANAGED_V2_REVOKE_TEST_URL": "revoke",
    "LONGO_MANAGED_V2_REVOKE_H_TEST_URL": "revoke_executor",
    "LONGO_MANAGED_V2_CRASH_TEST_URL": "crash",
    "LONGO_MANAGED_V2_CANCEL_CRASH_TEST_URL": "cancel_crash",
    "LONGO_MANAGED_V2_EXPIRE_TEST_URL": "expire",
    "LONGO_MANAGED_V2_CANCEL_WAIT_TEST_URL": "cancel_wait",
    "LONGO_MANAGED_V2_EFFECTS_TEST_URL": "effects",
    "LONGO_MANAGED_V2_COMMITTED_KEY_TEST_URL": "committed_key",
    "LONGO_MANAGED_V2_REVISED_PROPOSAL_TEST_URL": "revised_proposal",
    "LONGO_MANAGED_V2_READ_DISCLOSURE_TEST_URL": "read_disclosure",
    "LONGO_MANAGED_V2_RETENTION_TEST_URL": "retention",
    "LONGO_TARGET_ROLE_TEST_URL": "role_isolation",
    "LONGO_MANAGED_V2_REGISTERED_TEST_URL": "registered_host",
    "LONGO_MANAGED_V2_REGISTERED_CONFIGURED_TEST_URL": "registered_configured",
    "LONGO_MANAGED_V3_TEST_URL": "release_routing",
    "LONGO_MANAGED_V3_UNKNOWN_TEST_URL": "release_unknown",
    "LONGO_MANAGED_V3_ADMISSION_TEST_URL": "release_admission",
    "LONGO_MANAGED_RELEASE_DEPENDENCIES_TEST_URL": "release_dependencies",
}
SOURCE_ONLY_DATABASES = {"LONGO_MANAGED_MAIN_TEST_URL": "main_management"}
V1_DATABASES = {
    "LONGO_MANAGED_TEST_URL_A": "v1_a",
    "LONGO_MANAGED_TEST_URL_B": "v1_b",
    "LONGO_MANAGED_CONTROL_TEST_URL": "v1_control",
    "LONGO_MANAGED_OBSERVATION_TEST_URL": "v1_observation",
}
# The restore drill disables its owned original database and cannot share this fixture.
RESTORE_DRILL_METHOD = "staleQueuedBackupRemainsQuarantinedAfterIndependentTargetSuccess"
CONSUMER_METHODS = (
    "exactHumanApprovalExecutesOneNativeRefundAndRestoresOriginalScopeAndReceipts",
    "committedRefundWithLostAcknowledgementStaysUnknownUntilOriginalReceiptReconciliation",
    "changedParametersForCommittedBusinessKeyAreKnownPreparationRejectionWithoutAnotherWrite",
    "rejectedProposalDoesNotClaimBusinessKeyAgainstALaterPublishedIntent",
    "rejectedApprovalIsAppliedButNeverDispatchesARefund",
    "differentResponseKeysCompeteForOneNativeDecisionAndOneRefund",
    "approvedWriteStillChecksCurrentTargetPermissionBeforeMutation",
    "approvedWriteStillChecksCurrentExecutorPermissionBeforeMutation",
    "nativeApprovalDeadlineExpiresAndLateApprovalCannotCreateAWrite",
    "cancellingWhileAwaitingApprovalClosesOriginalWaitWithoutDispatchingAWrite",
    "consumedNativeOccurrencesPreserveManagedEvidenceAndUnacknowledgedRun",
    "effectEvidenceRequiresCurrentTargetDisclosureAndInvalidatesOldViews",
    "readOnlyTargetDataRequiresCurrentDisclosureWithoutAnyWriteProposal",
)
EXCLUDED_GENERATED = {"target", "node_modules", "__pycache__"}
EXCLUDED_ROOT = {"artifacts", "evidence", "docs"}


def write_json(path: Path, value: object) -> None:
    path.write_text(json.dumps(value, ensure_ascii=False, sort_keys=True, indent=2) + "\n", encoding="utf-8")


def fingerprint(path: Path) -> str:
    digest = hashlib.sha256()
    with path.open("rb") as source:
        for chunk in iter(lambda: source.read(1024 * 1024), b""):
            digest.update(chunk)
    return digest.hexdigest()


def sources() -> dict[str, str]:
    result = {}
    for directory, dirs, files in os.walk(ROOT):
        # Exclude the root evidence archive, not implementation packages/test resources
        # named evidence, docs or artifacts: those files affect the compiled product.
        at_root = Path(directory) == ROOT
        dirs[:] = sorted(d for d in dirs
                         if d not in EXCLUDED_GENERATED
                         and (not d.startswith(".") or d in {".github", ".mvn", ".storybook"})
                         and (not at_root or d not in EXCLUDED_ROOT)
                         and not (Path(directory) / d).is_symlink())
        for name in sorted(files):
            path = Path(directory) / name
            relative = path.relative_to(ROOT)
            if path.is_symlink() or name.startswith(".env") or path.suffix in {".key", ".pem", ".p12", ".pfx"}:
                continue
            if "src" in relative.parts or path.suffix in {".java", ".xml", ".sql", ".json", ".properties"} or relative.as_posix() in {
                "scripts/verify_managed_v2.py", "scripts/verify_managed_package.py",
                "mvnw", "mvnw.cmd", "LICENSE", "NOTICE"
            }:
                result[relative.as_posix()] = fingerprint(path)
    return result


def executable(value: str) -> str:
    resolved = shutil.which(value)
    if resolved is None:
        raise ValueError(f"Executable not found: {value}")
    return str(Path(resolved).absolute())


def main() -> int:
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--java-home", type=Path,
                        default=os.environ.get("JAVA_HOME") or os.environ.get("LONGO_BUILD_JAVA_HOME"))
    parser.add_argument("--maven", default=str(ROOT / "mvnw"))
    parser.add_argument("--settings", type=Path)
    parser.add_argument("--global-settings", type=Path)
    parser.add_argument("--local-repository", type=Path)
    parser.add_argument("--postgres-bin", type=Path)
    parser.add_argument("--evidence", type=Path, help="A new directory; never overwrites prior evidence")
    parser.add_argument("--with-v1", action="store_true", help="Also run the 16 existing V1 consumer/control/observation tests")
    parser.add_argument("--test", help="Optional Surefire selection; provide its exact --expected-tests count")
    parser.add_argument("--expected-tests", type=int)
    parser.add_argument("--timeout", type=int, default=1200)
    args = parser.parse_args()
    if args.test and args.expected_tests is None:
        parser.error("A custom --test requires --expected-tests")
    args.test = args.test or ("ManagedV2ConsumerConformanceTest#" + "+".join(CONSUMER_METHODS)
            + ",ManagedV2CrashRecoveryConformanceTest,TargetRoleIsolationConformanceTest,RegisteredManagedHostConformanceTest,ManagedV3ReleaseConformanceTest,ManagedV3AdmissionConformanceTest,ManagedMainManagementConformanceTest,ManagedReleaseDependenciesConformanceTest"
            + (",ManagedV1ConsumerConformanceTest,ManagedControlRecoveryConformanceTest,ManagedObservationConformanceTest" if args.with_v1 else ""))
    args.expected_tests = args.expected_tests if args.expected_tests is not None else (43 if args.with_v1 else 27)
    # Exact suites can use their dedicated domains; unknown selectors retain the full matrix.
    single_suite = {
        "RegisteredManagedHostConformanceTest":
            ("LONGO_MANAGED_V2_REGISTERED_TEST_URL", "LONGO_MANAGED_V2_REGISTERED_CONFIGURED_TEST_URL"),
        "ManagedV3AdmissionConformanceTest": ("LONGO_MANAGED_V3_ADMISSION_TEST_URL",),
        "ManagedMainManagementConformanceTest": ("LONGO_MANAGED_MAIN_TEST_URL",),
        "ManagedReleaseDependenciesConformanceTest": ("LONGO_MANAGED_RELEASE_DEPENDENCIES_TEST_URL",),
    }
    available = {**DATABASES, **SOURCE_ONLY_DATABASES, **(V1_DATABASES if args.with_v1 else {})}
    selected = [selector.split("#", 1)[0] for selector in args.test.split(",")]
    no_database_suites = {"ManagementCodecTest", "ManagementHttpServerTest", "ReleaseDependenciesCodecTest",
                          "ErrorEnvelopeReaderContractTest", "AgentClientContractTest", "RegisteredManagedExecutionHostTest"}
    database_suites = [name for name in selected if name not in no_database_suites]
    single_method = {
        "ManagedV2ConsumerConformanceTest#consumedNativeOccurrencesPreserveManagedEvidenceAndUnacknowledgedRun":
            ("LONGO_MANAGED_V2_TEST_URL", "LONGO_MANAGED_V2_RETENTION_TEST_URL"),
        "ManagedV2ConsumerConformanceTest#approvedWriteStillChecksCurrentExecutorPermissionBeforeMutation":
            ("LONGO_MANAGED_V2_TEST_URL", "LONGO_MANAGED_V2_REVOKE_H_TEST_URL"),
    }
    if not args.with_v1 and args.test in single_method:
        databases = {name: available[name] for name in single_method[args.test]}
    else:
        databases = ({variable: available[variable] for name in database_suites for variable in single_suite[name]}
                     if not args.with_v1 and all(name in single_suite for name in database_suites) else available)
    if args.expected_tests < 1 or not 1 <= args.timeout <= 3600:
        parser.error("A positive test count and a timeout in 1..3600 are required")
    # Reconstruct the fixture's complete Longo authority rather than inheriting
    # deployment settings. This also excludes recovery admin URLs and restore
    # evidence destinations, which are not named *TEST_URL.
    # Maven/JVM environment options must not inject another test selection,
    # database system property or repository into this explicit invocation.
    ambient_options = {"MAVEN_ARGS", "MAVEN_OPTS", "JAVA_TOOL_OPTIONS",
                       "JDK_JAVA_OPTIONS", "_JAVA_OPTIONS", "JDK_JAVAC_OPTIONS"}
    env = {key: value for key, value in os.environ.items()
           if not key.startswith("LONGO_") and key not in ambient_options}
    env.update(LC_ALL="C", LANG="C", LONGO_PROTOCOL_TEST_USER="postgres", LONGO_DURABLE_TEST_USER="postgres")
    # These credentials belong only to this newly owned cluster. Never inherit a
    # deployment secret or write passwords into command/evidence metadata.
    passwords = {role: secrets.token_urlsafe(32) for role in ["postgres", "cfa_source", "cfa_target_broker", "cfa_workload"]}
    env = libpq_environment(env, passwords["postgres"])
    env.update(LONGO_PROTOCOL_TEST_PASSWORD=passwords["postgres"],
               LONGO_DURABLE_TEST_PASSWORD=passwords["postgres"],
               LONGO_MANAGED_V2_ADMIN_USER="postgres", LONGO_MANAGED_V2_ADMIN_PASSWORD=passwords["postgres"],
               LONGO_MANAGED_V2_SOURCE_USER="cfa_source", LONGO_MANAGED_V2_SOURCE_PASSWORD=passwords["cfa_source"],
               LONGO_MANAGED_V2_TARGET_USER="cfa_target_broker", LONGO_MANAGED_V2_TARGET_PASSWORD=passwords["cfa_target_broker"],
               LONGO_MANAGED_V2_OWNER_ROLE="cfa_target_owner",
               LONGO_MANAGED_V2_WORKLOAD_USER="cfa_workload", LONGO_MANAGED_V2_WORKLOAD_PASSWORD=passwords["cfa_workload"])
    if args.java_home:
        java_home = args.java_home.expanduser().resolve()
        if not (java_home / "bin/java").is_file():
            parser.error("--java-home must name an installed JDK")
        env.update(JAVA_HOME=str(java_home), LONGO_BUILD_JAVA_HOME=str(java_home))
        env["PATH"] = str(java_home / "bin") + os.pathsep + env.get("PATH", "")
    else:
        parser.error("Set --java-home (or JAVA_HOME) so child JVM selection is explicit")
    binaries = {name: executable(str(args.postgres_bin / name) if args.postgres_bin else name)
                for name in ["initdb", "pg_ctl", "createdb", "psql"]}
    maven = executable(args.maven)
    if args.evidence:
        evidence = args.evidence.expanduser().resolve()
        if evidence.is_relative_to(ROOT):
            parser.error("--evidence must be outside the checkout to avoid self-referential source capture")
        evidence.mkdir(parents=True, exist_ok=False)
    else:
        evidence = Path(tempfile.mkdtemp(prefix="longo-managed-v2-"))
    free_bytes = shutil.disk_usage(evidence).free
    if free_bytes < 2 * 1024**3:
        parser.error("At least 2 GiB of free space is required for the private PostgreSQL cluster and complete evidence")
    data = evidence / "postgres"
    with socket.socket() as sock:
        sock.bind(("127.0.0.1", 0))
        port = sock.getsockname()[1]
    for variable, suffix in databases.items():
        env[variable] = f"jdbc:postgresql://127.0.0.1:{port}/cfa_v2_{suffix}"
    targets = {variable.replace("_TEST_URL", "_TARGET_TEST_URL"): suffix + "_target"
               for variable, suffix in databases.items() if variable in DATABASES}
    for variable, suffix in targets.items():
        env[variable] = f"jdbc:postgresql://127.0.0.1:{port}/cfa_v2_{suffix}"
    env["LONGO_MANAGED_TEST_EVIDENCE"] = str(evidence / "consumer")
    argv = [maven, "-B", "-ntp"]
    for flag, path in [("-s", args.settings), ("-gs", args.global_settings)]:
        if path:
            argv += [flag, str(path.expanduser().absolute())]
    if args.local_repository:
        argv.append("-Dmaven.repo.local=" + str(args.local_repository.expanduser().absolute()))
    # Another authorized build may write reports under the same target directory.
    # A unique Surefire suffix makes this run's JUnit evidence unambiguous.
    report_suffix = secrets.token_hex(12)
    argv += ["-Pcompileflow-durable,compileflow-durable-conformance", "-pl", str(MODULE), "-am", "-Dtest=" + args.test,
             "-Dsurefire.reportNameSuffix=" + report_suffix,
             "-Dsurefire.failIfNoSpecifiedTests=false", "-Dspotless.skip=true", "test"]
    started_at = time.time()
    command = {"argv": argv, "cwd": str(ROOT), "javaHome": env["LONGO_BUILD_JAVA_HOME"],
               "freeBytesBeforeRun": free_bytes,
               "startedAt": datetime.now(timezone.utc).isoformat(), "environment": {k: env[k] for k in databases.keys() | targets.keys()},
               "postgresOwnership": "new private loopback SCRAM cluster; separate source/target databases; stopped in finally",
               "authentication": "scram-sha-256; distinct random passwords; secrets excluded from metadata",
               "scope": "INTEGRATION_TEST_ONLY", "surefireReportSuffix": report_suffix,
               "databaseCount": len(databases) + len(targets), "expectedTests": args.expected_tests}
    write_json(evidence / "command.json", command)
    before = sources()
    write_json(evidence / "source-before.json", before)
    with tarfile.open(evidence / "source-before.tar.gz", "w:gz") as archive:
        for relative in before:
            archive.add(ROOT / relative, arcname=relative, recursive=False)
    print(f"Evidence: {evidence}", flush=True)
    rc = 1
    started = False
    password_file = None
    try:
        descriptor, name = tempfile.mkstemp(prefix="cfa-pg-bootstrap-")
        password_file = Path(name)
        with os.fdopen(descriptor, "w", encoding="utf-8") as secret:
            secret.write(passwords["postgres"] + "\n")
        with (evidence / "postgres-setup.log").open("w", encoding="utf-8") as log:
            subprocess.run([binaries["initdb"], "-D", str(data), "-U", "postgres", "--auth-local=scram-sha-256",
                            "--auth-host=scram-sha-256", "--pwfile=" + str(password_file),
                            "--encoding=UTF8", "--no-locale"], env=env,
                           stdout=log, stderr=subprocess.STDOUT, check=True, timeout=60)
            password_file.unlink()
            password_file = None
            # Socket names remain short on macOS even when the evidence path is long.
            subprocess.run([binaries["pg_ctl"], "-D", str(data), "-l", str(evidence / "postgres.log"),
                            "-o", f"-h 127.0.0.1 -p {port} -k {tempfile.gettempdir()}", "-w", "start"],
                           env=env, stdout=log, stderr=subprocess.STDOUT, check=True, timeout=45)
            started = True
            role_sql = "SET password_encryption = 'scram-sha-256';\nCREATE ROLE cfa_target_owner NOLOGIN;\n"
            for role in ["cfa_source", "cfa_target_broker", "cfa_workload"]:
                # Role names are fixed and token_urlsafe does not contain SQL quotes.
                role_sql += (f"CREATE ROLE {role} LOGIN NOSUPERUSER NOCREATEDB NOCREATEROLE NOINHERIT "
                             f"NOREPLICATION NOBYPASSRLS PASSWORD '{passwords[role]}';\n")
            subprocess.run([binaries["psql"], "-X", "-q", "-v", "ON_ERROR_STOP=1", "-h", "127.0.0.1",
                            "-p", str(port), "-U", "postgres", "-d", "postgres"],
                           input=role_sql.encode(), env=env, stdout=log, stderr=subprocess.STDOUT,
                           check=True, timeout=20)
            for suffix in databases.values():
                owner = "cfa_source" if suffix in DATABASES.values() else "postgres"
                subprocess.run([binaries["createdb"], "-h", "127.0.0.1", "-p", str(port), "-U", "postgres",
                                "-O", owner, "cfa_v2_" + suffix], env=env, stdout=log, stderr=subprocess.STDOUT,
                               check=True, timeout=20)
            for suffix in targets.values():
                subprocess.run([binaries["createdb"], "-h", "127.0.0.1", "-p", str(port), "-U", "postgres",
                                "cfa_v2_" + suffix], env=env, stdout=log, stderr=subprocess.STDOUT,
                               check=True, timeout=20)
        versions = {}
        for name, command_line in [("java", [str(Path(env["LONGO_BUILD_JAVA_HOME"]) / "bin/java"), "-version"]),
                                   ("postgres", [binaries["pg_ctl"], "--version"])]:
            value = subprocess.run(command_line, env=env, capture_output=True, text=True, timeout=15, check=True)
            versions[name] = value.stdout + value.stderr
        write_json(evidence / "versions.json", versions)
        with (evidence / "build.log").open("w", encoding="utf-8") as log:
            process = subprocess.Popen(argv, cwd=ROOT, env=env, stdout=log, stderr=subprocess.STDOUT,
                                       start_new_session=(os.name == "posix"))
            try:
                rc = process.wait(timeout=args.timeout)
            except BaseException:
                if os.name == "posix":
                    os.killpg(process.pid, signal.SIGKILL)
                else:
                    process.kill()
                process.wait(timeout=15)
                raise
    except (OSError, ValueError, subprocess.SubprocessError) as failure:
        command["executionError"] = str(failure)
        rc = 1
    finally:
        if password_file is not None:
            password_file.unlink(missing_ok=True)
        if started or (data / "postmaster.pid").exists():
            stop = subprocess.run([binaries["pg_ctl"], "-D", str(data), "-m", "fast", "-w", "stop"],
                                  env=env, capture_output=True, text=True, timeout=45)
            (evidence / "postgres-stop.log").write_text(stop.stdout + stop.stderr, encoding="utf-8")
            command["postgresStopExitCode"] = stop.returncode
            if stop.returncode != 0:
                rc = rc or 1
            else:
                # The private database is an ephemeral test resource, not archived evidence.
                # Never delete it if PostgreSQL failed to stop.
                try:
                    shutil.rmtree(data)
                    command["postgresDataRemoved"] = True
                except OSError:
                    rc = rc or 1
                    command["postgresDataRemoved"] = False
        after = sources()
        write_json(evidence / "source-after.json", after)
        changed = sorted(k for k in before.keys() | after.keys() if before.get(k) != after.get(k))
        command["sourceChanged"] = changed
        report_dir = evidence / "reports"
        report_dir.mkdir()
        suites, classpath = [], set()
        # Collect every selected reactor module using this invocation's unique suffix.
        # The source manifest bounds discovery; no unrelated workspace is traversed.
        for pom in sorted(path for path in before if Path(path).name == "pom.xml"):
            module = Path(pom).parent
            for report in sorted((ROOT / module / "target/surefire-reports").glob("TEST-*-" + report_suffix + ".xml")):
                if report.stat().st_mtime < started_at:
                    continue
                destination = report_dir / module
                destination.mkdir(parents=True, exist_ok=True)
                shutil.copy2(report, destination / report.name)
                suite = ET.parse(report).getroot()
                suites.append({**suite.attrib, "module": str(module),
                               "cases": [case.attrib for case in suite.findall("testcase")]})
                for prop in suite.findall("properties/property"):
                    if prop.get("name") in {"java.class.path", "surefire.test.class.path"}:
                        classpath.update(prop.get("value", "").split(os.pathsep))
                text_report = report.with_name(report.name[5:-4] + ".txt")
                if text_report.exists():
                    shutil.copy2(text_report, destination / text_report.name)
        runtime = {}
        for entry in sorted(classpath):
            path = Path(entry)
            if not entry or path.resolve() == ROOT:
                # Surefire can retain a trailing separator, which denotes cwd. Record that fact;
                # do not recursively fingerprint the checkout, caches or unrelated user files.
                runtime[entry] = {"workingDirectory": str(ROOT), "wholeDirectoryFingerprinted": False,
                                  "sourceManifest": "source-after.json"}
                continue
            if path.is_file():
                runtime[entry] = {"sha256": fingerprint(path), "bytes": path.stat().st_size}
            elif path.is_dir():
                files = {str(p.relative_to(path)): fingerprint(p) for p in sorted(path.rglob("*"))
                         if p.is_file() and not p.is_symlink()}
                runtime[entry] = {"treeSha256": hashlib.sha256(json.dumps(files, sort_keys=True).encode()).hexdigest(),
                                  "fileCount": len(files)}
            else:
                runtime[entry] = {"missing": True}
        write_json(evidence / "runtime-after.json", runtime)
        write_json(evidence / "test-summary.json", suites)
        # Evidence can be shared; private fixture credentials must not escape into
        # build/JUnit/consumer logs. The retained database itself is never archived.
        secret_leaks = []
        secret_bytes = [value.encode() for value in passwords.values()]
        for path in evidence.rglob("*"):
            if (path.is_file() and not path.is_symlink() and not path.is_relative_to(data)
                    and path.suffix in {".log", ".txt", ".xml", ".json", ".properties"}):
                content = path.read_bytes()
                if any(value in content for value in secret_bytes):
                    secret_leaks.append(str(path.relative_to(evidence)))
        totals = {key: sum(int(s.get(key, 0)) for s in suites) for key in ["tests", "failures", "errors", "skipped"]}
        valid = not changed and not secret_leaks and totals["tests"] == args.expected_tests and all(totals[k] == 0 for k in ["failures", "errors", "skipped"])
        command.update(exitCode=rc, validationPassed=(rc == 0 and valid),
                       finishedAt=datetime.now(timezone.utc).isoformat(), totals=totals,
                       secretLeakPaths=sorted(secret_leaks))
        write_json(evidence / "command.json", command)
        print(json.dumps({"evidence": str(evidence), "validationPassed": command["validationPassed"],
                          "sourceChanged": changed, **totals}), flush=True)
    return 0 if command["validationPassed"] else (rc or 1)


if __name__ == "__main__":
    sys.exit(main())
