#!/usr/bin/env python3
"""Owned-process boundary regressions. All child handles and clocks are controlled."""
from __future__ import annotations

from contextlib import contextmanager
import importlib.util
import json
from pathlib import Path
import subprocess
import tempfile
import unittest
from unittest.mock import patch

SPEC = importlib.util.spec_from_file_location(
    "context_operation_run_scenario", Path(__file__).with_name("run_scenario.py"))
DRIVER = importlib.util.module_from_spec(SPEC)
SPEC.loader.exec_module(DRIVER)


class Clock:
    def __init__(self, values):
        self.values = iter(values)
        self.last = 0

    def __call__(self):
        self.last = next(self.values, self.last)
        return self.last


class Child:
    def __init__(self, label, events, code=None, polls=(), waits=()):
        self.label, self.events, self.returncode = label, events, code
        self.polls, self.waits = list(polls), list(waits)
        self.timeouts = []
        self.terminated = self.killed = 0

    def poll(self):
        self.events.append((self.label, "poll"))
        if self.polls:
            result = self.polls.pop(0)
            if isinstance(result, BaseException):
                raise result
            self.returncode = result
        return self.returncode

    def terminate(self):
        self.events.append((self.label, "terminate"))
        self.terminated += 1

    def kill(self):
        self.events.append((self.label, "kill"))
        self.killed += 1

    def wait(self, timeout):
        if timeout <= 0:
            raise AssertionError("cleanup must retain a positive bounded wait")
        self.timeouts.append(timeout)
        self.events.append((self.label, "wait"))
        result = self.waits.pop(0)
        if isinstance(result, BaseException):
            raise result
        self.returncode = result
        return result


