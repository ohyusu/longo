#!/usr/bin/env python3
"""Consume public continuous child Sessions through direct and Local HTTP access.

The provider is the real DeepSeek adapter talking to a deterministic SSE peer.
No online-model, Managed, family-budget, or cross-JVM qualification is implied.
"""
from __future__ import annotations
import argparse
import hashlib
import json
import os
from pathlib import Path
import secrets
import shutil
import threading
import time

from verify_managed_application import Provider, clean_environment, invoke, sha, tool_result_payload
from verify_managed_package import canonical, require, write_json

MAIN = "example.children.ChildSessionMain"
PARENT_SYSTEM = "Coordinate the approved researcher through child_submit and child_collect. Cite the exact child result."
CHILD_SYSTEM = "Research the fixed records with read_record. Preserve your own committed Session history."
CHILD_ANSWERS = {
    "goal-1": "CHILD_VERIFIED goal-1 record=alpha amount=17",
    "goal-2": "CHILD_VERIFIED goal-2 record=beta amount=23 prior=goal-1:17",
}
PARENT_ANSWERS = {
    "normal-1": "PARENT_VERIFIED normal-1 child=goal-1:17",
    "normal-2": "PARENT_VERIFIED normal-2 child=goal-2:23 history=goal-1:17",
    "premature": "PARENT_PROVISIONAL_WITHOUT_CHILD",
    "after-settlement": "PARENT_AFTER_FAILED_WORK_SETTLED",
}


def command_ref(value):
    require(isinstance(value, dict) and set(value) == {"scope", "commandId"}
            and all(isinstance(v, str) and 0 < len(v) <= 512 for v in value.values()), "EXACT_COMMAND_REF")
    return value


def strings(value):
    if isinstance(value, str):
        yield value
    elif isinstance(value, dict):
        for item in value.values():
            yield from strings(item)
    elif isinstance(value, list):
        for item in value:
            yield from strings(item)


