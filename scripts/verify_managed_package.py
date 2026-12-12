#!/usr/bin/env python3
"""Consume a built Managed package outside the checkout against an externally provisioned test PG.

Uses LONGO_PACKAGE_TEST_URL / USER / PASSWORD. Owns only its output directory, HTTP fixture and
service processes; never creates, starts, stops or drops PostgreSQL. This controlled protocol
fixture proves package consumption, not real model quality, production qualification or HA.
"""
from __future__ import annotations
import argparse
import base64
import hashlib
from http.client import HTTPConnection, RemoteDisconnected
import json
import os
from pathlib import Path
import re
import secrets
import shutil
import signal
import socket
import subprocess
import sys
import threading
import time
from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer
from urllib.parse import quote, urlparse

MAX_BODY = 4 * 1024 * 1024
SCOPE = {"authorityId": "package-source", "tenantId": "package-tenant", "applicationId": "package-reader"}
EXECUTION = "package-read-execution"
DOCUMENTS = {
    "returns": {"title": "Return rule", "text": "A return requires its original receipt."},
    "shipping": {"title": "Shipping rule", "text": "Standard delivery takes three business days."},
}


def canonical(value):
    # Fixture values use ASCII field names and strings and no floating point values.
    return json.dumps(value, ensure_ascii=False, sort_keys=True, separators=(",", ":")).encode("utf-8")


def require(condition, code):
    if not condition:
        raise RuntimeError(code)


def write_json(path, value):
    path.write_bytes(canonical(value))


def http(method, uri, token, scope=None, key=None, body=None):
    target = urlparse(uri)
    require(target.scheme == "http" and target.hostname == "127.0.0.1", "LOOPBACK_HTTP_REQUIRED")
    connection = HTTPConnection(target.hostname, target.port, timeout=30)
    headers = {"Authorization": "Bearer " + token}
    if scope is not None:
        headers["CFA-Command-Scope"] = scope
    if key is not None:
        headers["Idempotency-Key"] = key
    if body is not None:
        headers["Content-Type"] = "application/json"
    try:
        connection.request(method, target.path + ("?" + target.query if target.query else ""), body, headers)
        response = connection.getresponse()
        raw = response.read(MAX_BODY + 1)
        require(len(raw) <= MAX_BODY, "HTTP_RESPONSE_BOUND")
        return response.status, raw
    finally:
        connection.close()


class ProtocolFixture:
    def __init__(self, directory, model_token, port=0):
        self.directory, self.model_token = directory, model_token
        self.lock = threading.Lock()
        self.requests, self.errors, self.steps = [], [], {}
        self.upstream = None
        self.lost_reply = None
        self.lost = threading.Event()
        self.lost_policy_reply = None
        self.policy_lost = threading.Event()
        fixture = self

        class Handler(BaseHTTPRequestHandler):
            protocol_version = "HTTP/1.1"

            def setup(self):
                super().setup()
                self.connection.settimeout(30)

            def log_message(self, *_):
                pass

            def do_PUT(self):
                try:
                    require(self.path == "/drop/v1/management/release-admission-policy"
                            and fixture.upstream is not None and fixture.lost_policy_reply is None, "POLICY_DROP_GATE_REUSED")
                    length = int(self.headers.get("Content-Length", "-1"))
                    require(0 <= length <= MAX_BODY, "POLICY_REQUEST_BOUND")
                    raw = self.rfile.read(length)
                    require(len(raw) == length, "TRUNCATED_POLICY_REQUEST")
                    status, reply = http("PUT", fixture.upstream + "/v1/management/release-admission-policy",
                        self.headers["Authorization"].removeprefix("Bearer "),
                        key=self.headers["Idempotency-Key"], body=raw)
                    require(status == 200, "DROP_GATE_DID_NOT_RECEIVE_MANAGEMENT_RECEIPT")
                    fixture.lost_policy_reply = reply
                    (fixture.directory / "lost-policy-original-receipt.json").write_bytes(reply)
                    fixture.policy_lost.set()
                    self.close_connection = True
                    self.connection.shutdown(socket.SHUT_RDWR)
                    self.connection.close()
                except Exception as failure:
                    with fixture.lock:
                        fixture.errors.append(type(failure).__name__ + ":" + str(failure))
                    self.close_connection = True
                    try:
                        self.send_error(500, "Policy transport fixture rejected request")
                    except (OSError, ValueError):
                        pass

            def do_POST(self):
                try:
                    length = int(self.headers.get("Content-Length", "-1"))
                    require(0 <= length <= MAX_BODY, "PROVIDER_REQUEST_BOUND")
                    raw = self.rfile.read(length)
                    require(len(raw) == length, "TRUNCATED_PROVIDER_REQUEST")
                    if self.path == "/drop/v1/sessions":
                        require(fixture.upstream is not None and fixture.lost_reply is None, "DROP_GATE_REUSED")
                        status, reply = http("POST", fixture.upstream + "/v1/sessions",
                                             self.headers["Authorization"].removeprefix("Bearer "),
                                             self.headers["CFA-Command-Scope"], self.headers["Idempotency-Key"], raw)
                        require(status == 202, "DROP_GATE_DID_NOT_RECEIVE_ACCEPTED_RECEIPT")
                        fixture.lost_reply = reply
                        (fixture.directory / "lost-create-accepted.json").write_bytes(reply)
                        fixture.lost.set()
                        self.close_connection = True
                        self.connection.shutdown(socket.SHUT_RDWR)
                        self.connection.close()
                        return
                    require(self.path == "/v1/responses", "UNEXPECTED_PROVIDER_PATH")
                    require(self.headers.get("Authorization") == "Bearer " + fixture.model_token, "PROVIDER_CREDENTIAL_NOT_USED")
                    request = json.loads(raw)
                    reply = fixture.respond(request, raw)
                    self.send_response(200)
                    self.send_header("Content-Type", "application/json")
                    self.send_header("Content-Length", str(len(reply)))
                    self.end_headers()
                    self.wfile.write(reply)
                except Exception as failure:
                    with fixture.lock:
                        fixture.errors.append(type(failure).__name__ + ":" + str(failure))
                    self.close_connection = True
                    try:
                        self.send_error(500, "Protocol fixture rejected request")
                    except (OSError, ValueError):
                        pass

        self.server = ThreadingHTTPServer(("127.0.0.1", port), Handler)
        self.server.daemon_threads = False
        self.thread = threading.Thread(target=self.server.serve_forever, daemon=True)
        self.thread.start()
        self.uri = "http://127.0.0.1:" + str(self.server.server_port)

    @staticmethod
    def strings(value):
        if isinstance(value, str):
            return [value]
        if isinstance(value, list):
            return [text for item in value for text in ProtocolFixture.strings(item)]
        if isinstance(value, dict):
            return [text for item in value.values() for text in ProtocolFixture.strings(item)]
        return []

    def respond(self, request, raw):
        require(request.get("stream", False) is False and request.get("model") == "package-model", "PROVIDER_OPTIONS_CHANGED")
        inputs = request.get("input")
        require(isinstance(inputs, list), "PROVIDER_ORIGINAL_CONVERSATION_MISSING")
        users = [i for i, item in enumerate(inputs) if isinstance(item, dict) and item.get("role") == "user"]
        require(bool(users), "PROVIDER_USER_MISSING")
        start = users[-1]
        markers = re.findall(r"PACKAGE_[A-Z0-9_]+", " ".join(self.strings(inputs[start])))
        require(len(set(markers)) == 1, "PROVIDER_TURN_MARKER_MISSING")
        marker = markers[0]
        outputs = [item for item in inputs[start + 1:] if item.get("type") == "function_call_output"]
        require(len(outputs) <= 2, "PROVIDER_TOOL_ROUND_COUNT")
        for index, item in enumerate(outputs):
            document_id = ("shipping", "returns")[index]
            require(item.get("call_id") == marker.lower() + "_" + str(index), "PROVIDER_ORIGINAL_CALL_ID_CHANGED")
            original = {"documentId": document_id, **DOCUMENTS[document_id]}
            decoded = []
            for value in self.strings(item.get("output")):
                try:
                    decoded.append(json.loads(value))
                except (json.JSONDecodeError, TypeError):
                    pass
            require(original in decoded, "PROVIDER_DID_NOT_RECEIVE_ORIGINAL_DOCUMENT_RESULT")
        step = len(outputs)
        with self.lock:
            pair = (marker, step)
            self.steps[pair] = self.steps.get(pair, 0) + 1
            require(self.steps[pair] == 1, "UNEXPECTED_PROVIDER_RETRY")
            index = len(self.requests)
            self.requests.append({"marker": marker, "step": step, "requestSha256": hashlib.sha256(raw).hexdigest()})
            (self.directory / ("provider-request-%02d.json" % index)).write_bytes(raw)
        if step < 2:
            tools = request.get("tools", [])
            require(any(item.get("name") == "lookup_document" for item in tools), "ACTUAL_TOOL_DECLARATION_MISSING")
            output = [{"id": "item_" + marker.lower() + str(step), "type": "function_call", "status": "completed",
                       "arguments": canonical({"documentId": ("shipping", "returns")[step]}).decode(),
                       "call_id": marker.lower() + "_" + str(step), "name": "lookup_document"}]
        else:
            output = [{"id": "message_" + marker.lower(), "type": "message", "status": "completed", "role": "assistant",
                       "content": [{"type": "output_text", "text": "PACKAGED_DOCUMENTS_VERIFIED " + marker,
                                    "annotations": [], "logprobs": []}]}]
        reply = {"id": "resp_" + marker.lower() + str(step), "object": "response", "created_at": 1,
                 "status": "completed", "model": "package-model", "output": output, "parallel_tool_calls": False,
                 "tools": [], "tool_choice": "auto", "usage": {"input_tokens": 1, "input_tokens_details": {"cached_tokens": 0, "cache_write_tokens": 0},
                    "output_tokens": 1, "output_tokens_details": {"reasoning_tokens": 0}, "total_tokens": 2}}
        return canonical(reply)

    def close(self):
        self.server.shutdown()
        self.server.server_close()
        self.thread.join(10)
        require(not self.thread.is_alive(), "FIXTURE_SHUTDOWN_UNCONFIRMED")


