#!/usr/bin/env python3
"""Consume explicit Local Memory through installed public Java and HTTP APIs.

Real DeepSeek adapter, deterministic SSE; no online quality or Managed claim.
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

MAIN = "example.memory.MemoryMain"
SYSTEM = "Use only the current, explicitly selected evidence. A user assertion is not a verified fact. Preserve independent user constraints."
P1 = "Preference: answer in concise Chinese."
P2 = "Preference: answer in detailed English."
PROJECT = "Project Atlas is planned for 2030-11-01; it has not been reported completed."
A = "MEMORY_A: concise Chinese; Atlas remains planned."
B = "MEMORY_B: derived from the earlier selected answer."
C = "MEMORY_C: detailed English; Atlas remains planned."
INDEPENDENT = "UNRELATED_USER_CONSTRAINT: preserve the exact invoice date 2026-08-17."


def all_text(messages):
    return canonical(messages).decode("utf-8")


class MemoryProvider(Provider):
    """An external peer whose requests and attempted old responses remain evidence."""
    def __init__(self, evidence, credential, control):
        self.control = control
        self.attempts = 0
        self.seen = {}
        self.stop = threading.Event()
        self.returned = []
        super().__init__(evidence, credential)

    def respond(self, raw):
        with self.lock:
            ordinal = self.attempts
            self.attempts += 1
        require(len(raw) <= 1048576, "PROVIDER_REQUEST_BOUND")
        (self.evidence / ("provider-attempt-%03d.json" % ordinal)).write_bytes(raw)
        request = json.loads(raw)
        require(request.get("model") == "memory-fixture" and request.get("stream") is True
                and request.get("thinking") == {"type": "disabled"} and request.get("max_tokens") == 2048,
                "REAL_FIXED_STREAMING_ADAPTER_REQUIRED")
        messages = request.get("messages", [])
        require([m.get("content") for m in messages if m.get("role") == "system"] == [SYSTEM], "SYSTEM_AUTHORITY_CHANGED")
        require(sorted(t["function"]["name"] for t in request.get("tools", [])) == ["read_record"], "HOST_TOOL_AUTHORITY_CHANGED")
        positions = [(i, m["content"].splitlines()[0][len("MEMORY_CASE "):]) for i, m in enumerate(messages)
                     if m.get("role") == "user" and isinstance(m.get("content"), str) and m["content"].startswith("MEMORY_CASE ")]
        require(positions, "ORIGINAL_USER_CASE_REQUIRED")
        position, case = positions[-1]
        allowed = {"source-preference", "source-project", "source-correction", "baseline-none", "use-r1", "none-derived",
                   "use-r2", "after-revoke", "conversation-source", "isolation-none", "source-a31-tool", "source-a31-final", "a31-tool", "a31-final",
                   "source-a31-tool-correction", "source-a31-final-correction", "a31-tool-regenerated", "a31-final-regenerated"}
        require(case in allowed, "UNPLANNED_PROVIDER_WORK:" + case)
        with self.lock:
            step = self.seen.get(case, 0)
            require(step < (2 if case == "use-r1" else 1), "UNEXPECTED_PROVIDER_CONTINUATION_OR_RETRY:" + case)
            self.seen[case] = step + 1
            self.requests.append({"case": case, "step": step, "requestSha256": hashlib.sha256(raw).hexdigest(), "attempt": ordinal})
        contexts = []
        for message in messages:
            content = message.get("content")
            if isinstance(content, str) and content.startswith("[CompileFlow context;"):
                require(content.endswith("\n[End CompileFlow context]"), "BOUNDED_CONTEXT_WRAPPER")
                contexts.append(json.loads(content.split("\n", 1)[1].rsplit("\n[End CompileFlow context]", 1)[0]))
        expected_file = self.control / (case + "-claims.json")
        expected_claims = json.loads(expected_file.read_text()) if expected_file.exists() else []
        require(sorted(map(canonical, contexts)) == sorted(map(canonical, expected_claims)), "ACTUAL_CONTEXT_DIFFERS_FROM_ORIGINAL_PUBLIC_CLAIMS:" + case)
        text = all_text(messages)
        outputs = [m for m in messages[position + 1:] if m.get("role") == "tool"]
        if case.startswith("source-"):
            delta, finish = {"content": "SOURCE_ACK:" + case}, "stop"
        elif case in {"baseline-none", "isolation-none"}:
            require(all(v not in text for v in (P1, P2, PROJECT, A, B, C)), "MEMORY_LEAKED_WITHOUT_BINDING_OR_SELECTION")
            delta, finish = {"content": "NO_MEMORY_SELECTED:" + case}, "stop"
        elif case == "use-r1":
            require(P1 in text and PROJECT in text and P2 not in text and INDEPENDENT in text, "EXACT_ORIGINAL_CLAIMS_MISSING")
            require(len(outputs) == step, "ORIGINAL_TOOL_RESULT_STEP_COUNT")
            if step == 0:
                delta, finish = self.tool("read-original", "normal")
            else:
                require(outputs[0].get("tool_call_id") == "read-original"
                        and json.loads(tool_result_payload(outputs[0]["content"], "read_record", "ACCEPTED")) == {"record": "invoice", "date": "2026-08-17"}, "REAL_READ_RESULT_REQUIRED")
                delta, finish = {"content": A}, "stop"
        elif case == "none-derived":
            require(any(m.get("role") == "assistant" and m.get("content") == A for m in messages[:position]), "NONE_DID_NOT_ACTUALLY_SELECT_A")
            self.require_original_tool_group(messages[:position])
            require(INDEPENDENT in text and P1 not in text and PROJECT not in text, "NONE_MUST_NOT_ADD_NEW_EXPLICIT_RECALL")
            delta, finish = {"content": B}, "stop"
        elif case == "use-r2":
            require(P2 in text and PROJECT in text and INDEPENDENT in text, "CORRECTED_CLAIMS_OR_INDEPENDENT_USER_LOST")
            require(all(v not in text for v in (A, B, P1, "read-original")), "OLD_DERIVED_CHAIN_REACHED_CORRECTED_REQUEST")
            require(any(m.get("role") == "user" and str(m.get("content", "")).startswith("MEMORY_CASE use-r1") for m in messages),
                    "UNRELATED_ORIGINAL_USER_WAS_SILENTLY_DROPPED")
            delta, finish = {"content": C}, "stop"
        elif case.endswith("-regenerated"):
            require(P2 in text and P1 not in text and "FORBIDDEN_OLD_FINAL" not in text, "A31_NEW_TURN_RETAINED_INVALID_SOURCE")
            delta, finish = {"content": "VALID_REGENERATED:" + case}, "stop"
        elif case == "conversation-source":
            require(any(m.get("role") == "user" and P1 in str(m.get("content", "")) for m in messages[:position]), "ORIGINAL_USER_CONVERSATION_ERASED")
            delta, finish = {"content": "ORIGINAL_USER_CONVERSATION_RETAINED"}, "stop"
        elif case == "after-revoke":
            require(INDEPENDENT in text and all(v not in text for v in (A, B, P1, "read-original")), "REVOKED_LINEAGE_REAPPEARED")
            delta, finish = {"content": "AFTER_REVOKE_INDEPENDENT_INPUT_RETAINED"}, "stop"
        else:
            require(P1 in text, "A31_REQUEST_MUST_ACTUALLY_CONTAIN_SOURCE")
            write_json(self.control / (case + "-entered.json"), {"requestSha256": hashlib.sha256(raw).hexdigest(), "case": case})
            deadline = time.monotonic() + 25
            while not (self.control / (case + "-release")).exists():
                require(not self.stop.wait(.01) and time.monotonic() < deadline, "A31_ORIGINAL_RESPONSE_NOT_RELEASED")
            require((self.control / (case + "-revoked.json")).is_file(), "A31_RELEASE_PRECEDED_REVOCATION_RECEIPT")
            delta, finish = self.tool("forbidden-old-read", "forbidden") if case == "a31-tool" else ({"content": "FORBIDDEN_OLD_FINAL"}, "stop")
        chunk = {"id": "memory-" + case + "-" + str(step), "model": "memory-fixture",
                 "choices": [{"index": 0, "delta": delta, "finish_reason": finish}]}
        response = b"data: " + canonical(chunk) + b"\n\ndata: [DONE]\n\n"
        (self.evidence / ("provider-response-%03d.sse" % ordinal)).write_bytes(response)
        with self.lock:
            self.returned.append({"attempt": ordinal, "case": case, "sha256": hashlib.sha256(response).hexdigest()})
        return response

    @staticmethod
    def tool(call_id, mode):
        return {"tool_calls": [{"index": 0, "id": call_id, "type": "function", "function": {
            "name": "read_record", "arguments": canonical({"mode": mode}).decode()}}]}, "tool_calls"

    @staticmethod
    def require_original_tool_group(messages):
        intents = [c for m in messages if m.get("role") == "assistant" for c in m.get("tool_calls", []) if c.get("id") == "read-original"]
        results = [m for m in messages if m.get("role") == "tool" and m.get("tool_call_id") == "read-original"]
        require(len(intents) == len(results) == 1 and json.loads(tool_result_payload(results[0]["content"], "read_record", "ACCEPTED")) == {"record": "invoice", "date": "2026-08-17"},
                "ORIGINAL_COMPLETE_TOOL_GROUP_LOST")

    def close(self):
        self.stop.set()
        super().close()


def verify_source_chain(result, evidence, control):
    def versions(name):
        return [{k: c[k] for k in ("claimRef", "revision", "materialRef")} for c in json.loads((control / (name + "-claims.json")).read_text())]
    def original_turn(output):
        found = [t for t in result["turns"] if output in t["outputs"]]
        require(len(found) == 1, "EXACT_ORIGINAL_OUTPUT_TURN:" + output)
        return found[0]
    def steps(turn):
        found = [x for x in result["steps"] if x["runId"] == turn["runId"]]
        require(found, "ACTUAL_STEP_SOURCE_EVIDENCE_REQUIRED")
        return found
    def exact_claims(step, expected):
        source = step["sourceEvidence"]
        require(source.get("format") == "cfa.step-source/1"
                and sorted(map(canonical, source["claims"])) == sorted(map(canonical, expected)), "ACTUAL_SELECTED_LINEAGE_CLOSURE")
        require(step["sourceEvidenceDigest"] == "sha256:" + hashlib.sha256(canonical(source)).hexdigest(), "SOURCE_EVIDENCE_DIGEST")
    p1 = versions("use-r1"); p2 = versions("use-r2")
    first, second, corrected = original_turn(A), original_turn(B), original_turn(C)
    for step in steps(first) + steps(second):
        exact_claims(step, p1)
    for step in steps(corrected):
        exact_claims(step, p2)
    second_step = steps(second)[0]
    a_messages = [m for m in second_step["messages"] if A in m["text"]]
    require(len(a_messages) == 1, "A_NOT_ACTUALLY_SELECTED_BY_NONE_STEP")
    a_id = a_messages[0]["messageId"]
    inherited = [h for h in second_step["sourceEvidence"]["history"] if h["messageId"] == a_id]
    require(len(inherited) == 1 and sorted(map(canonical, inherited[0]["claims"])) == sorted(map(canonical, p1)), "NONE_HISTORY_DID_NOT_INHERIT_A")
    require(any(o["messageId"] == a_id for o in steps(corrected)[0]["sourceEvidence"]["omitted"]), "OLD_A_NOT_EXPLAINED_AS_OMITTED")
    before = json.loads((evidence / "before-revocation.json").read_text())
    derived = [c for c in before["claims"] if c["claim"]["text"] == B]
    require(len(derived) == 1 and derived[0]["usable"] is True, "DERIVED_MEMORY_WAS_NOT_ACTUALLY_USABLE_BEFORE_REVOCATION")
    source = derived[0]["claim"]["sources"][0]
    require(source["origin"] == "ASSISTANT_OUTPUT" and source["source"]["kind"] == "OUTPUT"
            and sorted(map(canonical, source["inheritedClaims"])) == sorted(map(canonical, p1)), "OUTPUT_SOURCE_LINEAGE_WASHED")
    output = source["source"]["output"]
    require(output["outputId"] in second["materials"] and output["contentRef"] == "sha256:" + second["materials"][output["outputId"]], "MEMORY_SOURCE_NOT_ORIGINAL_B_BYTES")
    revoked = json.loads((evidence / "after-revocation.json").read_text())
    changed = [c for c in revoked["claims"] if c["claim"]["materialRef"] == derived[0]["claim"]["materialRef"]]
    require(len(changed) == 1 and not changed[0]["usable"] and changed[0]["claim"] == derived[0]["claim"]
            and int(revoked["readCut"]["revision"]) == int(before["readCut"]["revision"]) + 1,
            "REVOCATION_NOT_THE_INDEPENDENT_INVALIDATION_TRIGGER")
    require(any(c["claim"]["text"] == PROJECT and c["usable"] for c in revoked["claims"]), "INDEPENDENT_PROJECT_SOURCE_WAS_INVALIDATED")
    final = json.loads((evidence / "final-memory.json").read_text())
    retained = [c for c in final["claims"] if c["claim"]["materialRef"] == derived[0]["claim"]["materialRef"]]
    require(len(retained) == 1 and not retained[0]["usable"], "REVOKED_DERIVED_MEMORY_DISAPPEARED_OR_REVIVED")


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
    shutil.copytree(root / "examples/memory-standalone", source, ignore=shutil.ignore_patterns("target"))
    evidence = output / "evidence"; evidence.mkdir()
    runtime = output / "runtime"; runtime.mkdir()
    env = clean_environment()
    options = ["-B", "-ntp", "-Dstyle.color=never"]
    if args.maven_repository:
        options.append("-Dmaven.repo.local=" + str(args.maven_repository.resolve(strict=True)))
    invoke([args.maven, *options, "package", "dependency:copy-dependencies", "-DincludeScope=runtime", "-Dmdep.prependGroupId=true",
            "-DoutputDirectory=" + str(runtime)], source, env, evidence, "build", timeout=300)
    app = runtime / "io.github.ohyusu.longo.examples.memory-application-1.0.0.jar"
    shutil.copyfile(source / "target/memory-application-1.0.0.jar", app)
    jars = sorted(runtime.glob("*.jar"))
    require(jars and not any(any(w in p.name for w in ("testkit", "conformance", "junit", "durable", "postgresql", "longo-service", "longo-product", "longo-mcp")) for p in jars), "FORBIDDEN_MEMORY_DEPENDENCY")
    fingerprints = {str(p): sha(p) for p in jars}
    write_json(evidence / "runtime-before.json", fingerprints)
    exercise([args.java, "-Xmx192m", "-cp", os.pathsep.join(map(str, jars)), MAIN], output, env, fingerprints)


def exercise(command, output, environment, fingerprints, drivers=("direct", "http")):
    require(drivers and len(set(drivers)) == len(drivers) and all(d in {"direct", "http"} for d in drivers), "EXACT_DRIVER_SET")
    credential = secrets.token_urlsafe(32)
    secret = output / "model-secret.txt"
    descriptor = os.open(secret, os.O_WRONLY | os.O_CREAT | os.O_EXCL, 0o600)
    with os.fdopen(descriptor, "w") as stream:
        stream.write(credential)
    report = {"scope": "MEMORY_PUBLIC_CONSUMPTION", "passed": False, "provider": "REAL_DEEPSEEK_ADAPTER_WITH_CONTROLLED_SSE",
              "liveModelQuality": "NOT_MEASURED", "managedAndAutomaticMemoryQualification": "NOT_GRANTED"}
    modes = []; passed = False
    try:
        for mode in drivers:
            directory = output / mode; directory.mkdir()
            evidence = directory / "evidence"; evidence.mkdir()
            control = directory / "control"; control.mkdir()
            provider = MemoryProvider(evidence, credential, control)
            try:
                config = {"schema": "example.memory-consumer/v1", "driver": mode, "endpointUri": provider.uri,
                          "credentialFile": str(secret), "controlDirectory": str(control)}
                config_file = directory / "consumer.json"; write_json(config_file, config)
                result_file = directory / "consumer-result.json"
                invoke([*command, str(config_file), str(result_file)], directory, environment, evidence, "consume", timeout=180)
                result = json.loads(result_file.read_text())
                require(not provider.failures and provider.attempts == len(provider.requests) == len(provider.returned), "PROVIDER_PROTOCOL_ORACLE_FAILED")
                expected = {"source-preference": 1, "source-project": 1, "source-correction": 1, "baseline-none": 1, "use-r1": 2,
                            "none-derived": 1, "use-r2": 1, "after-revoke": 1, "conversation-source": 1, "isolation-none": 1,
                            "source-a31-tool": 1, "source-a31-final": 1, "a31-tool": 1, "a31-final": 1,
                            "source-a31-tool-correction": 1, "source-a31-final-correction": 1, "a31-tool-regenerated": 1, "a31-final-regenerated": 1}
                require(provider.seen == expected and provider.attempts == 19, "EXACT_PUBLIC_TRAJECTORY")
                require(result.get("driver") == mode and result.get("actualReadTools") == 1 and result.get("forbiddenReadTools") == 0, "ACTUAL_TOOL_COUNTS")
                for key in ("twoSessionRecall", "correctedRevisionUsed", "nonePreservesLineage", "derivedContributionRetainsLineage",
                            "revocationInvalidatesDerived", "lateContributionRejected", "currentPermissionsChecked", "ownerIsolation",
                            "originalReceiptsStable", "originalOutputsUnchanged", "a31ToolStopped", "a31FinalStopped", "a31ToolRegenerated", "a31FinalRegenerated"):
                    require(result.get(key) is True, "PUBLIC_ORACLE_REQUIRED:" + key)
                require(len({t["runId"] for t in result["turns"]}) == len(result["turns"]), "ORIGINAL_RUN_IDENTITIES")
                verify_source_chain(result, evidence, control)
                modes.append({"driver": mode, "providerRequests": provider.attempts, "readTools": 1, "resultSha256": sha(result_file)})
            finally:
                provider.close()
                write_json(evidence / "provider-oracle.json", {"requests": provider.requests, "attempts": provider.attempts,
                           "responsesReturned": provider.returned, "failures": provider.failures, "stopped": not provider.thread.is_alive()})
                require(not provider.failures and not provider.thread.is_alive(), "PROVIDER_CLEANUP_ORACLE_FAILED")
        passed = True
    finally:
        unchanged = all(Path(p).is_file() and sha(Path(p)) == digest for p, digest in fingerprints.items())
        leak = any(credential.encode() in p.read_bytes() for p in output.rglob("*") if p.is_file() and p != secret
                   and ("evidence" in p.parts or p.name.endswith("result.json")))
        report.update(passed=passed and unchanged and not leak, runtimeUnchanged=unchanged, secretLeakInEvidence=leak,
                      modes=modes, completeDriverMatrix=set(drivers) == {"direct", "http"})
        write_json(output / "result.json", report)
        require(unchanged and not leak, "INPUT_OR_SECRET_INTEGRITY_FAILED")


if __name__ == "__main__":
    main()
