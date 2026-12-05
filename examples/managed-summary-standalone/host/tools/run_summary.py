#!/usr/bin/env python3
"""Run one independent Host/peer/client scenario against an explicitly owned existing PG database.

Does not start or stop PostgreSQL, change credentials, retry admission, or build artifacts.
All Java classpath entries must be supplied installed product/application JARs; no repository/test class directories.
The caller owns database provisioning and the installed product/application packaging preceding this command.
"""
import argparse
import hashlib
import json
import os
from pathlib import Path
import re
import signal
import subprocess
import sys
import time
import xml.etree.ElementTree as ET

HERE = Path(__file__).resolve().parent
HOST = "example.managedsummary.ManagedSummaryHost"
CLIENT = "example.managedsummary.ManagedSummaryClient"


def encoded(value):
    return (json.dumps(value, ensure_ascii=False, sort_keys=True, indent=2) + "\n").encode()


def write_new(path, value):
    with path.open("xb") as output:
        output.write(value if isinstance(value, bytes) else encoded(value))


def sha(path):
    return hashlib.sha256(path.read_bytes()).hexdigest()


def classpath(file):
    entries = Path(file).read_text().strip().split(os.pathsep)
    if not entries or any(not x or "*" in x for x in entries):
        raise ValueError("EXPLICIT_JAR_CLASSPATH_REQUIRED")
    paths = [Path(x).resolve(strict=True) for x in entries]
    if len(set(paths)) != len(paths):
        raise ValueError("DUPLICATE_CLASSPATH_ENTRY")
    for path in paths:
        if os.pathsep in str(path):
            raise ValueError('LITERAL_JAR_CLASSPATH_REQUIRED')
        if not path.is_file() or path.suffix != ".jar" or any(word in path.name.lower() for word in ("testkit", "junit", "assertj", "conformance", "-tests", "candidate", "overlay")):
            raise ValueError("PRODUCT_JARS_ONLY")
    return os.pathsep.join(map(str, paths)), paths


def provider_snapshot(controls):
    entries = controls / "provider-entries"
    if not entries.is_dir():
        raise ValueError("ACTUAL_PROVIDER_ENTRIES_REQUIRED")
    return encoded({p.name: sha(p) for p in sorted(entries.glob("*.json"))})


def stop_owned_process(process, grace_seconds):
    """Bound only this owned direct child; interruption never renews its deadlines."""
    grace_end = time.monotonic() + grace_seconds
    final_end = grace_end + 10
    item = {'pid': process.pid, 'wasRunning': None, 'forced': False,
            'processExited': False, 'exitCode': None, 'stopFailures': []}
    interrupted = None
    def failed(stage, failure):
        nonlocal interrupted
        item['stopFailures'].append({'stage': stage, 'type': type(failure).__name__})
        if interrupted is None and isinstance(failure, (KeyboardInterrupt, SystemExit)):
            interrupted = failure
    def wait_until(deadline):
        while time.monotonic() < deadline:
            try:
                if process.poll() is not None:
                    return True
                remaining = deadline - time.monotonic()
                if remaining <= 0:
                    return False
                process.wait(timeout=remaining)
                return time.monotonic() < deadline and process.poll() is not None
            except subprocess.TimeoutExpired:
                return False
            except (KeyboardInterrupt, SystemExit) as failure:
                failed('wait', failure)
            except BaseException as failure:
                failed('wait', failure)
                return False
        return False
    try:
        item['wasRunning'] = process.poll() is None
    except BaseException as failure:
        failed('poll', failure)
    if item['wasRunning'] is not False:
        item['signal'] = 'SIGTERM'
        try:
            process.send_signal(signal.SIGTERM)
        except ProcessLookupError:
            item['signalRace'] = 'PROCESS_ALREADY_EXITED'
        except BaseException as failure:
            failed('signal', failure)
        if not wait_until(grace_end):
            item['forced'] = True
            while time.monotonic() < final_end:
                try:
                    process.kill()
                    break
                except ProcessLookupError:
                    break
                except (KeyboardInterrupt, SystemExit) as failure:
                    failed('kill', failure)
                except BaseException as failure:
                    failed('kill', failure)
                    break
            wait_until(final_end)
    try:
        item['exitCode'] = process.poll()
        item['processExited'] = item['exitCode'] is not None
    except BaseException as failure:
        failed('final-poll', failure)
    return item, interrupted


def restore_interruption(primary, interruptions):
    if isinstance(primary, (KeyboardInterrupt, SystemExit)):
        raise primary
    if interruptions:
        if primary is not None:
            raise interruptions[0] from primary
        raise interruptions[0]


