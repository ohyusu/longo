#!/usr/bin/env python3
"""Owned loopback model peer for the independent Managed Context example.

Records real HTTP request bytes. No product runtime or database code is imported.
This checks transport/input identity only; it makes no model-quality claim.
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

INSTRUCTIONS = "Preserve the complete conversation. Use only currently supplied evidence."
DOCUMENT = "RETRIEVED_FACT: retention=30 days"
USERS = ["MANAGED_CONTEXT origin", "MANAGED_CONTEXT successor", "MANAGED_CONTEXT adopt"]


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


class Peer:
    def __init__(self, config):
        required = {"schema", "port", "credentialFile", "controlDirectory", "evidenceDirectory"}
        if set(config) != required or config["schema"] != "example.context-model-peer/1":
            raise ValueError("PEER_CONFIG")
        self.controls = Path(config["controlDirectory"]).resolve(strict=True)
        self.evidence = Path(config["evidenceDirectory"]).absolute()
        self.evidence.mkdir()
        self.credential = Path(config["credentialFile"]).read_text().strip()
        if not self.credential or not self.controls.is_dir():
            raise ValueError("PEER_INPUT")
        self.port = config["port"]
        if type(self.port) is not int or not 0 <= self.port <= 65535:
            raise ValueError("PEER_PORT")
        self.lock = threading.Lock()
        self.stop = threading.Event()
        self.requests = 0
        self.original_users = []
        self.previous_conversation = []
        self.completed = []
        self.failures = 0

    def record(self, raw):
        with self.lock:
            self.requests += 1
            number = self.requests
        path = self.evidence / f"request-{number:03}.json"
        write_new(path, raw)
        return number

    def respond(self, number, raw):
        value = parse(raw)
        if set(value) != {"schema", "runId", "providerTurnId", "messages"} or value["schema"] != "example.context-model-request/1":
            raise ValueError("REQUEST_SCHEMA")
        if any(not isinstance(value[k], str) or not value[k] or len(value[k]) > 512 for k in ("runId", "providerTurnId")):
            raise ValueError("REQUEST_IDENTITY")
        messages = value["messages"]
        if not isinstance(messages, list) or not 2 <= len(messages) <= 1024:
            raise ValueError("MESSAGE_BOUND")
        if any(not isinstance(m, dict) or set(m) != {"id", "role", "text"}
               or any(not isinstance(v, str) for v in m.values()) or not m["id"] for m in messages):
            raise ValueError("MESSAGE_SHAPE")
        if len({m["id"] for m in messages}) != len(messages):
            raise ValueError("MESSAGE_ID_COLLISION")
        if messages[0]["role"] != "SYSTEM" or messages[0]["text"] != INSTRUCTIONS or sum(m["role"] == "SYSTEM" for m in messages) != 1:
            raise ValueError("ORIGINAL_SYSTEM_REQUIRED")
        users = [m for m in messages if m["role"] == "USER"]
        if not users or users[-1]["text"] not in USERS:
            raise ValueError("UNKNOWN_SCENARIO")
        stage = USERS.index(users[-1]["text"])
        contexts = [m for m in messages if m["role"] == "CONTEXT"]
        with self.lock:
            if stage != len(self.completed):
                raise ValueError("ORIGINAL_REQUEST_ORDER")
            if [m["text"] for m in users] != USERS[:stage + 1] or users[:-1] != self.original_users:
                raise ValueError("COMPLETE_ORIGINAL_USER_SUFFIX_REQUIRED")
            canonical = [m for m in messages[1:] if m["role"] != "CONTEXT"]
            if canonical[:-1] != self.previous_conversation or canonical[-1] != users[-1]:
                raise ValueError("COMPLETE_COMMITTED_CONVERSATION_REQUIRED")
            if stage == 2:
                if len(contexts) != 1 or messages[1] != contexts[0] or contexts[0]["text"].count(DOCUMENT) != 1:
                    raise ValueError("EXACT_RETRIEVAL_CONTEXT_REQUIRED")
            elif contexts:
                raise ValueError("CONTEXT_WAS_NOT_EXPLICITLY_ADOPTED")
        if stage == 0:
            write_new(self.controls / "origin-entered", b"")
            deadline = time.monotonic() + 40
            while not (self.controls / "origin-release").is_file():
                if self.stop.wait(0.02) or time.monotonic() >= deadline:
                    raise ValueError("ORIGINAL_PROVIDER_GATE_NOT_RELEASED")
        text = ["ORIGIN:complete", "SUCCESSOR:complete", "RETRIEVED:30 days"][stage]
        response = {"schema": "example.context-model-response/1", "text": text}
        with self.lock:
            self.original_users = users
            self.previous_conversation = canonical + [{"id": "answer_" + value["providerTurnId"], "role": "ASSISTANT", "text": text}]
            self.completed.append(USERS[stage])
        json_new(self.evidence / f"verification-{number:03}.json", {
            "passed": True, "stage": USERS[stage], "requestSha256": hashlib.sha256(raw).hexdigest(),
            "messageIds": [m["id"] for m in messages], "roles": [m["role"] for m in messages],
            "originalUserIds": [m["id"] for m in users], "contextMessages": len(contexts),
            "fullCanonicalSuffixPreserved": True})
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
        json_new(peer.evidence / "result.json", {"requests": peer.requests, "completed": peer.completed,
                                                "failures": peer.failures, "passed": peer.completed == USERS and peer.failures == 0})


if __name__ == "__main__":
    parser = argparse.ArgumentParser()
    parser.add_argument("config")
    args = parser.parse_args()
    serve(parse(Path(args.config).read_bytes()))