class ServiceProcess:
    GRACE_SECONDS = 30
    KILL_SECONDS = 10

    def __init__(self, log):
        # Publish this owner to the caller before acquiring process or reader resources.
        self.log_path = log
        self.log = self.process = self.reader = None
        self.ready = threading.Event()
        self.uri = None
        self.reader_failed = False

    def start(self, command, cwd, environment):
        self.log = self.log_path.open("wb")
        self.process = subprocess.Popen(command, cwd=cwd, env=environment, stdout=subprocess.PIPE,
                                        stderr=subprocess.STDOUT, start_new_session=True)

        def capture():
            try:
                for line in iter(self.process.stdout.readline, b""):
                    self.log.write(line)
                    self.log.flush()
                    if line.startswith(b"READY "):
                        value = line[6:].decode("ascii").strip()
                        if re.fullmatch(r"http://127\.0\.0\.1:[0-9]+/?", value):
                            self.uri = value.rstrip("/")
                            self.ready.set()
            except Exception:
                self.reader_failed = True
            finally:
                self.ready.set()
        self.reader = threading.Thread(target=capture, daemon=True)
        self.reader.start()
        if not self.ready.wait(90) or self.uri is None or self.process.poll() is not None:
            raise RuntimeError("SERVICE_NOT_READY")

    def group_exists(self):
        try:
            os.killpg(self.process.pid, 0)
            return True
        except ProcessLookupError:
            return False
        except PermissionError:
            # Lack of permission is not evidence that the owned group has exited.
            return True

    def signal_group(self, value):
        try:
            os.killpg(self.process.pid, value)
        except (ProcessLookupError, PermissionError):
            # Only the subsequent group/leader/reader observations establish settlement.
            pass

    def wait_settled(self, seconds, *, deadline=None):
        if deadline is None:
            deadline = time.monotonic() + seconds
        while True:
            self.process.poll()
            if self.process.returncode is not None and not self.group_exists() \
                    and (self.reader is None or not self.reader.is_alive()):
                return True
            remaining = deadline - time.monotonic()
            if remaining <= 0:
                return False
            time.sleep(min(remaining, 0.05))

    def stop(self, strict=True):
        if self.process is None:
            if self.log is not None:
                self.log.close()
            return
        # One stop attempt owns both deadlines, including interrupted waits.
        started = time.monotonic()
        grace_deadline = started + self.GRACE_SECONDS
        kill_deadline = grace_deadline + self.KILL_SECONDS
        failures = []

        def attempt(action):
            try:
                return action()
            except BaseException as failure:
                failures.append(failure)
                return None

        def settled_until(deadline):
            while True:
                try:
                    return self.wait_settled(0, deadline=deadline)
                except BaseException as failure:
                    failures.append(failure)
                    if isinstance(failure, Exception) or time.monotonic() >= deadline:
                        return False

        running = attempt(self.process.poll) is None
        attempt(lambda: self.signal_group(signal.SIGTERM))
        timed_out = not settled_until(grace_deadline)
        settled = not timed_out
        if timed_out:
            attempt(lambda: self.signal_group(signal.SIGKILL))
            settled = settled_until(kill_deadline)
        if settled:
            # Only confirmed group, leader and reader settlement releases these handles.
            attempt(self.process.stdout.close)
            attempt(self.log.close)
        if not settled or strict and (not running or timed_out or self.reader_failed
                                      or self.process.returncode not in (0, 143, -signal.SIGTERM)):
            failures.append(RuntimeError("SERVICE_SHUTDOWN_UNCONFIRMED"))
        if failures:
            failure = next((item for item in failures if not isinstance(item, Exception)), failures[0])
            secondary = tuple(item for item in failures if item is not failure)
            failure.cleanup_failures = tuple(getattr(failure, "cleanup_failures", ())) + secondary
            if hasattr(failure, "add_note"):
                for item in secondary:
                    failure.add_note("Owned process cleanup: " + type(item).__name__ + ": " + str(item))
            raise failure

def run(command, cwd, environment, log, timeout=120):
    result = subprocess.run(command, cwd=cwd, env=environment, stdout=subprocess.PIPE,
                            stderr=subprocess.STDOUT, timeout=timeout)
    log.write_bytes(result.stdout)
    require(result.returncode == 0, "PACKAGE_COMMAND_FAILED:" + log.name)
    return result.stdout


def libpq_dbname(database):
    """Encode a literal database name for psql's expanding -d argument."""
    return "dbname='" + database.replace("\\", "\\\\").replace("'", "\\'") + "'"


def libpq_environment(environment, password):
    """Use only explicit libpq settings, without changing the caller environment."""
    env = {key: value for key, value in environment.items() if not key.startswith("PG")}
    env["PGPASSWORD"] = password
    return env


