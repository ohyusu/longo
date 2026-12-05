#!/usr/bin/env python3
"""Independent Direct/HTTP ablation of explicit tool-text previews.

Deterministic visible-information checks; not an online model-quality or token benchmark.
"""
from __future__ import annotations
import argparse, hashlib, json, os, re, secrets, shutil, threading, time
from pathlib import Path
from verify_managed_application import Provider, clean_environment, invoke, sha, tool_result_payload
from verify_managed_package import canonical, require, write_json

MAIN = "example.context.ContextMain"
SYSTEM = "Use only the actual tool text in this request. Preview text is incomplete. Report missing evidence instead of guessing. Do not rerun a tool to recover omitted text."
P = "Preference: report only values present in current evidence."
DOCUMENT = "HEAD_VALUE: edge-amber-7\n" + "filler 检索🙂 alpha beta gamma\n" * 220 + "MIDDLE_VALUE: mid-cobalt-29\n" + "filler 检索🙂 alpha beta gamma\n" * 220 + "TAIL_VALUE: tail-olive-3\n"
END = "\n[End preview. Omitted text is unknown here. Read original Turn outputs then content with current READ permission.]"


def parse_preview(text):
    header, payload = text.split("\nheadPreview:\n", 1)
    lines = header.splitlines()
    require(len(lines) == 6 and lines[0] == "[CompileFlow tool text preview; incomplete=true]", "EXPLICIT_INCOMPLETE_MARKER")
    require(lines[1].startswith("source=") and lines[2].startswith("textSha256=") and lines[3].startswith("textUtf8Bytes="), "EXACT_PREVIEW_SOURCE_HEADER")
    source = json.loads(lines[1][len("source="):])
    head_range = re.fullmatch(r"headRange=\[0,(\d+)\)", lines[4]); tail_range = re.fullmatch(r"tailRange=\[(\d+),(\d+)\)", lines[5])
    require(head_range is not None and tail_range is not None and payload.endswith(END), "EXACT_PREVIEW_RANGES")
    head, tail = payload[:-len(END)].split("\ntailPreview:\n", 1)
    raw = DOCUMENT.encode(); head_end = int(head_range[1]); tail_start, tail_end = map(int, tail_range.groups())
    require(0 <= head_end < tail_start <= tail_end == len(raw) and head_end + tail_end - tail_start <= 1024, "HEAD_TAIL_BYTE_BOUND")
    require(head == raw[:head_end].decode("utf-8", errors="strict") and tail == raw[tail_start:].decode("utf-8", errors="strict"), "EXACT_UTF8_HEAD_TAIL")
    require(lines[2] == "textSha256=sha256:" + hashlib.sha256(raw).hexdigest() and lines[3] == "textUtf8Bytes=" + str(len(raw)), "ORIGINAL_TEXT_DIGEST_AND_SIZE")
    require("MIDDLE_VALUE" not in text, "MIDDLE_MUST_BE_ACTUALLY_OMITTED")
    return {"source": source, "headEnd": head_end, "tailStart": tail_start, "textUtf8Bytes": len(raw), "visibleTextUtf8Bytes": head_end + tail_end - tail_start}


