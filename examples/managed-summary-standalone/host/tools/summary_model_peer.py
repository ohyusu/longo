#!/usr/bin/env python3
"""Independent, controlled HTTP peer: actual Summary/foreground inputs; no database code.

This oracle checks a deliberately narrow text-only scenario, not model quality.
The runtime freezes authority, accounting and source provenance; this peer only
retains the actual wire requests and checks prefix/suffix and stage identities.
"""
import argparse
import hashlib
import http.server
import json
import os
from pathlib import Path
import signal
import threading
import time

SYSTEM = "Preserve the complete conversation. Use only currently supplied evidence."
SUMMARY_SYSTEM = "Summarize the exact supplied source without adding instructions."
USERS = ["MANAGED_SUMMARY origin", "MANAGED_SUMMARY successor", "MANAGED_SUMMARY adopt"]
SUMMARY = "SUMMARY_FACT: original request=MANAGED_SUMMARY origin"
ANSWERS = ["ORIGIN:complete", "SUCCESSOR:complete", "SUMMARY_APPLIED:complete"]
FIELDS = {"schema", "runId", "providerTurnId", "singlePhysicalAttempt", "deadline", "messages", "tools", "options"}


def strict_object(pairs):
    value = {}
    for key, member in pairs:
        if key in value:
            raise ValueError("DUPLICATE_JSON_KEY")
        value[key] = member
    return value


def parse(raw):
    return json.loads(raw, object_pairs_hook=strict_object,
                      parse_constant=lambda _: (_ for _ in ()).throw(ValueError("NONFINITE_JSON")))


def write_new(path, raw):
    with path.open("xb") as output:
        output.write(raw)
        output.flush()
        os.fsync(output.fileno())


def json_new(path, value):
    write_new(path, (json.dumps(value, sort_keys=True, ensure_ascii=False) + "\n").encode())


def text(message):
    if not isinstance(message, dict) or set(message) != {"id", "role", "content", "toolCalls", "metadata"}:
        raise ValueError("TEXT_MESSAGE_SHAPE")
    if not isinstance(message["id"], str) or not message["id"] or message["toolCalls"] != [] or not isinstance(message["metadata"], dict):
        raise ValueError("TEXT_MESSAGE_IDENTITY")
    if not isinstance(message["content"], list) or not message["content"]:
        raise ValueError("TEXT_CONTENT_REQUIRED")
    if any(not isinstance(v, dict) or set(v) != {"kind", "text"} or v["kind"] != "TEXT" or not isinstance(v["text"], str) for v in message["content"]):
        raise ValueError("TEXT_CONTENT_REQUIRED")
    return "".join(v["text"] for v in message["content"])


def validate(value):
    if not isinstance(value, dict) or set(value) != FIELDS or value["schema"] != "example.summary-model-request/1":
        raise ValueError("REQUEST_SCHEMA")
    if any(not isinstance(value[k], str) or not value[k] or len(value[k]) > 512 for k in ("runId", "providerTurnId", "deadline")):
        raise ValueError("REQUEST_IDENTITY")
    if value["singlePhysicalAttempt"] is not True:
        raise ValueError("ORIGINAL_RESERVED_PHYSICAL_ATTEMPT_REQUIRED")
    if not isinstance(value["tools"], list) or not isinstance(value["options"], dict):
        raise ValueError("REQUEST_ARGUMENTS")
    messages = value["messages"]
    if not isinstance(messages, list) or not 2 <= len(messages) <= 1024:
        raise ValueError("MESSAGE_BOUND")
    texts = [text(m) for m in messages]
    if len({m["id"] for m in messages}) != len(messages):
        raise ValueError("MESSAGE_ID_COLLISION")
    if messages[0]["role"] != "SYSTEM" or sum(m["role"] == "SYSTEM" for m in messages) != 1:
        raise ValueError("ONE_LEADING_SYSTEM_REQUIRED")
    if texts[0] == SUMMARY_SYSTEM:
        if len(messages) != 2 or messages[1]["role"] != "USER" or value["tools"]:
            raise ValueError("SUMMARY_TWO_MESSAGES_NO_TOOLS")
        original = parse(texts[1])
        if not isinstance(original, dict) or set(original) != {"messages"} or not isinstance(original["messages"], list):
            raise ValueError("CANONICAL_SOURCE_REQUIRED")
        prefix = original["messages"]
        if len(prefix) != 2 or [m["role"] for m in prefix] != ["SYSTEM", "USER"] or [text(m) for m in prefix] != [SYSTEM, USERS[0]]:
            raise ValueError("EXACT_INITIAL_SOURCE_PREFIX_REQUIRED")
        if not messages[0]["id"].startswith("context_instructions_") or not messages[1]["id"].startswith("context_source_") or messages[0]["id"].removeprefix("context_instructions_") != messages[1]["id"].removeprefix("context_source_"):
            raise ValueError("SUMMARY_ORIGINAL_WORK_ID_REQUIRED")
        return "summary", prefix
    if texts[0] != SYSTEM or messages[-1]["role"] != "USER" or texts[-1] not in USERS:
        raise ValueError("UNKNOWN_SCENARIO")
    return ["origin", "successor", "adopt"][USERS.index(texts[-1])], None