def db_query(psql, environment, sql):
    url = environment["LONGO_PACKAGE_TEST_URL"]
    require(url.startswith("jdbc:postgresql://"), "POSTGRES_URL_REQUIRED")
    address = urlparse(url.removeprefix("jdbc:"))
    require(address.hostname in ("127.0.0.1", "localhost") and not address.query and not address.username,
            "ISOLATED_LOCAL_POSTGRES_REQUIRED")
    dbname = libpq_dbname(address.path.removeprefix("/"))
    env = libpq_environment(environment, environment["LONGO_PACKAGE_TEST_PASSWORD"])
    result = subprocess.run([psql, "-X", "-w", "-q", "-A", "-t", "-v", "ON_ERROR_STOP=1", "-h", address.hostname,
        "-p", str(address.port or 5432), "-U", environment["LONGO_PACKAGE_TEST_USER"], "-d", dbname],
        input=sql.encode(), stdout=subprocess.PIPE, stderr=subprocess.PIPE, env=env, timeout=20)
    require(result.returncode == 0, "SOURCE_ORACLE_QUERY_FAILED")
    return json.loads(result.stdout)


def db_snapshot(psql, environment):
    sql = """SELECT json_build_object(
      'nativeRuns',(SELECT count(*) FROM cf_durable_run WHERE run_id IN (SELECT run_id FROM cfa_durable_admission WHERE scope_id='package-read-execution')),
      'startedAttempts',(SELECT count(*) FROM cf_durable_effect_attempt WHERE started_at IS NOT NULL AND run_id IN (SELECT run_id FROM cfa_durable_admission WHERE scope_id='package-read-execution')),
      'snapshotCuts',(SELECT count(DISTINCT(scope_ref,revision,view_ref)) FROM cfa_session_output_snapshot
          WHERE scope_id='package-read-execution' AND parent_snapshot_ref IS NULL)
          + (SELECT count(*) FROM cfa_session_view_snapshot WHERE scope_id='package-read-execution'),
      'liveSnapshotCuts',(SELECT count(DISTINCT(scope_ref,revision,view_ref)) FROM cfa_session_output_snapshot
          WHERE scope_id='package-read-execution' AND parent_snapshot_ref IS NULL AND expires_at>statement_timestamp())
          + (SELECT count(*) FROM cfa_session_view_snapshot WHERE scope_id='package-read-execution'
             AND snapshot_expires_at>statement_timestamp()),
      'sessions',COALESCE((SELECT json_agg(json_build_object('sessionId',session_id,'scope',command_scope_ref,
        'releaseRef',release_ref,'creationPolicyRef',creation_policy_ref,'definitionDigest',definition_digest,'profileRef',profile_ref,'createCommandId',create_command_id)
        ORDER BY session_id) FROM cfa_durable_session_head WHERE scope_id='package-read-execution'),'[]'::json),
      'commands',COALESCE((SELECT json_agg(json_build_object('commandId',command_id,'scope',scope_ref,'key',command_key,
        'kind',kind,'receiptDigest',receipt_digest,'receiptBytes',encode(receipt_bytes,'hex')) ORDER BY command_id)
        FROM cfa_durable_command WHERE scope_id='package-read-execution'),'[]'::json),
      'turns',COALESCE((SELECT json_agg(json_build_object('turnId',s.turn_id,'sessionId',s.session_id,
        'releaseRef',s.release_ref,'state',s.state,'runId',s.run_id,'terminalKind',a.terminal_kind)
        ORDER BY s.turn_id) FROM cfa_durable_submission s LEFT JOIN cfa_durable_admission a ON a.run_id=s.run_id
        WHERE s.scope_id='package-read-execution'),'[]'::json));"""
    return db_query(psql, environment, sql)


def accepted(raw, kind):
    value = json.loads(raw)
    require(value.get("reply") == "accepted" and value["receipt"]["kind"] == kind, "ORIGINAL_RECEIPT_REQUIRED")
    return value["receipt"]


def found(raw):
    value = json.loads(raw)
    require(value.get("status") == "FOUND", "ORIGINAL_KEY_NOT_FOUND")
    return value["commandView"]["receipt"]


def verify_public_outputs(outputs, expected_tools, expected_answer):
    # Public output IDs identify the retained materials; call IDs are checked separately at the provider.
    require(outputs and outputs[-1][0]["kind"] == "MESSAGE", "ORIGINAL_FINAL_MESSAGE_REQUIRED")
    seen, tools = set(), []
    for index, (item, content) in enumerate(outputs):
        output_id = item["outputId"]
        require(isinstance(output_id, str) and output_id and output_id not in seen, "OUTPUT_ID_REUSED")
        seen.add(output_id)
        if item["kind"] == "TOOL_RESULT":
            # Both lookup fixtures and the refund handler expose the same JSON as text and structured data.
            structured = content.get("structuredJson")
            require(isinstance(structured, str) and content == {
                "schema": "compileflow-agent.tool-result-payload/v1",
                "parts": [{"type": "text", "text": structured}], "structuredJson": structured,
            }, "TOOL_CONTENT_SCHEMA")
            tools.append(json.loads(structured))
        else:
            # A function-only Responses turn can retain one empty assistant text before its tool result.
            final = index == len(outputs) - 1
            require(item["kind"] == "MESSAGE" and (final or outputs[index + 1][0]["kind"] == "TOOL_RESULT")
                    and content == {"schema": "compileflow-agent.message-payload/v1",
                                    "content": [{"type": "text", "text": expected_answer if final else ""}]},
                    "ORIGINAL_ASSISTANT_CONTENT_REQUIRED")
    require(tools == expected_tools, "ORIGINAL_TOOL_RESULTS_REQUIRED")


def check_turn(base, token, session, turn, marker, evidence):
    scope, session_id = session["scope"], session["sessionId"]
    path = "/v1/sessions/" + quote(session_id, safe="") + "/turns/" + quote(turn["turnId"], safe="")
    deadline = time.monotonic() + 90
    while True:
        status, raw = http("GET", base + path, token, scope)
        require(status == 200, "TURN_READ_FAILED")
        current = json.loads(raw)["turn"]
        if current["progress"]["state"] == "TERMINAL":
            break
        if time.monotonic() >= deadline or current["progress"]["state"] == "BLOCKED":
            (evidence / (marker + "-uncompleted-turn.json")).write_bytes(raw)
            raise RuntimeError("TURN_DID_NOT_TERMINATE")
        time.sleep(2.0)
    require(current["progress"]["termination"]["reason"] == "COMPLETED", "TURN_NOT_COMPLETED")
    (evidence / (marker + "-turn.json")).write_bytes(raw)
    outputs = []
    cursor = current["outputs"]["collectionRef"]
    page_number = 0
    while cursor is not None:
        status, raw = http("GET", base + path + "/outputs?cursor=" + quote(cursor, safe=""), token, scope)
        require(status == 200, "OUTPUT_PAGE_READ_FAILED")
        (evidence / (marker + "-outputs-%d.json" % page_number)).write_bytes(raw)
        page = json.loads(raw)
        for item in page["items"]:
            status, material = http("GET", base + "/v1/materials/" + quote(item["contentRef"], safe=""), token, scope)
            require(status == 200 and len(material) == int(item["byteLength"])
                    and "sha256:" + hashlib.sha256(material).hexdigest() == item["contentRef"], "OUTPUT_ORIGINAL_BYTES_MISSING")
            (evidence / (item["contentRef"][7:] + ".json")).write_bytes(material)
            outputs.append((item, json.loads(material)))
        cursor = page.get("nextPageRef")
        page_number += 1
        require(page_number <= 10, "OUTPUT_PAGE_BOUND")
    verify_public_outputs(outputs, [dict(documentId=name, **DOCUMENTS[name]) for name in ("shipping", "returns")],
                          "PACKAGED_DOCUMENTS_VERIFIED " + marker)
    # Existing public projection deliberately claims a partial known-effects boundary, including at terminal.
    require(current["effects"]["coverage"] == "PARTIAL" and int(current["effects"]["knownApplied"]) == 2
            and int(current["effects"]["unknown"]) == 0 and int(current["effects"]["pending"]) == 0
            and int(current["effects"]["knownNotApplied"]) == 0,
            "KNOWN_READ_EFFECTS_NOT_ADOPTED")
    return current