class ChildProvider(Provider):
    """No product state is fabricated: every answer follows an observed real request."""
    def __init__(self, evidence, credential, control):
        self.control = control
        self.attempts = 0
        self.seen = {}
        self.works = {}
        self.deliveries = {}
        self.target_bytes = None
        self.child2_release = threading.Event()
        super().__init__(evidence, credential)

    def target(self):
        raw = (self.control / "target.json").read_bytes()
        require(len(raw) <= 65536, "HOST_TARGET_BOUND")
        if self.target_bytes is None:
            self.target_bytes = raw
        require(raw == self.target_bytes, "HOST_TARGET_CHANGED")
        target = json.loads(raw)["target"]
        require(set(target) == {"targetId", "bindingRef"} and target["targetId"] == "researcher"
                and isinstance(target["bindingRef"], str) and len(target["bindingRef"]) <= 256,
                "EXACT_HOST_TARGET_REQUIRED")
        return target

    def respond(self, raw):
        with self.lock:
            ordinal = self.attempts
            self.attempts += 1
        require(len(raw) <= 1048576, "PROVIDER_REQUEST_BOUND")
        (self.evidence / ("provider-attempt-%03d.json" % ordinal)).write_bytes(raw)
        request = json.loads(raw)
        role = {"child-parent-fixture": "parent", "child-researcher-fixture": "child"}.get(request.get("model"))
        require(role is not None and request.get("stream") is True
                and request.get("thinking") == {"type": "disabled"} and request.get("max_tokens") == 2048,
                "REAL_FIXED_STREAMING_ADAPTER_REQUIRED")
        messages = request.get("messages", [])
        require([m["content"] for m in messages if m.get("role") == "system"] ==
                [PARENT_SYSTEM if role == "parent" else CHILD_SYSTEM], "AGENT_SYSTEM_AUTHORITY_CHANGED")
        names = sorted(t["function"]["name"] for t in request.get("tools", []))
        require(names == (["child_collect", "child_submit"] if role == "parent" else ["read_record"]),
                "PARENT_CHILD_CAPABILITY_BOUNDARY")
        prefix = "PARENT_CASE " if role == "parent" else "CHILD_CASE "
        positions = [(i, m["content"][len(prefix):]) for i, m in enumerate(messages)
                     if m.get("role") == "user" and isinstance(m.get("content"), str) and m["content"].startswith(prefix)]
        require(positions, "ORIGINAL_ROLE_INPUT_REQUIRED")
        position, case = positions[-1]
        require(case in (set(PARENT_ANSWERS) if role == "parent" else set(CHILD_ANSWERS) | {"borrowed-owner"}),
                "UNPLANNED_PROVIDER_WORK")
        with self.lock:
            step = self.seen.get((role, case), 0)
            limit = 3 if role == "parent" and case.startswith("normal-") else 2 if role == "child" and case in CHILD_ANSWERS else 1
            require(step < limit, "UNEXPECTED_PROVIDER_CONTINUATION_OR_RETRY")
            self.seen[role, case] = step + 1
            self.requests.append({"role": role, "case": case, "step": step,
                                  "requestSha256": hashlib.sha256(raw).hexdigest(), "attempt": ordinal})
        outputs = [m for m in messages[position + 1:] if m.get("role") == "tool"]
        require(len(outputs) == step, "ORIGINAL_CURRENT_TURN_TOOL_RESULT_COUNT")
        if role == "child":
            delta, finish = self.child(case, step, messages, position, outputs)
        else:
            delta, finish = self.parent(case, step, messages, position, outputs)
        chunk = {"id": role + "-" + case + "-" + str(step), "model": request["model"],
                 "choices": [{"index": 0, "delta": delta, "finish_reason": finish}]}
        return b"data: " + canonical(chunk) + b"\n\ndata: [DONE]\n\n"

    @staticmethod
    def tool(name, call_id, arguments):
        return {"tool_calls": [{"index": 0, "id": call_id, "type": "function",
                                "function": {"name": name, "arguments": canonical(arguments).decode()}}]}, "tool_calls"

    def child(self, goal, step, messages, position, outputs):
        require(not any(m.get("role") == "user" and str(m.get("content", "")).startswith("PARENT_CASE ") for m in messages),
                "CHILD_RECEIVED_PARENT_TRANSCRIPT_WITHOUT_DECLARATION")
        if goal == "borrowed-owner":
            return {"content": "BORROWED_CHILD_OWNER_REMAINS_OPEN"}, "stop"
        if goal == "goal-2":
            prior = messages[:position]
            require(any(m.get("role") == "user" and m.get("content") == "CHILD_CASE goal-1" for m in prior),
                    "SAME_CHILD_ORIGINAL_INPUT_HISTORY_MISSING")
            require(any(m.get("role") == "assistant" and m.get("content") == CHILD_ANSWERS["goal-1"] for m in prior),
                    "SAME_CHILD_ORIGINAL_FINAL_HISTORY_MISSING")
            prior_tools = [m for m in prior if m.get("role") == "tool" and m.get("tool_call_id") == "read-goal-1"]
            require(len(prior_tools) == 1 and json.loads(tool_result_payload(prior_tools[0]["content"], "read_record", "ACCEPTED")) == {"sourceId": "alpha", "amount": 17},
                    "SAME_CHILD_ORIGINAL_TOOL_HISTORY_MISSING")
            if step == 0:
                write_json(self.control / "child2-entered.json", {"originalHistoryObserved": True})
                deadline = time.monotonic() + 30
                while not (self.control / "child2-release").exists() and not self.child2_release.is_set():
                    require(time.monotonic() < deadline, "ORIGINAL_CHILD2_NOT_RELEASED")
                    self.child2_release.wait(.02)
                require((self.control / "child2-release").exists(), "CLEANUP_IS_NOT_SUCCESSFUL_CHILD_RELEASE")
        if step == 0:
            return self.tool("read_record", "read-" + goal, {"goal": goal})
        require(outputs[0].get("tool_call_id") == "read-" + goal, "ORIGINAL_CHILD_TOOL_CALL_ID")
        expected = {"sourceId": "alpha", "amount": 17} if goal == "goal-1" else {"sourceId": "beta", "amount": 23}
        require(json.loads(tool_result_payload(outputs[0]["content"], "read_record", "ACCEPTED")) == expected, "ACTUAL_CHILD_READ_BYTES_REQUIRED")
        return {"content": CHILD_ANSWERS[goal]}, "stop"

    def parent(self, case, step, messages, position, outputs):
        if case == "after-settlement":
            require((self.control / "settlement-started").exists(), "NEXT_PARENT_TURN_ESCAPED_BARRIER")
            deadline = time.monotonic() + 20
            while not (self.control / "failed-work-settled").exists():
                require(time.monotonic() < deadline, "SETTLEMENT_DID_NOT_CONFIRM")
                time.sleep(.02)
        if not case.startswith("normal-"):
            return {"content": PARENT_ANSWERS[case]}, "stop"
        number = case[-1]
        goal = "goal-" + number
        if number == "2":
            require(any(m.get("role") == "assistant" and m.get("content") == PARENT_ANSWERS["normal-1"] for m in messages[:position]),
                    "ORIGINAL_PARENT_HISTORY_MISSING")
        if step == 0:
            destination = ({"kind": "NEW_SESSION", "target": self.target()} if number == "1" else
                           {"kind": "FOLLOW_UP", "linkCommand": self.works["normal-1"]["linkCommand"], "expectedGoalRevision": "1"})
            return self.tool("child_submit", "submit-" + case, {"destination": destination, "input": "CHILD_CASE " + goal})
        require(outputs[0].get("tool_call_id") == "submit-" + case, "ORIGINAL_PARENT_SUBMIT_CALL_ID")
        work = json.loads(tool_result_payload(outputs[0]["content"], "child_submit", "NOT_APPLICABLE"))
        require(work.get("schema") == "cfa.child-work/1" and work.get("goalRevision") == number, "EXACT_CHILD_WORK_RESULT")
        command_ref(work.get("workCommand")); command_ref(work.get("linkCommand"))
        if number == "1":
            require(work["workCommand"] == work["linkCommand"], "FIRST_COMMAND_IS_LINK")
        else:
            require(work["linkCommand"] == self.works["normal-1"]["linkCommand"]
                    and work["workCommand"] != self.works["normal-1"]["workCommand"], "FOLLOWUP_MUST_REUSE_LINK_NOT_WORK")
        if step == 1:
            self.works[case] = work
            write_json(self.control / (case + "-work.json"), work)
            return self.tool("child_collect", "collect-" + case, {"workCommand": work["workCommand"], "goalRevision": number})
        require(outputs[1].get("tool_call_id") == "collect-" + case, "ORIGINAL_PARENT_COLLECT_CALL_ID")
        delivery = json.loads(tool_result_payload(outputs[1]["content"], "child_collect", "NOT_APPLICABLE"))
        require(delivery.get("schema") == "cfa.child-delivery/1" and delivery.get("workCommand") == work["workCommand"]
                and delivery.get("goalRevision") == number and isinstance(delivery.get("deliveryRef"), str),
                "EXACT_CURRENT_CHILD_SOURCE_REQUIRED")
        require(CHILD_ANSWERS[goal] in delivery.get("outputText", "").splitlines(), "ACTUAL_MODEL_REQUEST_OMITTED_CHILD_BODY")
        source = delivery.get("source", {}).get("turn", {})
        require(source.get("turnRef", {}).get("turnId") and source.get("binding", {}).get("executionRef"), "ORIGINAL_CHILD_TURN_RUN_REQUIRED")
        if number == "2":
            old = self.deliveries["normal-1"]
            require(delivery["deliveryRef"] != old["deliveryRef"] and source["turnRef"] != old["source"]["turn"]["turnRef"]
                    and source["turnRef"]["sessionRef"] == old["source"]["turn"]["turnRef"]["sessionRef"], "NEW_GOAL_MUST_NOT_USE_OLD_SOURCE")
        self.deliveries[case] = delivery
        write_json(self.control / (case + "-delivery.json"), delivery)
        return {"content": PARENT_ANSWERS[case]}, "stop"

    def close(self):
        self.child2_release.set()
        super().close()


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--output", type=Path, required=True)
    parser.add_argument("--maven", default="mvn")
    parser.add_argument("--maven-repository", type=Path)
    parser.add_argument("--java", default="java")
    args = parser.parse_args()
    root = Path(__file__).resolve().parent.parent
    output = args.output.resolve()
    require(not output.is_relative_to(root), "EXTERNAL_NEW_OUTPUT_REQUIRED")
    output.mkdir(parents=True, exist_ok=False); output.chmod(0o700)
    source = output / "consumer-source"
    shutil.copytree(root / "examples/child-session-standalone", source, ignore=shutil.ignore_patterns("target"))
    evidence = output / "evidence"; evidence.mkdir()
    runtime = output / "runtime"; runtime.mkdir()
    env = clean_environment()
    options = ["-B", "-ntp", "-Dstyle.color=never"]
    if args.maven_repository:
        options.append("-Dmaven.repo.local=" + str(args.maven_repository.resolve(strict=True)))
    invoke([args.maven, *options, "package", "dependency:copy-dependencies", "-DincludeScope=runtime",
            "-Dmdep.prependGroupId=true", "-DoutputDirectory=" + str(runtime)], source, env, evidence, "build", timeout=300)
    app = runtime / "io.github.ohyusu.longo.examples.child-session-application-1.0.0.jar"
    shutil.copyfile(source / "target/child-session-application-1.0.0.jar", app)
    jars = sorted(runtime.glob("*.jar"))
    require(jars and not any(any(word in p.name for word in ("testkit", "conformance", "junit", "durable", "postgresql", "longo-service", "longo-product", "longo-mcp")) for p in jars),
            "FORBIDDEN_CHILD_CONSUMER_DEPENDENCY")
    fingerprints = {str(p): sha(p) for p in jars}
    write_json(evidence / "runtime-before.json", fingerprints)
    command = [args.java, "-Xmx192m", "-cp", os.pathsep.join(map(str, jars)), MAIN]
    exercise(command, output, env, fingerprints)


