#!/usr/bin/env python3
"""Consume the frozen Orders PREVIEW package using real external PostgreSQL and HTTP.

Never creates/drops databases or roles. The separate Java fixture prepares only test records;
it is absent from the service classpath. RESPOND reply loss is not target commit-ACK loss.
"""
from __future__ import annotations
import argparse
import base64
import hashlib
import json
import os
import re
from pathlib import Path
import secrets
import shutil
import socket
import subprocess
import sys
import threading
import time
from http.client import RemoteDisconnected
from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer
from urllib.parse import quote, urlparse
from verify_managed_package import verify_public_outputs, ProtocolFixture, ServiceProcess, canonical, http, require, run, write_json, accepted, found, libpq_dbname
from orders_prepared_stage import save_stage_sources, load_prepared_stage, require_unstarted_facts, borrow_prepared_content, file_hash
from orders_failure_diagnostics import capture_admission, exact_uuid, require_fresh_databases

SCOPE = {"authorityId": "orders-package-source", "tenantId": "orders-package-tenant", "applicationId": "orders-app"}
TARGET = {"authorityId": "orders-package-target", "tenantId": "orders-package-tenant", "applicationId": SCOPE["applicationId"]}
EXECUTION = "orders-package-execution"
REQUEST = "orders-original-request"
ORDER = "original-order"
ACCOUNT = "orders-account"
REFUND_MINOR = 100
REFUND_AMOUNT = f"CNY {REFUND_MINOR // 100}.{REFUND_MINOR % 100:02d}"
ORIGINAL_READ = {"orderId": ORDER, "refundableMinor": "500", "version": "7", "currency": "CNY"}
IDENTITY = {"targetAuthorityId": TARGET["authorityId"], "tenantId": TARGET["tenantId"],
            "applicationId": TARGET["applicationId"], "namespace": "refund", "businessKey": REQUEST}
SYSTEM_ENV = {"PATH", "JAVA_HOME", "LANG", "LC_ALL", "TZ", "TMPDIR", "HOME"}
DATABASE_ENV = {"LONGO_PACKAGE_TEST_URL", "LONGO_PACKAGE_TEST_USER", "LONGO_PACKAGE_TEST_PASSWORD",
                "LONGO_PACKAGE_TARGET_TEST_URL", "LONGO_PACKAGE_TARGET_USER", "LONGO_PACKAGE_TARGET_PASSWORD",
                "LONGO_PACKAGE_ADMIN_USER", "LONGO_PACKAGE_ADMIN_PASSWORD", "LONGO_PACKAGE_OWNER_ROLE", "LONGO_PACKAGE_WORKLOAD_USER"}
SECRET_ENV = {"LONGO_ORDERS_MODEL_SECRET", "LONGO_ORDERS_A_TOKEN", "LONGO_ORDERS_B_TOKEN", "LONGO_ORDERS_ADMIN_TOKEN",
              "LONGO_ORDERS_INBOX_KEY", "LONGO_ORDERS_SOURCE_MATERIAL_KEY", "LONGO_ORDERS_TARGET_MATERIAL_KEY"}


def digest(data):
    return hashlib.sha256(data).hexdigest()


def verified_runtime_archive(path):
    require(not path.is_symlink() and path.is_file() and re.fullmatch(r"[0-9a-f]{64}", path.name) is not None,
            "IMMUTABLE_RUNTIME_ARCHIVE_REQUIRED")
    before = path.stat()
    require(before.st_size > 0, "EMPTY_RUNTIME_ARCHIVE")
    with path.open("rb") as stream:
        actual = hashlib.file_digest(stream, "sha256").hexdigest()
    after = path.stat()
    require((before.st_dev, before.st_ino, before.st_size, before.st_mtime_ns)
            == (after.st_dev, after.st_ino, after.st_size, after.st_mtime_ns)
            and actual == path.name, "RUNTIME_ARCHIVE_CHANGED")
    return {"path": str(path), "sha256": actual, "byteLength": before.st_size,
            "device": before.st_dev, "inode": before.st_ino, "mode": before.st_mode,
            "modifiedNanos": before.st_mtime_ns}


def link_verified_runtime_artifacts(runtime, bundle, entries):
    linked = []
    for name in entries:
        original = runtime / name
        require(not original.is_symlink() and original.is_file(), "REGULAR_RUNTIME_ARTIFACT_REQUIRED")
        with original.open("rb") as stream:
            expected = hashlib.file_digest(stream, "sha256").hexdigest()
        destination = bundle / "content" / expected
        require(not destination.is_symlink() and destination.is_file(), "EXACT_RELEASE_ARTIFACT_REQUIRED")
        source_stat, prior = original.stat(), destination.stat()
        require(source_stat.st_dev == prior.st_dev and source_stat.st_size == prior.st_size
                and source_stat.st_mode == prior.st_mode, "ARTIFACT_LINK_IDENTITY_DIFFERS")
        with destination.open("rb") as stream:
            require(hashlib.file_digest(stream, "sha256").hexdigest() == expected, "RELEASE_ARTIFACT_CHANGED")
        if source_stat.st_ino != prior.st_ino:
            temporary = destination.with_name("." + expected + ".link")
            require(not temporary.exists(), "ARTIFACT_LINK_PATH_OCCUPIED")
            try:
                os.link(original, temporary, follow_symlinks=False)
                os.replace(temporary, destination)
            finally:
                if temporary.exists():
                    temporary.unlink()
        with destination.open("rb") as stream:
            require(hashlib.file_digest(stream, "sha256").hexdigest() == expected, "LINKED_ARTIFACT_CHANGED")
        require(destination.stat().st_ino == original.stat().st_ino, "ARTIFACT_LINK_IDENTITY_CHANGED")
        linked.append({"path": str(destination), "canonical": str(original), "sha256": expected,
                       "bytes": prior.st_size, "device": prior.st_dev, "mode": prior.st_mode,
                       "originalInode": prior.st_ino, "inode": destination.stat().st_ino})
    return linked


def actor(subject, kind="HUMAN"):
    return {"issuer": "orders-package-auth", "subject": subject, "kind": kind}


def json_outputs(item):
    values = []
    for text in ProtocolFixture.strings(item.get("output")):
        try:
            value = json.loads(text)
            if isinstance(value, dict):
                values.append(value)
        except (ValueError, TypeError):
            pass
    return values