POLICY_PATH = "/v1/management/release-admission-policy"
COMMAND_PATH = "/v1/management/commands/"
MANAGEMENT_ACTOR = {"issuerId": "package-auth", "subjectId": "reader", "kind": "HUMAN"}


def digest(raw):
    return "sha256:" + hashlib.sha256(raw).hexdigest()


def policy(raw, revision, default, admitted):
    value = json.loads(raw)
    fields = {"schema", "domainRef", "revision", "defaultReleaseRef", "admittedReleaseRefs", "recordedAt", "origin"}
    require(set(value) == fields | ({"actor"} if revision > 1 else set()) and raw == canonical(value),
            "POLICY_CANONICAL_SHAPE_CHANGED")
    require(value["schema"] == "compileflow-agent.release-admission-policy/v1" and value["domainRef"] == EXECUTION
            and value["revision"] == str(revision) and value["defaultReleaseRef"] == default
            and value["admittedReleaseRefs"] == sorted(admitted)
            and value["origin"] == ("BOOTSTRAP" if revision == 1 else "COMMAND")
            and re.fullmatch(r"\d{4}-\d\d-\d\dT\d\d:\d\d:\d\d\.\d{6}Z", value["recordedAt"]),
            "ORIGINAL_POLICY_FIELDS_CHANGED")
    if revision > 1:
        require(value["actor"] == MANAGEMENT_ACTOR, "POLICY_STABLE_ACTOR_CHANGED")
    return value


def management_receipt(raw, key, update):
    value = json.loads(raw)
    require(raw == canonical(value) and set(value) == {"schema", "domainRef", "commandId", "commandKey", "actor",
                "intentDigest", "acceptedAt", "policyRef", "policy"}
            and value["schema"] == "compileflow-agent.management-command-receipt/v1"
            and value["domainRef"] == EXECUTION and value["commandKey"] == key and value["actor"] == MANAGEMENT_ACTOR,
            "MANAGEMENT_RECEIPT_SHAPE_OR_IDENTITY_CHANGED")
    original = policy(canonical(value["policy"]), int(update["expectedRevision"]) + 1,
                      update["defaultReleaseRef"], update["admittedReleaseRefs"])
    intent = {"schema": "compileflow-agent.release-admission-intent/v1", "domainRef": EXECUTION,
              "actor": MANAGEMENT_ACTOR, "request": update}
    require(value["policyRef"] == digest(canonical(original)) and value["intentDigest"] == digest(canonical(intent))
            and value["acceptedAt"] == original["recordedAt"] and value["commandId"].startswith("mgmt_"),
            "MANAGEMENT_RECEIPT_CONTENT_JOIN_FAILED")
    return value


def policy_facts(psql, environment):
    return db_query(psql, environment, """SELECT json_build_object(
      'head',(SELECT json_build_object('revision',revision,'policyRef',policy_ref)
        FROM cfa_release_admission_policy_head WHERE scope_id='package-read-execution'),
      'facts',COALESCE((SELECT json_agg(json_build_object('revision',revision,'origin',origin,
        'policyRef',policy_ref,'commandId',command_id,'key',command_key,'intentRef',intent_ref,'receiptRef',receipt_ref,
        'actorIssuer',actor_issuer,'actorSubject',actor_subject,'actorKind',actor_kind) ORDER BY revision)
        FROM cfa_release_admission_policy_fact WHERE scope_id='package-read-execution'),'[]'::json));""")


def dependency_source(psql, environment, release_ref):
    require(re.fullmatch(r"sha256:[0-9a-f]{64}", release_ref), "EXACT_RELEASE_REQUIRED")
    selected = "SELECT session_id FROM cfa_durable_session_head WHERE scope_id='package-read-execution' AND release_ref='" + release_ref[7:] + "'"
    session_filter = "scope_id='package-read-execution' AND session_id IN (" + selected + ")"
    runs = "SELECT run_id FROM cfa_durable_admission WHERE " + session_filter
    command_filter = "scope_id='package-read-execution' AND (owner_session_id IN (" + selected + ") OR created_session_id IN (" + selected + "))"
    groups = {
        "sessions": ("cfa_durable_session_head", session_filter, {"total": "true", "open": "lifecycle='OPEN'",
            "newWorkClosed": "lifecycle='NEW_WORK_CLOSED'", "sealed": "lifecycle='SEALED'", "receiptCoverageFull": "receipt_coverage='FULL'"}),
        "turns": ("cfa_durable_submission", session_filter, {"queued": "state='QUEUED'", "bound": "state='BOUND'", "terminal": "state='TERMINAL'"}),
        "runs": ("cf_durable_run", "run_id IN (" + runs + ")", {"nonTerminal": "status IN('RUNNABLE','RUNNING','WAITING')",
            "terminal": "status IN('SUCCEEDED','FAILED','CANCELLED')", "untagged": "execution_requirement_ref IS NULL"}),
        "effects": ("cf_durable_effect", "run_id IN (" + runs + ")", {"pending": "status='PENDING'", "running": "status='RUNNING'",
            "unknownOutcome": "unknown_since IS NOT NULL", "reconciling": "status='RUNNING' AND running_operation='RECONCILE'", "reviewRequired": "review_required_at IS NOT NULL"}),
        "interactions": ("cfa_durable_inbox", session_filter + " AND interaction_id IS NOT NULL", {"open": "interaction_state='OPEN'",
            "responding": "interaction_state='RESPONDING'", "closedKnowledgeUnknown": "interaction_state='CLOSED' AND close_basis='TARGET_CLOSED_KNOWLEDGE_UNKNOWN'"}),
        "commands": ("cfa_durable_command", command_filter, {"pending": "application='PENDING'", "unknown": "application='UNKNOWN'", "unclosedClaims": "NOT claim_closed"}),
    }
    def count(table, where):
        return "(SELECT count(*)::text FROM " + table + " WHERE " + where + ")"
    def obj(fields):
        return "json_build_object(" + ",".join("'" + k + "'," + v for k, v in fields.items()) + ")"
    fields = {name: obj({key: count(table, "(" + where + ") AND (" + predicate + ")")
                for key, predicate in predicates.items()}) for name, (table, where, predicates) in groups.items()}
    fields["activeWaits"] = count("cf_durable_wait", "run_id IN (" + runs + ") AND status='ACTIVE'")
    native = "cfa_durable_admission a JOIN cf_durable_run n USING(run_id)"
    fields["projection"] = obj({
        "laggingRuns": count(native, "a.run_id IN (" + runs + ") AND a.projected_seq<n.last_emission_seq"),
        "unsettledTerminalRuns": count(native, "a.run_id IN (" + runs + ") AND n.completed_at IS NOT NULL AND a.settled_at IS NULL"),
        "unreleasedAdmissions": count("cfa_durable_admission", session_filter + " AND released_at IS NULL"),
        "pendingOutbox": count("cf_durable_outbox", "run_id IN (" + runs + ") AND status='PENDING'"),
        "deliveringOutbox": count("cf_durable_outbox", "run_id IN (" + runs + ") AND status='DELIVERING'")})
    # All four original owner kinds; no invented domain/Release owner or whole-PARENT retention.
    roots = """WITH s AS (SELECT * FROM cfa_durable_session_head WHERE scope_id='package-read-execution' AND release_ref='""" + release_ref[7:] + """'), owners AS (
      SELECT command_scope_ref scope_ref,'SESSION' owner_kind,session_id owner_id FROM s
      UNION SELECT s.command_scope_ref,'TURN',t.turn_id FROM s JOIN cfa_durable_submission t USING(scope_id,session_id)
      UNION SELECT c.scope_ref,'COMMAND',c.command_id FROM s JOIN cfa_durable_command c ON c.scope_id=s.scope_id
        AND (c.owner_session_id=s.session_id OR c.created_session_id=s.session_id)
      UNION SELECT s.command_scope_ref,'INTERACTION',i.interaction_id FROM s JOIN cfa_durable_inbox i USING(scope_id,session_id)
        WHERE i.interaction_id IS NOT NULL), roots AS (
      SELECT r.tenant,r.digest FROM cfa_durable_material_root r JOIN owners o USING(scope_ref,owner_kind,owner_id)) """
    fields["retention"] = "(SELECT json_build_object('materialRoots',count(*)::text,'distinctContentObjects',count(DISTINCT(tenant,digest))::text) FROM roots)"
    return db_query(psql, environment, roots + "SELECT " + obj(fields))