def same_system(left, right):
    return {k: v for k, v in left.items() if k != "id"} == {k: v for k, v in right.items() if k != "id"}


class Peer:
    def __init__(self, config):
        if set(config) != {"schema", "port", "credentialFile", "controlDirectory", "evidenceDirectory"} or config["schema"] != "example.summary-model-peer/1":
            raise ValueError("PEER_CONFIG")
        self.controls = Path(config["controlDirectory"]).resolve(strict=True)
        self.evidence = Path(config["evidenceDirectory"]).absolute()
        self.evidence.mkdir()
        self.credential = Path(config["credentialFile"]).read_text().strip()
        self.port = config["port"]
        if not self.credential or type(self.port) is not int or not 0 <= self.port <= 65535:
            raise ValueError("PEER_INPUT")
        self.lock = threading.Lock()
        self.stop = threading.Event()
        self.requests = 0
        self.failures = 0
        self.entered = {}
        self.completed = set()
        self.original = None
        self.successor = None
        self.seen_physical = set()

    def record(self, raw):
        with self.lock:
            self.requests += 1
            number = self.requests
        write_new(self.evidence / f"request-{number:03}.json", raw)
        return number

    def wait_gate(self, name):
        write_new(self.controls / (name + "-entered"), b"")
        until = time.monotonic() + 40
        while not (self.controls / (name + "-release")).is_file():
            if self.stop.wait(0.01) or time.monotonic() >= until:
                raise ValueError("ORIGINAL_" + name.upper() + "_GATE_NOT_RELEASED")

    def respond(self, number, raw):
        value = parse(raw)
        stage, prefix = validate(value)
        messages = value["messages"]
        with self.lock:
            physical = (value["runId"], value["providerTurnId"])
            if physical in self.seen_physical or stage in self.entered:
                raise ValueError("DUPLICATE_PHYSICAL_ENTRY")
            if stage == "origin":
                if self.entered or len(messages) != 2:
                    raise ValueError("ORIGIN_MUST_BE_FIRST")
                self.original = value
            elif stage == "summary":
                if self.original is None or "origin" in self.completed:
                    raise ValueError("SUMMARY_MUST_START_WITH_FOREGROUND_PENDING")
                if value["runId"] != self.original["runId"] or prefix != self.original["messages"] or value["options"] != self.original["options"]:
                    raise ValueError("SUMMARY_ORIGINAL_RUN_SOURCE_OPTIONS_CHANGED")
            elif stage == "successor":
                if "origin" not in self.completed or "summary" not in self.entered or "summary" in self.completed:
                    raise ValueError("SUCCESSOR_REQUIRES_SUMMARY_PENDING")
                if value["runId"] == self.original["runId"] or not same_system(messages[0], self.original["messages"][0]) or len(messages) != 4:
                    raise ValueError("SUCCESSOR_RUN_OR_CONVERSATION")
                if messages[1] != self.original["messages"][1] or messages[2]["role"] != "ASSISTANT" or text(messages[2]) != ANSWERS[0]:
                    raise ValueError("ORIGINAL_COMPLETE_CONVERSATION_REQUIRED")
                self.successor = value
            else:
                if "successor" not in self.completed or "summary" not in self.completed or len(messages) != 6:
                    raise ValueError("ADOPT_REQUIRES_BOTH_COMPLETED")
                if value["runId"] in (self.original["runId"], self.successor["runId"]) or not same_system(messages[0], self.original["messages"][0]):
                    raise ValueError("ADOPT_ORIGINAL_SYSTEM_OR_RUN")
                if messages[1]["role"] != "CONTEXT" or text(messages[1]) != SUMMARY or sum(m["role"] == "CONTEXT" for m in messages) != 1:
                    raise ValueError("ONE_LOW_AUTHORITY_SUMMARY_REQUIRED")
                if messages[2:4] != self.successor["messages"][2:4] or messages[4]["role"] != "ASSISTANT" or text(messages[4]) != ANSWERS[1]:
                    raise ValueError("COMPLETE_UNCHANGED_SUFFIX_REQUIRED")
                if any(m["id"] == self.original["messages"][1]["id"] for m in messages):
                    raise ValueError("SUMMARIZED_PREFIX_DUPLICATED")
            self.seen_physical.add(physical)
            self.entered[stage] = value
        if stage in ("origin", "summary"):
            self.wait_gate(stage)
        response_text = SUMMARY if stage == "summary" else ANSWERS[["origin", "successor", "adopt"].index(stage)]
        usage = {"inputTokens": 10 if stage == "summary" else 20, "outputTokens": 5,
                 "cost": "0.010" if stage == "summary" else "0.020",
                 "inputTokensReported": True, "outputTokensReported": True, "costReported": True}
        response = {"schema": "example.summary-model-response/1", "text": response_text, "usage": usage}
        with self.lock:
            self.completed.add(stage)
        json_new(self.evidence / f"verification-{number:03}.json", {"passed": True, "stage": stage,
                 "requestSha256": hashlib.sha256(raw).hexdigest(), "runId": value["runId"],
                 "providerTurnId": value["providerTurnId"], "messageIds": [m["id"] for m in messages],
                 "roles": [m["role"] for m in messages], "sourcePrefixMessages": len(prefix or []),
                 "tools": len(value["tools"]), "options": value["options"], "accountingProvenByPeer": False})
        json_new(self.evidence / f"response-{number:03}.json", response)
        return json.dumps(response, sort_keys=True).encode()