class OrdersProtocol(ProtocolFixture):
    def respond(self, request, raw):
        require(request.get("model") == "orders-package-model" and not request.get("stream", False), "PROVIDER_OPTIONS_CHANGED")
        inputs = request.get("input")
        require(isinstance(inputs, list), "PROVIDER_INPUT_REQUIRED")
        users = [i for i, item in enumerate(inputs) if item.get("role") == "user"]
        require(bool(users) and f"ORDERS_PACKAGE Read original-order and refund {REFUND_AMOUNT} after approval."
                in self.strings(inputs[users[-1]]), "ORIGINAL_INPUT_REQUIRED")
        outputs = [item for item in inputs[users[-1]+1:] if item.get("type") == "function_call_output"]
        step = len(outputs)
        require(step <= 2, "UNEXPECTED_TOOL_ROUND")
        parameters = None
        if step >= 1:
            require(outputs[0].get("call_id") == "orders_read", "READ_CALL_ID_CHANGED")
            reads = [value for value in json_outputs(outputs[0]) if value.get("orderId") == ORDER]
            require(bool(reads), "REAL_READ_RESULT_REQUIRED")
            read = reads[0]
            require(read == ORIGINAL_READ,
                    "ORIGINAL_SQL_ORDER_REQUIRED")
            parameters = {"orderId": read["orderId"], "currency": read["currency"],
                          "amountMinor": str(REFUND_MINOR), "expectedOrderVersion": read["version"]}
        if step == 2:
            require(outputs[1].get("call_id") == "orders_refund", "WRITE_CALL_ID_CHANGED")
            results = [value for value in json_outputs(outputs[1]) if "receiptRef" in value]
            require(bool(results), "REAL_REFUND_RESULT_REQUIRED")
            self.write_result = results[0]
            require(self.write_result["amountMinor"] == str(REFUND_MINOR) and self.write_result["orderVersionAfter"] == "8"
                    and self.write_result["currency"] == "CNY", "REFUND_RESULT_CHANGED")
        with self.lock:
            require(step not in self.steps, "UNEXPECTED_PROVIDER_RETRY")
            self.steps[step] = True
            index = len(self.requests)
            self.requests.append({"step": step, "requestSha256": digest(raw)})
            (self.directory / ("provider-request-%02d.json" % index)).write_bytes(raw)
        names = {tool.get("name") for tool in request.get("tools", [])}
        require({"lookup_order", "refund_order"} <= names, "REAL_TOOL_DECLARATIONS_REQUIRED")
        if step < 2:
            output = [{"id": "orders_item_" + str(step), "type": "function_call", "status": "completed",
                       "call_id": "orders_read" if step == 0 else "orders_refund",
                       "name": "lookup_order" if step == 0 else "refund_order",
                       "arguments": canonical({"orderId": ORDER} if step == 0 else parameters).decode()}]
        else:
            output = [{"id": "orders_message", "type": "message", "status": "completed", "role": "assistant",
                       "content": [{"type": "output_text", "text": "ORDERS_PACKAGE_REFUND_VERIFIED",
                                    "annotations": [], "logprobs": []}]}]
        return canonical({"id": "orders_response_" + str(step), "object": "response", "created_at": 1,
                          "status": "completed", "model": "orders-package-model", "output": output,
                          "parallel_tool_calls": False, "tools": [], "tool_choice": "auto",
                          "usage": {"input_tokens": 1, "input_tokens_details": {"cached_tokens": 0, "cache_write_tokens": 0},
                                    "output_tokens": 1, "output_tokens_details": {"reasoning_tokens": 0}, "total_tokens": 2}})


class LostResponse:
    def __init__(self, upstream, path, evidence):
        self.reply = None
        self.error = None
        self.done = threading.Event()
        outer = self
        class Handler(BaseHTTPRequestHandler):
            protocol_version = "HTTP/1.1"
            def log_message(self, *_):
                pass
            def do_POST(self):
                try:
                    require(self.path == "/respond" and outer.reply is None, "RESPONSE_DROP_REUSED")
                    length = int(self.headers.get("Content-Length", "-1"))
                    require(0 <= length <= 65536, "RESPOND_BODY_BOUND")
                    body = self.rfile.read(length)
                    require(len(body) == length, "TRUNCATED_RESPOND")
                    status, reply = http("POST", upstream + path,
                        self.headers["Authorization"].removeprefix("Bearer "), self.headers["CFA-Command-Scope"],
                        self.headers["Idempotency-Key"], body)
                    require(status == 202, "RESPOND_NOT_ACCEPTED_BEFORE_DROP")
                    outer.reply = reply
                    (evidence / "lost-respond-accepted.json").write_bytes(reply)
                except Exception:
                    outer.error = "RESPOND_DROP_FAILED"
                finally:
                    outer.done.set()
                    self.close_connection = True
                    try:
                        self.connection.shutdown(socket.SHUT_RDWR)
                    except OSError:
                        pass
                    self.connection.close()
        self.server = ThreadingHTTPServer(("127.0.0.1", 0), Handler)
        self.server.daemon_threads = True
        self.thread = threading.Thread(target=self.server.serve_forever, daemon=True)
        self.thread.start()
        self.uri = "http://127.0.0.1:" + str(self.server.server_port) + "/respond"
    def close(self):
        self.server.shutdown()
        self.server.server_close()
        self.thread.join(10)


def psql(psql_binary, environment, target, sql):
    prefix = "LONGO_PACKAGE_TARGET" if target else "LONGO_PACKAGE"
    address = urlparse(environment[prefix + "_TEST_URL"].removeprefix("jdbc:"))
    require(address.scheme == "postgresql" and address.hostname in ("127.0.0.1", "localhost")
            and not address.query and not address.username, "ISOLATED_LOCAL_POSTGRES_REQUIRED")
    user = environment["LONGO_PACKAGE_ADMIN_USER"] if target else environment["LONGO_PACKAGE_TEST_USER"]
    password = environment["LONGO_PACKAGE_ADMIN_PASSWORD"] if target else environment["LONGO_PACKAGE_TEST_PASSWORD"]
    child = {k: v for k, v in environment.items() if k in SYSTEM_ENV}
    child["PGPASSWORD"] = password
    result = subprocess.run([psql_binary, "-X", "-w", "-q", "-A", "-t", "-v", "ON_ERROR_STOP=1",
        "-h", address.hostname, "-p", str(address.port or 5432), "-U", user, "-d", libpq_dbname(address.path[1:])],
        input=sql.encode(), stdout=subprocess.PIPE, stderr=subprocess.PIPE, env=child, timeout=20)
    require(result.returncode == 0, "ORIGINAL_SQL_ORACLE_FAILED")
    return json.loads(result.stdout)


def source_snapshot(psql_binary, environment):
    require(re.fullmatch(r"[A-Za-z0-9._~-]{1,160}", EXECUTION) is not None, "EXECUTION_SCOPE_INVALID")
    return psql(psql_binary, environment, False, f"""SELECT json_build_object(
      'sessions',COALESCE((SELECT json_agg(json_build_object('sessionId',session_id,'scope',command_scope_ref,
        'releaseRef',release_ref,'definitionDigest',definition_digest,'profileRef',profile_ref,
        'bindingRef',session_binding_ref,'registrationRef',execution_registration_ref,'requirementRef',execution_requirement_ref,
        'policyRef',creation_policy_ref,'createCommandId',create_command_id) ORDER BY session_id)
        FROM cfa_durable_session_head WHERE scope_id='{EXECUTION}'),'[]'::json),
      'commands',COALESCE((SELECT json_agg(json_build_object('commandId',command_id,'key',command_key,'kind',kind,
        'receiptDigest',receipt_digest,'receiptBytes',encode(receipt_bytes,'hex'),'intentDigest',intent_digest) ORDER BY command_id)
        FROM cfa_durable_command WHERE scope_id='{EXECUTION}'),'[]'::json),
      'turns',COALESCE((SELECT json_agg(json_build_object('turnId',s.turn_id,'runId',s.run_id,'state',s.state,
        'terminalKind',a.terminal_kind,'releaseRef',s.release_ref) ORDER BY s.turn_id)
        FROM cfa_durable_submission s LEFT JOIN cfa_durable_admission a ON a.run_id=s.run_id
        WHERE s.scope_id='{EXECUTION}'),'[]'::json),
      'interactions',COALESCE((SELECT json_agg(json_build_object('interactionId',interaction_id,'runId',binding_run_id,
        'waitId',source_wait_id,'requestRef',request_ref,'preparedRef',prepared_call_ref,'viewRef',prepared_call_view_ref,
        'state',interaction_state,'responseCommand',decided_response_command_id,'nativeRef',native_adoption_evidence_ref,
        'approvalRef',approval_fact_ref,'closeBasis',close_basis) ORDER BY interaction_id)
        FROM cfa_durable_inbox WHERE scope_id='{EXECUTION}'),'[]'::json),
      'nativeToolReceipts',(SELECT count(*) FROM cfa_durable_receipt r JOIN cfa_durable_admission a ON a.run_id::text=r.run_id
        WHERE a.scope_id='{EXECUTION}' AND r.operation='tool'),
      'nativeApprovalReceipts',(SELECT count(*) FROM cfa_durable_receipt r JOIN cfa_durable_admission a ON a.run_id::text=r.run_id
        WHERE a.scope_id='{EXECUTION}' AND r.operation='approval'))""")