def check_dependencies(base, token, release_ref, current, psql, environment, evidence, label):
    deadline = time.monotonic() + 30
    while True:
        before = dependency_source(psql, environment, release_ref)
        # URI contract requires the exact raw digest; percent-encoded ':' is a different invalid path.
        status, raw = http("GET", base + "/v1/management/releases/" + release_ref + "/dependencies", token)
        require(status == 200, "RELEASE_DEPENDENCIES_READ_FAILED")
        value = json.loads(raw)
        require(raw == canonical(value) and set(value) == {"schema", "domainRef", "releaseRef", "source", "local", "coverage"}
                and value["schema"] == "compileflow-agent.release-dependencies/v1" and value["domainRef"] == EXECUTION
                and value["releaseRef"] == release_ref and value["coverage"] == "SOURCE_DATABASE_ONLY", "DEPENDENCY_BOUNDARY_CHANGED")
        local = value["local"]
        require(local["serviceState"] == "RUNNING" and local["routingMode"] == "REGISTERED"
                and local["registeredRequirementCount"] == "1" and local["qualification"] == "NOT_EVALUATED",
                "DEPENDENCY_LOCAL_OBSERVATION_OVERCLAIMED")
        after = dependency_source(psql, environment, release_ref)
        if before == after:
            observed = dict(value["source"])
            require(observed.pop("policy") == {"policyRef": digest(canonical(current)), "revision": current["revision"],
                "admittedForNewSessions": release_ref in current["admittedReleaseRefs"],
                "defaultForNewSessions": release_ref == current["defaultReleaseRef"]}, "DEPENDENCY_POLICY_JOIN_FAILED")
            observed.pop("observedAt")
            require(observed == before, "EXACT_RELEASE_DEPENDENCY_SQL_MISMATCH")
            (evidence / (label + "-dependencies.json")).write_bytes(raw)
            write_json(evidence / (label + "-dependencies-source.json"), before)
            return value
        require(time.monotonic() < deadline, "DEPENDENCY_SOURCE_DID_NOT_STABILIZE")
        time.sleep(0.1)


def exercise_management(base, fixture, r1, r2, business_token, admin_token, parent, psql, environment, evidence):
    until = time.monotonic() + 30
    while True:
        settled = dependency_source(psql, environment, r1)
        if settled["runs"]["nonTerminal"] == "0" and all(v == "0" for v in settled["projection"].values()):
            break
        require(time.monotonic() < until, "ORIGINAL_RUN_NOT_SETTLED_BEFORE_MANAGEMENT")
        time.sleep(0.1)
    before = db_snapshot(psql, environment)
    calls = len(fixture.requests)
    status, raw = http("GET", base + POLICY_PATH, admin_token)
    require(status == 200, "BOOTSTRAP_POLICY_READ_FAILED")
    policy(raw, 1, r1, [r1, r2])
    (evidence / "management-bootstrap-policy.json").write_bytes(raw)
    for method, key, body in [("GET", None, None), ("PUT", "business-cannot-promote",
            canonical({"expectedRevision": "1", "defaultReleaseRef": r2, "admittedReleaseRefs": [r2]}))]:
        status, denied = http(method, base + POLICY_PATH, business_token, key=key, body=body)
        require(status == 401 and json.loads(denied)["error"]["code"] == "UNAUTHENTICATED",
                "BUSINESS_TOKEN_ACQUIRED_MANAGEMENT_AUTHORITY")
        (evidence / ("management-business-token-refused-" + method.lower() + ".json")).write_bytes(denied)
    updates = [
        ("package-policy-promote", {"expectedRevision": "1", "defaultReleaseRef": r2, "admittedReleaseRefs": [r2]}),
        ("package-policy-lost", {"expectedRevision": "2", "defaultReleaseRef": r1, "admittedReleaseRefs": sorted([r1, r2])}),
        ("package-policy-final", {"expectedRevision": "3", "defaultReleaseRef": r2, "admittedReleaseRefs": [r2]})]
    receipts = []
    for index, (key, update) in enumerate(updates):
        if index == 1:
            try:
                http("PUT", fixture.uri + "/drop" + POLICY_PATH, admin_token, key=key, body=canonical(update))
                raise RuntimeError("MANAGEMENT_REPLY_WAS_NOT_LOST")
            except (RemoteDisconnected, ConnectionResetError):
                pass
            require(fixture.policy_lost.wait(10), "POLICY_RECEIPT_NOT_OBSERVED_BEFORE_DROP")
            raw = fixture.lost_policy_reply
        else:
            status, raw = http("PUT", base + POLICY_PATH, admin_token, key=key, body=canonical(update))
            require(status == 200, "MANAGEMENT_CAS_UPDATE_FAILED")
        receipts.append(management_receipt(raw, key, update))
        (evidence / (key + "-receipt.json")).write_bytes(raw)
    current = receipts[-1]["policy"]
    status, raw = http("GET", base + POLICY_PATH, admin_token)
    require(status == 200 and raw == canonical(current), "CURRENT_POLICY_DID_NOT_ADVANCE_TO_FOUR")
    (evidence / "management-current-policy.json").write_bytes(raw)
    lost_key, lost_update = updates[1]
    for method, path, key, body in [("GET", COMMAND_PATH + lost_key, None, None),
            ("PUT", POLICY_PATH, lost_key, canonical(lost_update))]:
        status, raw = http(method, base + path, admin_token, key=key, body=body)
        require(status == 200 and raw == fixture.lost_policy_reply, "ORIGINAL_MANAGEMENT_RECEIPT_REPLACED_BY_CURRENT_POLICY")
        (evidence / ("management-lost-recovered-" + method.lower() + ".json")).write_bytes(raw)
    status, raw = http("POST", base + "/v1/sessions", business_token, parent, "package-closed-release", canonical({"releaseRef": r1}))
    error = json.loads(raw).get("error", {})
    require(status == 409 and error.get("code") == "PRECONDITION_FAILED" and error.get("phase") == "ADMIT"
            and error.get("admissionKnowledge") == "NOT_ACCEPTED_THIS_ATTEMPT", "CLOSED_RELEASE_NOT_DEFINITIVELY_REJECTED")
    (evidence / "closed-release-refused.json").write_bytes(raw)
    original = policy_facts(psql, environment)
    require(original["head"] == {"revision": 4, "policyRef": digest(canonical(current))[7:]}
            and len(original["facts"]) == 4, "MANAGEMENT_SOURCE_REVISION_OR_KEY_COUNT_CHANGED")
    for fact, receipt in zip(original["facts"][1:], receipts):
        require(fact["revision"] == int(receipt["policy"]["revision"]) and fact["origin"] == "COMMAND"
                and fact["key"] == receipt["commandKey"] and fact["commandId"] == receipt["commandId"]
                and fact["actorIssuer"] == MANAGEMENT_ACTOR["issuerId"] and fact["actorSubject"] == MANAGEMENT_ACTOR["subjectId"]
                and fact["actorKind"] == MANAGEMENT_ACTOR["kind"] and fact["policyRef"] == receipt["policyRef"][7:]
                and fact["receiptRef"] == digest(canonical(receipt))[7:] and fact["intentRef"] == receipt["intentDigest"][7:],
                "ORIGINAL_MANAGEMENT_FACT_RECEIPT_JOIN_FAILED")
    write_json(evidence / "management-original-facts.json", original)
    for release, label in [(r1, "management-r1"), (r2, "management-r2")]:
        check_dependencies(base, admin_token, release, current, psql, environment, evidence, label)
    after = db_snapshot(psql, environment)
    for name in ("sessions", "commands", "turns", "nativeRuns", "startedAttempts"):
        require(after[name] == before[name], "MANAGEMENT_CHANGED_BUSINESS_FACTS_OR_EXECUTED_WORK")
    require(len(fixture.requests) == calls and not fixture.errors, "MANAGEMENT_CALLED_PROVIDER")
    write_json(evidence / "management-business-before.json", before)
    write_json(evidence / "management-business-after.json", after)
    return current, original