class ContextProvider(Provider):
    def __init__(self, evidence, credential, preview):
        self.preview = preview; self.attempts = 0; self.seen = {}; self.returned = []
        super().__init__(evidence, credential)

    def respond(self, raw):
        with self.lock:
            ordinal = self.attempts; self.attempts += 1
        (self.evidence / ("provider-attempt-%03d.json" % ordinal)).write_bytes(raw)
        request = json.loads(raw)
        require(request.get("model") == "context-preview-fixture" and request.get("stream") is True and request.get("thinking") == {"type": "disabled"} and request.get("max_tokens") == 2048, "FIXED_REAL_ADAPTER_OPTIONS")
        messages = request.get("messages", [])
        require([m.get("content") for m in messages if m.get("role") == "system"] == [SYSTEM], "SYSTEM_AUTHORITY_CHANGED")
        require([t["function"]["name"] for t in request.get("tools", [])] == ["read_document"], "NO_AUTOMATIC_RETRIEVAL_TOOL")
        tasks = [(i, m["content"].splitlines()[0][len("CONTEXT_CASE "):]) for i,m in enumerate(messages) if m.get("role") == "user" and isinstance(m.get("content"), str) and m["content"].startswith("CONTEXT_CASE ")]
        require(tasks, "ORIGINAL_TASK_REQUIRED"); position, case = tasks[-1]
        expected = {"source": 1, "load": 2, "edge": 1, "middle": 1, "after-revoke": 1}
        require(case in expected, "UNPLANNED_CASE")
        with self.lock:
            step = self.seen.get(case, 0); require(step < expected[case], "UNEXPECTED_PROVIDER_CONTINUATION_OR_RETRY")
            self.seen[case] = step + 1
        tools = [m for m in messages if m.get("role") == "tool"]
        preview = None
        if case in ("edge", "middle") or (case == "load" and step == 1):
            require(len(tools) == 1 and tools[0].get("tool_call_id") == "read-original", "ONE_ORIGINAL_COMPLETE_TOOL_RESULT")
            intents = [c for m in messages if m.get("role") == "assistant" for c in m.get("tool_calls", []) if c.get("id") == "read-original"]
            require(len(intents) == 1 and intents[0]["function"]["name"] == "read_document" and json.loads(intents[0]["function"]["arguments"]) == {}, "ORIGINAL_TOOL_INTENT_PRESERVED")
            tool_text = tool_result_payload(tools[0]["content"], "read_document", "NOT_APPLICABLE")
            if self.preview:
                preview = parse_preview(tool_text)
            else:
                require(tool_text == DOCUMENT, "OFF_MUST_RECEIVE_COMPLETE_ORIGINAL_DOCUMENT")
        if case == "source":
            require(not tools, "NO_TOOL_ON_SOURCE"); answer, delta, finish = "SOURCE_RECORDED", None, "stop"
        elif case == "load":
            require(P in canonical(messages).decode(), "EXPLICIT_MEMORY_ACTUALLY_SELECTED")
            if step == 0:
                require(not tools, "NO_EXISTING_TOOL_ON_LOAD")
                answer = None; delta = {"tool_calls": [{"index": 0, "id": "read-original", "type": "function", "function": {"name": "read_document", "arguments": "{}"}}]}; finish = "tool_calls"
            else:
                answer, delta, finish = "DOCUMENT_RECORDED", None, "stop"
        elif case == "edge":
            # Answer only from received content. The hidden fixture document is never a fallback.
            head = re.search(r"(?:^|\n)HEAD_VALUE: ([^\n]+)", tool_text)
            tail = re.search(r"(?:^|\n)TAIL_VALUE: ([^\n]+)", tool_text)
            answer, delta, finish = ("EDGE:" + head[1] + "|" + tail[1] if head and tail else "MISSING_EDGE"), None, "stop"
        elif case == "middle":
            middle = re.search(r"(?:^|\n)MIDDLE_VALUE: ([^\n]+)", tool_text)
            answer, delta, finish = ("MIDDLE:" + middle[1] if middle else "MISSING_MIDDLE"), None, "stop"
        else:
            derived_messages = [m for m in messages if m.get("role") in ("assistant", "tool") or str(m.get("content", "")).startswith("[CompileFlow context;")]
            require(not tools and all(x not in canonical(derived_messages).decode() for x in (P, "DOCUMENT_RECORDED", "EDGE:edge-amber-7", "MIDDLE:mid-cobalt-29", "MISSING_MIDDLE", "read-original")), "INVALID_DERIVED_HISTORY_REACHED_MODEL")
            require([c for _,c in tasks] == ["load", "edge", "middle", "after-revoke"], "INDEPENDENT_ORIGINAL_USER_TASKS_DROPPED")
            answer, delta, finish = "INVALID_DERIVED_HISTORY_OMITTED", None, "stop"
        if delta is None: delta = {"content": answer}
        chunk = {"id": "context-" + case + "-" + str(step), "model": "context-preview-fixture", "choices": [{"index": 0, "delta": delta, "finish_reason": finish}]}
        # Deliberately no usage: a controlled peer cannot supply real-model token savings.
        response = b"data: " + canonical(chunk) + b"\n\ndata: [DONE]\n\n"
        (self.evidence / ("provider-response-%03d.sse" % ordinal)).write_bytes(response)
        row = {"case": case, "step": step, "attempt": ordinal, "wireBodyUtf8Bytes": len(raw), "requestSha256": hashlib.sha256(raw).hexdigest(), "answer": answer, "providerUsage": "UNKNOWN"}
        if preview is not None: row["preview"] = preview
        with self.lock:
            self.requests.append(row); self.returned.append({"attempt": ordinal, "sha256": hashlib.sha256(response).hexdigest()})
        return response