def require_diagnostic_source(source, session, turn_ref, diagnosis):
    """Fail closed if a stopped diagnostic snapshot does not describe its original Run."""
    require(isinstance(source, dict), "DIAGNOSIS_SOURCE_SHAPE_INVALID")
    sessions, turns, commands, interactions = (
        source.get(name) for name in ("sessions", "turns", "commands", "interactions"))
    require(all(isinstance(rows, list) for rows in (sessions, turns, commands, interactions)),
            "DIAGNOSIS_SOURCE_SHAPE_INVALID")
    require(len(sessions) == 1 and sessions[0].get("sessionId") == session["sessionId"]
            and sessions[0].get("scope") == session["scope"], "DIAGNOSIS_ORIGINAL_SESSION_NOT_OBSERVED")
    require(len(turns) == 1 and turns[0].get("turnId") == turn_ref["turnId"]
            and turns[0].get("runId") == diagnosis["diagnosticRunId"],
            "DIAGNOSIS_ORIGINAL_TURN_RUN_NOT_OBSERVED")
    require(len(commands) == 2 and
            {(row.get("kind"), row.get("key")) for row in commands}
            == {("CREATE_SESSION", "orders-create"), ("SUBMIT", "orders-submit")},
            "DIAGNOSIS_ORIGINAL_COMMANDS_NOT_OBSERVED")
    require(type(source.get("nativeToolReceipts")) is int and source["nativeToolReceipts"] == 1
            and type(source.get("nativeApprovalReceipts")) is int and source["nativeApprovalReceipts"] == 0,
            "DIAGNOSIS_ORIGINAL_RECEIPTS_NOT_OBSERVED")
    if diagnosis["outcome"] == "ADMISSION_SUCCEEDED_ON_NEW_RUNTIME":
        require(len(interactions) == 1 and interactions[0].get("runId") == diagnosis["diagnosticRunId"]
                and interactions[0].get("state") == "OPEN"
                and interactions[0].get("waitId") and interactions[0].get("preparedRef")
                and interactions[0].get("viewRef"),
                "DIAGNOSIS_ORIGINAL_APPROVAL_NOT_OBSERVED")
    else:
        require(not interactions, "DIAGNOSIS_UNEXPECTED_APPROVAL_FACT")


def target_snapshot(psql_binary, environment):
    return psql(psql_binary, environment, True, """SELECT json_build_object(
      'orders',(SELECT json_agg(json_build_object('orderId',order_id,'balance',refundable_minor,'version',version)) FROM cfa_refund.orders),
      'refunds',(SELECT count(*) FROM cfa_refund.refund),
      'requests',(SELECT count(*) FROM cfa_refund.refund_request),
      'approvals',(SELECT json_agg(json_build_object('preparedRef',prepared_ref,'approvalRef',approval_ref,
        'issuer',approver_issuer,'subject',approver_subject,'kind',approver_kind,'waitObservedAt',wait_observed_at)) FROM cfa_refund.approval_registry),
      'receipts',(SELECT json_agg(json_build_object('businessKey',business_key,'intentRef',intent_ref,'state',state,
        'preparedRef',prepared_ref,'approvalRef',approval_ref,'dispatchRef',dispatch_ref,'dispatchBytes',encode(dispatch_bytes,'hex'),
        'resultRef',result_ref,'resultBytes',encode(result_bytes,'hex'),'receiptRef',receipt_ref,
        'receiptBytes',encode(receipt_bytes,'hex'))) FROM cfa_refund.refund_receipt))""")


def require_diagnostic_target_unchanged(target):
    """A zero-refund count alone cannot prove the original business order was untouched."""
    require(isinstance(target, dict)
            and target.get("orders") == [{"orderId": ORDER, "balance": 500, "version": 7}]
            and type(target.get("requests")) is int and target["requests"] == 1
            and type(target.get("refunds")) is int and target["refunds"] == 0
            and not target.get("receipts") and not target.get("approvals"),
            "DIAGNOSIS_TARGET_BUSINESS_FACTS_CHANGED")


def prepared_stage_facts(psql_binary, environment):
    source = psql(psql_binary, environment, False, """SELECT json_build_object(
      'sessions',(SELECT count(*) FROM cfa_durable_session_head),
      'commands',(SELECT count(*) FROM cfa_durable_command),
      'turns',(SELECT count(*) FROM cfa_durable_submission),
      'admissions',(SELECT count(*) FROM cfa_durable_admission),
      'interactions',(SELECT count(*) FROM cfa_durable_inbox),
      'nativeReceipts',(SELECT count(*) FROM cfa_durable_receipt),
      'nativeRuns',(SELECT count(*) FROM cf_durable_run),
      'nativeOutbox',(SELECT count(*) FROM cf_durable_outbox),
      'content',(SELECT count(*) FROM cfa_durable_content),
      'domains',(SELECT count(*) FROM cfa_durable_application_domain))""")
    target = psql(psql_binary, environment, True, """SELECT json_build_object(
      'guards',COALESCE((SELECT json_agg(json_build_object('authorityId',authority_id,'tenantId',tenant_id,
        'applicationId',application_id,'revision',security_revision)) FROM cfa_refund.security_guard),'[]'::json),
      'orders',COALESCE((SELECT json_agg(json_build_object('authorityId',authority_id,'tenantId',tenant_id,
        'applicationId',application_id,'accountId',account_id,'orderId',order_id,'currency',currency,
        'balance',refundable_minor,'version',version)) FROM cfa_refund.orders),'[]'::json),
      'requests',COALESCE((SELECT json_agg(json_build_object('authorityId',authority_id,'tenantId',tenant_id,
        'applicationId',application_id,'namespace',operation_namespace,'requestId',request_id,
        'issuer',issuer_id,'subject',subject_id,'kind',subject_kind,'accountId',account_id,'orderId',order_id,
        'currency',currency,'amountMinor',amount_minor,'expectedOrderVersion',expected_order_version))
        FROM cfa_refund.refund_request),'[]'::json),
      'grants',COALESCE((SELECT json_agg(json_build_object('authorityId',authority_id,'tenantId',tenant_id,
        'applicationId',application_id,'issuer',issuer_id,'subject',subject_id,'kind',subject_kind,
        'action',action,'accountId',account_id,'currency',currency,'amountLimit',amount_limit,'enabled',enabled)
        ORDER BY authority_id,tenant_id,application_id,issuer_id,subject_id,subject_kind,action,account_id,currency)
        FROM cfa_refund.permission_grant),'[]'::json),
      'refunds',(SELECT count(*) FROM cfa_refund.refund),
      'receipts',(SELECT count(*) FROM cfa_refund.refund_receipt),
      'approvals',(SELECT count(*) FROM cfa_refund.approval_registry))""")
    return source, target


def read_json(base, path, token, scope=None, key=None, evidence=None):
    status, raw = http("GET", base + path, token, scope, key)
    require(status == 200, "PUBLIC_READ_FAILED")
    if evidence:
        evidence.write_bytes(raw)
    return json.loads(raw)