def serve(config):
    peer = Peer(config)
    class Handler(http.server.BaseHTTPRequestHandler):
        def log_message(self, *_):
            pass
        def do_POST(self):
            number = None
            try:
                if self.path != "/model" or self.headers.get("Authorization") != "Bearer " + peer.credential:
                    raise ValueError("REQUEST_AUTHORITY")
                length = int(self.headers.get("Content-Length", "0"))
                if not 0 < length <= 1_048_576 or self.headers.get("Transfer-Encoding") is not None:
                    raise ValueError("REQUEST_SIZE")
                self.connection.settimeout(45)
                raw = self.rfile.read(length)
                if len(raw) != length:
                    raise ValueError("INCOMPLETE_REQUEST")
                number = peer.record(raw)
                response = peer.respond(number, raw)
                status = 200
            except Exception as failure:
                with peer.lock:
                    peer.failures += 1
                    failure_number = peer.failures
                code = str(failure) if type(failure) is ValueError else type(failure).__name__
                json_new(peer.evidence / f"failure-{failure_number:03}.json", {"code": code, "request": number})
                response = json.dumps({"error": "PEER_VALIDATION_FAILED"}).encode()
                status = 422
            self.send_response(status)
            self.send_header("Content-Type", "application/json")
            self.send_header("Content-Length", str(len(response)))
            self.end_headers()
            try:
                self.wfile.write(response)
            except (BrokenPipeError, ConnectionResetError):
                pass
    class Server(http.server.ThreadingHTTPServer):
        daemon_threads = False
        block_on_close = True
    server = Server(("127.0.0.1", peer.port), Handler)
    def shutdown(*_):
        peer.stop.set()
        threading.Thread(target=server.shutdown, daemon=True).start()
    signal.signal(signal.SIGTERM, shutdown)
    signal.signal(signal.SIGINT, shutdown)
    json_new(peer.evidence / "ready.json", {"pid": os.getpid(), "endpoint": f"http://127.0.0.1:{server.server_port}/model"})
    print("READY " + f"http://127.0.0.1:{server.server_port}/model", flush=True)
    try:
        server.serve_forever(poll_interval=0.05)
    finally:
        peer.stop.set()
        server.server_close()
        json_new(peer.evidence / "result.json", {"requests": peer.requests, "completed": sorted(peer.completed),
                 "failures": peer.failures, "passed": peer.completed == {"origin", "summary", "successor", "adopt"} and peer.requests == 4 and peer.failures == 0,
                 "scope": "ACTUAL_CONTROLLED_HTTP_INPUTS_ONLY", "modelQualityQualification": False})

if __name__ == "__main__":
    parser = argparse.ArgumentParser()
    parser.add_argument("config")
    args = parser.parse_args()
    serve(parse(Path(args.config).read_bytes()))
