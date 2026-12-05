#!/usr/bin/env python3
"""Build and consume an external user-owned READ application using public Longo artifacts installed from source.

--local-only needs no CF, Service or PostgreSQL artifact/configuration. Managed verification uses
PostgreSQL supplied through LONGO_PACKAGE_TEST_URL / USER / PASSWORD; this script never starts,
creates, stops or drops a database. DeepSeek is the actual first-party adapter against a controlled
SSE protocol fixture. This verifies authoring/packaging/continuation, not live model quality.
"""
from __future__ import annotations
import argparse
import base64
import hashlib
import json
import os
from pathlib import Path
import re
import secrets
import signal
import shutil
import subprocess
import threading
import time
import zipfile
from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer
from urllib.parse import quote, urlparse

import verify_managed_package as support

MAIN = "example.research.ResearchManagedMain"
LOCAL = "example.research.ResearchLocalMain"
EXECUTION = "research-application-proof"
SCOPE = {"authorityId": "research-source", "tenantId": "research-tenant", "applicationId": "research-app"}
SOURCE = {"title": "Retention policy", "uri": "https://example.org/policy", "text": "The retention period is 30 days."}
ANSWER = "The retention period is 30 days. [policy](https://example.org/policy)"
PROMPT = "Find the retention period and cite the published source."
MAX_BODY = 4 * 1024 * 1024

require, canonical, write_json = support.require, support.canonical, support.write_json


def sha(path):
    value = hashlib.sha256()
    with path.open("rb") as stream:
        for chunk in iter(lambda: stream.read(1024 * 1024), b""):
            value.update(chunk)
    return value.hexdigest()


def clean_environment():
    return {key: os.environ[key] for key in ("PATH", "HOME", "JAVA_HOME", "LANG", "LC_ALL", "TMPDIR") if key in os.environ}


def invoke(command, cwd, env, evidence, label, timeout=150, success=True):
    write_json(evidence / (label + ".command.json"), {"argv": command, "cwd": str(cwd)})
    result = subprocess.run(command, cwd=cwd, env=env, stdout=subprocess.PIPE, stderr=subprocess.STDOUT, timeout=timeout)
    (evidence / (label + ".log")).write_bytes(result.stdout)
    require((result.returncode == 0) == success, "UNEXPECTED_COMMAND_EXIT:" + label)
    return result.stdout


def maven_options(args, *, managed=True):
    options = ["-B", "-ntp", "-Dstyle.color=never"]
    if managed:
        options.append("-Pmanaged")
    if args.maven_repository:
        options.append("-Dmaven.repo.local=" + str(args.maven_repository.resolve(strict=True)))
    return options


def local_runtime_jars(jars, *, complete=False):
    prefixes = ("io.github.ohyusu.longo.longo-api-", "io.github.ohyusu.longo.longo-core-",
        "io.github.ohyusu.longo.longo-protocol-", "io.github.ohyusu.longo.longo-harness-",
        "io.github.ohyusu.longo.longo-deepseek-", "com.fasterxml.jackson.core.jackson-annotations-",
        "com.networknt.json-schema-validator-", "tools.jackson.core.jackson-core-", "tools.jackson.core.jackson-databind-",
        "org.slf4j.slf4j-api-", "org.slf4j.slf4j-nop-", "io.github.ohyusu.longo.examples.research-application-")
    selected = [path for path in jars if path.name.startswith(prefixes)]
    require(any("longo-deepseek-" in path.name for path in selected), "ACTUAL_DEEPSEEK_ADAPTER_REQUIRED")
    require(not complete or selected == jars, "LOCAL_BUILD_HAS_NON_LOCAL_DEPENDENCIES")
    return selected


def research_definition(provider_uri):
    return {"schema": "cfa.research-agent/v1", "definitionVersion": "research-v1",
            "instructions": "Use the published catalog to answer with exact source citations.",
            "model": {"endpointUri": provider_uri, "endpointAuthorityId": "research-provider", "accountId": "protocol-fixture",
                      "modelId": "research-fixture", "credentialAuthorityId": "host-secrets", "credentialLogicalId": "research-model"},
            "modelResponseWindowMillis": "30000", "toolTimeoutMillis": "10000",
            "sources": {"policy": SOURCE, "unrelated": {"title": "Transport", "uri": "https://example.org/transport", "text": "Transport uses TLS."}}}


def validate_local_result(result):
    require(result.get("driver") == "LOCAL" and result.get("originalKeyPreserved") is True, "LOCAL_ORIGINAL_WORK")
    require(result.get("toolResults") == [
        {"sources": [{"sourceId": "policy", "title": SOURCE["title"], "uri": SOURCE["uri"]}]},
        dict(sourceId="policy", **SOURCE)] and ANSWER in result.get("messages", []), "REAL_APPLICATION_RESULT_REQUIRED")


def tool_result_payload(content, tool_name, admission):
    """Validate controlled success facts and return the unchanged Tool-owned text."""
    # These fixture tool names are fixed ASCII; use the native six-field projection order.
    facts = {"toolName": tool_name, "outcome": "SUCCEEDED", "admission": admission,
             "disposition": "CONTINUE", "errorCode": "", "admissionCode": ""}
    header = ("[CompileFlow tool result facts v1]\n"
              + json.dumps(facts, ensure_ascii=False, separators=(",", ":"))
              + "\n[Tool-owned output follows]\n")
    require(isinstance(content, str) and content.startswith(header), "ORIGINAL_TOOL_RESULT_FACTS")
    return content[len(header):]


class Provider:
    def __init__(self, evidence, credential, pause_second=False, review_crash=False):
        self.evidence, self.credential = evidence, credential
        self.pause_second = pause_second
        self.review_crash = review_crash
        self.abort_second = threading.Event()
        self.second_aborted = threading.Event()
        self.aborted_responses = []
        self.second_entered, self.second_release = threading.Event(), threading.Event()
        self.phase = "PREPARE"
        self.counts = {"LOCAL": 0, "MANAGED": 0}
        self.requests, self.failures = [], []
        self.lock = threading.Lock()
        owner = self

        class Handler(BaseHTTPRequestHandler):
            protocol_version = "HTTP/1.1"
            def setup(self):
                super().setup()
                self.connection.settimeout(20)
            def log_message(self, *_):
                pass
            def do_POST(self):
                try:
                    require(self.path == "/v1/chat/completions", "DEEPSEEK_PATH")
                    require(self.headers.get("Authorization") == "Bearer " + owner.credential, "DECLARED_CREDENTIAL")
                    length = int(self.headers.get("Content-Length", "-1"))
                    require(0 <= length <= MAX_BODY, "PROVIDER_REQUEST_BOUND")
                    raw = self.rfile.read(length)
                    require(len(raw) == length, "TRUNCATED_PROVIDER_REQUEST")
                    payload = owner.respond(raw)
                    if payload is None:
                        self.close_connection = True
                        return
                    self.send_response(200)
                    self.send_header("Content-Type", "text/event-stream")
                    self.send_header("Content-Length", str(len(payload)))
                    self.end_headers()
                    self.wfile.write(payload)
                except Exception as problem:
                    with owner.lock:
                        owner.failures.append(type(problem).__name__ + ":" + str(problem))
                    self.close_connection = True
                    try:
                        self.send_error(500, "Controlled provider rejected request")
                    except OSError:
                        pass
        self.server = ThreadingHTTPServer(("127.0.0.1", 0), Handler)
        self.server.daemon_threads = False
        self.thread = threading.Thread(target=self.server.serve_forever, daemon=True)
        self.thread.start()
        self.uri = "http://127.0.0.1:" + str(self.server.server_port) + "/v1"

    def respond(self, raw):
        request = json.loads(raw)
        with self.lock:
            phase = self.phase
            require(phase in self.counts, "NO_PROVIDER_DURING_PREPARATION_OR_RECOVERY")
            index = self.counts[phase]
            require(index < 3, "NO_UNEXPECTED_PROVIDER_RETRY")
            self.counts[phase] += 1
        require(request.get("model") == "research-fixture" and request.get("stream") is True, "ACTUAL_STREAMING_MODEL")
        require(request.get("thinking") == {"type": "disabled"} and request.get("max_tokens") == 2048, "ORIGINAL_MODEL_OPTIONS")
        require([item["function"]["name"] for item in request["tools"]] == ["search_sources", "read_source"], "ORIGINAL_TOOL_DECLARATIONS")
        outputs = [item for item in request["messages"] if item["role"] == "tool"]
        require(len(outputs) == index, "ORIGINAL_TOOL_RESULT_ROUND_COUNT")
        if index >= 1:
            require(outputs[0]["tool_call_id"] == "search-original", "ORIGINAL_SEARCH_CALL")
            require(json.loads(tool_result_payload(outputs[0]["content"], "search_sources", "ACCEPTED")) == {"sources": [{"sourceId": "policy", "title": SOURCE["title"], "uri": SOURCE["uri"]}]}, "ORIGINAL_SEARCH_RESULT")
        if index == 2:
            require(outputs[1]["tool_call_id"] == "read-original", "ORIGINAL_READ_CALL")
            require(json.loads(tool_result_payload(outputs[1]["content"], "read_source", "ACCEPTED")) == dict(sourceId="policy", **SOURCE), "ORIGINAL_SOURCE_BYTES")
        (self.evidence / ("provider-" + phase.lower() + "-" + str(index) + ".json")).write_bytes(raw)
        self.requests.append({"phase": phase, "step": index, "requestSha256": hashlib.sha256(raw).hexdigest()})
        if self.pause_second and phase == "MANAGED" and index == 1:
            self.second_entered.set()
            require(self.second_release.wait(120), "SECOND_PROVIDER_RESPONSE_NOT_RELEASED")
            if self.review_crash and self.abort_second.is_set():
                self.aborted_responses.append({"phase": phase, "step": index, "reason": "OWNED_SERVICE_CRASH_CONFIRMED"})
                self.second_aborted.set()
                return None
        if index < 2:
            name, call_id, arguments = (("search_sources", "search-original", {"query": "retention"}) if index == 0
                                       else ("read_source", "read-original", {"sourceId": "policy"}))
            delta = {"tool_calls": [{"index": 0, "id": call_id, "type": "function", "function": {"name": name, "arguments": canonical(arguments).decode()}}]}
            finish = "tool_calls"
        else:
            delta, finish = {"content": ANSWER}, "stop"
        chunk = {"id": "research-" + phase.lower() + "-" + str(index), "model": "research-fixture",
                 "choices": [{"index": 0, "delta": delta, "finish_reason": finish}]}
        return b"data: " + canonical(chunk) + b"\n\ndata: [DONE]\n\n"

    def close(self):
        self.second_release.set()
        self.server.shutdown()
        self.server.server_close()
        self.thread.join(10)
        require(not self.thread.is_alive(), "PROVIDER_SHUTDOWN_UNCONFIRMED")