def scenario_passed(result, processes, stops):
    peer = result.get('peer')
    return bool(result.get('exerciseAndRestartRecoveryPassed')
                and isinstance(peer, dict) and peer.get('passed')
                and not result.get('firstFailure') and not result.get('cleanupFailures')
                and not result.get('evidenceFailures') and result.get('hostResourcesClosed')
                and result.get('inputsStable') and result.get('workerFaultLogCount') == 0
                and result.get('allEntryCountsStableSinceExercise')
                and set(processes) == set(stops)
                and {'peer', 'host', 'host-restart'} <= set(stops)
                and all(isinstance(item, dict) and item.get('processExited')
                        and not item.get('forced') and not item.get('stopFailures')
                        for item in stops.values())
                and stops['host-restart'].get('wasRunning')
                and stops['host-restart'].get('exitCode') in (0, 143, -signal.SIGTERM)
                and stops['peer'].get('exitCode') == 0)


def run(config_file, directory):
    started = time.monotonic()
    config = json.loads(config_file.read_bytes())
    expected = {"schema", "java", "hostClasspathFile", "clientClasspathFile", "jdbcUrl", "jdbcUser", "jdbcPasswordFile"}
    if set(config) != expected or config["schema"] != "example.summary-independent-run/1":
        raise ValueError("RUN_CONFIG")
    match = re.fullmatch(r"jdbc:postgresql://127\.0\.0\.1:([0-9]{1,5})/(longo_summary_[a-z0-9][a-z0-9_]{0,31})", config["jdbcUrl"])
    if (not match or not 1024 <= int(match.group(1)) <= 65535
            or config["jdbcUser"] != match.group(2)):
        raise ValueError("EXPLICIT_DEDICATED_SUMMARY_DATABASE_REQUIRED")
    host_cp, host_jars = classpath(config["hostClasspathFile"])
    client_cp, client_jars = classpath(config["clientClasspathFile"])
    java = str(Path(config["java"]).resolve(strict=True))
    database_password = Path(config["jdbcPasswordFile"]).resolve(strict=True)
    directory.mkdir()
    controls = directory / "controls"
    controls.mkdir()
    secrets = directory / "secrets"
    secrets.mkdir(mode=0o700)
    for name in ("business-token", "model-token"):
        write_new(secrets / name, os.urandom(24).hex().encode())
        (secrets / name).chmod(0o600)
    for name in ("material-key", "inbox-key"):
        write_new(secrets / name, os.urandom(32))
        (secrets / name).chmod(0o600)
    inputs = set(host_jars + client_jars + [Path(java), config_file, HERE / "summary_model_peer.py", Path(__file__), HERE.parent / "profile-template.json"])
    before = {str(p): sha(p) for p in sorted(inputs)}
    write_new(directory / "inputs-before.json", before)
    write_new(directory / "classpath-bindings.json", {"host": [{"path": str(p), "sha256": sha(p)} for p in host_jars],
                                                     "client": [{"path": str(p), "sha256": sha(p)} for p in client_jars]})
    processes, logs, commands, stops = {}, {}, [], {}
    result = {"scope": "INSTALLED_JAR_HTTP_SUMMARY_PUBLICATION_SUFFIX_ADOPTION_HOST_RESTART", "passed": False,
              "databaseOwnedExternally": True, "phases": {}}
    primary_error = None
    interruptions = []
    stage = "prepare-peer"
    def record_command(name, argv):
        commands.append({"stage": name, "argv": argv})
        (directory / "commands.json").write_bytes(encoded(commands))
    def execute(name, argv, timeout):
        record_command(name, argv)
        with (directory / (name + ".log")).open("wb") as output:
            completed = subprocess.run(argv, stdout=output, stderr=subprocess.STDOUT, timeout=timeout)
        if completed.returncode:
            raise RuntimeError(name + "_EXIT_" + str(completed.returncode))
    def start(name, argv):
        record_command(name, argv)
        logs[name] = (directory / (name + ".log")).open("wb")
        process = subprocess.Popen(argv, stdout=logs[name], stderr=subprocess.STDOUT)
        processes[name] = process
        result[name + "Pid"] = process.pid
        return process
    def ready(name, timeout):
        deadline = time.monotonic() + timeout
        while time.monotonic() < deadline:
            for line in (directory / (name + ".log")).read_text(errors="replace").splitlines():
                if line.startswith("READY "):
                    return line[6:]
            if processes[name].poll() is not None:
                raise RuntimeError(name + "_EXIT_BEFORE_READY")
            time.sleep(0.05)
        raise RuntimeError(name + "_READY_TIMEOUT")
    def phase(name, value):
        result["phases"][name] = value
        write_new(directory / (name + "-result.json"), value)
    def stop(name):
        if name in stops:
            return stops[name]
        process = processes[name]
        stopped, interrupted = stop_owned_process(process, 30)
        stops[name] = stopped
        if interrupted is not None:
            interruptions.append(interrupted)
        if name.startswith("host"):
            marker = controls / ("host-resources-closed-" + str(process.pid) + ".json")
            stopped["resourcesClosed"] = False
            try:
                if marker.is_file():
                    original = json.loads(marker.read_bytes())
                    stopped["stopEvidence"] = original
                    stopped["resourcesClosed"] = (original.get("schema") == "example.managed-summary-stop/1"
                                                   and original.get("pid") == process.pid
                                                   and isinstance(original.get("startedAt"), str)
                                                   and isinstance(original.get("closedAt"), str))
            except BaseException as failure:
                stopped["stopEvidenceError"] = type(failure).__name__
                if isinstance(failure, (KeyboardInterrupt, SystemExit)):
                    interruptions.append(failure)
                    if interrupted is None:
                        interrupted = failure
        write_new(directory / (name + "-stop.json"), stopped)
        if interrupted is not None:
            raise interrupted
        if stopped['stopFailures']:
            raise RuntimeError(name + '_STOP_UNCONFIRMED')
        return stopped
    def require_normal_host_stop(stopped):
        if not (stopped["wasRunning"] and stopped["processExited"] and not stopped["forced"]
                and stopped["exitCode"] in (0, 143, -signal.SIGTERM) and stopped["resourcesClosed"]):
            raise RuntimeError("ORIGINAL_HOST_STOP_NOT_CONFIRMED")
    try:
        peer_config = directory / "peer-config.json"
        write_new(peer_config, {"schema": "example.summary-model-peer/1", "port": 0,
                               "credentialFile": str(secrets / "model-token"), "controlDirectory": str(controls),
                               "evidenceDirectory": str(directory / "peer-evidence")})
        start("peer", [sys.executable, str(HERE / "summary_model_peer.py"), str(peer_config)])
        endpoint = ready("peer", 10)
        write_new(directory / "definition.json", {"schema": "example.managed-summary-definition/1", "endpoint": endpoint})
        write_new(directory / "profile.json", (HERE.parent / "profile-template.json").read_bytes())
        host_config = directory / "host-config.json"
        write_new(host_config, {"schema": "example.managed-summary-host/1", "bundleDirectory": str(directory / "bundle"),
                                "definitionFile": str(directory / "definition.json"), "profileFile": str(directory / "profile.json"),
                                "controlDirectory": str(controls), "jdbcUrl": config["jdbcUrl"], "jdbcUser": config["jdbcUser"],
                                "jdbcPasswordFile": str(database_password), "businessTokenFile": str(secrets / "business-token"),
                                "modelCredentialFile": str(secrets / "model-token"), "materialKeyFile": str(secrets / "material-key"),
                                "inboxKeyFile": str(secrets / "inbox-key"), "listenPort": 0})
        install_config = directory / "install-config.json"
        write_new(install_config, {"schema": "cfa.managed-read-install/v1", "source": {
            "url": config["jdbcUrl"], "user": config["jdbcUser"], "password": {"file": str(database_password)}}})
        stage = "install"
        execute(stage, [java, "-Xmx384m", "-cp", host_cp, HOST, "install", str(install_config)], 60)
        stage = "prepare"
        execute(stage, [java, "-Xmx384m", "-cp", host_cp, HOST, "prepare", str(host_config)], 60)
        stage = "host"
        start(stage, [java, "-Xmx384m", "-cp", host_cp, HOST, "serve", str(host_config)])
        uri = ready(stage, 40)
        if not re.fullmatch(r"http://127\.0\.0\.1:[0-9]+", uri):
            raise ValueError("ACTUAL_HOST_URI")
        client_config = directory / "client-config.json"
        original_client_config = {"schema": "example.managed-context-http/1", "sessionBaseUri": uri,
                                  "credentialFile": str(secrets / "business-token"), "issuerId": "context-consumer",
                                  "subjectId": "context-owner", "policyId": "summary", "commandPrefix": "managed-summary-original",
                                  "controlDirectory": str(controls)}
        write_new(client_config, original_client_config)
        stage = "exercise"
        execute(stage, [java, "-Xmx128m", "-cp", client_cp, CLIENT, "exercise", str(client_config), str(directory / "client-evidence")], 180)
        exercise = json.loads((directory / "client-evidence/result.json").read_bytes())
        if exercise.get("passed") is not True:
            raise RuntimeError("HTTP_EXERCISE_NOT_CONFIRMED")
        probe_before = provider_snapshot(controls)
        write_new(directory / "probe-before-host-stop.json", probe_before)
        phase("http-exercise", {"passed": True, "hostPid": processes["host"].pid, "hostUri": uri,
                                "allOriginalTurnsSettled": True, "clientResult": exercise})
        originals = [host_config, directory / "definition.json", directory / "profile.json", install_config,
                     client_config, database_password] + list(secrets.iterdir())
        originals += [p for root in (directory / "bundle", directory / "client-evidence")
                      for p in root.rglob("*") if p.is_file()]
        original_hashes = {str(p): sha(p) for p in sorted(originals)}
        write_new(directory / "restart-originals-before.json", original_hashes)
        stage = "original-host-stop"
        original_stop = stop("host")
        require_normal_host_stop(original_stop)
        probe_stopped = provider_snapshot(controls)
        write_new(directory / "probe-after-host-stop.json", probe_stopped)
        if probe_before != probe_stopped:
            raise ValueError("HOST_STOP_CHANGED_ACTUAL_ENTRY_COUNTS")
        phase(stage, {"passed": True, "stop": original_stop})
        stage = "host-restart"
        start(stage, [java, "-Xmx384m", "-cp", host_cp, HOST, "serve", str(host_config)])
        restarted_uri = ready(stage, 40)
        if not re.fullmatch(r"http://127\.0\.0\.1:[0-9]+", restarted_uri):
            raise ValueError("ACTUAL_RESTARTED_HOST_URI")
        if processes[stage].pid == processes["host"].pid:
            raise ValueError("DISTINCT_RESTART_PROCESS_IDENTITY_REQUIRED")
        probe_restarted = provider_snapshot(controls)
        write_new(directory / "probe-after-host-restart.json", probe_restarted)
        if probe_before != probe_restarted:
            raise ValueError("HOST_RESTART_DISPATCHED_WORK")
        restarted_config = dict(original_client_config, sessionBaseUri=restarted_uri)
        restart_client_config = directory / "client-restart-config.json"
        write_new(restart_client_config, restarted_config)
        phase(stage, {"passed": True, "originalHostPid": processes["host"].pid, "hostPid": processes[stage].pid,
                      "hostUri": restarted_uri, "originalHostConfigSha256": original_hashes[str(host_config)],
                      "sameCommandIdentity": {key: restarted_config[key] for key in
                                              ("issuerId", "subjectId", "policyId", "commandPrefix")},
                      "repeatedInstallOrPrepare": False})
        stage = "restart-verify"
        execute(stage, [java, "-Xmx128m", "-cp", client_cp, CLIENT, "verify", str(restart_client_config), str(directory / "client-evidence"),
                        str(directory / "recovery.json")], 60)
        probe_after = provider_snapshot(controls)
        write_new(directory / "probe-after-restart-verify.json", probe_after)
        if probe_before != probe_after:
            raise ValueError("RECOVERY_CHANGED_ACTUAL_ENTRY_COUNTS")
        recovered_hashes = {str(p): sha(p) for p in sorted(originals)}
        write_new(directory / "restart-originals-after.json", recovered_hashes)
        if recovered_hashes != original_hashes:
            raise ValueError("RESTART_CHANGED_ORIGINAL_KEYS_PUBLICATION_OR_RECEIPTS")
        recovered = json.loads((directory / "recovery.json").read_bytes())
        if recovered.get("passed") is not True:
            raise RuntimeError("RESTART_QUERY_NOT_CONFIRMED")
        phase(stage, {"passed": True, "originalsUnchanged": True, "actualEntriesUnchanged": True,
                      "recovery": recovered})
        result["exerciseAndRestartRecoveryPassed"] = True
    except BaseException as failure:
        primary_error = failure
        result['firstFailure'] = {'stage': stage, 'type': type(failure).__name__, 'reason': str(failure)}
    finally:
        cleanup_failures = []
        def evidence(label, action):
            nonlocal primary_error
            try:
                return action()
            except BaseException as failure:
                result.setdefault('evidenceFailures', []).append({'stage': label, 'type': type(failure).__name__})
                if primary_error is None:
                    primary_error = failure
                if isinstance(failure, (KeyboardInterrupt, SystemExit)):
                    interruptions.append(failure)
                return None
        for name in reversed(processes):
            try:
                stop(name)
            except BaseException as failure:
                cleanup_failures.append({'process': name, 'pid': processes[name].pid, 'type': type(failure).__name__})
                if primary_error is None:
                    primary_error = failure
                if isinstance(failure, (KeyboardInterrupt, SystemExit)):
                    interruptions.append(failure)
        for name, output in logs.items():
            try:
                output.close()
            except BaseException as failure:
                cleanup_failures.append({'process': name, 'resource': 'log', 'type': type(failure).__name__})
                if primary_error is None:
                    primary_error = failure
                if isinstance(failure, (KeyboardInterrupt, SystemExit)):
                    interruptions.append(failure)
        result['cleanupFailures'] = cleanup_failures
        if cleanup_failures and 'firstFailure' not in result:
            process_stop_failed = any(failure.get('resource') != 'log' for failure in cleanup_failures)
            result['firstFailure'] = {'stage': 'cleanup', 'type':
                                     'UNCONFIRMED_PROCESS_STOP' if process_stop_failed else 'LOG_CLOSE_FAILED'}
        result['processStops'] = stops
        result['hostResourcesClosed'] = all(stops.get(name, {}).get('resourcesClosed', False)
                                            for name in ('host', 'host-restart'))
        peer = evidence('peer-result', lambda: json.loads((directory/'peer-evidence/result.json').read_bytes()))
        if peer is not None:
            result['peer'] = peer
        def final_probe():
            current = provider_snapshot(controls)
            write_new(directory/'probe-after-final-stop.json', current)
            result['allEntryCountsStableSinceExercise'] = current == (directory/'probe-before-host-stop.json').read_bytes()
        evidence('final-probe', final_probe)
        after = evidence('input-hashes', lambda: {str(p):sha(p) for p in sorted(inputs)})
        if after is not None:
            result['inputsStable'] = before == after
            evidence('inputs-after', lambda: write_new(directory/'inputs-after.json', after))
        faults = evidence('worker-logs', lambda: sum((directory/(name+'.log')).read_text(errors='replace').count('Durable turn fault:')
                          for name in ('host', 'host-restart') if (directory/(name+'.log')).exists()))
        if faults is not None:
            result['workerFaultLogCount'] = faults
        result['passed'] = scenario_passed(result, processes, stops)
        def report():
            elapsed = time.monotonic() - started
            suite=ET.Element('testsuite',name='ManagedSummaryInstalledHttp',tests='1',failures='0' if result['passed'] else '1',errors='0',skipped='0',time=f'{elapsed:.6f}')
            case=ET.SubElement(suite,'testcase',classname='example.managedsummary.ManagedSummaryInstalledHttp',name='summaryPublicationSuffixAdoptionAndSameDatabaseHostRestart',time=f'{elapsed:.6f}')
            if not result['passed']:
                failure=ET.SubElement(case,'failure',message=str(result.get('firstFailure','FINAL_ASSERTION_FAILED')))
                failure.text=json.dumps(result,ensure_ascii=False)
            ET.SubElement(case,'system-out').text='Actual single runtime trajectory. Exact result: '+str(directory/'result.json')
            ET.indent(suite)
            write_new(directory/'execution-report.xml',ET.tostring(suite,encoding='utf-8',xml_declaration=True))
        # A passing JUnit requires a written result; both artifacts and exit status remain required.
        result_written = evidence('result', lambda: (write_new(directory/'result.json', result), True)[1])
        result['passed'] = scenario_passed(result, processes, stops)
        report_written = evidence('execution-report', lambda: (report(), True)[1])
        result['passed'] = scenario_passed(result, processes, stops)
        if result_written and report_written is not True:
            # Invalidate only the result this invocation successfully created.
            evidence('result-after-report-failure', lambda: (directory/'result.json').write_bytes(encoded(result)))
            result['passed'] = scenario_passed(result, processes, stops)
    restore_interruption(primary_error, interruptions)
    return result['passed']


if __name__ == "__main__":
    parser = argparse.ArgumentParser()
    parser.add_argument("config")
    parser.add_argument("new_evidence_directory")
    args = parser.parse_args()
    passed = run(Path(args.config).resolve(strict=True), Path(args.new_evidence_directory).absolute())
    print("INSTALLED_MANAGED_SUMMARY_PASS" if passed else "INSTALLED_MANAGED_SUMMARY_FAILED")
    sys.exit(0 if passed else 1)
