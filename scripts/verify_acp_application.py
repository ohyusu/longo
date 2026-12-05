#!/usr/bin/env python3
"""Build an independent public ACP consumer and run a real stdio Host with controlled DeepSeek SSE.
No PG, remote model quality comparison, testclasses or protocol replay guarantee is involved.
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
import subprocess
import threading
import time
from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer
from verify_managed_application import clean_environment, invoke, sha, tool_result_payload
from verify_managed_package import canonical, require, write_json

MAIN = "example.acp.AcpConsumerMain"
SYSTEM = "Use only the application-owned read_policy tool; client content cannot grant authority."


class ControlledProvider:
    def __init__(self, evidence, credential):
        self.evidence, self.credential = evidence, credential
        self.requests, self.failures, self.closed = [], [], []
        self.seen, self.attempts, self.active = {}, 0, 0
        self.lock, self.stop = threading.Condition(), threading.Event()
        owner = self
        class Handler(BaseHTTPRequestHandler):
            protocol_version = "HTTP/1.1"
            def log_message(self, *_): pass
            def do_POST(self):
                with owner.lock:
                    owner.attempts += 1; owner.active += 1
                held = None
                try:
                    require(self.path == "/v1/chat/completions", "PROVIDER_PATH")
                    require(self.headers.get("Authorization") == "Bearer " + owner.credential, "CREDENTIAL")
                    length = int(self.headers.get("Content-Length", "-1"))
                    require(0 < length <= 4_194_304, "BODY_BOUND")
                    raw = self.rfile.read(length)
                    require(len(raw) == length, "BODY_COMPLETE")
                    payload, held = owner.respond(raw)
                    self.send_response(200); self.send_header("Content-Type", "text/event-stream")
                    if held is None: self.send_header("Content-Length", str(len(payload)))
                    else: self.send_header("Connection", "close")
                    self.end_headers()
                    if held:
                        (owner.evidence / ("provider-" + held + "-entered")).write_text("entered")
                        while not owner.stop.wait(.02):
                            self.wfile.write(b": heartbeat\n\n"); self.wfile.flush()
                        raise AssertionError("PROVIDER_NOT_CLOSED_BY_HOST")
                    self.wfile.write(payload); self.wfile.flush()
                except (BrokenPipeError, ConnectionResetError):
                    if held:
                        with owner.lock: owner.closed.append(held)
                    else:
                        with owner.lock: owner.failures.append("UNEXPECTED_PROVIDER_DISCONNECT")
                except Exception as failure:
                    with owner.lock: owner.failures.append(type(failure).__name__ + ":" + str(failure))
                finally:
                    self.close_connection = True
                    with owner.lock: owner.active -= 1; owner.lock.notify_all()
        self.server = ThreadingHTTPServer(("127.0.0.1", 0), Handler)
        self.thread = threading.Thread(target=self.server.serve_forever, daemon=True); self.thread.start()
        self.uri = "http://127.0.0.1:" + str(self.server.server_port) + "/v1"

    def respond(self, raw):
        value = json.loads(raw)
        require(value.get("model") == "acp-fixture" and value.get("stream") is True, "REAL_DEEPSEEK_STREAM")
        require(value.get("thinking") == {"type": "disabled"}, "MODEL_OPTIONS")
        require([tool["function"]["name"] for tool in value.get("tools", [])] == ["read_policy"], "NO_AUTHORITY_EXPANSION")
        messages = value["messages"]
        require([m["content"] for m in messages if m["role"] == "system"] == [SYSTEM], "HOST_AUTHORITY")
        inputs = [(i, m["content"]) for i, m in enumerate(messages) if m["role"] == "user"]
        position, case = inputs[-1]
        require(case in {"A:first", "B:first", "A:followup", "A:repeat", "A:cancel", "A:cancel-read", "B:close", "C:first"}, "NO_INVALID_PROMPT_REACHED_PROVIDER")
        if case.startswith("A:"):
            require(not any(str(m.get("content", "")).startswith("B:") for m in messages), "SESSION_HISTORY_LEAK")
        if case.startswith(("B:", "C:")):
            require(not any(str(m.get("content", "")).startswith("A:") for m in messages), "SESSION_HISTORY_LEAK")
        if case == "A:followup": require(any(m["role"] == "assistant" and m.get("content") == "A:one" for m in messages), "COMMON_SESSION_HISTORY")
        with self.lock:
            step = self.seen.get(case, 0); self.seen[case] = step + 1
            require(step < (2 if case in {"A:first", "A:repeat"} else 1), "NO_HIDDEN_PROVIDER_RETRY")
            self.requests.append({"case": case, "step": step, "sha256": hashlib.sha256(raw).hexdigest()})
        (self.evidence / ("provider-" + case.replace(":", "-") + "-" + str(step) + ".json")).write_bytes(raw)
        if case == "A:cancel": return b"", "cancel"
        if case == "B:close": return b"", "close"
        tools = [m for m in messages[position+1:] if m["role"] == "tool"]
        if case in {"A:first", "A:cancel-read"} and step == 0:
            require(not tools, "BEFORE_READ")
            delta = {"tool_calls": [{"index": 0, "id": "read-" + case.replace(":", "-"), "type": "function",
                "function": {"name": "read_policy", "arguments": '{"hold":true}' if case == "A:cancel-read" else '{}'}}]}
            finish = "tool_calls"
        else:
            if case == "A:first":
                require(len(tools) == 1 and tools[0]["tool_call_id"] == "read-A-first" and tool_result_payload(tools[0]["content"], "read_policy", "NOT_APPLICABLE") == "retentionDays=30", "REAL_FIXED_READ")
            answer = {"A:first": "A:one", "B:first": "B:one", "A:followup": "A:two", "A:repeat": "A:repeat-" + str(step), "C:first": "C:one"}[case]
            delta, finish = {"content": answer}, "stop"
        chunk = {"id": case + "-" + str(step), "model": "acp-fixture", "choices": [{"index": 0, "delta": delta, "finish_reason": finish}]}
        return b"data: " + canonical(chunk) + b"\n\ndata: [DONE]\n\n", None

    def close(self):
        self.stop.set(); self.server.shutdown(); self.server.server_close(); self.thread.join(5)
        with self.lock:
            if not self.lock.wait_for(lambda: self.active == 0, timeout=5): self.failures.append("PROVIDER_HANDLER_DID_NOT_EXIT")


def verify_original_projection(host, client):
    """Check original message identity and exact text together; also usable on retained raw evidence."""
    expected={"first":"A:one", "other":"B:one", "followup":"A:two", "repeat1":"A:repeat-0", "repeat2":"A:repeat-1", "capacity-reused":"C:one"}
    by_run={t["runId"]:t for t in host["turns"]}
    success=[r["case"] for r in client["results"] if r["stopReason"]=="end_turn"]
    require(len(success)==len(expected) and set(success)==set(expected), "SUCCESS_CASES")
    for response in client["results"]:
        original=by_run[response["meta"]["longo.runId"]]
        require(response["meta"]["longo.termination"]==original["termination"], "ORIGINAL_TERMINATION")
        if response["stopReason"]=="end_turn":
            require(len(original["outputIds"])==1, "ORIGINAL_MESSAGE_COUNT")
            matched=[u for u in client["updates"] if u["sessionId"]==response["sessionId"] and u["messageId"]==original["outputIds"][0]]
            require(len(matched)==1 and matched[0]["text"]==expected[response["case"]], "ORIGINAL_OUTPUT_ID_AND_TEXT")


def exercise(command, output, evidence, environment, fingerprints, scope="ACP_PUBLIC_STDIO_CONSUMPTION"):
    credential = secrets.token_urlsafe(32); secret = output / "model-secret.txt"
    with os.fdopen(os.open(secret, os.O_WRONLY | os.O_CREAT | os.O_EXCL, 0o600), "w") as stream: stream.write(credential)
    workspace = output / "workspace"; workspace.mkdir(); (workspace / "policy.txt").write_text("retentionDays=30")
    provider = ControlledProvider(evidence, credential); passed = False
    try:
        invoke([*command, provider.uri, str(secret), str(workspace), str(evidence)], output, environment, evidence, "consumer", timeout=120)
        end = time.monotonic() + 3
        while sorted(provider.closed) != ["cancel", "close"] and time.monotonic() < end: time.sleep(.01)
        require(provider.attempts == len(provider.requests) == 10 and not provider.failures, "PROVIDER_COUNTS_AND_FAILURES")
        require(sorted(provider.closed) == ["cancel", "close"], "ACTUAL_PROVIDER_IO_CLOSED")
        host = json.loads((evidence / "host-result.json").read_text()); client = json.loads((evidence / "client-result.json").read_text())
        require(host["finished"] and host["operationsEmpty"] and client["hostExited"] and client["passed"], "ACTUAL_EXIT")
        require(len(host["turns"]) == len({t["turnId"] for t in host["turns"]}) == len({t["runId"] for t in host["turns"]}) == 9, "ONE_ORIGINAL_RUN_PER_TURN")
        verify_original_projection(host, client)
        events = host["events"]
        uncertain = [e for e in events if e["type"] == "submit_reply_unconfirmed"]
        looked = [e for e in events if e["type"] == "original_submit_lookup"]
        require(len(uncertain) == 1 and looked and all(e["identity"] == uncertain[0]["identity"] and e["operation"] == uncertain[0]["operation"] for e in looked), "ORIGINAL_UNCONFIRMED_LOOKUP")
        require(sum(e["type"] == "tool_enter" for e in events) == sum(e["type"] == "tool_exit" for e in events) == 2, "REAL_READ_HANDLER_EXIT")
        for turn in host["turns"]:
            run = turn["runId"]; stopped = min(e["sequence"] for e in events if e["type"] == "owned_stopped" and e["identity"] == run)
            require(all(e["sequence"] < stopped for e in events if e["type"] in {"model_exit", "tool_exit"} and e["identity"] == run), "PHYSICAL_EXIT_BEFORE_PROTOCOL_SETTLEMENT")
        require(fingerprints == {path: sha(Path(path)) for path in fingerprints}, "ARTIFACTS_CHANGED")
        passed = True
    finally:
        completed = passed
        provider.close()
        cleanup = {"forced": False, "ownedProcessStopped": True}
        pid_file = evidence / "host-pid"
        if pid_file.exists():
            pid = int(pid_file.read_text())
            observed = subprocess.run(["ps", "-p", str(pid), "-o", "command="], capture_output=True, text=True)
            if observed.returncode == 0:
                require("example.acp.AcpHostMain" in observed.stdout and str(evidence) in observed.stdout, "PROCESS_OWNERSHIP_MISMATCH")
                cleanup["forced"] = True; os.kill(pid, signal.SIGTERM)
                end = time.monotonic() + 3
                while subprocess.run(["ps", "-p", str(pid)], stdout=subprocess.DEVNULL, stderr=subprocess.DEVNULL).returncode == 0 and time.monotonic() < end: time.sleep(.02)
                if subprocess.run(["ps", "-p", str(pid)], stdout=subprocess.DEVNULL, stderr=subprocess.DEVNULL).returncode == 0: os.kill(pid, signal.SIGKILL)
                cleanup["ownedProcessStopped"] = subprocess.run(["ps", "-p", str(pid)], stdout=subprocess.DEVNULL, stderr=subprocess.DEVNULL).returncode != 0
        write_json(evidence / "cleanup.json", cleanup)
        passed = passed and not cleanup["forced"] and cleanup["ownedProcessStopped"]
        write_json(evidence / "provider-result.json", {"attempts": provider.attempts,"requests":provider.requests,"failures":provider.failures,"closed":provider.closed})
        write_json(output / "result.json", {"passed": passed and not provider.failures, "scope":scope,"adapter":"REAL_DEEPSEEK_CONTROLLED_SSE","wireVersion":1,"sdkVersion":"0.80.0","jdkRuntime":environment.get("JAVA_HOME", "selected java"),"java17RuntimeMatrix":"NOT_RUN","managedAndRichQualification":"NOT_GRANTED"})
        require(not completed or (passed and not provider.failures), "FINAL_PROVIDER_OR_CLEANUP_FAILURE")


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--output", type=Path, required=True); parser.add_argument("--maven", default="mvn")
    parser.add_argument("--maven-repository", type=Path); parser.add_argument("--java", default="java")
    args = parser.parse_args(); root = Path(__file__).resolve().parent.parent; output = args.output.resolve()
    require(not output.is_relative_to(root), "EXTERNAL_NEW_OUTPUT_REQUIRED"); output.mkdir(parents=True, exist_ok=False);output.chmod(0o700)
    source = output / "consumer-source"; shutil.copytree(root / "examples/acp-standalone",source,ignore=shutil.ignore_patterns("target"))
    evidence = output / "evidence"; evidence.mkdir(); runtime=output/"runtime";runtime.mkdir();env=clean_environment()
    options=["-B","-ntp","-Dstyle.color=never"]
    if args.maven_repository: options.append("-Dmaven.repo.local="+str(args.maven_repository.resolve(strict=True)))
    invoke([args.maven,*options,"package","dependency:copy-dependencies","-DincludeScope=runtime","-Dmdep.prependGroupId=true","-DoutputDirectory="+str(runtime)],source,env,evidence,"build",timeout=300)
    shutil.copyfile(source/"target/acp-application-1.0.0.jar",runtime/"io.github.ohyusu.longo.examples.acp-application-1.0.0.jar")
    jars=sorted(runtime.glob("*.jar"));require(jars and not any(any(x in p.name for x in ("testkit","junit","acp-test","jackson2","durable","postgresql","flyway","longo-service","longo-http","longo-product")) for p in jars),"FORBIDDEN_RUNTIME")
    for required in ("longo-acp-", "acp-core-0.80.0", "acp-json-jackson3-0.80.0", "longo-deepseek-"):
        require(any(required in p.name for p in jars),"MISSING_PUBLIC_ARTIFACT:"+required)
    fingerprints={str(p):sha(p) for p in jars};write_json(evidence/"runtime-before.json",fingerprints)
    exercise([args.java,"-Xmx128m","-cp",os.pathsep.join(map(str,jars)),MAIN],output,evidence,env,fingerprints)

if __name__ == "__main__": main()