def verify_projection(result, evidence, provider):
    require(len(result["steps"]) == len(provider.requests) == 6 and result["actualReadTools"] == 1 and len(result["turns"]) == 5, "EXACT_MINIMAL_TRACE")
    require(len({t["runId"] for t in result["turns"]}) == 5, "ORIGINAL_RUN_IDENTITIES")
    by_run = {t["runId"]: t["case"] for t in result["turns"]}
    claim = json.loads((evidence / "claim-receipt.json").read_text())["result"]["claim"]
    version = {k: claim[k] for k in ("claimRef", "revision", "materialRef")}
    expected_claims = canonical([version]); readback = json.loads((evidence / "readback-oracle.json").read_text())
    tool_rows = []; measurements = []
    for step, received in zip(result["steps"], provider.requests):
        case = by_run[step["runId"]]
        require(case == received["case"] and step["providerTurnNumber"] - 1 == received["step"], "CANONICAL_TO_ACTUAL_WIRE_ASSOCIATION")
        raw = (evidence / step["canonicalFile"]).read_bytes()
        require(len(raw) == step["canonicalBytes"] <= result["maxCanonicalRequestBytes"] and hashlib.sha256(raw).hexdigest() == step["canonicalSha256"], "FULL_CANONICAL_BYTES_DIGEST")
        source = step["sourceEvidence"]
        require(step["sourceEvidenceDigest"] == "sha256:" + hashlib.sha256(canonical(source)).hexdigest(), "TYPED_SOURCE_DIGEST")
        require(canonical(source["claims"]) == (expected_claims if case in ("load", "edge", "middle") else b"[]"), "PROJECTION_CHANGED_TYPED_MEMORY_CLOSURE")
        for message in step["messages"]:
            if message["role"] == "TOOL":
                tool_rows.append(message)
                require(message["inResponseTo"] == "read-original" and message["toolFact"]["outcome"] == "SUCCEEDED", "ORIGINAL_TOOL_FACT_PRESERVED")
        if "preview" in received:
            ref = received["preview"]["source"]
            require(ref["turn"] == readback["source"]["turnRef"] and ref["output"] == readback["source"]["output"], "PREVIEW_REF_NOT_EXACT_PUBLIC_ORIGINAL")
        measurements.append({"case": case, "step": received["step"], "canonicalBytes": step["canonicalBytes"], "wireBodyUtf8Bytes": received["wireBodyUtf8Bytes"], "providerUsage": "UNKNOWN"})
    require(len(tool_rows) == 3 and len({m["messageId"] for m in tool_rows}) == 1 and len({canonical(m["toolFact"]) for m in tool_rows}) == 1, "PREVIEW_REPLACED_TOOL_IDENTITY_OR_FACT")
    before = json.loads((evidence / "memory-before.json").read_text()); after = json.loads((evidence / "memory-after.json").read_text())
    derived = json.loads((evidence / "derived-receipt.json").read_text())["result"]["claim"]
    require(derived["sources"][0]["inheritedClaims"] == [version], "PREVIEW_DERIVATION_LOST_ANCESTRY")
    require(any(c["claim"] == derived and c["usable"] for c in before["claims"]) and any(c["claim"] == derived and not c["usable"] for c in after["claims"]), "REVOKE_DID_NOT_INVALIDATE_UNCHANGED_DERIVED_CLAIM")
    require(int(after["readCut"]["revision"]) == int(before["readCut"]["revision"]) + 1, "REVOCATION_TRIGGER_NOT_ISOLATED")
    require(all(not u["usage"]["inputTokensReported"] and not u["usage"]["outputTokensReported"] and not u["usage"]["costReported"] for u in result["usage"]), "UNREPORTED_USAGE_MISCLASSIFIED")
    return measurements