class ObservationProvider(Provider):
    """Forty independent original Research inputs; each real adapter round consumes its Tool result."""
    def __init__(self, evidence, credential):
        self.turn_counts = {}
        super().__init__(evidence, credential)

    def respond(self, raw):
        request = json.loads(raw)
        require(request.get("model") == "research-fixture" and request.get("stream") is True, "ACTUAL_STREAMING_MODEL")
        require(request.get("thinking") == {"type": "disabled"} and request.get("max_tokens") == 2048, "ORIGINAL_MODEL_OPTIONS")
        require([item["function"]["name"] for item in request["tools"]] == ["search_sources", "read_source"], "ORIGINAL_TOOL_DECLARATIONS")
        messages = request["messages"]
        last_user = max(i for i, message in enumerate(messages) if message["role"] == "user")
        content = messages[last_user]["content"]
        match = re.fullmatch(re.escape(PROMPT) + r" \[observation:([0-9]+)\]", content)
        require(match is not None, "EXACT_ORIGINAL_OBSERVATION_INPUT")
        marker = int(match.group(1)); require(0 <= marker < 40, "ORIGINAL_TURN_BOUND")
        with self.lock:
            require(self.phase == "MANAGED", "NO_PROVIDER_DURING_PREPARATION_OR_RECOVERY")
            step = self.turn_counts.get(marker, 0)
            require(step < 3, "NO_UNEXPECTED_ORIGINAL_TURN_RETRY")
            self.turn_counts[marker] = step + 1
            self.counts["MANAGED"] += 1
        outputs = [item for item in messages[last_user + 1:] if item["role"] == "tool"]
        require(len(outputs) == step, "ORIGINAL_TURN_RESULT_ROUND_COUNT")
        search_id, read_id = "search-observation-" + str(marker), "read-observation-" + str(marker)
        if step >= 1:
            require(outputs[0]["tool_call_id"] == search_id and json.loads(tool_result_payload(outputs[0]["content"], "search_sources", "ACCEPTED")) ==
                    {"sources": [{"sourceId": "policy", "title": SOURCE["title"], "uri": SOURCE["uri"]}]}, "ORIGINAL_SEARCH_RESULT")
        if step == 2:
            require(outputs[1]["tool_call_id"] == read_id and json.loads(tool_result_payload(outputs[1]["content"], "read_source", "ACCEPTED")) == dict(sourceId="policy", **SOURCE), "ORIGINAL_READ_RESULT")
        (self.evidence / ("provider-observation-" + str(marker) + "-" + str(step) + ".json")).write_bytes(raw)
        with self.lock:
            self.requests.append({"phase": "MANAGED", "turn": marker, "step": step, "requestSha256": hashlib.sha256(raw).hexdigest()})
        if step < 2:
            name, call_id, arguments = (("search_sources", search_id, {"query": "retention"}) if step == 0
                                       else ("read_source", read_id, {"sourceId": "policy"}))
            delta = {"tool_calls": [{"index": 0, "id": call_id, "type": "function", "function": {"name": name, "arguments": canonical(arguments).decode()}}]}
            finish = "tool_calls"
        else:
            delta, finish = {"content": ANSWER}, "stop"
        chunk = {"id": "research-observation-" + str(marker) + "-" + str(step), "model": "research-fixture",
                 "choices": [{"index": 0, "delta": delta, "finish_reason": finish}]}
        return b"data: " + canonical(chunk) + b"\n\ndata: [DONE]\n\n"


def database_snapshot(psql, environment):
    sql = """SELECT json_build_object(
      'runs',(SELECT count(*) FROM cf_durable_run WHERE run_id IN (SELECT run_id FROM cfa_durable_admission WHERE scope_id='research-application-proof')),
      'sessions',COALESCE((SELECT json_agg(json_build_object('sessionId',session_id,'scope',command_scope_ref,
        'releaseRef',release_ref,'definitionDigest',definition_digest,'registrationRef',execution_registration_ref,
        'requirementRef',execution_requirement_ref,'createCommandId',create_command_id) ORDER BY session_id)
        FROM cfa_durable_session_head WHERE scope_id='research-application-proof'),'[]'::json),
      'commands',COALESCE((SELECT json_agg(json_build_object('commandId',command_id,'scope',scope_ref,'key',command_key,
        'kind',kind,'receiptDigest',receipt_digest,'receiptBytes',encode(receipt_bytes,'hex')) ORDER BY command_id)
        FROM cfa_durable_command WHERE scope_id='research-application-proof'),'[]'::json),
      'turns',COALESCE((SELECT json_agg(json_build_object('turnId',s.turn_id,'sessionId',s.session_id,
        'releaseRef',s.release_ref,'state',s.state,'runId',s.run_id,'terminalKind',a.terminal_kind) ORDER BY s.turn_id)
        FROM cfa_durable_submission s LEFT JOIN cfa_durable_admission a ON a.run_id=s.run_id
        WHERE s.scope_id='research-application-proof'),'[]'::json));"""
    return support.db_query(psql, environment, sql)


def observe(base, token, session, turn, evidence, label):
    path = "/v1/sessions/" + quote(session["sessionId"], safe="") + "/turns/" + quote(turn["turnId"], safe="")
    deadline = time.monotonic() + 120
    while True:
        status, raw = support.http("GET", base + path, token, session["scope"])
        require(status == 200, "TURN_READ_FAILED")
        view = json.loads(raw)["turn"]
        if view["progress"]["state"] == "TERMINAL":
            break
        if time.monotonic() > deadline or view["progress"]["state"] == "BLOCKED":
            (evidence / (label + "-uncompleted.json")).write_bytes(raw)
            raise RuntimeError("TURN_DID_NOT_COMPLETE")
        time.sleep(1)
    require(view["progress"]["termination"]["reason"] == "COMPLETED", "TURN_NOT_COMPLETED")
    (evidence / (label + "-turn.json")).write_bytes(raw)
    cursor = view["outputs"]["collectionRef"]
    messages, tools, contents, pages = [], [], {}, 0
    while cursor is not None:
        status, page_bytes = support.http("GET", base + path + "/outputs?cursor=" + quote(cursor, safe=""), token, session["scope"])
        require(status == 200, "OUTPUT_PAGE_FAILED")
        page = json.loads(page_bytes)
        (evidence / (label + "-page-" + str(pages) + ".json")).write_bytes(page_bytes)
        for item in page["items"]:
            ref = item["contentRef"]
            status, material = support.http("GET", base + "/v1/materials/" + quote(ref, safe=""), token, session["scope"])
            require(status == 200 and len(material) == int(item["byteLength"])
                    and "sha256:" + hashlib.sha256(material).hexdigest() == ref, "ORIGINAL_OUTPUT_BYTES")
            contents[ref] = material.hex()
            (evidence / (ref[7:] + ".json")).write_bytes(material)
            content = json.loads(material)
            if item["kind"] == "TOOL_RESULT":
                require(content["schema"] == "compileflow-agent.tool-result-payload/v1", "TOOL_CONTENT_SCHEMA")
                tools.append(json.loads(content["structuredJson"]))
            else:
                require(content["schema"] == "compileflow-agent.message-payload/v1", "MESSAGE_CONTENT_SCHEMA")
                messages += [part["text"] for part in content["content"] if part["type"] == "text"]
        cursor = page.get("nextPageRef")
        pages += 1
        require(pages <= 16, "OUTPUT_PAGE_BOUND")
    require(tools == [{"sources": [{"sourceId": "policy", "title": SOURCE["title"], "uri": SOURCE["uri"]}]}, dict(sourceId="policy", **SOURCE)]
            and ANSWER in messages, "REAL_APPLICATION_RESULT_REQUIRED")
    require(view["effects"]["coverage"] == "PARTIAL" and view["effects"]["knownApplied"] == "2"
            and view["effects"]["unknown"] == "0" and view["effects"]["pending"] == "0", "KNOWN_READ_EFFECTS")
    return {"messages": messages, "toolResults": tools}, contents