def wait_turn(base, path, token, scope, desired, evidence):
    end = time.monotonic() + 150
    while True:
        value = read_json(base, path, token, scope)
        state = value["turn"]["progress"]["state"]
        if state == desired:
            evidence.write_bytes(canonical(value))
            return value["turn"]
        if state in ("TERMINAL", "BLOCKED") or time.monotonic() >= end:
            evidence.with_name(evidence.stem + "-last.json").write_bytes(canonical(value))
            raise RuntimeError("TURN_DID_NOT_REACH_" + desired)
        time.sleep(2)


def material(base, ref, token, scope, evidence):
    status, raw = http("GET", base + "/v1/materials/" + quote(ref, safe=""), token, scope)
    require(status == 200 and "sha256:" + digest(raw) == ref, "MATERIAL_BYTES_UNAVAILABLE")
    (evidence / (ref[7:] + ".json")).write_bytes(raw)
    return json.loads(raw)


def check_outputs(base, path, turn, token, scope, expected_result, evidence):
    cursor = turn["outputs"]["collectionRef"]
    outputs, pages = [], 0
    while cursor is not None:
        value = read_json(base, path + "/outputs?cursor=" + quote(cursor, safe=""), token, scope,
                          evidence=evidence / ("output-page-" + str(pages) + ".json"))
        for item in value["items"]:
            content = material(base, item["contentRef"], token, scope, evidence)
            encoded = canonical(content)
            require(len(encoded) == int(item["byteLength"]), "OUTPUT_BYTE_LENGTH_CHANGED")
            outputs.append((item, content))
        cursor = value.get("nextPageRef")
        pages += 1
        require(pages <= 10, "OUTPUT_PAGE_BOUND")
    require(expected_result is not None, "REFUND_RESULT_REQUIRED")
    verify_public_outputs(outputs, [ORIGINAL_READ, expected_result], "ORDERS_PACKAGE_REFUND_VERIFIED")
    require(turn["progress"]["termination"]["reason"] == "COMPLETED" and int(turn["effects"]["knownApplied"]) == 2,
            "TERMINAL_EFFECT_FACTS_REQUIRED")


def save_service_checkpoint(work, config, state, required):
    # Recovery reads this file even if the preflight prevents the first launch.
    config_path = work / "serve.json"
    write_json(config_path, config)
    require(shutil.disk_usage(state).free >= required, "INSUFFICIENT_SPACE_FOR_SERVICE_RETENTION")
    return config_path


def package_hashes(runtime):
    manifest = json.loads((runtime / "package.sha256.json").read_bytes())
    for name, expected in manifest.items():
        path = runtime / name
        require(not Path(name).is_absolute() and ".." not in Path(name).parts and path.is_file()
                and digest(path.read_bytes()) == expected, "FROZEN_RUNTIME_CHANGED")
    return manifest