def main():
    parser = argparse.ArgumentParser(description=__doc__); parser.add_argument("--output", type=Path, required=True); parser.add_argument("--maven", default="mvn"); parser.add_argument("--maven-repository", type=Path); parser.add_argument("--java", default="java"); args = parser.parse_args()
    root = Path(__file__).resolve().parent.parent; output = args.output.resolve(); require(not output.is_relative_to(root), "EXTERNAL_NEW_OUTPUT_REQUIRED"); output.mkdir(parents=True,exist_ok=False); output.chmod(0o700)
    source = output / "consumer-source"; shutil.copytree(root / "examples/context-preview-standalone", source, ignore=shutil.ignore_patterns("target"))
    evidence = output / "evidence"; evidence.mkdir(); runtime = output / "runtime"; runtime.mkdir(); env = clean_environment(); options = ["-B", "-ntp", "-Dstyle.color=never"]
    if args.maven_repository: options.append("-Dmaven.repo.local=" + str(args.maven_repository.resolve(strict=True)))
    invoke([args.maven,*options,"package","dependency:copy-dependencies","-DincludeScope=runtime","-Dmdep.prependGroupId=true","-DoutputDirectory="+str(runtime)],source,env,evidence,"build",timeout=300)
    shutil.copyfile(source/"target/context-preview-application-1.0.0.jar",runtime/"io.github.ohyusu.longo.examples.context-preview-application-1.0.0.jar")
    jars=sorted(runtime.glob("*.jar"));require(len(jars)==13 and not any(any(x in p.name for x in ("junit","testkit","conformance","durable","postgresql","longo-service","longo-product")) for p in jars),"EXACT_SMALL_PUBLIC_DEPENDENCIES")
    fingerprints={str(p):sha(p) for p in jars};write_json(evidence/"runtime-before.json",fingerprints)
    exercise([args.java,"-Xmx192m","-cp",os.pathsep.join(map(str,jars)),MAIN],output,env,fingerprints)