def run_local(args, repo, output):
    """Consume the default independent POM without Managed artifacts or database configuration."""
    output.mkdir()
    evidence = output / "evidence"; evidence.mkdir()
    work = output / "work"; work.mkdir(mode=0o700)
    source = output / "consumer-source"
    shutil.copytree(repo / "examples/managed-application-standalone", source,
                    ignore=shutil.ignore_patterns("target", ".idea", "*.class"))
    source_files = [{"path": str(path.relative_to(source)), "sha256": sha(path)}
                    for path in sorted(source.rglob("*")) if path.is_file()]
    write_json(evidence / "source-files.json", source_files)
    runtime = output / "runtime"; (runtime / "lib").mkdir(parents=True)
    environment = clean_environment()
    provider = None
    credential = secrets.token_urlsafe(32)
    secret_path = work / "model-secret.txt"
    try:
        invoke([args.maven, *maven_options(args, managed=False), "clean", "package", "dependency:copy-dependencies",
                "-DincludeScope=runtime", "-Dmdep.prependGroupId=true", "-DoutputDirectory=" + str(runtime / "lib")],
               source, environment, evidence, "build", timeout=300)
        app = runtime / "lib/io.github.ohyusu.longo.examples.research-application-1.0.0.jar"
        shutil.copyfile(source / "target/research-application-1.0.0.jar", app)
        jars = sorted((runtime / "lib").glob("*.jar"))
        require(jars and all(path.is_file() and not path.is_symlink() for path in jars), "EXACT_JARS_REQUIRED")
        # Inspect the entire resolved graph; do not make an oversized build appear Local by filtering its runtime.
        local_runtime_jars(jars, complete=True)
        with zipfile.ZipFile(app) as archive:
            classes = {name for name in archive.namelist() if name.endswith(".class")}
            require(all(name.startswith(("example/research/ResearchAgent", "example/research/ResearchSpec",
                                         "example/research/ResearchLocalMain")) for name in classes)
                    and "example/research/ResearchLocalMain.class" in classes, "LOCAL_APPLICATION_CLASSES_REQUIRED")
        (runtime / "local.classpath").write_text("\n".join(str(path.relative_to(runtime)) for path in jars) + "\n")
        jar_facts = [{"path": str(path.relative_to(runtime)), "sha256": sha(path), "bytes": path.stat().st_size} for path in jars]
        write_json(evidence / "runtime-before.json", jar_facts)
        provider = Provider(evidence, credential)
        definition = work / "definition.json"; write_json(definition, research_definition(provider.uri))
        prompt = work / "prompt.txt"; prompt.write_text(PROMPT)
        descriptor = os.open(secret_path, os.O_CREAT | os.O_EXCL | os.O_WRONLY, 0o600)
        with os.fdopen(descriptor, "w") as stream:
            stream.write(credential)
        provider.phase = "LOCAL"
        invoke([args.java, "-cp", os.pathsep.join(map(str, jars)), LOCAL, str(definition), str(secret_path),
                str(prompt), str(evidence / "local-result.json")], work, environment, evidence, "local")
        validate_local_result(json.loads((evidence / "local-result.json").read_bytes()))
        require(provider.counts == {"LOCAL": 3, "MANAGED": 0} and not provider.failures, "ACTUAL_PROVIDER_COUNTS")
        require(all(sha(runtime / item["path"]) == item["sha256"] for item in jar_facts), "RUNTIME_ARTIFACT_CHANGED")
        require(all(sha(source / item["path"]) == item["sha256"] for item in source_files), "CONSUMER_SOURCE_CHANGED")
        write_json(evidence / "runtime-after.json", jar_facts)
    except Exception as failure:
        write_json(output / "result.json", {"passed": False, "mode": "LOCAL_ONLY", "failureType": type(failure).__name__,
            "failureCode": str(failure) if isinstance(failure, RuntimeError) else "SEE_COMMAND_EVIDENCE",
            "qualification": "NOT_GRANTED"})
        raise
    finally:
        cleanup = []
        if provider:
            try: provider.close()
            except Exception as error: cleanup.append(type(error).__name__)
            write_json(evidence / "provider-observations.json", {"counts": provider.counts,
                "requests": provider.requests, "failures": provider.failures})
        if secret_path.exists(): secret_path.unlink()
        leaks = [path.name for path in evidence.rglob("*") if path.is_file() and credential.encode() in path.read_bytes()]
        if cleanup or leaks or provider and provider.failures:
            write_json(output / "result.json", {"passed": False, "mode": "LOCAL_ONLY",
                "failureCode": "PROVIDER_PROTOCOL_CLEANUP_OR_SECRET_FAILED", "cleanupFailureTypes": cleanup,
                "secretLeakFiles": leaks, "qualification": "NOT_GRANTED"})
            raise RuntimeError("PROVIDER_PROTOCOL_CLEANUP_OR_SECRET_FAILED")
    write_json(output / "result.json", {"passed": True, "mode": "LOCAL_ONLY", "localProviderCalls": 3,
        "managedProviderCalls": 0, "toolResults": 2, "originalKeyPreserved": True,
        "buildAndRuntimeWithoutServiceCfJdbc": True, "databaseAccess": "NOT_USED",
        "qualification": "NOT_GRANTED", "modelQuality": "NOT_MEASURED_CONTROLLED_PROTOCOL"})


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--output", required=True, type=Path)
    parser.add_argument("--maven", default="mvn")
    parser.add_argument("--maven-repository", type=Path)
    parser.add_argument("--java", default="java")
    parser.add_argument("--psql", default="psql")
    parser.add_argument("--local-only", action="store_true", help="Build and consume the default Local application without CF, Service, PostgreSQL or cloud credentials")
    parser.add_argument("--review-only", action="store_true", help="Verify original effect review across an owned service crash and a second JVM using only public HTTP client reads")
    parser.add_argument("--pause-only", action="store_true", help="Verify original Managed pause causes across three server JVMs with an isolated public client")
    parser.add_argument("--observation-only", action="store_true", help="Verify sustained public Turn reads and original collection cursors across service JVMs")
    parser.add_argument("--observation-runtime-manifest", type=Path)
    parser.add_argument("--observation-diagnostics", type=Path)

    args = parser.parse_args()
    require(sum((args.local_only, args.pause_only, args.observation_only, args.review_only)) <= 1, "SELECT_ONE_SCENARIO")
    repo = Path(__file__).resolve().parent.parent
    output = args.output.absolute()
    require(not output.exists() and not output.is_symlink(), "NEW_OUTPUT_REQUIRED")
    output = output.parent.resolve(strict=True) / output.name
    require(not output.is_relative_to(repo) and ":" not in str(output), "EXTERNAL_OUTPUT_REQUIRED")
    require(shutil.disk_usage(output.parent).free >= 160 * 1024**2, "INSUFFICIENT_BUILD_SPACE")
    if args.local_only:
        run_local(args, repo, output)
        return
    for name in ("LONGO_PACKAGE_TEST_URL", "LONGO_PACKAGE_TEST_USER", "LONGO_PACKAGE_TEST_PASSWORD"):
        require(bool(os.environ.get(name)), "EXTERNAL_POSTGRES_CONFIGURATION_REQUIRED")
    if args.pause_only or args.observation_only or args.review_only:
        run_pause(args, repo, output, observation=args.observation_only, review=args.review_only)
        return
    output.mkdir()
    evidence = output / "evidence"; evidence.mkdir()
    work = output / "work"; work.mkdir()
    source = output / "consumer-source"
    shutil.copytree(repo / "examples/managed-application-standalone", source,
                    ignore=shutil.ignore_patterns("target", ".idea", "*.class"))
    source_files = [{"path": str(p.relative_to(source)), "sha256": sha(p)} for p in sorted(source.rglob("*")) if p.is_file()]
    write_json(evidence / "source-files.json", source_files)
    runtime = output / "runtime"; (runtime / "lib").mkdir(parents=True)
    environment = clean_environment()
    provider = service = None
    secret_path = work / "model-secret.txt"
    tokens = [secrets.token_urlsafe(32) for _ in range(3)]
    material_key, inbox_key = [base64.b64encode(secrets.token_bytes(32)).decode() for _ in range(2)]
    try:
        options = maven_options(args)
        invoke([args.maven, *options, "clean", "package", "dependency:copy-dependencies", "-DincludeScope=runtime",
                "-Dmdep.prependGroupId=true", "-DoutputDirectory=" + str(runtime / "lib")], source, environment, evidence, "build", timeout=300)
        app = runtime / "lib/io.github.ohyusu.longo.examples.research-application-1.0.0.jar"
        shutil.copyfile(source / "target/research-application-1.0.0.jar", app)
        jars = sorted((runtime / "lib").glob("*.jar"))
        require(jars and all(p.is_file() and not p.is_symlink() for p in jars), "EXACT_JARS_REQUIRED")
        require(not any(any(x in p.name for x in ("conformance", "testkit", "junit", "example-managed")) for p in jars), "FORBIDDEN_RUNTIME_ARTIFACT")
        local_jars = local_runtime_jars(jars)
        for label, selected in (("managed", jars), ("local", local_jars)):
            (runtime / (label + ".classpath")).write_text("\n".join(str(p.relative_to(runtime)) for p in selected) + "\n")
        jar_facts = [{"path": str(p.relative_to(runtime)), "sha256": sha(p), "bytes": p.stat().st_size} for p in jars]
        write_json(evidence / "runtime-before.json", jar_facts)
        require(shutil.disk_usage(output).free >= sum(p.stat().st_size for p in jars) + 48 * 1024**2, "INSUFFICIENT_BUNDLE_SPACE")
        managed = [args.java, "-cp", os.pathsep.join(map(str, jars)), MAIN]
        local = [args.java, "-cp", os.pathsep.join(map(str, local_jars)), LOCAL]
        provider = Provider(evidence, tokens[0])
        spec = research_definition(provider.uri)
        definition = work / "definition.json"; write_json(definition, spec)
        prompt = work / "prompt.txt"; prompt.write_text(PROMPT)
        bundle = work / "release"
        prepared = invoke([*managed, "prepare", str(definition), str(bundle)], work, environment, evidence, "prepare")
        lines = [line for line in prepared.splitlines() if line.startswith(b"{")]
        require(len(lines) == 1, "PREPARED_RELEASE_REF_REQUIRED")
        released = json.loads(lines[0]); release = released["releaseRef"]
        require(released["definitionSchema"] == spec["schema"] and released["qualification"] == "NOT_EVALUATED", "NO_FAKE_QUALIFICATION")
        inspect = invoke([*managed, "inspect", str(bundle)], work, environment, evidence, "inspect")
        require(json.loads([line for line in inspect.splitlines() if line.startswith(b"{")][0]) == released, "ORIGINAL_RELEASE_CHANGED")
        require(not provider.requests and not provider.failures, "PREPARATION_MUST_NOT_OPEN_PROVIDER")
        manifest = json.loads((bundle / "release.json").read_bytes())
        definition_content = bundle / "content" / manifest["definition"]["content"]["digest"][7:]
        original_content = definition_content.read_bytes()
        try:
            definition_content.write_bytes(b"!" + original_content[1:])
            invoke([*managed, "inspect", str(bundle)], work, environment, evidence, "tampered-original-definition", success=False)
        finally:
            definition_content.write_bytes(original_content)
        require(not provider.requests and not provider.failures, "INVALID_RELEASE_MUST_NOT_OPEN_PROVIDER")
        fd = os.open(secret_path, os.O_CREAT | os.O_EXCL | os.O_WRONLY, 0o600)
        with os.fdopen(fd, "w") as stream: stream.write(tokens[0])
        provider.phase = "LOCAL"
        invoke([*local, str(definition), str(secret_path), str(prompt), str(evidence / "local-result.json")], work, environment, evidence, "local")
        local_result = json.loads((evidence / "local-result.json").read_bytes())
        validate_local_result(local_result)
        require(provider.counts["LOCAL"] == 3, "LOCAL_ORIGINAL_WORK")
        provider.phase = "PREPARE"
        service_env = dict(environment, LONGO_PACKAGE_TEST_URL=os.environ["LONGO_PACKAGE_TEST_URL"],
                LONGO_PACKAGE_TEST_USER=os.environ["LONGO_PACKAGE_TEST_USER"], LONGO_PACKAGE_TEST_PASSWORD=os.environ["LONGO_PACKAGE_TEST_PASSWORD"],
                LONGO_RESEARCH_MODEL=tokens[0], LONGO_RESEARCH_USER=tokens[1], LONGO_RESEARCH_ADMIN=tokens[2],
                LONGO_RESEARCH_MATERIAL=material_key, LONGO_RESEARCH_INBOX=inbox_key)
        source_config = {"url": service_env["LONGO_PACKAGE_TEST_URL"], "user": service_env["LONGO_PACKAGE_TEST_USER"],
                         "password": {"env": "LONGO_PACKAGE_TEST_PASSWORD"}}
        # Validate the loopback-only test target and actual credentials before any migration.
        # support.db_query rejects non-local/credential-bearing/query-bearing JDBC URLs before connecting.
        target = support.db_query(args.psql, service_env, "SELECT json_build_object('database',current_database());")
        expected_database = urlparse(service_env["LONGO_PACKAGE_TEST_URL"].removeprefix("jdbc:")).path.removeprefix("/")
        require(target == {"database": expected_database}, "EXACT_TEST_DATABASE_REQUIRED")
        write_json(evidence / "database-preflight.json", target)
        install = work / "install.json"; write_json(install, {"schema": "cfa.managed-read-install/v1", "source": source_config})
        invoke([*managed, "admin-install", str(install)], work, service_env, evidence, "install")
        initial = database_snapshot(args.psql, service_env)
        require(not initial["sessions"] and not initial["commands"] and initial["runs"] == 0, "FRESH_EXECUTION_DOMAIN_REQUIRED")
        actor = {"issuer": "research-auth", "subject": "reader", "kind": "HUMAN"}
        config = {"schema": "cfa.managed-read-host/v1", "mode": "PREVIEW", "scope": SCOPE, "executionScope": EXECUTION,
                "source": source_config, "inboxKey": {"env": "LONGO_RESEARCH_INBOX"},
                "material": {"namespace": "research-content", "keyAuthorityId": "research-keys", "writeKeyId": "v1",
                             "keys": [{"keyId": "v1", "secret": {"env": "LONGO_RESEARCH_MATERIAL"}}]},
                "releases": [{"bundle": str(bundle), "credentials": [{"authorityId": "host-secrets", "logicalId": "research-model", "secret": {"env": "LONGO_RESEARCH_MODEL"}}]}],
                "defaultReleaseRef": release,
                "auth": {"business": [{"actor": actor, "ownerBindingRef": "sha256:" + hashlib.sha256(b"research-owner").hexdigest(),
                    "permissions": ["CREATE_SESSION", "SUBMIT", "READ"], "tokens": [{"env": "LONGO_RESEARCH_USER"}]}],
                    "management": [{"actor": actor, "permissions": ["READ_OPERATIONS", "UPDATE_PUBLICATION_POLICY"], "tokens": [{"env": "LONGO_RESEARCH_ADMIN"}]}], "approvers": []},
                "listen": {"host": "127.0.0.1", "port": 0}}
        config_path = work / "host.json"; write_json(config_path, config)
        # Unknown host credential is refused before any factory open, Session admission or provider call.
        bad = json.loads(json.dumps(config)); bad["releases"][0]["credentials"][0]["logicalId"] = "not-declared"
        bad_path = work / "undeclared-credential.json"; write_json(bad_path, bad)
        invoke([*managed, "serve", str(bad_path)], work, service_env, evidence, "undeclared-credential", success=False)
        require(database_snapshot(args.psql, service_env) == initial and provider.counts["MANAGED"] == 0 and not provider.failures, "INVALID_HOST_CONFIG_CREATED_WORK")
        service = support.ServiceProcess(evidence / "service-1.log")
        write_json(evidence / "service-1.command.json", {"argv": [*managed, "serve", str(config_path)], "cwd": str(work)})
        service.start([*managed, "serve", str(config_path)], work, service_env)
        status, raw = support.http("GET", service.uri + "/v1/session-scope", tokens[1])
        require(status == 200, "CREATION_SCOPE")
        parent = json.loads(raw)["scope"]
        status, create_bytes = support.http("POST", service.uri + "/v1/sessions", tokens[1], parent, "research-create", canonical({}))
        require(status == 202, "CREATE_NOT_ACCEPTED")
        create = support.accepted(create_bytes, "CREATE_SESSION"); session = create["result"]["sessionRef"]
        (evidence / "create-original.json").write_bytes(create_bytes)
        provider.phase = "MANAGED"
        body = canonical({"input": {"content": [{"type": "text", "text": PROMPT}]}})
        submit_path = "/v1/sessions/" + quote(session["sessionId"], safe="") + "/turns"
        status, submit_bytes = support.http("POST", service.uri + submit_path, tokens[1], session["scope"], "research-submit", body)
        require(status == 202, "SUBMIT_NOT_ACCEPTED")
        receipt = support.accepted(submit_bytes, "SUBMIT"); turn = receipt["result"]["turnRef"]
        (evidence / "submit-original.json").write_bytes(submit_bytes)
        status, duplicate = support.http("POST", service.uri + submit_path, tokens[1], session["scope"], "research-submit", body)
        require(status == 202 and duplicate == submit_bytes, "ORIGINAL_SUBMIT_BYTES_CHANGED")
        managed_result, contents = observe(service.uri, tokens[1], session, turn, evidence, "managed")
        require(managed_result == {key: local_result[key] for key in ("messages", "toolResults")}, "LOCAL_MANAGED_BUSINESS_RESULT_DIFFERS")
        require(provider.counts == {"LOCAL": 3, "MANAGED": 3} and not provider.failures, "ACTUAL_PROVIDER_COUNTS")
        provider.phase = "RECOVERY"
        before = database_snapshot(args.psql, service_env); write_json(evidence / "source-before-restart.json", before)
        require(before["runs"] == 1 and len(before["sessions"]) == 1 and len(before["commands"]) == 2 and len(before["turns"]) == 1,
                "EXACT_MANAGED_WORK_COUNTS")
        require(before["sessions"][0]["releaseRef"] == release[7:] and before["sessions"][0]["registrationRef"]
                and before["sessions"][0]["requirementRef"] and before["turns"][0]["terminalKind"] == "SUCCEEDED", "ORIGINAL_R_X_REQUIREMENT")
        service.stop(); service = None
        service = support.ServiceProcess(evidence / "service-2.log")
        write_json(evidence / "service-2.command.json", {"argv": [*managed, "serve", str(config_path)], "cwd": str(work)})
        service.start([*managed, "serve", str(config_path)], work, service_env)
        status, raw = support.http("GET", service.uri + "/v1/session-creations/commands", tokens[1], parent, "research-create")
        require(status == 200 and support.found(raw) == create, "RESTART_CREATE_RECEIPT_CHANGED")
        status, raw = support.http("GET", service.uri + "/v1/sessions/" + quote(session["sessionId"], safe="") + "/commands", tokens[1], session["scope"], "research-submit")
        require(status == 200 and support.found(raw) == receipt, "RESTART_SUBMIT_RECEIPT_CHANGED")
        for path, scope, key, payload, original in (("/v1/sessions", parent, "research-create", canonical({}), create_bytes),
                (submit_path, session["scope"], "research-submit", body, submit_bytes)):
            status, raw = support.http("POST", service.uri + path, tokens[1], scope, key, payload)
            require(status == 202 and raw == original, "RESTART_ORIGINAL_KEY_CHANGED")
        restored, restored_contents = observe(service.uri, tokens[1], session, turn, evidence, "restored")
        after = database_snapshot(args.psql, service_env); write_json(evidence / "source-after-restart.json", after)
        require(after == before and restored == managed_result and restored_contents == contents and not provider.failures,
                "RESTART_CHANGED_ORIGINAL_WORK_OR_OUTPUT")
        service.stop(); service = None
        require(provider.counts == {"LOCAL": 3, "MANAGED": 3}, "RECOVERY_DISPATCHED_NEW_MODEL_WORK")
        require(all(sha(runtime / item["path"]) == item["sha256"] for item in jar_facts), "RUNTIME_ARTIFACT_CHANGED")
        require(all(sha(source / item["path"]) == item["sha256"] for item in source_files), "CONSUMER_SOURCE_CHANGED")
        write_json(evidence / "runtime-after.json", jar_facts)
        write_json(output / "result.json", {"passed": True, "localProviderCalls": 3, "managedProviderCalls": 3,
            "toolResultsPerMode": 2, "sameBusinessResult": True, "originalRestartReceiptsAndMaterial": True,
            "managedSessions": 1, "managedRuns": 1, "publicFactoryFacade": True, "factoryIsTrustedTCB": True,
            "localWithoutServiceCfJdbc": True, "qualification": "NOT_GRANTED", "modelQuality": "NOT_MEASURED_CONTROLLED_PROTOCOL"})
    except Exception as failure:
        write_json(output / "result.json", {"passed": False, "failureType": type(failure).__name__,
            "failureCode": str(failure) if isinstance(failure, RuntimeError) else "SEE_COMMAND_EVIDENCE", "qualification": "NOT_GRANTED"})
        raise
    finally:
        cleanup = []
        if service:
            try: service.stop(strict=False)
            except Exception as error: cleanup.append(type(error).__name__)
        if provider:
            try: provider.close()
            except Exception as error: cleanup.append(type(error).__name__)
            write_json(evidence / "provider-observations.json", {"counts": provider.counts, "requests": provider.requests, "failures": provider.failures})
        if secret_path.exists(): secret_path.unlink()
        leaks = []
        for p in evidence.rglob("*"):
            if p.is_file() and any(value.encode() in p.read_bytes() for value in tokens + [material_key, inbox_key, os.environ["LONGO_PACKAGE_TEST_PASSWORD"]]): leaks.append(p.name)
        if leaks or cleanup:
            write_json(output / "result.json", {"passed": False, "failureCode": "SECRET_LEAK_OR_CLEANUP_UNCONFIRMED",
                "secretLeakFiles": leaks, "cleanupFailureTypes": cleanup, "qualification": "NOT_GRANTED"})
            raise RuntimeError("SECRET_LEAK_OR_CLEANUP_UNCONFIRMED")
    if provider and provider.failures:
        write_json(output / "result.json", {"passed": False, "failureCode": "PROVIDER_PROTOCOL_FAILED",
            "qualification": "NOT_GRANTED"})
        raise RuntimeError("PROVIDER_PROTOCOL_FAILED")