def exercise(command, output, environment, fingerprints, scope="CHILD_SESSION_PUBLIC_CONSUMPTION", drivers=("direct", "http")):
    require(drivers and len(set(drivers)) == len(drivers) and all(d in {"direct", "http"} for d in drivers), "EXACT_DRIVER_SET")
    credential = secrets.token_urlsafe(32)
    secret = output / "model-secret.txt"
    descriptor = os.open(secret, os.O_WRONLY | os.O_CREAT | os.O_EXCL, 0o600)
    with os.fdopen(descriptor, "w") as stream:
        stream.write(credential)
    passed = False
    report = {"scope": scope, "passed": False, "provider": "REAL_DEEPSEEK_ADAPTER_WITH_CONTROLLED_SSE",
              "liveModelQuality": "NOT_MEASURED", "managedOrFamilyBudgetQualification": "NOT_GRANTED"}
    modes = []
    try:
        for mode in drivers:
            directory = output / mode; directory.mkdir()
            evidence = directory / "evidence"; evidence.mkdir()
            control = directory / "control"; control.mkdir()
            provider = ChildProvider(evidence, credential, control)
            try:
                config = {"schema": "example.child-session-consumer/v1", "driver": mode,
                          "endpointUri": provider.uri, "credentialFile": str(secret), "controlDirectory": str(control)}
                config_file = directory / "consumer.json"; write_json(config_file, config)
                result_file = directory / "consumer-result.json"
                invoke([*command, str(config_file), str(result_file)], directory, environment, evidence, "consume", timeout=180)
                result = json.loads(result_file.read_text())
                require(not provider.failures and provider.attempts == len(provider.requests), "PROVIDER_PROTOCOL_ORACLE_FAILED")
                require(provider.seen.get(("parent", "normal-1")) == provider.seen.get(("parent", "normal-2")) == 3
                        and provider.seen.get(("child", "goal-1")) == provider.seen.get(("child", "goal-2")) == 2,
                        "EXACT_NORMAL_PARENT_CHILD_TRAJECTORY")
                require(result["driver"] == mode and result["actualReadTools"] == 2
                        and result["sameChildSessionTwoGoals"] and result["oldGoalDidNotSettleNewWork"], "NORMAL_IDENTITY_CAUSALITY_REQUIRED")
                require(result["lateCreateReplyDidNotLaunchChild"] and result["failedParentNotReopened"]
                        and result["borrowedChildOwnerRemainsOpen"] and result["currentParentAuthorizationChecked"]
                        and result["unregisteredTargetRejected"], "FAILED_PARENT_SETTLEMENT_BOUNDARY")
                require(len(provider.requests) == 13 and provider.seen.get(("parent", "premature")) == 1
                        and provider.seen.get(("parent", "after-settlement")) == 1
                        and provider.seen.get(("child", "borrowed-owner")) == 1, "EXACT_FULL_TRAJECTORY")
                observed = result["turns"]
                require(len(observed) == 5 and len({t["runId"] for t in observed}) == 5, "PARENT_AND_BORROWED_RUN_IDENTITY")
                for case, expected in (("normal-1", PARENT_ANSWERS["normal-1"]), ("normal-2", PARENT_ANSWERS["normal-2"]),
                                       ("after-settlement", PARENT_ANSWERS["after-settlement"])):
                    require(sum(expected in t["outputs"] and t["termination"] == "COMPLETED" for t in observed) == 1,
                            "ORIGINAL_PUBLIC_FINAL_TEXT_MISMATCH:" + case)
                for number in (1, 2):
                    public = json.loads((evidence / ("work%d-adopted.json" % number)).read_text())
                    sent = provider.deliveries["normal-" + str(number)]
                    require(all(sent[key] == value for key, value in public["delivery"].items()),
                            "MODEL_RECEIVED_DIFFERENT_CHILD_SOURCE_MATERIAL")
                    adoption = public["adoption"]
                    require(any(step["role"] == "parent" and step["runId"] == adoption["runId"]
                                and step["stepDigest"] == adoption["stepRef"] for step in result["steps"]),
                            "ADOPTION_NOT_BOUND_TO_ACTUAL_PARENT_STEP")
                modes.append({"driver": mode, "providerRequests": len(provider.requests), "resultSha256": sha(result_file)})
            finally:
                provider.close()
                write_json(evidence / "provider-oracle.json", {"requests": provider.requests, "attempts": provider.attempts,
                           "failures": provider.failures, "works": provider.works, "deliveries": provider.deliveries,
                           "stopped": not provider.thread.is_alive()})
                require(not provider.failures and not provider.thread.is_alive(), "PROVIDER_CLEANUP_ORACLE_FAILED")
        passed = True
    finally:
        unchanged = all(Path(path).is_file() and sha(Path(path)) == digest for path, digest in fingerprints.items())
        leak = any(credential.encode() in p.read_bytes() for p in output.rglob("*") if p.is_file()
                   and p != secret and ("evidence" in p.parts or p.name.endswith("result.json")))
        report.update(passed=passed and unchanged and not leak, runtimeUnchanged=unchanged,
                      secretLeakInEvidence=leak, modes=modes, completeDriverMatrix=set(drivers) == {"direct", "http"})
        write_json(output / "result.json", report)
        require(unchanged and not leak, "INPUT_OR_SECRET_INTEGRITY_FAILED")


if __name__ == "__main__":
    main()