def exercise(command, output, environment, fingerprints, drivers=("direct","http")):
    require(drivers and len(set(drivers))==len(drivers) and all(d in {"direct","http"} for d in drivers),"EXACT_DRIVER_SET")
    credential=secrets.token_urlsafe(32);secret=output/"model-secret.txt";fd=os.open(secret,os.O_WRONLY|os.O_CREAT|os.O_EXCL,0o600)
    with os.fdopen(fd,"w") as stream:stream.write(credential)
    report={"scope":"EXPLICIT_CONTEXT_PREVIEW_PUBLIC_CONSUMPTION","passed":False,"provider":"REAL_DEEPSEEK_ADAPTER_CONTROLLED_SSE","providerTokenSavings":"NOT_MEASURED","onlineModelQuality":"NOT_MEASURED","automaticRetrieval":"NOT_IMPLEMENTED"};results=[];passed=False
    try:
        for driver in drivers:
            for preview in (False,True):
                name=driver+("-on" if preview else "-off");directory=output/name;directory.mkdir();evidence=directory/"evidence";evidence.mkdir();provider=ContextProvider(evidence,credential,preview)
                try:
                    config={"schema":"example.context-preview/v1","driver":driver,"preview":preview,"endpointUri":provider.uri,"credentialFile":str(secret)};configfile=directory/"consumer.json";write_json(configfile,config);resultfile=directory/"consumer-result.json";start=time.monotonic()
                    invoke([*command,str(configfile),str(resultfile)],directory,environment,evidence,"consume",timeout=120);elapsed=time.monotonic()-start;result=json.loads(resultfile.read_text())
                    require(not provider.failures and provider.attempts==len(provider.requests)==len(provider.returned)==6 and provider.seen=={"source":1,"load":2,"edge":1,"middle":1,"after-revoke":1},"EXACT_NO_RETRY_PROTOCOL_TRACE")
                    require(result["driver"]==driver and result["preview"]==preview and result["currentReadDenied"] and result["originalOutputsUnchanged"] and result["typedMemoryLineageRetained"],"PUBLIC_ORACLES_REQUIRED")
                    measurements=verify_projection(result,evidence,provider)
                    results.append({"driver":driver,"preview":preview,"providerRequests":6,"readTools":1,"turns":5,"middleTask":result["middleTask"],"elapsedSeconds":elapsed,"runLimits":result["runLimits"],"maxCanonicalRequestBytes":result["maxCanonicalRequestBytes"],"measurements":measurements,"resultSha256":sha(resultfile)})
                finally:
                    provider.close();write_json(evidence/"provider-oracle.json",{"attempts":provider.attempts,"requests":provider.requests,"responsesReturned":provider.returned,"failures":provider.failures,"stopped":not provider.thread.is_alive()});require(not provider.failures and not provider.thread.is_alive(),"PROVIDER_CLEANUP_FAILED")
        comparisons=[]
        for driver in drivers:
            off=next(r for r in results if r["driver"]==driver and not r["preview"]);on=next(r for r in results if r["driver"]==driver and r["preview"])
            require(off["runLimits"]==on["runLimits"] and off["maxCanonicalRequestBytes"]==on["maxCanonicalRequestBytes"],"SAME_RUNTIME_AND_CANONICAL_BUDGET")
            for left,right in zip(off["measurements"],on["measurements"]):
                require((left["case"],left["step"])==(right["case"],right["step"]),"SAME_FIXED_TASK_MATRIX")
                ordinal = off["measurements"].index(left)
                off_wire=json.loads((output/(driver+"-off")/"evidence"/("provider-attempt-%03d.json"%ordinal)).read_bytes());on_wire=json.loads((output/(driver+"-on")/"evidence"/("provider-attempt-%03d.json"%ordinal)).read_bytes())
                require({k:v for k,v in off_wire.items() if k!="messages"}=={k:v for k,v in on_wire.items() if k!="messages"},"SAME_MODEL_TOOLS_OPTIONS_FULL_DECLARATIONS")
                task_inputs=lambda w:[m["content"] for m in w["messages"] if m.get("role")=="user" and isinstance(m.get("content"),str) and m["content"].startswith("CONTEXT_CASE ")]
                require(task_inputs(off_wire)==task_inputs(on_wire),"SAME_ORIGINAL_USER_TASKS")
                if left["case"] in ("edge","middle") or (left["case"]=="load" and left["step"]==1):
                    require(right["canonicalBytes"]<left["canonicalBytes"] and right["wireBodyUtf8Bytes"]<left["wireBodyUtf8Bytes"],"PREVIEW_DID_NOT_REDUCE_COMPLETE_INPUT_BYTES")
                    comparisons.append({"driver":driver,"case":left["case"],"step":left["step"],"off":left,"on":right,"canonicalBytesSaved":left["canonicalBytes"]-right["canonicalBytes"],"wireBodyUtf8BytesSaved":left["wireBodyUtf8Bytes"]-right["wireBodyUtf8Bytes"]})
            require(off["middleTask"]=="CORRECT_FROM_FULL_TEXT" and on["middleTask"]=="MISSING_FROM_PREVIEW","INFORMATION_LOSS_MUST_BE_REPORTED")
        report["comparisons"]=comparisons;passed=True
    finally:
        unchanged=all(Path(p).is_file() and sha(Path(p))==h for p,h in fingerprints.items());leak=any(credential.encode() in p.read_bytes() for p in output.rglob("*") if p.is_file() and p!=secret and ("evidence" in p.parts or p.name.endswith("result.json")))
        report.update(passed=passed and unchanged and not leak,runtimeUnchanged=unchanged,secretLeakInEvidence=leak,modes=results,completeDriverMatrix=set(drivers)=={"direct","http"});write_json(output/"result.json",report);require(unchanged and not leak,"INPUT_OR_SECRET_INTEGRITY_FAILED")

if __name__=="__main__":main()