def observation_database_snapshot(psql, environment):
    sql = """WITH sessions AS (SELECT command_scope_ref FROM cfa_durable_session_head WHERE scope_id='research-application-proof'),
      runs AS (SELECT run_id FROM cfa_durable_admission WHERE scope_id='research-application-proof')
      SELECT json_build_object(
      'sessionKeys',(SELECT count(*) FROM cfa_durable_session_head WHERE scope_id='research-application-proof' AND octet_length(observation_key)=32),
      'explicitSnapshots',(SELECT count(*) FROM cfa_session_view_snapshot WHERE scope_id='research-application-proof'),
      'liveExplicitSnapshots',(SELECT count(*) FROM cfa_session_view_snapshot WHERE scope_id='research-application-proof' AND snapshot_expires_at>clock_timestamp()),
      'standaloneCollections',(SELECT count(*) FROM cfa_session_output_snapshot WHERE scope_id='research-application-proof' AND parent_snapshot_ref IS NULL),
      'materialRoots',(SELECT count(*) FROM cfa_durable_material_root WHERE scope_ref IN(SELECT command_scope_ref FROM sessions)),
      'publicMaterials',(SELECT count(*) FROM cfa_session_public_material WHERE scope_ref IN(SELECT command_scope_ref FROM sessions)),
      'toolDispatchAttempts',(SELECT COALESCE(sum(e.dispatch_attempts),0) FROM cf_durable_effect e JOIN runs r USING(run_id) WHERE e.element_id='tool'),
      'providerDispatchAttempts',(SELECT COALESCE(sum(e.dispatch_attempts),0) FROM cf_durable_effect e JOIN runs r USING(run_id) WHERE e.element_id='provider'),
      'toolReceipts',(SELECT count(*) FROM cfa_durable_receipt p JOIN runs r ON p.run_id=r.run_id::text WHERE p.operation='tool'),
      'ordinaryRunLeases',(SELECT count(*) FROM cf_durable_run n JOIN runs r USING(run_id) WHERE n.status='RUNNING' AND NOT(n.termination_requested_at IS NOT NULL AND n.stop_mode='BOUNDED_DRAIN')),
      'ordinaryDispatchLeases',(SELECT count(*) FROM cf_durable_effect e JOIN runs r USING(run_id) WHERE e.status='RUNNING' AND e.running_operation='DISPATCH'));"""
    return {"authority": database_snapshot(psql, environment), "observation": support.db_query(psql, environment, sql)}