def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--runtime", type=Path, required=True)
    parser.add_argument("--output", type=Path, required=True)
    parser.add_argument("--psql", default=shutil.which("psql"))
    args = parser.parse_args()
    require(args.psql is not None, "PSQL_REQUIRED")
    environment = dict(os.environ)
    for name in ("LONGO_PACKAGE_TEST_URL", "LONGO_PACKAGE_TEST_USER", "LONGO_PACKAGE_TEST_PASSWORD"):
        require(bool(environment.get(name)), "MISSING_DATABASE_ENVIRONMENT")
    output = args.output.resolve()
    checkout = Path(__file__).resolve().parent.parent
    require(not output.is_relative_to(checkout), "CONSUMER_MUST_RUN_OUTSIDE_CHECKOUT")
    output.mkdir(parents=True, exist_ok=False)
    work = output / "consumer"
    work.mkdir()
    evidence = output / "evidence"
    evidence.mkdir()
    runtime = work / "runtime"
    runtime.mkdir()
    original = args.runtime.resolve(strict=True)
    shutil.copytree(original / "lib", runtime / "lib", symlinks=False)
    shutil.copytree(original / "bin", runtime / "bin", symlinks=False)
    shutil.copy2(original / "classpath.list", runtime / "classpath.list")
    hashes = {}
    for path in runtime.rglob("*"):
        if path.is_file():
            relative = path.relative_to(runtime)
            artifact_digest = hashlib.sha256(path.read_bytes()).hexdigest()
            require(artifact_digest == hashlib.sha256((original / relative).read_bytes()).hexdigest(), "PACKAGE_COPY_CHANGED_BYTES")
            hashes[str(relative)] = artifact_digest
    write_json(evidence / "runtime-files.json", hashes)
    for name in ("LONGO_PACKAGE_MODEL_SECRET", "LONGO_PACKAGE_USER_TOKEN", "LONGO_PACKAGE_ADMIN_TOKEN"):
        environment[name] = secrets.token_urlsafe(32)
    environment["LONGO_PACKAGE_INBOX_KEY"] = base64.b64encode(secrets.token_bytes(32)).decode()
    environment["LONGO_PACKAGE_MATERIAL_KEY"] = base64.b64encode(secrets.token_bytes(32)).decode()
    fixture = ProtocolFixture(evidence, environment["LONGO_PACKAGE_MODEL_SECRET"])
    serving = None
    report = {"passed": False, "scope": "READ_PREVIEW_PACKAGE_CONSUMPTION", "runtimeFiles": len(hashes)}
    success = False
    try:
        spec = {"schema": "cfa.example.read-release-spec/v1", "definitionVersion": "package-v1",
                "instructions": "Read the two original published documents before answering.", "source": SCOPE,
                "model": {"endpointUri": fixture.uri + "/v1/", "modelId": "package-model", "endpointAuthorityId": "package-provider",
                    "accountId": "package-account", "credential": {"authorityId": "package-secrets", "logicalId": "model"}},
                "documents": DOCUMENTS, "modelResponseWindowMillis": "30000", "toolTimeoutMillis": "5000"}
        spec_path, bundle = work / "read-spec.json", work / "release"
        write_json(spec_path, spec)
        launcher = str(runtime / "bin/longo")
        prepared = json.loads(run([launcher, "prepare", "read", str(spec_path), str(bundle)], work, environment,
                                  evidence / "prepare.log").splitlines()[-1])
        require(prepared["qualification"] == "NOT_EVALUATED", "PREPARE_MUST_NOT_GRANT_QUALIFICATION")
        release_ref = prepared["releaseRef"]
        inspected = json.loads(run([launcher, "inspect", str(bundle)], work, environment, evidence / "inspect.log").splitlines()[-1])
        require(prepared == inspected, "PREPARED_BUNDLE_DID_NOT_ROUND_TRIP")
        second_spec = dict(spec, definitionVersion="package-v2")
        second_path, second_bundle = work / "read-spec-v2.json", work / "release-v2"
        write_json(second_path, second_spec)
        prepared2 = json.loads(run([launcher, "prepare", "read", str(second_path), str(second_bundle)], work, environment,
                                   evidence / "prepare-v2.log").splitlines()[-1])
        release2 = prepared2["releaseRef"]
        require(prepared2["qualification"] == "NOT_EVALUATED" and release2 != release_ref, "SECOND_REAL_RELEASE_REQUIRED")
        inspected2 = json.loads(run([launcher, "inspect", str(second_bundle)], work, environment,
                                   evidence / "inspect-v2.log").splitlines()[-1])
        require(prepared2 == inspected2, "SECOND_BUNDLE_DID_NOT_ROUND_TRIP")
        source = {"url": environment["LONGO_PACKAGE_TEST_URL"], "user": environment["LONGO_PACKAGE_TEST_USER"],
                  "password": {"env": "LONGO_PACKAGE_TEST_PASSWORD"}}
        # Validate the exact loopback test database before any migration.
        target = db_query(args.psql, environment, "SELECT json_build_object('database',current_database());")
        expected_database = urlparse(source["url"].removeprefix("jdbc:")).path.removeprefix("/")
        require(target == {"database": expected_database}, "EXACT_TEST_DATABASE_REQUIRED")
        write_json(evidence / "database-preflight.json", target)
        installation = work / "install.json"
        write_json(installation, {"schema": "cfa.managed-starter-install/v1", "source": source})
        run([launcher, "admin-install", str(installation)], work, environment, evidence / "install.log")
        initial = db_snapshot(args.psql, environment)
        require(not initial["sessions"] and not initial["commands"] and not initial["turns"], "FRESH_TEST_SCOPE_REQUIRED")
        state = work / "state"
        state.mkdir()
        actor = {"issuer": "package-auth", "subject": "reader", "kind": "HUMAN"}
        config = {"schema": "cfa.managed-starter/v1", "application": "read", "mode": "PREVIEW", "scope": SCOPE,
            "executionScope": EXECUTION, "source": source, "stateDirectory": str(state),
            "inboxKey": {"env": "LONGO_PACKAGE_INBOX_KEY"},
            "material": {"namespace": "package-material", "keyAuthorityId": "package-keys", "writeKeyId": "v1",
                "keys": [{"keyId": "v1", "secret": {"env": "LONGO_PACKAGE_MATERIAL_KEY"}}]},
            "releases": [{"bundle": str(bundle), "modelSecret": {"env": "LONGO_PACKAGE_MODEL_SECRET"}},
                         {"bundle": str(second_bundle), "modelSecret": {"env": "LONGO_PACKAGE_MODEL_SECRET"}}],
            "defaultReleaseRef": release_ref,
            "auth": {"business": [{"actor": actor, "ownerBindingRef": "sha256:" + hashlib.sha256(b"package-owner").hexdigest(),
                "permissions": ["CREATE_SESSION", "SUBMIT", "READ"], "tokens": [{"env": "LONGO_PACKAGE_USER_TOKEN"}]}],
                "management": [{"actor": actor, "permissions": ["READ_OPERATIONS", "UPDATE_PUBLICATION_POLICY"],
                                "tokens": [{"env": "LONGO_PACKAGE_ADMIN_TOKEN"}]}], "approvers": []},
            "listen": {"host": "127.0.0.1", "port": 0}}
        config_path = work / "serve.json"
        write_json(config_path, config)
        serving = ServiceProcess(evidence / "service-1.log")
        serving.start([launcher, "serve", str(config_path)], work, environment)
        token = environment["LONGO_PACKAGE_USER_TOKEN"]
        status, raw = http("GET", serving.uri + "/v1/session-scope", token)
        require(status == 200, "PARENT_SCOPE_READ_FAILED")
        (evidence / "parent-scope.json").write_bytes(raw)
        parent = json.loads(raw)["scope"]
        fixture.upstream = serving.uri
        try:
            http("POST", fixture.uri + "/drop/v1/sessions", token, parent, "package-create", b"{}")
            raise RuntimeError("CREATE_REPLY_WAS_NOT_LOST")
        except (RemoteDisconnected, ConnectionResetError):
            pass
        require(fixture.lost.wait(10), "ACCEPTED_REPLY_NOT_OBSERVED_BEFORE_DROP")
        original_create = accepted(fixture.lost_reply, "CREATE_SESSION")
        status, raw = http("GET", serving.uri + "/v1/session-creations/commands", token, parent, "package-create")
        require(status == 200 and found(raw) == original_create, "LOST_CREATE_DID_NOT_RECOVER_ORIGINAL_RECEIPT")
        (evidence / "recovered-create.json").write_bytes(raw)
        status, raw = http("POST", serving.uri + "/v1/sessions", token, parent, "package-create", b"{}")
        require(status == 202 and raw == fixture.lost_reply, "CREATE_REPLAY_CHANGED_ACCEPTED_BYTES")
        session = original_create["result"]["sessionRef"]
        first_submit = None
        final_policy = management_facts = None
        for index, marker in enumerate(("PACKAGE_HTTP_FIRST", "PACKAGE_HTTP_RESTART")):
            if index == 1:
                final_policy, management_facts = exercise_management(serving.uri, fixture, release_ref, release2, token,
                    environment["LONGO_PACKAGE_ADMIN_TOKEN"], parent, args.psql, environment, evidence)
                status, raw = http("POST", serving.uri + "/v1/sessions", token, parent, "package-create", b"{}")
                require(status == 202 and raw == fixture.lost_reply, "CLOSED_RELEASE_CHANGED_ORIGINAL_CREATE_REPLAY")
                before = db_snapshot(args.psql, environment)
                write_json(evidence / "before-restart.json", before)
                serving.stop()
                serving = None
                serving = ServiceProcess(evidence / "service-2.log")
                serving.start([launcher, "serve", str(config_path)], work, environment)
                status, raw = http("GET", serving.uri + "/v1/session-creations/commands", token, parent, "package-create")
                require(status == 200 and found(raw) == original_create, "NEW_JVM_CHANGED_CREATE_RECEIPT")
                status, raw = http("GET", serving.uri + "/v1/sessions/" + session["sessionId"] + "/commands", token,
                                   session["scope"], "package-submit-0")
                require(status == 200 and found(raw) == first_submit, "NEW_JVM_CHANGED_SUBMIT_RECEIPT")
                after = db_snapshot(args.psql, environment)
                require(after["commands"] == before["commands"] and after["sessions"] == before["sessions"],
                        "RESTART_CHANGED_ORIGINAL_ACCEPTANCE_FACTS")
                write_json(evidence / "after-restart.json", after)
                # The unchanged config still bootstraps R1; persisted revision 4 must win in the new JVM.
                status, raw = http("GET", serving.uri + POLICY_PATH, environment["LONGO_PACKAGE_ADMIN_TOKEN"])
                require(status == 200 and raw == canonical(final_policy), "OLD_BOOTSTRAP_OVERWROTE_CURRENT_POLICY")
                (evidence / "management-restarted-policy.json").write_bytes(raw)
                status, raw = http("GET", serving.uri + COMMAND_PATH + "package-policy-lost", environment["LONGO_PACKAGE_ADMIN_TOKEN"])
                require(status == 200 and raw == fixture.lost_policy_reply, "NEW_JVM_LOST_ORIGINAL_MANAGEMENT_RECEIPT")
                (evidence / "management-restarted-original-receipt.json").write_bytes(raw)
                require(policy_facts(args.psql, environment) == management_facts, "RESTART_CHANGED_ORIGINAL_MANAGEMENT_FACTS")
            body = canonical({"input": {"content": [{"type": "text", "text": marker + " Read shipping and returns."}]}})
            status, raw = http("POST", serving.uri + "/v1/sessions/" + session["sessionId"] + "/turns", token,
                               session["scope"], "package-submit-" + str(index), body)
            require(status == 202, "SUBMIT_NOT_ACCEPTED")
            receipt = accepted(raw, "SUBMIT")
            (evidence / (marker + "-accepted.json")).write_bytes(raw)
            turn = receipt["result"]["turnRef"]
            require(turn["sessionRef"] == session, "TURN_SESSION_CHANGED")
            check_turn(serving.uri, token, session, turn, marker, evidence)
            if index == 0:
                first_submit = receipt
        snapshot = db_snapshot(args.psql, environment)
        write_json(evidence / "source-after-http.json", snapshot)
        require(len(snapshot["sessions"]) == 1 and snapshot["sessions"][0]["releaseRef"] == release_ref[7:],
                "HTTP_CREATE_OR_RELEASE_IDENTITY_CHANGED")
        require(len(snapshot["commands"]) == 3 and len(snapshot["turns"]) == 2
                and all(t["terminalKind"] == "SUCCEEDED" and t["releaseRef"] == release_ref[7:] for t in snapshot["turns"]),
                "SOURCE_ORIGINAL_RUN_ORACLE_FAILED")
        require(not fixture.errors, "PROVIDER_PROTOCOL_ORACLE_FAILED")
        require(len(fixture.requests) == 6, "HTTP_PROVIDER_ENTRY_COUNT_CHANGED")
        classpath = os.pathsep.join(str(runtime / line) for line in (runtime / "classpath.list").read_text().splitlines())
        java = str(Path(environment["JAVA_HOME"]) / "bin/java") if environment.get("JAVA_HOME") else "java"
        client_environment = {key: value for key, value in environment.items()
                              if key in ("PATH", "JAVA_HOME", "LANG", "LC_ALL", "TZ", "TMPDIR", "SYSTEMROOT")}
        client_environment["LONGO_PACKAGE_USER_TOKEN"] = token
        java_output = run([java, "-cp", classpath, "io.github.ohyusu.longo.example.managed.ManagedClientExample",
                          serving.uri, "LONGO_PACKAGE_USER_TOKEN", "package-auth", "reader", "HUMAN",
                          "package-java-create", "package-java-submit", "PACKAGE_JAVA Read shipping and returns."],
                         work, client_environment, evidence / "java-consumer.log", timeout=180)
        java_events = [json.loads(line) for line in java_output.splitlines() if line.startswith(b"{")]
        require(any(e.get("event") == "TURN_OBSERVED" and e.get("termination") == "COMPLETED" for e in java_events),
                "JAVA_CLIENT_DID_NOT_COMPLETE")
        require(sum(e.get("event") == "TOOL_RESULT" for e in java_events) == 2
                and any(e.get("event") == "MESSAGE" and e.get("text") == "PACKAGED_DOCUMENTS_VERIFIED PACKAGE_JAVA" for e in java_events),
                "JAVA_CLIENT_TYPED_CONTENT_MISSING")
        final = db_snapshot(args.psql, environment)
        write_json(evidence / "source-after-java.json", final)
        require(len(final["sessions"]) == 2 and len(final["commands"]) == 5 and len(final["turns"]) == 3
                and all(t["terminalKind"] == "SUCCEEDED" for t in final["turns"]), "JAVA_SOURCE_ORACLE_FAILED")
        original_sessions = [s for s in final["sessions"] if s["sessionId"] == session["sessionId"]]
        new_sessions = [s for s in final["sessions"] if s["sessionId"] != session["sessionId"]]
        require(len(original_sessions) == len(new_sessions) == 1 and original_sessions[0]["releaseRef"] == release_ref[7:]
                and new_sessions[0]["releaseRef"] == release2[7:]
                and new_sessions[0]["creationPolicyRef"] == digest(canonical(final_policy))[7:]
                and sum(t["releaseRef"] == release_ref[7:] for t in final["turns"]) == 2
                and sum(t["releaseRef"] == release2[7:] for t in final["turns"]) == 1,
                "ORIGINAL_SESSION_OR_NEW_DEFAULT_RELEASE_ROUTING_CHANGED")
        management_before = db_snapshot(args.psql, environment)
        for release, label in [(release_ref, "final-r1"), (release2, "final-r2")]:
            observed = check_dependencies(serving.uri, environment["LONGO_PACKAGE_ADMIN_TOKEN"], release, final_policy,
                args.psql, environment, evidence, label)
            require(observed["source"]["sessions"]["total"] == "1"
                    and observed["source"]["runs"]["terminal"] == ("2" if release == release_ref else "1"),
                    "PER_RELEASE_SESSION_OR_RUN_INVENTORY_CHANGED")
        management_after = db_snapshot(args.psql, environment)
        require(all(management_before[k] == management_after[k] for k in ("sessions", "commands", "turns", "nativeRuns", "startedAttempts")),
                "FINAL_MANAGEMENT_READ_EXECUTED_BUSINESS_WORK")
        require(policy_facts(args.psql, environment) == management_facts, "BUSINESS_WORK_CHANGED_MANAGEMENT_FACTS")
        write_json(evidence / "management-final-facts.json", management_facts)
        require(not fixture.errors and len(fixture.requests) == 9, "COMBINED_PROVIDER_ORACLE_FAILED")
        report.update({"releaseRef": release_ref, "release2Ref": release2, "sessions": 2, "turns": 3,
                       "managementOperations": ["CURRENT_POLICY", "REPLACE_POLICY", "COMMAND", "RELEASE_DEPENDENCIES"],
                       "policyRevision": 4, "managementCommands": 3, "managementLostReplyOriginalBytes": True,
                       "managementNoBusinessExecution": True, "businessTokenHasNoManagementAuthority": True,
                       "oldBootstrapPreservesPolicy": True, "newSessionUsesR2OldSessionKeepsR1": True,
                       "exactReleaseDependenciesAgainstSql": True,
                       "actualProviderRequests": 9, "actualToolResults": 6, "retainedSnapshotCuts": final["snapshotCuts"],
                       "liveSnapshotCuts": final["liveSnapshotCuts"], "effectsCoverage": "PARTIAL", "publicJavaClient": True,
                       "createReplyLostAfterAccepted": True, "sameKeyOriginalReceipt": True,
                       "newJvmOriginalSessionContinued": True, "productionQualification": "NOT_GRANTED",
                       "realModelTaskQuality": "NOT_MEASURED", "inFlightUnknownRecovery": "NOT_TESTED"})
        success = True
    finally:
        primary_failed = sys.exc_info()[0] is not None
        cleanup_failed = False
        if serving is not None:
            try:
                serving.stop()
            except Exception:
                cleanup_failed = True
        try:
            fixture.close()
        except Exception:
            cleanup_failed = True
        secret_values = [environment[name].encode() for name in ("LONGO_PACKAGE_TEST_PASSWORD", "LONGO_PACKAGE_MODEL_SECRET",
            "LONGO_PACKAGE_USER_TOKEN", "LONGO_PACKAGE_ADMIN_TOKEN", "LONGO_PACKAGE_INBOX_KEY", "LONGO_PACKAGE_MATERIAL_KEY")]
        secret_leak = any(secret in path.read_bytes() for path in evidence.iterdir() if path.is_file() for secret in secret_values)
        report["secretLeakInEvidence"] = secret_leak
        report["passed"] = success and not primary_failed and not cleanup_failed and not secret_leak and not fixture.errors
        report["cleanupConfirmed"] = not cleanup_failed
        write_json(evidence / "provider-oracle.json", {"requests": fixture.requests, "errors": fixture.errors})
        write_json(output / "result.json", report)
        if (cleanup_failed or secret_leak) and not primary_failed:
            raise RuntimeError("SERVICE_CLEANUP_OR_EVIDENCE_UNCONFIRMED")
        if not primary_failed and fixture.errors:
            raise RuntimeError("PROVIDER_PROTOCOL_FAILED")
    print(json.dumps(report, sort_keys=True))


if __name__ == "__main__":
    try:
        main()
    except Exception as failure:
        # Static failure codes only: never echo the environment, credentials or database driver output.
        print("Managed package validation failed: " + type(failure).__name__ + ":" + str(failure), file=sys.stderr)
        raise SystemExit(1)