class ScenarioBoundaryTest(unittest.TestCase):
    @contextmanager
    def invocation(self, consumer, clock, hash_results=None):
        with tempfile.TemporaryDirectory() as temporary:
            root = Path(temporary).resolve()
            java = root / "java"
            java.write_text("controlled executable placeholder")
            java.chmod(0o700)
            jar = root / "consumer.jar"
            jar.write_bytes(b"controlled JAR placeholder")
            classpath = root / "classpath.txt"
            classpath.write_text(str(jar))
            output = root / "evidence"
            peer = Child("peer", consumer.events, code=0)

            def launch(command, **kwargs):
                if command[1] == str(DRIVER.BASE / "controlled_provider.py"):
                    evidence = output / "peer/evidence"
                    evidence.mkdir(parents=True)
                    (output / "peer/ready.json").write_text(json.dumps({
                        "endpointUri": "http://127.0.0.1:1",
                        "credentialFile": "controlled",
                        "controlDirectory": "controlled"}))
                    count = sum(DRIVER.TRACES["normal"].values())
                    (evidence / "provider-oracle.json").write_text(json.dumps({
                        "attempts": list(range(count)), "returned": list(range(count)),
                        "failures": [], "stopped": True, "seen": DRIVER.TRACES["normal"]}))
                    return peer
                self.assertEqual(command[0], str(java))
                self.assertEqual(command[-3], "example.contextoperation.ContextHostMain")
                return consumer

            arguments = ["run_scenario.py", "--java", str(java),
                         "--classpath-file", str(classpath), "--output", str(output),
                         "--driver", "direct", "--scenario", "normal"]
            with patch.object(DRIVER.sys, "argv", arguments), \
                    patch.object(DRIVER.subprocess, "Popen", side_effect=launch) as popen, \
                    patch.object(DRIVER.time, "monotonic", side_effect=clock), \
                    patch.object(DRIVER, "hashes", side_effect=hash_results or [{}, {}]):
                yield output
                self.assertEqual(popen.call_count, 2)

    def test_exit_zero_first_observed_after_deadline_stays_failed(self):
        child = Child("consumer", [], code=0)
        with self.invocation(child, Clock([0, 0, 0, 101])) as output:
            with self.assertRaisesRegex(RuntimeError, "CONSUMER_100_SECOND_BOUND"):
                DRIVER.main()
            result = json.loads((output / "verification-result.json").read_text())
            self.assertTrue(result["consumerTimedOut"])
            self.assertEqual(result["consumerExitCode"], 0)
            self.assertTrue(result["cleanupCompleted"])
            self.assertTrue(result["exactPeerTrace"])
            self.assertFalse(DRIVER.scenario_passed(result, "normal"))
            self.assertTrue((output / "commands.json").is_file())

    def test_repeated_interrupts_still_force_reap_and_clean_other_children(self):
        events = []
        first, second = KeyboardInterrupt("grace"), KeyboardInterrupt("force")
        child = Child("consumer", events, waits=[first, second, 0])
        proxy, peer = Child("proxy", events, code=0), Child("peer", events, code=0)
        outcome = {}
        clock = Clock([0, 0, 0, 8, 8, 8, 9, 9])
        with patch.object(DRIVER.time, "monotonic", side_effect=clock):
            failures = DRIVER.stop_all(
                (("consumer", child), ("proxy", proxy), ("peer", peer)), outcome)
        self.assertEqual(failures, [first, second])
        self.assertEqual((child.terminated, child.killed), (1, 1))
        self.assertEqual(child.timeouts, [8, 5, 4])
        self.assertTrue(outcome["consumerReaped"])
        self.assertTrue(outcome["cleanupCompleted"])
        self.assertTrue(outcome["forcedConsumerKill"])
        self.assertEqual(events[-1], ("peer", "poll"))
        self.assertFalse(DRIVER.scenario_passed(outcome, "normal"))

    def test_wait_failure_and_unreaped_child_do_not_skip_other_cleanup(self):
        events = []
        first = OSError("owned wait failed")
        child = Child("consumer", events, waits=[
            first, subprocess.TimeoutExpired("controlled", 13)])
        proxy, peer = Child("proxy", events, code=0), Child("peer", events, code=0)
        outcome = {}
        with patch.object(DRIVER.time, "monotonic", return_value=0):
            failures = DRIVER.stop_all(
                (("consumer", child), ("proxy", proxy), ("peer", peer)), outcome)
        self.assertIs(failures[0], first)
        self.assertEqual(child.killed, 1)
        self.assertTrue(all(0 < timeout <= 13 for timeout in child.timeouts))
        self.assertTrue(outcome["consumerCleanupTimeout"])
        self.assertFalse(outcome["cleanupCompleted"])
        self.assertTrue(outcome["proxyReaped"])
        self.assertTrue(outcome["peerReaped"])

    def test_original_interrupt_is_raised_after_cleanup_and_evidence(self):
        original = KeyboardInterrupt("original")
        child = Child("consumer", [], code=0, polls=[original, 0])
        with self.invocation(child, Clock([0, 0, 0])) as output:
            with self.assertRaises(KeyboardInterrupt) as caught:
                DRIVER.main()
            self.assertIs(caught.exception, original)
            result = json.loads((output / "verification-result.json").read_text())
            self.assertEqual(result["failureType"], "KeyboardInterrupt")
            self.assertTrue(result["cleanupCompleted"])
            self.assertTrue((output / "commands.json").is_file())

    def test_cleanup_interrupt_retains_original_failure_as_cause(self):
        interrupted = KeyboardInterrupt("during cleanup")
        child = Child("consumer", [], code=0, polls=[0, interrupted, 0])
        with self.invocation(child, Clock([0, 0, 0, 101])) as output:
            with self.assertRaises(KeyboardInterrupt) as caught:
                DRIVER.main()
            self.assertIs(caught.exception, interrupted)
            self.assertEqual(str(caught.exception.__cause__), "CONSUMER_100_SECOND_BOUND")
            result = json.loads((output / "verification-result.json").read_text())
            self.assertTrue(result["consumerTimedOut"])
            self.assertTrue(result["peerReaped"])
            self.assertEqual(result["cleanupFailures"][0]["type"], "KeyboardInterrupt")

    def test_evidence_failure_does_not_replace_original_interrupt(self):
        original = KeyboardInterrupt("original")
        child = Child("consumer", [], code=0, polls=[original, 0])
        with self.invocation(child, Clock([0, 0, 0]), [{}, OSError("hash evidence")]) as output:
            with self.assertRaises(KeyboardInterrupt) as caught:
                DRIVER.main()
            self.assertIs(caught.exception, original)
            result = json.loads((output / "verification-result.json").read_text())
            self.assertEqual(result["failureType"], "KeyboardInterrupt")
            self.assertEqual(result["evidenceFailureType"], "OSError")
            self.assertFalse(DRIVER.scenario_passed(result, "normal"))

    def test_success_gate_rejects_each_latched_failure(self):
        passed = {"executionCompleted": True, "cleanupCompleted": True,
                  "consumerExitCode": 0, "peerExitCode": 0, "inputsStable": True,
                  "ownedPeerStopped": True, "exactPeerTrace": True, "peerFailures": []}
        self.assertTrue(DRIVER.scenario_passed(passed, "normal"))
        for marker, value in (("consumerTimedOut", True), ("failureType", "RuntimeError"),
                              ("cleanupFailures", [{"type": "KeyboardInterrupt"}]),
                              ("evidenceFailureType", "OSError"),
                              ("cleanupCompleted", False), ("forcedConsumerKill", True)):
            with self.subTest(marker=marker):
                self.assertFalse(DRIVER.scenario_passed({**passed, marker: value}, "normal"))


if __name__ == "__main__":
    unittest.main()