def observation_trace(consume, stop_service, launch, provider, psql, service_env, evidence, state, config_path, stage):
    consume("exercise")
    before = observation_database_snapshot(psql, service_env)
    write_json(evidence / "source-before-read-only.json", before)
    authority, counts = before["authority"], before["observation"]
    require(authority["runs"] == 40 and len(authority["sessions"]) == 2 and len(authority["turns"]) == 40
            and len(authority["commands"]) == 43 and all(t["terminalKind"] == "SUCCEEDED" for t in authority["turns"]), "ORIGINAL_RESEARCH_WORK_COUNTS")
    require({k: v for k, v in counts.items() if k not in ("materialRoots", "publicMaterials")} == {
            "sessionKeys": 2, "explicitSnapshots": 32, "liveExplicitSnapshots": 32, "standaloneCollections": 0,
            "toolDispatchAttempts": 80, "providerDispatchAttempts": 120, "toolReceipts": 80,
            "ordinaryRunLeases": 0, "ordinaryDispatchLeases": 0}, "ORIGINAL_OBSERVATION_COUNTS")
    require(provider.counts == {"LOCAL": 0, "MANAGED": 120} and len(provider.turn_counts) == 40
            and set(provider.turn_counts.values()) == {3} and not provider.failures, "ACTUAL_PROVIDER_COUNTS")
    provider.phase = "RECOVERY"
    consume("observe-only")
    after_reads = observation_database_snapshot(psql, service_env)
    write_json(evidence / "source-after-read-only.json", after_reads)
    require(after_reads == before, "ORDINARY_READS_CHANGED_AUTHORITY_OR_RETAINED_ROWS")
    stage("restart", lambda: (stop_service(), launch(2, config_path)))
    consume("recover")
    recovered = observation_database_snapshot(psql, service_env)
    write_json(evidence / "source-after-restart.json", recovered)
    require(recovered == before and not provider.failures and provider.counts["MANAGED"] == 120,
            "ORIGINAL_TOKEN_RECOVERY_CHANGED_WORK_OR_RETAINED_ROWS")
    commands = {entry["commandId"]: entry for entry in authority["commands"]}
    receipts = sorted(state.glob("*.receipt.json"))
    require(len(receipts) == 43, "ALL_ORIGINAL_RECEIPTS_REQUIRED")
    for path in receipts:
        raw = path.read_bytes(); receipt = json.loads(raw)
        require(raw.hex() == commands[receipt["commandRef"]["commandId"]]["receiptBytes"], "DATABASE_ORIGINAL_RECEIPT_DIFFERS")
    return {"passed": True, "mode": "managed-observation", "serverJvms": 2,
            "managedSessions": 2, "managedTurns": 40, "managedRuns": 40, "managedProviderCalls": 120,
            "actualToolDispatches": 80, "observers": 2, "concurrentOrdinaryReads": 160, "explicitSnapshots": 32,
            "capacityCode": "OBSERVATION_CAPACITY", "ordinaryReadsAfterSnapshotCapacity": True,
            "originalRestartReceiptsAndPages": True, "originalCursorWindowSeconds": 300,
            "originalTokensRefreshed": False, "ordinaryReadRetainedRowsUnchanged": True,
            "publicClientOnly": True, "clientHasDatabaseOrProviderCredentials": False,
            "unknownToAppliedTransition": "SEPARATE_REAL_POSTGRES_ORACLE_REQUIRED",
            "qualification": "NOT_GRANTED", "modelQuality": "NOT_MEASURED_CONTROLLED_PROTOCOL"}


def pause_database_snapshot(psql, environment):
    # Independent native dispatch evidence counts all Tool attempts, including incomplete ones.
    sql = """WITH runs AS (
      SELECT run_id FROM cfa_durable_admission WHERE scope_id='research-application-proof'),
      tool AS (SELECT e.* FROM cf_durable_effect e JOIN runs r USING(run_id) WHERE e.element_id='tool')
      SELECT json_build_object(
      'toolReceipts',(SELECT count(*) FROM cfa_durable_receipt p JOIN runs r ON p.run_id=r.run_id::text WHERE p.operation='tool'),
      'toolDispatchAttempts',(SELECT COALESCE(sum(dispatch_attempts),0) FROM tool),
      'toolCompleted',(SELECT count(*) FROM tool WHERE status='COMPLETED'),
      'toolRunning',(SELECT count(*) FROM tool WHERE status='RUNNING'),
      'ordinaryRunLeases',(SELECT count(*) FROM cf_durable_run n JOIN runs r USING(run_id) WHERE n.status='RUNNING' AND NOT(n.termination_requested_at IS NOT NULL AND n.stop_mode='BOUNDED_DRAIN')),
      'ordinaryDispatchLeases',(SELECT count(*) FROM cf_durable_effect e JOIN runs r USING(run_id) WHERE e.status='RUNNING' AND e.running_operation='DISPATCH'),
      'activeHolds',(SELECT count(*) FROM cf_durable_run_hold h JOIN runs r USING(run_id) WHERE h.state='ACTIVE'),
      'holdRevision',(SELECT COALESCE(sum(n.hold_revision),0) FROM cf_durable_run n JOIN runs r USING(run_id)),
      'pauseCommands',(SELECT count(*) FROM cfa_durable_command WHERE scope_id='research-application-proof' AND kind='PAUSE_TURN'),
      'resumeCommands',(SELECT count(*) FROM cfa_durable_command WHERE scope_id='research-application-proof' AND kind='RESUME_TURN'));"""
    return {"authority": database_snapshot(psql, environment), "native": support.db_query(psql, environment, sql)}


def review_source_facts(psql, environment):
    # Only original immutable Session facts and the original terminal row, never guessed view/cut positions.
    sql = """WITH turns AS (SELECT scope_id,session_id,turn_id,run_id,revision,state,rejection_reason,barrier_evidence_ref
        FROM cfa_durable_submission WHERE scope_id='research-application-proof'),
      reviews AS (SELECT f.revision,f.kind,f.fact_bytes,f.fact_digest FROM turns t
        JOIN cfa_durable_session_revision_fact f USING(scope_id,session_id)
        WHERE CASE WHEN f.kind='TURN_OBSERVED' AND substring(f.fact_bytes FROM 1 FOR 1)=decode('7b','hex')
          THEN convert_from(f.fact_bytes,'UTF8')::jsonb ELSE '{}'::jsonb END
          @> jsonb_build_object('schema','cfa.native-review-observation/1','runId',t.run_id::text,'turnId',t.turn_id)),
      terminal AS (SELECT t.revision,t.rejection_reason,t.barrier_evidence_ref,f.kind,f.fact_bytes,f.fact_digest
        FROM turns t LEFT JOIN cfa_durable_session_revision_fact f USING(scope_id,session_id,revision)
        WHERE t.state='TERMINAL')
      SELECT json_build_object(
       'reviews',COALESCE((SELECT json_agg(json_build_object('revision',revision,'kind',kind,
          'bytes',encode(fact_bytes,'base64'),'digest',fact_digest) ORDER BY revision) FROM reviews),'[]'::json),
       'terminal',COALESCE((SELECT json_agg(json_build_object('revision',revision,'kind',kind,'reason',rejection_reason,
          'barrier',barrier_evidence_ref,'bytes',encode(fact_bytes,'base64'),'digest',fact_digest)) FROM terminal),'[]'::json))"""
    return support.db_query(psql, environment, sql)


def validate_public_review_events(state, phase, snapshot_name, facts, expected_terminal=False):
    manifest = json.loads((state / (snapshot_name + '-snapshot.json')).read_bytes())
    public_turn = json.loads((state / (phase + '.json')).read_bytes())
    turn_ref = public_turn['turn']['turnRef']
    view_cut = int(public_turn['readCut']['revision'])
    summary = json.loads((state / (phase + '-events-summary.json')).read_bytes())
    require(1 <= int(summary['pages']) <= 32 and summary['originalTailCursor'] == manifest['tailCursor'], 'ORIGINAL_EVENT_CURSOR_REQUIRED')
    start = covered = int(manifest['readCut']['revision'])
    cursor = manifest['tailCursor']; events = []
    for number in range(int(summary['pages'])):
        page = json.loads((state / (phase + '-events-' + str(number) + '.json')).read_bytes())
        require(page['sessionRef'] == turn_ref['sessionRef'], 'ORIGINAL_EVENT_SESSION_REQUIRED')
        for event in page['events']:
            covered += 1
            require(int(event['sequence']) == covered and int(event['revision']) == covered, 'PUBLIC_EVENT_PREFIX_GAP')
            events.append(event)
        require(page['coverage']['kind'] == 'COMPLETE_VISIBLE_PREFIX'
                and int(page['coverage']['throughSequence']) == covered, 'PUBLIC_EVENT_COVERAGE_GAP')
        if number + 1 == int(summary['pages']):
            require(not page['events'] and page['nextCursor'] == cursor and int(page['readCut']['revision']) == covered,
                    'PUBLIC_STABLE_EMPTY_TAIL_REQUIRED')
        else:
            require(page['events'] and page['nextCursor'] != cursor, 'PUBLIC_EVENT_CURSOR_DID_NOT_ADVANCE')
        cursor = page['nextCursor']
    require(cursor == summary['nextCursor'] and covered == int(summary['throughSequence']), 'PUBLIC_EVENT_SUMMARY_MISMATCH')

    def match_original_fact(fact):
        raw = base64.b64decode(fact['bytes'])
        require(hashlib.sha256(raw).hexdigest() == fact['digest'] and fact['kind'] == 'TURN_OBSERVED', 'ORIGINAL_FACT_INTEGRITY_REQUIRED')
        revision = int(fact['revision'])
        require(start < revision <= covered, 'ORIGINAL_FACT_OUTSIDE_RETAINED_PUBLIC_PREFIX')
        observed = [event for event in events if int(event['revision']) == revision]
        require(len(observed) == 1 and observed[0]['kind'] == 'TURN_OBSERVED'
                and observed[0]['subject'] == {'type': 'TURN', 'turnRef': turn_ref}, 'EXACT_SOURCE_TURN_EVENT_REQUIRED')
        return raw

    true_facts = []
    for fact in facts['reviews']:
        raw = base64.b64decode(fact['bytes'])
        require(hashlib.sha256(raw).hexdigest() == fact['digest'], 'ORIGINAL_REVIEW_FACT_DIGEST')
        value = json.loads(raw)
        require(set(value) == {'schema', 'runId', 'turnId', 'reviewRequired'}
                and value['schema'] == 'cfa.native-review-observation/1'
                and value['turnId'] == turn_ref['turnId'] and isinstance(value['reviewRequired'], bool), 'ORIGINAL_REVIEW_FACT_SCHEMA')
        # The source SQL already joins the original run; compare independently with public binding too.
        execution = public_turn['turn']['binding']['executionRef']
        require(value['runId'] == execution['runId'], 'ORIGINAL_REVIEW_RUN_MISMATCH')
        if value['reviewRequired']: true_facts.append(fact)
        require(int(fact['revision']) <= covered, 'REVIEW_FACT_BEYOND_CAPTURED_PUBLIC_PREFIX')
        if start < int(fact['revision']): match_original_fact(fact)
    require(len(true_facts) == 1, 'ONE_ORIGINAL_REVIEW_ADOPTION_REQUIRED')
    if expected_terminal:
        require(len(facts['terminal']) == 1, 'ONE_ORIGINAL_TERMINAL_FACT_REQUIRED')
        terminal = facts['terminal'][0]; raw = match_original_fact(terminal)
        fields = ('terminal', 'FAILED', terminal['barrier'])
        expected = ''.join(str(len(field)) + ':' + field for field in fields).encode()
        require(terminal['reason'] == 'FAILED' and raw == expected and int(terminal['revision']) <= view_cut,
                'EXACT_TERMINAL_SOURCE_AND_PUBLIC_FAILED_CUT_REQUIRED')
    else:
        require(not facts['terminal'] and len(facts['reviews']) == 1, 'OBSERVATION_MUST_NOT_DUPLICATE_OR_CLEAR_REVIEW')
        match_original_fact(true_facts[0])
        require(int(true_facts[0]['revision']) <= view_cut, 'REVIEW_FACT_NOT_COVERED_BY_PUBLIC_VIEW')
    return {'phase': phase, 'startRevision': start, 'throughSequence': covered,
            'reviewFactRevisions': [int(f['revision']) for f in facts['reviews']],
            'terminalFactRevisions': [int(f['revision']) for f in facts['terminal']], 'matchedExactSourceRevisions': True}