def main():
    global SCOPE, TARGET, EXECUTION, IDENTITY
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--runtime", type=Path, required=True)
    parser.add_argument("--output", type=Path, required=True)
    parser.add_argument("--psql", default=shutil.which("psql"))
    parser.add_argument("--runtime-archive", type=Path,
                        help="Borrow one immutable SHA-256-named complete JDK archive; original runtime is still fully measured")
    parser.add_argument("--link-runtime-artifacts", action="store_true",
                        help="After exact bundle verification, hardlink its identical JAR objects to the frozen runtime")
    parser.add_argument("--resume-prepared-run", type=Path,
                        help="Continue only a verified original preparation that never entered service")
    parser.add_argument("--diagnose-admission-of", metavar="HISTORICAL_RUN_UUID",
                        help="New isolated related-scenario diagnosis; stop before RESPOND and never resume the named Run")
    args = parser.parse_args()
    if args.diagnose_admission_of is not None:
        exact_uuid(args.diagnose_admission_of)
        require(args.resume_prepared_run is None, "DIAGNOSIS_CANNOT_RESUME_ORIGINAL_WORK")
        tag = secrets.token_hex(6)
        SCOPE = {"authorityId": "orders-diagnostic-source-" + tag,
                 "tenantId": "orders-diagnostic-tenant-" + tag, "applicationId": "orders-diagnostic-app"}
        TARGET = {"authorityId": "orders-diagnostic-target-" + tag,
                  "tenantId": SCOPE["tenantId"], "applicationId": SCOPE["applicationId"]}
        EXECUTION = "orders-diagnostic-" + tag
        IDENTITY = {"targetAuthorityId": TARGET["authorityId"], "tenantId": TARGET["tenantId"],
                    "applicationId": TARGET["applicationId"], "namespace": "refund", "businessKey": REQUEST}
    environment = {key: value for key, value in os.environ.items() if key in SYSTEM_ENV | DATABASE_ENV}
    require(args.psql and all(environment.get(key) for key in DATABASE_ENV | {"JAVA_HOME"}), "TEST_DEPLOYMENT_ENVIRONMENT_REQUIRED")
    repo = Path(__file__).resolve().parent.parent
    runtime = args.runtime.resolve(strict=True)
    output = args.output.resolve()
    require(not runtime.is_relative_to(repo) and not output.is_relative_to(repo), "EXTERNAL_FROZEN_PACKAGE_REQUIRED")
    require(args.resume_prepared_run is None or (args.runtime_archive is None and not args.link_runtime_artifacts),
            "RESUME_CANNOT_REAUTHOR_OR_RESEED")
    stage = load_prepared_stage(args.resume_prepared_run, runtime, environment) if args.resume_prepared_run else None
    require(stage is None or (not output.is_relative_to(stage["prior"]) and not stage["prior"].is_relative_to(output)),
            "RESUME_MUST_PRESERVE_PRIOR_RUN")
    original_hashes = package_hashes(runtime)
    original_manifest_digest = digest((runtime / "package.sha256.json").read_bytes())
    output.mkdir(parents=True, exist_ok=False)
    if args.diagnose_admission_of is not None:
        output.chmod(0o700)
    work, evidence = output / "consumer", output / "evidence"
    work.mkdir(); evidence.mkdir()
    save_stage_sources(output, repo)
    java_home = Path(environment["JAVA_HOME"]).resolve(strict=True)
    version = re.search(r'^JAVA_VERSION="([0-9]+)', (java_home / "release").read_text(), re.MULTILINE)
    require(version is not None and int(version.group(1)) >= 21, "ACTUAL_JDK_21_REQUIRED")
    java_bytes = sum(p.stat().st_size for p in java_home.rglob("*") if p.is_file())
    # The runtime itself is borrowed. The author imports its exact JAR closure once into the
    # bundle and the service retains that closure once. With verified linking enabled, the
    # bundle copy is replaced before the service retains its copy, so these peaks are sequential.
    # JDK retention has a separate exact
    # compressed-length check in MeasuredRuntime, after streaming the complete actual tree.
    runtime_artifact_bytes = sum((runtime / name).stat().st_size for name in
                                 (runtime / "classpath.list").read_text().splitlines())
    if args.link_runtime_artifacts:
        require(runtime.stat().st_dev == output.stat().st_dev, "ARTIFACT_LINK_DEVICE_DIFFERS")
    release_copies_at_peak = 0 if stage else (1 if args.link_runtime_artifacts else 2)
    required = (0 if stage else runtime_artifact_bytes * release_copies_at_peak) + 64 * 1024**2
    write_json(evidence / "resource-preflight.json", {"freeBytes": shutil.disk_usage(output).free,
               "requiredFreeBytes": required, "stage": "RESUME_CHECK" if stage else "RELEASE_PREPARATION",
               "packageMode": "BORROW_EXACT_IMMUTABLE_INPUT", "javaHomeBytes": java_bytes,
               "runtimeArtifactBytes": runtime_artifact_bytes, "releaseCopiesAtPeak": release_copies_at_peak,
               "runtimeArchiveGate": "EXACT_MEASURED_ZIP_LENGTH_PLUS_64_MIB_BEFORE_COLD_WRITE"})
    require(shutil.disk_usage(output).free >= required, "INSUFFICIENT_SPACE_FOR_RELEASE_PREPARATION")
    for name in SECRET_ENV:
        environment[name] = base64.b64encode(secrets.token_bytes(32)).decode() if name.endswith("_KEY") else secrets.token_urlsafe(32)
    fixture = OrdersProtocol(evidence, environment["LONGO_ORDERS_MODEL_SECRET"], port=stage["providerPort"] if stage else 0)
    serving, proxy = None, None
    success = False
    report = {"scope": "ORDERS_PREVIEW_PACKAGE_CONSUMPTION", "passed": False,
              "qualification": "INTEGRATION_TEST_ONLY", "targetCommitAckLoss": "NOT_INJECTED",
              "realModelTaskQuality": "NOT_MEASURED", "productionQualification": "NOT_GRANTED"}
    if args.diagnose_admission_of is not None:
        report.update(scope="ORDERS_ADMISSION_DIAGNOSTIC", comparisonToOriginalRunId=args.diagnose_admission_of,
                      historicalExceptionRecovered=False, businessAcceptance="NOT_RUN",
                      sourceScope=SCOPE, targetScope=TARGET, executionScope=EXECUTION)
    try:
        if args.diagnose_admission_of is not None:
            write_json(evidence / "fresh-database-preflight.json",
                       require_fresh_databases(psql, args.psql, environment))
            # Only new fixture keys, outside shareable evidence, remain available for exact-material inspection.
            descriptor = os.open(work / "diagnostic-fixture-secrets.json", os.O_WRONLY | os.O_CREAT | os.O_EXCL, 0o600)
            with os.fdopen(descriptor, "w", encoding="utf-8") as secret_file:
                json.dump({key: environment[key] for key in sorted(SECRET_ENV)}, secret_file)
        write_json(evidence / "runtime-files.json", original_hashes)
        entries = (runtime / "classpath.list").read_text().splitlines()
        require(len(entries) == len(set(entries)) and all(x.startswith("lib/") and x.endswith(".jar") for x in entries), "EXACT_JAR_CLASSPATH_REQUIRED")
        classpath = os.pathsep.join(str(runtime / x) for x in entries)
        require(not any("test" in x.lower() or "conformance" in x.lower() for x in entries), "TEST_CODE_IN_SERVICE_PACKAGE")
        java, javac = str(java_home / "bin/java"), str(java_home / "bin/javac")
        fixture_source = output / "input/scripts/fixtures/OrdersPackageFixture.java"
        classes = work / "fixture-classes"; classes.mkdir()
        run([javac, "-cp", classpath, "-d", str(classes), str(fixture_source)], work,
            {k:v for k,v in environment.items() if k in SYSTEM_ENV}, evidence / "fixture-compile.log")
        fixture_command = [java, "-cp", str(classes) + os.pathsep + classpath, "OrdersPackageFixture"]
        launcher = str(runtime / "bin/longo")
        spec_path, bundle, state = work / "orders-spec.json", work / "release", work / "state"
        if stage is None:
            state.mkdir()
        if args.runtime_archive is not None:
            archive_input = args.runtime_archive.absolute()
            borrowed_archive = verified_runtime_archive(archive_input)
            content = state / "content"
            content.mkdir()
            destination = content / borrowed_archive["sha256"]
            require(content.stat().st_dev == archive_input.stat().st_dev, "RUNTIME_ARCHIVE_DEVICE_DIFFERS")
            os.link(archive_input, destination, follow_symlinks=False)
            linked = verified_runtime_archive(destination)
            require(linked["sha256"] == borrowed_archive["sha256"]
                    and linked["byteLength"] == borrowed_archive["byteLength"]
                    and linked["inode"] == borrowed_archive["inode"], "RUNTIME_ARCHIVE_LINK_CHANGED")
            write_json(evidence / "borrowed-runtime-archive.json", borrowed_archive)
        if stage is None:
            spec = {"schema": "cfa.example.orders-release-spec/v1", "definitionVersion": "orders-package-v1",
                "instructions": f"Read the original order, then propose a {REFUND_AMOUNT} refund of that exact version. Await approval.",
                "source": SCOPE, "target": TARGET, "accountId": ACCOUNT, "operationNamespace": "refund",
                "model": {"endpointUri": fixture.uri + "/v1", "modelId": "orders-package-model", "endpointAuthorityId": "package-provider",
                          "accountId": "protocol-fixture", "credential": {"authorityId": "package-credentials", "logicalId": "orders-model"}},
                "targetBroker": {"authorityId": "package-credentials", "logicalId": "orders-broker"},
                "modelResponseWindowMillis": "30000", "toolTimeoutMillis": "30000", "approvalWindowMillis": "300000"}
            write_json(spec_path, spec)
            prepared = json.loads(run([launcher, "prepare", "orders", str(spec_path), str(bundle)], work, environment,
                                      evidence / "prepare.log").splitlines()[-1])
            inspected = json.loads(run([launcher, "inspect", str(bundle)], work, environment, evidence / "inspect.log").splitlines()[-1])
            require(prepared == inspected and prepared["qualification"] == "NOT_EVALUATED", "PREPARE_CANNOT_QUALIFY")
            release = prepared["releaseRef"]
            bundle_hashes = {str(p.relative_to(bundle)): digest(p.read_bytes()) for p in sorted(bundle.rglob("*")) if p.is_file()}
            require("sha256:" + bundle_hashes["release.json"] == release, "PREPARED_RELEASE_HASH_CHANGED")
            require(all(name == "release.json" or (name.startswith("content/") and name[8:] == value)
                        for name, value in bundle_hashes.items()), "RELEASE_CONTENT_HASH_CHANGED")
            write_json(evidence / "release-files.json", bundle_hashes)
            if args.link_runtime_artifacts:
                write_json(evidence / "linked-runtime-artifacts.json",
                           link_verified_runtime_artifacts(runtime, bundle, entries))
            source = {"url": environment["LONGO_PACKAGE_TEST_URL"], "user": environment["LONGO_PACKAGE_TEST_USER"], "password": {"env": "LONGO_PACKAGE_TEST_PASSWORD"}}
            target = {"url": environment["LONGO_PACKAGE_TARGET_TEST_URL"], "user": environment["LONGO_PACKAGE_TARGET_USER"], "password": {"env": "LONGO_PACKAGE_TARGET_PASSWORD"}}
            if args.diagnose_admission_of is None:
                database_preflight = {}
                for is_target, name, url in ((False, "source", source["url"]), (True, "target", target["url"])):
                    observed = psql(args.psql, environment, is_target,
                                    "SELECT json_build_object('database',current_database());")
                    expected_database = urlparse(url.removeprefix("jdbc:")).path[1:]
                    require(observed == {"database": expected_database}, "EXACT_TEST_DATABASE_REQUIRED")
                    database_preflight[name] = observed
                write_json(evidence / "database-preflight.json", database_preflight)
            binding = {"database": urlparse(target["url"].removeprefix("jdbc:")).path[1:], "roles": {
                "owner": environment["LONGO_PACKAGE_OWNER_ROLE"], "broker": target["user"], "source": source["user"], "workload": environment["LONGO_PACKAGE_WORKLOAD_USER"]}}
            install = work / "install.json"
            write_json(install, {"schema": "cfa.managed-starter-install/v1", "source": source,
                "targetAdmin": {"url": target["url"], "user": environment["LONGO_PACKAGE_ADMIN_USER"], "password": {"env": "LONGO_PACKAGE_ADMIN_PASSWORD"}}, "targetDeployment": binding})
            run([launcher, "admin-install", str(install)], work, environment, evidence / "install.log")
            require(source_snapshot(args.psql, environment)["sessions"] == [], "FRESH_SOURCE_REQUIRED")
            qualification = work / "fixture-result.json"
            run(fixture_command + ["prepare", str(bundle), str(state), str(qualification)], work, environment,
                evidence / "fixture-prepare.log", timeout=300)
            q = json.loads(qualification.read_bytes()); write_json(evidence / "qualification-input.json", q)
            require(q["scope"] == "INTEGRATION_TEST_ONLY" and q["releaseRef"] == release, "EXTERNAL_TEST_QUALIFICATION_REQUIRED")
            archive = state / "content" / q["runtimeDistributionRef"].removeprefix("sha256:")
            require(isinstance(q["runtimeDistributionBytes"], str)
                    and re.fullmatch(r"[1-9][0-9]{0,18}", q["runtimeDistributionBytes"]) is not None
                    and archive.is_file() and archive.stat().st_size == int(q["runtimeDistributionBytes"]),
                    "ACTUAL_RETAINED_RUNTIME_ARCHIVE_REQUIRED")
            if args.runtime_archive is not None:
                require(q["runtimeDistributionRef"] == "sha256:" + borrowed_archive["sha256"]
                        and int(q["runtimeDistributionBytes"]) == borrowed_archive["byteLength"],
                        "BORROWED_ARCHIVE_NOT_ACTUAL_RUNTIME")
        else:
            bundle, spec, release = stage["bundle"], stage["spec"], stage["release"]
            bundle_hashes = stage["bundleHashes"]
            require(spec["model"]["endpointUri"] == fixture.uri + "/v1", "ORIGINAL_PROVIDER_ENDPOINT_CHANGED")
            source_before, target_before = prepared_stage_facts(args.psql, environment)
            require_unstarted_facts(source_before, target_before, spec)
            write_json(evidence / "resume-source-before.json", source_before)
            write_json(evidence / "resume-target-before.json", target_before)
            write_json(evidence / "resume-content-links.json", borrow_prepared_content(stage, state))
            write_json(evidence / "release-files.json", bundle_hashes)
            inspected = json.loads(run([launcher, "inspect", str(bundle)], work, environment,
                                       evidence / "inspect.log").splitlines()[-1])
            require(inspected["releaseRef"] == release and inspected["qualification"] == "NOT_EVALUATED",
                    "ORIGINAL_PREPARED_RELEASE_REQUIRED")
            q = stage["qualification"]
            qualification = stage["prior"] / "consumer/fixture-result.json"
            verified = work / "verified-prepared.json"
            run(fixture_command + ["verify-prepared", str(bundle), str(state), str(verified), str(qualification)],
                work, environment, evidence / "verify-prepared.log", timeout=300)
            require(json.loads(verified.read_bytes()) == q, "PREPARED_VERIFICATION_CHANGED_ORIGINAL_FACTS")
            source_after, target_after = prepared_stage_facts(args.psql, environment)
            require_unstarted_facts(source_after, target_after, spec)
            require(source_before == source_after and target_before == target_after, "PREPARED_VERIFICATION_MUTATED_FACTS")
            write_json(evidence / "resume-source-after.json", source_after)
            write_json(evidence / "resume-target-after.json", target_after)
            write_json(evidence / "qualification-input.json", q)
            source, target = stage["config"]["source"], stage["config"]["orders"]["target"]
            binding = stage["config"]["orders"]["targetDeployment"]
            report["resumedPreparedRun"] = str(stage["prior"])
            report["resumeStage"] = "BEFORE_FIRST_SERVICE_START"
            report["reusedOriginalRefundRequest"] = REQUEST
            report["reissuedQualification"] = False
        # The cold archive is now retained. All later JVMs verify and reuse it; no second
        # archive is needed. Reserve only the exact still-missing Release objects plus headroom.
        missing_release_bytes = sum(p.stat().st_size for p in (bundle / "content").iterdir()
                                    if p.is_file() and not (state / "content" / p.name).exists())
        required = missing_release_bytes + 64 * 1024**2
        write_json(evidence / "service-resource-preflight.json", {"stage": "SERVICE_START",
                   "freeBytes": shutil.disk_usage(state).free, "requiredFreeBytes": required,
                   "missingReleaseBytes": missing_release_bytes,
                   "runtimeDistributionRef": q["runtimeDistributionRef"],
                   "runtimeDistributionBytes": q["runtimeDistributionBytes"],
                   "runtimeMode": "VERIFY_EXISTING_ARCHIVE_WITHOUT_TEMP_COPY"})
        def protection(namespace, authority, secret):
            return {"namespace": namespace, "keyAuthorityId": authority, "writeKeyId": "v1", "keys": [{"keyId": "v1", "secret": {"env": secret}}]}
        def principal(subject, permissions, token):
            return {"actor": actor(subject), "ownerBindingRef": "sha256:" + digest(subject.encode()), "permissions": permissions, "tokens": [{"env": token}]}
        config = {"schema": "cfa.managed-starter/v1", "application": "orders", "mode": "PREVIEW", "scope": SCOPE,
            "executionScope": EXECUTION, "source": source, "stateDirectory": str(state), "inboxKey": {"env": "LONGO_ORDERS_INBOX_KEY"},
            "material": protection(EXECUTION + "-material" if args.diagnose_admission_of is not None else "orders-source-material",
                                   "orders-source-keys", "LONGO_ORDERS_SOURCE_MATERIAL_KEY"),
            "releases": [{"bundle": str(bundle), "modelSecret": {"env": "LONGO_ORDERS_MODEL_SECRET"}, "compatibilityRef": q["compatibilityRef"]}],
            "defaultReleaseRef": release, "orders": {"target": target, "targetDeployment": binding,
                "targetMaterial": protection("orders-target-material", "orders-target-keys", "LONGO_ORDERS_TARGET_MATERIAL_KEY"),
                "executor": actor("executor", "SERVICE"), "security": {"authorityId": "package-iam", "realmId": "orders-package"},
                "qualificationRegistry": q["registry"], "qualificationAuthorities": [actor("test-registrar", "SERVICE")]},
            "auth": {"business": [principal("applicant", ["CREATE_SESSION", "SUBMIT", "READ"], "LONGO_ORDERS_A_TOKEN"),
                principal("approver", ["RESPOND", "READ"], "LONGO_ORDERS_B_TOKEN")], "approvers": [actor("approver")],
                "management": [{"actor": actor("operator"), "permissions": ["READ_OPERATIONS", "UPDATE_PUBLICATION_POLICY"], "tokens": [{"env": "LONGO_ORDERS_ADMIN_TOKEN"}]}]},
            "listen": {"host": "127.0.0.1", "port": 0}}
        config_path = save_service_checkpoint(work, config, state, required)
        service_env = {k:v for k,v in environment.items() if k in SYSTEM_ENV | SECRET_ENV | {
            "LONGO_PACKAGE_TEST_PASSWORD", "LONGO_PACKAGE_TARGET_PASSWORD"}}
        def start(number):
            nonlocal serving
            serving = ServiceProcess(evidence / ("service-" + str(number) + ".log"))
            serving.start([launcher, "serve", str(config_path)], work, service_env)
            return serving
        if stage is not None:
            current_source, current_target = prepared_stage_facts(args.psql, environment)
            require_unstarted_facts(current_source, current_target, spec)
            load_prepared_stage(stage["prior"], runtime, environment)
        serving = start(1)
        a, b, management = (environment[x] for x in ("LONGO_ORDERS_A_TOKEN", "LONGO_ORDERS_B_TOKEN", "LONGO_ORDERS_ADMIN_TOKEN"))
        policy_path = "/v1/management/release-admission-policy"
        initial_policy = read_json(serving.uri, policy_path, management, evidence=evidence / "initial-policy.json")
        require(http("GET", serving.uri + policy_path, a)[0] in (401, 403), "BUSINESS_TOKEN_BECAME_MANAGER")
        update = canonical({"expectedRevision": initial_policy["revision"], "defaultReleaseRef": release, "admittedReleaseRefs": [release]})
        status, policy_reply = http("PUT", serving.uri + policy_path, management, key="orders-policy", body=update)
        require(status == 200, "MANAGEMENT_POLICY_NOT_ACCEPTED")
        (evidence / "policy-receipt.json").write_bytes(policy_reply)
        status, replay = http("PUT", serving.uri + policy_path, management, key="orders-policy", body=update)
        require(status == 200 and replay == policy_reply, "MANAGEMENT_REPLAY_CHANGED")
        status, lookup = http("GET", serving.uri + "/v1/management/commands/orders-policy", management)
        require(status == 200 and lookup == policy_reply, "MANAGEMENT_ORIGINAL_RECEIPT_CHANGED")
        parent = read_json(serving.uri, "/v1/session-scope", a)["scope"]
        status, raw = http("POST", serving.uri + "/v1/sessions", a, parent, "orders-create", b"{}")
        require(status == 202, "CREATE_NOT_ACCEPTED")
        (evidence / "create-accepted.json").write_bytes(raw); created = accepted(raw, "CREATE_SESSION")
        session = created["result"]["sessionRef"]; scope = session["scope"]; session_path = "/v1/sessions/" + session["sessionId"]
        body = canonical({"input": {"content": [{"type": "text", "text": f"ORDERS_PACKAGE Read original-order and refund {REFUND_AMOUNT} after approval."}], "metadata": {"refundRequestId": REQUEST}}})
        status, raw = http("POST", serving.uri + session_path + "/turns", a, scope, "orders-submit", body)
        require(status == 202, "SUBMIT_NOT_ACCEPTED")
        (evidence / "submit-accepted.json").write_bytes(raw); submitted = accepted(raw, "SUBMIT")
        turn_ref = submitted["result"]["turnRef"]; path = session_path + "/turns/" + turn_ref["turnId"]
        if args.diagnose_admission_of is not None:
            diagnosis = capture_admission(psql, args.psql, environment, EXECUTION, turn_ref["turnId"],
                                          args.diagnose_admission_of, evidence)
            report.update({key: value for key, value in diagnosis.items() if key not in {"diagnostic", "rawEnvelopeHex"}})
            report.update(releaseRef=release, diagnosticSessionRef=session, diagnosticTurnRef=turn_ref,
                          originalCreateReceiptSha256=digest(canonical(created)),
                          originalSubmitReceiptSha256=digest(canonical(submitted)),
                          runtimeDescriptorRef=q["runtimeDescriptorRef"], compatibilityRef=q["compatibilityRef"],
                          sourceNamespace=config["material"]["namespace"], targetNamespace=config["orders"]["targetMaterial"]["namespace"])
            serving.stop(); serving = None
            original_source = source_snapshot(args.psql, environment)
            original_target = target_snapshot(args.psql, environment)
            write_json(evidence / "diagnostic-source-stopped.json", original_source)
            write_json(evidence / "diagnostic-target-stopped.json", original_target)
            require_diagnostic_target_unchanged(original_target)
            require_diagnostic_source(original_source, session, turn_ref, diagnosis)
            require(not fixture.errors and len(fixture.requests) == 2,
                    "DIAGNOSIS_ORIGINAL_PROVIDER_TRAJECTORY_CHANGED")
            require(diagnosis["outcome"] in {"ADMISSION_DISPATCH_FAILURE_CAPTURED", "ADMISSION_SUCCEEDED_ON_NEW_RUNTIME"},
                    "DIAGNOSTIC_PAYLOAD_UNAVAILABLE")
            report.update(actualProviderRequests=len(fixture.requests), targetMutations=0, responds=0,
                          diagnosticComplete=True)
            success = True
            return
        waiting = wait_turn(serving.uri, path, a, scope, "WAITING", evidence / "waiting-turn.json")
        require(len(waiting["progress"]["interactionRefs"]) == 1, "ORIGINAL_INTERACTION_REQUIRED")
        interaction = waiting["progress"]["interactionRefs"][0]
        interaction_path = path + "/interactions/" + interaction["interactionId"]
        view = read_json(serving.uri, interaction_path, b, scope, evidence=evidence / "b-interaction.json")["interaction"]
        display = material(serving.uri, view["preparedCallViewRef"], b, scope, evidence)
        require(display["preparedCallRef"] == view["preparedCallRef"] and display["operation"]["identity"] == IDENTITY
                and display["finalParameters"] == {"orderId": ORDER, "amountMinor": str(REFUND_MINOR), "currency": "CNY", "expectedOrderVersion": "7"}, "EXACT_PVIEW_REQUIRED")
        require(http("GET", serving.uri + path, b, scope)[0] in (403, 404), "B_INHERITED_A_OWNER")
        require(http("GET", serving.uri + "/v1/materials/" + quote(view["preparedCallRef"], safe=""), b, scope)[0] == 404,
                "PRIVATE_P_DISCLOSED_TO_B")
        prior = source_snapshot(args.psql, environment); write_json(evidence / "source-waiting.json", prior)
        require(len(prior["interactions"]) == 1 and prior["nativeToolReceipts"] == 1 and prior["nativeApprovalReceipts"] == 0,
                "REAL_WAIT_AFTER_ONE_READ_REQUIRED")
        require(target_snapshot(args.psql, environment)["refunds"] == 0, "WRITE_BEFORE_APPROVAL")
        serving.stop(); serving = None; serving = start(2)
        restored = source_snapshot(args.psql, environment); write_json(evidence / "source-after-wait-restart.json", restored)
        require(len(prior["sessions"]) == 1 and prior["sessions"][0]["sessionId"] == session["sessionId"]
                and "sha256:" + prior["sessions"][0]["releaseRef"] == release
                and all(prior["sessions"][0][field] for field in ("bindingRef", "registrationRef", "requirementRef", "policyRef")),
                "ORIGINAL_CREATE_BINDING_REQUIRED")
        require(prior["sessions"] == restored["sessions"] and prior["commands"] == restored["commands"]
                and prior["interactions"] == restored["interactions"], "WAIT_RESTART_REBOUND_ORIGINAL_FACTS")
        require(read_json(serving.uri, "/v1/session-creations/commands", a, parent, "orders-create")["commandView"]["receipt"] == created,
                "RESTART_CREATE_RECEIPT_CHANGED")
        require(read_json(serving.uri, interaction_path, b, scope)["interaction"] == view, "RESTART_INTERACTION_CHANGED")
        response = canonical({"expectedRevision": view["revision"], "decision": {"kind": "APPROVE", "preparedCallRef": view["preparedCallRef"]}})
        proxy = LostResponse(serving.uri, interaction_path + "/responses", evidence)
        try:
            http("POST", proxy.uri, b, scope, "orders-response", response)
            raise RuntimeError("RESPOND_REPLY_NOT_LOST")
        except (RemoteDisconnected, ConnectionResetError):
            pass
        require(proxy.done.wait(10) and proxy.error is None and proxy.reply is not None, "RESPOND_DROP_UNCONFIRMED")
        original_response = accepted(proxy.reply, "RESPOND")
        proxy.close(); proxy = None
        status, raw = http("GET", serving.uri + session_path + "/commands", b, scope, "orders-response")
        require(status == 200 and found(raw) == original_response, "LOST_RESPONSE_ORIGINAL_KEY_FAILED")
        (evidence / "response-original-key.json").write_bytes(raw)
        status, raw = http("POST", serving.uri + interaction_path + "/responses", b, scope, "orders-response", response)
        require(status == 202 and accepted(raw, "RESPOND") == original_response, "REPLAY_REPLACED_RESPONSE")
        terminal = wait_turn(serving.uri, path, a, scope, "TERMINAL", evidence / "terminal-turn.json")
        require(not fixture.errors and len(fixture.requests) == 3, "PROVIDER_REPLAY_OR_FAILURE")
        check_outputs(serving.uri, path, terminal, a, scope, fixture.write_result, evidence)
        source_final = source_snapshot(args.psql, environment); target_final = target_snapshot(args.psql, environment)
        write_json(evidence / "source-final.json", source_final); write_json(evidence / "target-final.json", target_final)
        require(len(source_final["commands"]) == 3 and len(source_final["turns"]) == 1
                and source_final["turns"][0]["terminalKind"] == "SUCCEEDED" and source_final["nativeToolReceipts"] == 2
                and source_final["nativeApprovalReceipts"] == 1, "ORIGINAL_NATIVE_FACTS_CHANGED")
        native = source_final["interactions"][0]
        require(native["nativeRef"] and native["approvalRef"] and native["closeBasis"] == "ADOPTED", "NATIVE_AF_REQUIRED")
        require(target_final["refunds"] == 1 and target_final["requests"] == 1
                and target_final["orders"] == [{"orderId": ORDER, "balance": int(ORIGINAL_READ["refundableMinor"]) - REFUND_MINOR, "version": 8}]
                and len(target_final["receipts"]) == len(target_final["approvals"]) == 1, "EXACT_ONE_TARGET_MUTATION_REQUIRED")
        target_receipt = target_final["receipts"][0]; target_approval = target_final["approvals"][0]
        require(target_receipt["preparedRef"] == view["preparedCallRef"] and target_receipt["approvalRef"] == "sha256:" + native["approvalRef"]
                and target_receipt["receiptRef"] == fixture.write_result["receiptRef"] and target_receipt["resultRef"] == fixture.write_result["resultRef"]
                and target_approval["subject"] == "approver" and target_approval["issuer"] == "orders-package-auth", "TARGET_ORIGINAL_APPROVAL_JOIN_FAILED")
        target_original = evidence / "target-original"
        run(fixture_command + ["query", str(bundle), str(state), str(target_original)], work, environment, evidence / "target-query.log")
        require("sha256:" + digest((target_original / "target-receipt.json").read_bytes()) == target_receipt["receiptRef"], "PERMANENT_RECEIPT_QUERY_CHANGED")
        dependencies = read_json(serving.uri, "/v1/management/releases/" + release + "/dependencies", management,
                                 evidence=evidence / "dependencies.json")
        require(dependencies["releaseRef"] == release and dependencies["coverage"] == "SOURCE_DATABASE_ONLY", "DEPENDENCY_SCOPE_CHANGED")
        serving.stop(); serving = None; serving = start(3)
        require(read_json(serving.uri, session_path + "/commands", b, scope, "orders-response")["commandView"]["receipt"] == original_response,
                "FINAL_RESTART_RESPONSE_CHANGED")
        require(read_json(serving.uri, policy_path, management)["revision"] == str(int(initial_policy["revision"]) + 1), "BOOTSTRAP_REPLACED_POLICY")
        final = source_snapshot(args.psql, environment); final_target = target_snapshot(args.psql, environment)
        write_json(evidence / "source-restarted.json", final); write_json(evidence / "target-restarted.json", final_target)
        require(final == source_final and final_target == target_final, "RESTART_CHANGED_SELECTED_ORIGINAL_FACTS")
        require(len(fixture.requests) == 3 and not fixture.errors, "RESTART_REEXECUTED_MODEL")
        for command in final["commands"]:
            require(digest(bytes.fromhex(command["receiptBytes"])) == command["receiptDigest"], "ORIGINAL_RECEIPT_DIGEST_MISMATCH")
        report.update({"releaseRef": release, "sessions": 1, "turns": 1, "commands": 3, "actualProviderRequests": 3,
            "actualToolResults": 2, "targetMutations": 1, "respondReplyLostAfterAccepted": True,
            "originalWaitAcrossJvm": True, "originalTargetReceiptAfterRestart": True, "managementOperationsConsumed": 4,
            "fixtureOnServiceClasspath": False, "serviceRuntimeJars": len(entries)})
        success = True
    finally:
        failed = sys.exc_info()[0] is not None
        cleanup_failed = False
        for resource in (proxy, serving, fixture):
            if resource is not None:
                try:
                    resource.stop() if isinstance(resource, ServiceProcess) else resource.close()
                except Exception:
                    cleanup_failed = True
        if failed:
            failure = sys.exc_info()[1]
            message = str(failure)
            report["failure"] = message if (isinstance(failure, RuntimeError)
                and re.fullmatch(r"[A-Z][A-Z0-9_]*(?::[a-z0-9_.-]+)?", message)) else type(failure).__name__
        write_json(evidence / "provider-oracle.json", {"requests": fixture.requests, "errors": fixture.errors})
        immutable = (package_hashes(runtime) == original_hashes
                     and digest((runtime / "package.sha256.json").read_bytes()) == original_manifest_digest)
        if "bundle_hashes" in locals():
            immutable = immutable and bundle_hashes == {str(p.relative_to(bundle)): digest(p.read_bytes())
                for p in sorted(bundle.rglob("*")) if p.is_file()}
        if "borrowed_archive" in locals():
            try:
                archive_after = verified_runtime_archive(archive_input)
                archive_unchanged = archive_after == borrowed_archive
            except Exception:
                archive_unchanged = False
            write_json(evidence / "borrowed-runtime-archive-after.json", {"unchanged": archive_unchanged})
            immutable = immutable and archive_unchanged
        if stage is not None:
            # Only immutable inputs are compared here; the external live registry may revoke normally.
            for name, size in stage["retained"].items():
                original = stage["state"] / "content" / name
                immutable = immutable and original.stat().st_size == size and file_hash(original) == name
        secrets_to_check = [environment[k].encode() for k in SECRET_ENV | {"LONGO_PACKAGE_TEST_PASSWORD", "LONGO_PACKAGE_TARGET_PASSWORD", "LONGO_PACKAGE_ADMIN_PASSWORD"}]
        leak = any(secret in file.read_bytes() for file in evidence.rglob("*") if file.is_file() for secret in secrets_to_check)
        report.update({"passed": success and not failed and not cleanup_failed and immutable and not leak and not fixture.errors,
                       "cleanupConfirmed": not cleanup_failed, "runtimeAndReleaseUnchanged": immutable, "runtimeManifestSha256": original_manifest_digest, "secretLeakInEvidence": leak})
        write_json(output / "result.json", report)
        if not failed and (cleanup_failed or not immutable or leak):
            raise RuntimeError("CLEANUP_OR_INPUT_INTEGRITY_FAILED")
        if not failed and fixture.errors:
            raise RuntimeError("PROVIDER_PROTOCOL_FAILED")
    print(json.dumps(report, sort_keys=True))


if __name__ == "__main__":
    try:
        main()
    except Exception as failure:
        message = str(failure)
        code = message if (isinstance(failure, RuntimeError)
            and re.fullmatch(r"[A-Z][A-Z0-9_]*(?::[a-z0-9_.-]+)?", message)) else type(failure).__name__
        print("ORDERS_PACKAGE_CONSUMER_FAILED:" + code, file=sys.stderr)
        sys.exit(1)