def review_database_snapshot(psql, environment):
    sql = """WITH runs AS (SELECT run_id FROM cfa_durable_admission WHERE scope_id='research-application-proof'),
      effects AS (SELECT e.* FROM cf_durable_effect e JOIN runs r USING(run_id))
      SELECT json_build_object(
      'attempts',COALESCE((SELECT json_agg(json_build_object('effectId',effect_id,'elementId',element_id,
         'dispatch',dispatch_attempts,'reconcile',reconcile_attempts) ORDER BY effect_id) FROM effects),'[]'::json),
      'providerDispatchAttempts',(SELECT COALESCE(sum(dispatch_attempts),0) FROM effects WHERE element_id='provider'),
      'toolDispatchAttempts',(SELECT COALESCE(sum(dispatch_attempts),0) FROM effects WHERE element_id='tool'),
      'reviewRequiredEffects',(SELECT count(*) FROM effects WHERE review_required_at IS NOT NULL),
      'unknownEffects',(SELECT count(*) FROM effects WHERE status='UNKNOWN'))"""
    return {"authority": database_snapshot(psql, environment), "native": support.db_query(psql, environment, sql),
            "facts": review_source_facts(psql, environment)}


def require_review_identity(original, current):
    a, b = original["authority"], current["authority"]
    require(a["runs"] == b["runs"] == 1 and len(a["sessions"]) == len(b["sessions"]) == 1
            and len(a["turns"]) == len(b["turns"]) == 1 and len(a["commands"]) == len(b["commands"]) == 2,
            "EXACT_ORIGINAL_REVIEW_AUTHORITY_REQUIRED")
    require(a["sessions"] == b["sessions"] and a["commands"] == b["commands"], "ORIGINAL_REVIEW_RECEIPTS_OR_SESSION_CHANGED")
    require(all(a["turns"][0][key] == b["turns"][0][key] for key in ("runId", "turnId", "sessionId", "releaseRef")), "ORIGINAL_REVIEW_RUN_CHANGED")
    require(original["native"]["attempts"] == current["native"]["attempts"], "OBSERVATION_OR_RESTART_REDISPATCHED")


def run_pause(args, repo, output, observation=False, review=False):
    """The verifier owns SQL and host secrets; each client JVM receives only its HTTP token."""
    output.mkdir()
    evidence = output / "evidence"; evidence.mkdir()
    work = output / "work"; work.mkdir()
    source = output / "consumer-source"
    shutil.copytree(repo / "examples/managed-application-standalone", source,
                    ignore=shutil.ignore_patterns("target", ".idea", "*.class"))
    if review:
        private_support = source / "verifier-support"; private_support.mkdir()
        shutil.copyfile(repo / "scripts/fixtures/NativeEffectReviewDriver.java", private_support / "NativeEffectReviewDriver.java")
    source_facts = [{"path": str(p.relative_to(source)), "sha256": sha(p)} for p in sorted(source.rglob("*")) if p.is_file()]
    write_json(evidence / "source-files.json", source_facts)
    runtime = output / "runtime"; (runtime / "lib").mkdir(parents=True)
    environment = clean_environment()
    build_environment = dict(environment, MAVEN_OPTS="-Xmx256m")
    provider = service = None
    tokens = [secrets.token_urlsafe(32) for _ in range(3)]
    material_key, inbox_key = [base64.b64encode(secrets.token_bytes(32)).decode() for _ in range(2)]
    service_pids = []
    measurement_failures = []
    failure_live_captured = False
    raw_jfr = output / "private-jfr"
    if observation and args.observation_diagnostics:
        raw_jfr.mkdir(mode=0o700)
    def stage_event(name, edge, started=None, failed=False):
        at = time.monotonic()
        value = {"name": name, "edge": edge, "utc": __import__("datetime").datetime.now(__import__("datetime").timezone.utc).isoformat(),
                 "monotonicNanos": time.monotonic_ns(), "failed": failed}
        if started is not None: value["elapsedMillis"] = round((at - started) * 1000, 3)
        try:
            with (evidence / "validation-phases.jsonl").open("a") as stream: stream.write(json.dumps(value) + "\n")
        except Exception as failure: measurement_failures.append(type(failure).__name__)
        return at
    def stage(name, operation):
        started = stage_event(name, "start"); failed = True
        try:
            value = operation(); failed = False; return value
        finally: stage_event(name, "end", started, failed)
    def capture_live(label):
        nonlocal failure_live_captured
        if not observation or not args.observation_diagnostics or service is None or service.process is None: return
        failure_live_captured = True
        started = time.monotonic(); record = {"label": label, "pid": service.process.pid, "diagnosticOnly": True,
                                              "serviceAlive": service.process.poll() is None}
        try:
            require(record["serviceAlive"], "NO_LIVE_SERVICE")
            java = Path(shutil.which(args.java) or args.java).resolve(strict=True)
            dump = subprocess.run([str(java.with_name("jcmd")), str(service.process.pid), "Thread.print", "-l"],
                    stdout=subprocess.PIPE, stderr=subprocess.PIPE, env=environment, timeout=5)
            require(len(dump.stdout) <= 2097152 and not any(value.encode() in dump.stdout for value in tokens + [material_key,inbox_key,os.environ["LONGO_PACKAGE_TEST_PASSWORD"]]), "DIAGNOSTIC_OUTPUT_REJECTED")
            (evidence / (label + "-threads.txt")).write_bytes(dump.stdout)
            record["threadExitCode"] = dump.returncode
        except Exception as failure: record["threadFailureType"] = type(failure).__name__
        try:
            database = os.environ["LONGO_PACKAGE_TEST_URL"].rsplit("/",1)[1]
            diag_env = dict(environment, PGPASSWORD=os.environ["LONGO_PACKAGE_TEST_PASSWORD"])
            collector = subprocess.run(["python3", str(args.observation_diagnostics / "collect.py"), "--database", database,
                    "--output", str(evidence / (label + "-database"))], env=diag_env, stdout=subprocess.PIPE, stderr=subprocess.PIPE, timeout=10)
            record["collectorExitCode"] = collector.returncode
            record["collectorStdoutSha256"] = hashlib.sha256(collector.stdout).hexdigest()
        except Exception as failure: record["collectorFailureType"] = type(failure).__name__
        finally:
            record["elapsedMillis"] = round((time.monotonic() - started) * 1000, 3)
            try: write_json(evidence / (label + "-capture.json"), record)
            except Exception as failure: measurement_failures.append(type(failure).__name__)
    try:
        options = maven_options(args)
        app = runtime / "lib/io.github.ohyusu.longo.examples.research-application-1.0.0.jar"
        if args.observation_runtime_manifest:
            require(observation, "FROZEN_RUNTIME_ONLY_FOR_OBSERVATION")
            require(args.observation_runtime_manifest.stat().st_size <= 262144, "FROZEN_MANIFEST_BOUND")
            frozen = json.loads(args.observation_runtime_manifest.read_text())
            require(frozen["schema"] == "research08.frozen-runtime/v1" and len(frozen["jars"]) == 43, "EXACT_FROZEN_RUNTIME")
            for name, item in frozen["jars"].items():
                original = Path(item["path"])
                require(name == Path(name).name and name.endswith(".jar") and original.is_file()
                        and not original.is_symlink() and sha(original) == item["sha256"]
                        and original.stat().st_size == item["bytes"], "FROZEN_RUNTIME_CHANGED")
                os.link(original, runtime / "lib" / name)
            require(app.is_file(), "ORIGINAL_INDEPENDENT_APPLICATION_REQUIRED")
            write_json(evidence / "build.json", {"mode": "REUSE_EXACT_PREVIOUSLY_INSTALLED_PUBLIC_RUNTIME",
                       "newMavenBuild": False, "diagnosticClientCompiledSeparately": True, "sourceManifest": str(args.observation_runtime_manifest)})
        else:
            invoke([args.maven, *options, "clean", "package", "dependency:copy-dependencies", "-DincludeScope=runtime",
                    "-Dmdep.prependGroupId=true", "-DoutputDirectory=" + str(runtime / "lib")],
                    source, build_environment, evidence, "build", timeout=300)
            shutil.copyfile(source / "target/research-application-1.0.0.jar", app)
        jars = sorted((runtime / "lib").glob("*.jar"))
        require(jars and all(p.is_file() and not p.is_symlink() for p in jars), "EXACT_JARS_REQUIRED")
        require(not any(any(x in p.name for x in ("conformance", "testkit", "junit", "example-managed")) for p in jars), "FORBIDDEN_RUNTIME_ARTIFACT")
        # These are the complete declared public Client dependencies: API, Protocol and Jackson Core.
        # Compile the single consumer source again against precisely this closure, then package it alone.
        public_prefixes = ("io.github.ohyusu.longo.longo-api-", "io.github.ohyusu.longo.longo-protocol-",
                           "io.github.ohyusu.longo.longo-client-", "tools.jackson.core.jackson-core-")
        selected = [p for p in jars if p.name.startswith(public_prefixes)]
        require(len(selected) == 4 and all(sum(p.name.startswith(prefix) for p in selected) == 1 for prefix in public_prefixes),
                "EXACT_PUBLIC_CLIENT_CLOSURE_REQUIRED")
        client_runtime = runtime / "client"; client_runtime.mkdir()
        client_dependencies = []
        for item in selected:
            target = client_runtime / item.name; shutil.copyfile(item, target); client_dependencies.append(target)
        classes = work / "client-classes"; classes.mkdir()
        java_executable = Path(shutil.which(args.java) or args.java).resolve(strict=True)
        javac, jar = java_executable.with_name("javac"), java_executable.with_name("jar")
        consumer_name = "ManagedObservationClient" if observation else "ManagedPauseClient"
        client_source = source / ("src/main/java/example/research/" + consumer_name + ".java")
        invoke([str(javac), "--release", "17", "-cp", os.pathsep.join(map(str, client_dependencies)), "-d", str(classes), str(client_source)],
                work, environment, evidence, "client-javac")
        client_jar = client_runtime / ("managed-observation-client.jar" if observation else "managed-pause-client.jar")
        invoke([str(jar), "--create", "--file", str(client_jar), "-C", str(classes), "."], work, environment, evidence, "client-jar")
        client_jars = [*client_dependencies, client_jar]
        driver = None
        driver_jar = None
        if review:
            driver_classes = work / "native-review-driver-classes"; driver_classes.mkdir()
            invoke([str(javac), "--release", "17", "-cp", os.pathsep.join(map(str, jars)), "-d", str(driver_classes),
                    str(source / "verifier-support/NativeEffectReviewDriver.java")], work, environment, evidence, "review-driver-javac")
            driver_jar = runtime / "native-review-driver.jar"
            invoke([str(jar), "--create", "--file", str(driver_jar), "-C", str(driver_classes), "."], work, environment, evidence, "review-driver-jar")
            driver = [args.java, "-Xmx128m", "-cp", os.pathsep.join(map(str, [*jars, driver_jar])), "example.review.NativeEffectReviewDriver"]
            write_json(evidence / "review-driver-boundary.json", {"publicClientClasspathIncludesDriver": False,
                       "serviceClasspathIncludesDriver": False, "runtimeCreatedByDriver": False,
                       "operations": ["requestEffectReview", "resolveEffect:FAIL_RUN"], "directSqlWrites": False})
        for artifact in [*jars, *client_jars]:
            with zipfile.ZipFile(artifact) as archive:
                manifest = archive.read("META-INF/MANIFEST.MF") if "META-INF/MANIFEST.MF" in archive.namelist() else b""
                require(re.search(rb"(?im)^Class-Path\s*:", manifest) is None, "MANIFEST_CLASSPATH_NOT_ALLOWED")
        client = [args.java, "-Xmx128m", "-cp", os.pathsep.join(map(str, client_jars)), "example.research." + consumer_name]
        managed = [args.java, "-Xmx256m", "-cp", os.pathsep.join(map(str, jars)), MAIN]
        for label, paths in (("managed", jars), ("client", client_jars)):
            (runtime / (label + ".classpath")).write_text("\n".join(str(p.relative_to(runtime)) for p in paths) + "\n")
        jar_facts = [{"path": str(p.relative_to(runtime)), "sha256": sha(p), "bytes": p.stat().st_size} for p in [*jars, *client_jars, *([driver_jar] if review else [])]]
        write_json(evidence / "runtime-before.json", jar_facts)
        provider = ObservationProvider(evidence, tokens[0]) if observation else Provider(evidence, tokens[0], pause_second=True, review_crash=review)
        spec = {"schema": "cfa.research-agent/v1", "definitionVersion": "research-v1",
                "instructions": "Use the published catalog to answer with exact source citations.",
                "model": {"endpointUri": provider.uri, "endpointAuthorityId": "research-provider", "accountId": "protocol-fixture",
                          "modelId": "research-fixture", "credentialAuthorityId": "host-secrets", "credentialLogicalId": "research-model"},
                "modelResponseWindowMillis": "120000", "toolTimeoutMillis": "10000",
                "sources": {"policy": SOURCE, "unrelated": {"title": "Transport", "uri": "https://example.org/transport", "text": "Transport uses TLS."}}}
        definition = work / "definition.json"; write_json(definition, spec)
        bundle = work / "release"
        prepared = invoke([*managed, "prepare", str(definition), str(bundle)], work, environment, evidence, "prepare")
        lines = [line for line in prepared.splitlines() if line.startswith(b"{")]
        require(len(lines) == 1, "PREPARED_RELEASE_REF_REQUIRED")
        released = json.loads(lines[0]); release = released["releaseRef"]
        require(released["definitionSchema"] == spec["schema"] and released["qualification"] == "NOT_EVALUATED", "NO_FAKE_QUALIFICATION")
        require(not provider.requests and not provider.failures, "PREPARATION_OPENED_PROVIDER")
        bundle_facts = [{"path": str(p.relative_to(bundle)), "sha256": sha(p)} for p in sorted(bundle.rglob("*")) if p.is_file()]
        write_json(evidence / "bundle-before.json", bundle_facts)
        service_env = dict(environment, LONGO_PACKAGE_TEST_URL=os.environ["LONGO_PACKAGE_TEST_URL"],
                LONGO_PACKAGE_TEST_USER=os.environ["LONGO_PACKAGE_TEST_USER"], LONGO_PACKAGE_TEST_PASSWORD=os.environ["LONGO_PACKAGE_TEST_PASSWORD"],
                LONGO_RESEARCH_MODEL=tokens[0], LONGO_RESEARCH_USER=tokens[1], LONGO_RESEARCH_ADMIN=tokens[2],
                LONGO_RESEARCH_MATERIAL=material_key, LONGO_RESEARCH_INBOX=inbox_key)
        source_config = {"url": service_env["LONGO_PACKAGE_TEST_URL"], "user": service_env["LONGO_PACKAGE_TEST_USER"],
                         "password": {"env": "LONGO_PACKAGE_TEST_PASSWORD"}}
        target = support.db_query(args.psql, service_env, "SELECT json_build_object('database',current_database());")
        expected_database = urlparse(service_env["LONGO_PACKAGE_TEST_URL"].removeprefix("jdbc:")).path.removeprefix("/")
        require(target == {"database": expected_database}, "EXACT_TEST_DATABASE_REQUIRED")
        write_json(evidence / "database-preflight.json", target)
        install = work / "install.json"; write_json(install, {"schema": "cfa.managed-read-install/v1", "source": source_config})
        invoke([*managed, "admin-install", str(install)], work, service_env, evidence, "install")
        initial = database_snapshot(args.psql, service_env)
        require(not initial["sessions"] and not initial["commands"] and initial["runs"] == 0, "FRESH_EXECUTION_DOMAIN_REQUIRED")
        actor = {"issuer": "research-auth", "subject": "reader", "kind": "HUMAN"}
        config = {"schema": "cfa.managed-read-host/v1", "mode": "PREVIEW", "scope": SCOPE, "executionScope": EXECUTION,
                "sessionControls": {"maxSessionUpdates": "4", "maxSessionPauseCauses": "2"},
                "source": source_config, "inboxKey": {"env": "LONGO_RESEARCH_INBOX"},
                "material": {"namespace": "research-content", "keyAuthorityId": "research-keys", "writeKeyId": "v1",
                             "keys": [{"keyId": "v1", "secret": {"env": "LONGO_RESEARCH_MATERIAL"}}]},
                "releases": [{"bundle": str(bundle), "credentials": [{"authorityId": "host-secrets", "logicalId": "research-model", "secret": {"env": "LONGO_RESEARCH_MODEL"}}]}],
                "defaultReleaseRef": release,
                "auth": {"business": [{"actor": actor, "ownerBindingRef": "sha256:" + hashlib.sha256(b"research-owner").hexdigest(),
                    "permissions": ["CREATE_SESSION", "SUBMIT", "READ", "PAUSE_TURN", "RESUME_TURN"], "tokens": [{"env": "LONGO_RESEARCH_USER"}]}],
                    "management": [{"actor": actor, "permissions": ["READ_OPERATIONS", "UPDATE_PUBLICATION_POLICY"], "tokens": [{"env": "LONGO_RESEARCH_ADMIN"}]}], "approvers": []},
                "listen": {"host": "127.0.0.1", "port": 0}}
        if observation:
            del config["sessionControls"]
            config["auth"]["business"][0]["permissions"] = ["CREATE_SESSION", "SUBMIT", "READ", "CLOSE_NEW_WORK"]
        config_path = work / "host.json"; write_json(config_path, config)
        withdrawn = json.loads(json.dumps(config)); withdrawn["auth"]["business"][0]["permissions"] = [p for p in withdrawn["auth"]["business"][0]["permissions"] if p != "RESUME_TURN"]
        withdrawn_path = work / "host-withdrawn-resume.json"; write_json(withdrawn_path, withdrawn)
        client_environment = dict(environment, LONGO_RESEARCH_USER=tokens[1])
        require(not any(k in client_environment for k in service_env.keys() - environment.keys() - {"LONGO_RESEARCH_USER"}), "CLIENT_CREDENTIAL_ISOLATION")
        write_json(evidence / "client-environment-names.json", sorted(client_environment))
        state = evidence / "client-state"

        def consume(mode):
            return stage(mode, lambda: invoke([*client, mode, service.uri, "LONGO_RESEARCH_USER", str(state)], work,
                    client_environment, evidence, "client-" + mode, timeout=300 if mode == "exercise" else 150))

        def snapshot(label, tools, holds, revision, resumes):
            value = pause_database_snapshot(args.psql, service_env)
            write_json(evidence / (label + ".json"), value)
            native, authority = value["native"], value["authority"]
            ordinary_run, ordinary_dispatch = native["ordinaryRunLeases"], native["ordinaryDispatchLeases"]
            if label == "source-before-provider-release":
                require(ordinary_dispatch >= 1, "ORIGINAL_ADMITTED_PROVIDER_LEASE_REQUIRED")
            else:
                require(ordinary_run == 0 and ordinary_dispatch == 0, "ORDINARY_LEASE_NOT_SETTLED:" + label)
            require({k: v for k, v in native.items() if k not in ("ordinaryRunLeases", "ordinaryDispatchLeases")} == {"toolReceipts": tools, "toolDispatchAttempts": tools, "toolCompleted": tools, "toolRunning": 0,
                    "activeHolds": holds, "holdRevision": revision, "pauseCommands": 2, "resumeCommands": resumes}, "ORIGINAL_NATIVE_COUNTS:" + label)
            require(authority["runs"] == 1 and len(authority["sessions"]) == 1 and len(authority["turns"]) == 1
                    and len(authority["commands"]) == 4 + resumes, "ORIGINAL_AUTHORITY_COUNTS:" + label)
            return value

        def launch(number, path):
            nonlocal service
            service = support.ServiceProcess(evidence / ("service-" + str(number) + ".log"))
            command = [*managed, "serve", str(path)]
            if observation and args.observation_diagnostics:
                settings = args.observation_diagnostics / "observation.jfc"
                require(settings.is_file() and "," not in str(settings) and "," not in str(raw_jfr), "EXACT_JFR_SETTINGS")
                flag = "-XX:StartFlightRecording=name=research08,settings=" + str(settings) + ",filename=" + str(raw_jfr / ("service-" + str(number) + ".jfr")) + ",disk=true,dumponexit=true,maxsize=32m,maxage=15m"
                command.insert(1, flag)
            write_json(evidence / ("service-" + str(number) + ".command.json"), {"argv": command, "cwd": str(work)})
            stage("service-" + str(number) + "-start", lambda: service.start(command, work, service_env))
            service_pids.append(service.process.pid)
            write_json(evidence / "service-live.json", {"pid": service.process.pid, "generation": number})

        def stop_service():
            nonlocal service
            stage("service-stop", lambda: service.stop()); service = None

        launch(1, config_path)
        provider.phase = "MANAGED"
        if observation:
            result = observation_trace(consume, stop_service, launch, provider, args.psql, service_env, evidence, state, config_path, stage)
        elif review:
            consume("init")
            require(provider.second_entered.wait(30), "REAL_SECOND_PROVIDER_NOT_ENTERED")
            consume("review-baseline")
            before_arm = review_database_snapshot(args.psql, service_env)
            write_json(evidence / "review-before-arm.json", before_arm)
            require(before_arm["native"]["providerDispatchAttempts"] == 2 and before_arm["native"]["toolDispatchAttempts"] == 1,
                    "ORIGINAL_SECOND_PROVIDER_AND_FIRST_TOOL_REQUIRED")
            stage("native-review-arm", lambda: invoke([*driver, "arm", str(state)], work, service_env, evidence, "native-review-arm"))
            consume("review-blocked")
            blocked = review_database_snapshot(args.psql, service_env)
            write_json(evidence / "review-before-crash.json", blocked)
            write_json(evidence / "review-blocked-event-source-match.json", validate_public_review_events(
                    state, "review-blocked", "review-before", blocked["facts"], expected_terminal=False))
            require_review_identity(before_arm, blocked)
            require(blocked["native"]["reviewRequiredEffects"] == 1 and blocked["native"]["unknownEffects"] == 1,
                    "ORIGINAL_NATIVE_REVIEW_REQUIRED")
            require(provider.counts == {"LOCAL": 0, "MANAGED": 2} and not provider.failures, "REVIEW_OBSERVATION_REDISPATCHED")
            # Kill only the process group created by this ServiceProcess owner; this is a crash gate,
            # never a graceful-shutdown claim. No late model result can be adopted after confirmed exit.
            require(service.process.poll() is None and os.getpgid(service.process.pid) == service.process.pid,
                    "EXACT_OWNED_SERVICE_GROUP_REQUIRED")
            crashed_pid = service.process.pid
            service.signal_group(signal.SIGKILL)
            require(service.wait_settled(service.KILL_SECONDS), "OWNED_CRASH_EXIT_UNCONFIRMED")
            require(service.process.returncode == -signal.SIGKILL, "EXACT_CRASH_SIGNAL_REQUIRED")
            service.process.stdout.close(); service.log.close(); service = None
            write_json(evidence / "first-service-crash.json", {"pid": crashed_pid, "signal": "SIGKILL",
                       "exitCode": -signal.SIGKILL, "ownedGroupAbsent": True, "kind": "CONTROLLED_CRASH"})
            provider.abort_second.set(); provider.second_release.set()
            require(provider.second_aborted.wait(10), "ORIGINAL_RESPONSE_ABORT_UNCONFIRMED")
            provider.phase = "RECOVERY"
            launch(2, config_path)
            consume("review-restored")
            restored = review_database_snapshot(args.psql, service_env)
            write_json(evidence / "review-after-restart.json", restored)
            write_json(evidence / "review-restored-event-source-match.json", validate_public_review_events(
                    state, "review-restored", "review-before", restored["facts"], expected_terminal=False))
            require_review_identity(blocked, restored)
            require(blocked["facts"] == restored["facts"], "RESTART_OR_POLLS_CHANGED_REVIEW_FACTS")
            require(restored["native"]["reviewRequiredEffects"] == 1 and restored["native"]["unknownEffects"] == 1,
                    "RESTART_MUST_RETAIN_ORIGINAL_REVIEW")
            require(provider.counts == {"LOCAL": 0, "MANAGED": 2} and not provider.failures, "RESTART_REDISPATCHED")
            stage("native-review-resolve", lambda: invoke([*driver, "resolve", str(state)], work, service_env, evidence, "native-review-resolve"))
            consume("review-failed")
            finished = review_database_snapshot(args.psql, service_env)
            write_json(evidence / "review-after-fail-run.json", finished)
            write_json(evidence / "review-failed-event-source-match.json", validate_public_review_events(
                    state, "review-failed", "review-blocked", finished["facts"], expected_terminal=True))
            require_review_identity(blocked, finished)
            require(finished["native"]["reviewRequiredEffects"] == 0 and finished["native"]["unknownEffects"] == 0
                    and finished["authority"]["turns"][0]["terminalKind"] == "FAILED", "AUDITED_ORIGINAL_FAILURE_REQUIRED")
            require(provider.counts == {"LOCAL": 0, "MANAGED": 2} and not provider.failures
                    and len(provider.aborted_responses) == 1, "EXACT_PROVIDER_REVIEW_COUNTS")
            original_commands = {entry["key"]: entry for entry in finished["authority"]["commands"]}
            for name, key in (("create", "research-pause-create"), ("submit", "research-pause-submit")):
                require((state / (name + ".receipt.json")).read_bytes().hex() == original_commands[key]["receiptBytes"],
                        "DATABASE_ORIGINAL_RECEIPT_DIFFERS")
            result = {"passed": True, "mode": "managed-review", "serverJvms": 2, "firstRestartKind": "CONTROLLED_CRASH",
                "managedProviderCalls": 2, "actualToolDispatches": 1, "managedSessions": 1, "managedTurns": 1, "managedRuns": 1,
                "originalRestartReceipts": True, "originalSnapshotPages": True, "originalTailCursor": True,
                "restartPreservedBlocked": True, "operatorDecision": "FAIL_RUN", "externalInvocationExecution": "POSSIBLE",
                "noRedispatch": True, "publicClientOnly": True, "clientHasDatabaseOrProviderCredentials": False,
                "qualification": "NOT_GRANTED", "modelQuality": "NOT_MEASURED_CONTROLLED_PROTOCOL"}
        else:
            consume("init")
            require(provider.second_entered.wait(30), "REAL_SECOND_PROVIDER_NOT_ENTERED")
            consume("pause")
            # Receipt evidence proves Tool 1 completed before both native causes adopted and response 2 released.
            before_release = snapshot("source-before-provider-release", 1, 2, 2, 0)
            require(provider.counts == {"LOCAL": 0, "MANAGED": 2}, "SECOND_PROVIDER_GATE_COUNTS")
            provider.second_release.set()
            consume("await-paused")
            before_restart = snapshot("source-before-restart", 1, 2, 2, 0)
            require(before_restart["authority"] == before_release["authority"], "PAUSE_SETTLEMENT_CHANGED_COMMANDS")
            provider.phase = "RECOVERY"
            service.stop(); service = None
            launch(2, withdrawn_path)
            consume("revoked")
            after_denial = snapshot("source-after-denial", 1, 2, 2, 0)
            require(after_denial == before_restart, "DENIED_RESUME_CHANGED_ORIGINAL_WORK")
            service.stop(); service = None
            launch(3, config_path)
            consume("release-one")
            one_remaining = snapshot("source-one-cause", 1, 1, 3, 1)
            require(provider.counts == {"LOCAL": 0, "MANAGED": 2} and not provider.failures, "RESTART_OR_SINGLE_RELEASE_DISPATCHED_PROVIDER")
            provider.phase = "MANAGED"
            consume("finish")
            finished = snapshot("source-completed", 2, 0, 4, 2)
            require(provider.counts == {"LOCAL": 0, "MANAGED": 3} and not provider.failures, "FINAL_PROVIDER_COUNTS")
            # Independently match every persisted consumer receipt to original immutable database receipt bytes.
            original_commands = {entry["key"]: entry for entry in finished["authority"]["commands"]}
            for name, key in (("create", "research-pause-create"), ("submit", "research-pause-submit"),
                    ("pause-a", "research-pause-a"), ("pause-b", "research-pause-b"),
                    ("release-a", "research-release-a"), ("release-b", "research-release-b")):
                require((state / (name + ".receipt.json")).read_bytes().hex() == original_commands[key]["receiptBytes"], "DATABASE_ORIGINAL_RECEIPT_DIFFERS")
            identities = before_restart["authority"]
            require(finished["authority"]["sessions"] == identities["sessions"]
                    and finished["authority"]["turns"][0]["runId"] == identities["turns"][0]["runId"]
                    and finished["authority"]["turns"][0]["terminalKind"] == "SUCCEEDED", "ORIGINAL_RUN_OR_SESSION_REPLACED")
            business = json.loads((state / "business-result.json").read_bytes())
            require([json.loads(value) for value in business["toolResults"]] == [
                    {"sources": [{"sourceId": "policy", "title": SOURCE["title"], "uri": SOURCE["uri"]}]},
                    dict(sourceId="policy", **SOURCE)] and ANSWER in business["messages"], "REAL_RESEARCH_RESULT_REQUIRED")
        service.stop(); service = None
        require(all(sha(runtime / fact["path"]) == fact["sha256"] for fact in jar_facts), "RUNTIME_ARTIFACT_CHANGED")
        require(all(sha(source / fact["path"]) == fact["sha256"] for fact in source_facts), "CONSUMER_SOURCE_CHANGED")
        require(all(sha(bundle / fact["path"]) == fact["sha256"] for fact in bundle_facts), "ORIGINAL_RELEASE_BUNDLE_CHANGED")
        require(len(set(service_pids)) == (2 if observation or review else 3), "DISTINCT_SERVER_JVMS_REQUIRED")
        write_json(evidence / "runtime-after.json", jar_facts)
        write_json(evidence / "bundle-after.json", bundle_facts)
        if observation or review:
            result.update({"clientDependencyJars": [p.name for p in client_dependencies], "serverProcessIds": service_pids})
            write_json(output / "result.json", result)
        else:
            write_json(output / "result.json", {"passed": True, "mode": "managed-pause", "serverJvms": 3,
                "managedProviderCalls": 3, "actualToolDispatches": 2, "managedSessions": 1, "managedTurns": 1, "managedRuns": 1,
                "sameKeyPauseRequests": 8, "pauseCauses": 2, "releaseCommands": 2,
                "originalRestartReceipts": True, "currentPermissionWithdrawalAtRestart": True,
                "permissionHotReload": "NOT_TESTED", "singleCauseReleaseRemainsPaused": True,
                "publicClientOnly": True, "clientHasDatabaseOrProviderCredentials": False,
                "clientDependencyJars": [p.name for p in client_dependencies], "serverProcessIds": service_pids,
                "qualification": "NOT_GRANTED", "modelQuality": "NOT_MEASURED_CONTROLLED_PROTOCOL"})
    except Exception as failure:
        capture_live("failure-before-stop")
        write_json(output / "result.json", {"passed": False, "mode": "managed-observation" if observation else "managed-review" if review else "managed-pause", "failureType": type(failure).__name__,
            "failureCode": str(failure) if isinstance(failure, RuntimeError) else "SEE_COMMAND_EVIDENCE", "qualification": "NOT_GRANTED"})
        raise
    finally:
        cleanup = []
        if service:
            try: service.stop(strict=False)
            except Exception as error: cleanup.append(type(error).__name__)
        if provider:
            if review and (service is None or service.process is None or service.process.poll() is not None):
                provider.abort_second.set()
            try: provider.close()
            except Exception as error: cleanup.append(type(error).__name__)
            write_json(evidence / "provider-observations.json", {"counts": provider.counts, "requests": provider.requests, "failures": provider.failures, **({"expectedAbortedResponses": provider.aborted_responses} if review else {})})
        leaks = []
        for path in evidence.rglob("*"):
            if path.is_file() and any(value.encode() in path.read_bytes() for value in tokens + [material_key, inbox_key, os.environ["LONGO_PACKAGE_TEST_PASSWORD"]]):
                leaks.append(str(path.relative_to(evidence)))
        if observation:
            try: write_json(evidence / "measurement-status.json", {"failures": measurement_failures,
                    "failureLiveCapturedBeforeStop": failure_live_captured, "rawJfrPublicSharing": "FORBIDDEN"})
            except Exception: pass
        if leaks or cleanup:
            write_json(output / "result.json", {"passed": False, "failureCode": "SECRET_LEAK_OR_CLEANUP_UNCONFIRMED",
                "secretLeakFiles": leaks, "cleanupFailureTypes": cleanup, "qualification": "NOT_GRANTED"})
            raise RuntimeError("SECRET_LEAK_OR_CLEANUP_UNCONFIRMED")
    if provider and provider.failures:
        write_json(output / "result.json", {"passed": False, "failureCode": "PROVIDER_PROTOCOL_FAILED",
            "qualification": "NOT_GRANTED"})
        raise RuntimeError("PROVIDER_PROTOCOL_FAILED")


if __name__ == "__main__":
    main()
