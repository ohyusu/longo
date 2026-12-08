#!/usr/bin/env python3
"""Run the standalone Java tutorial against an owned loopback model, never a live provider."""

from __future__ import annotations

import argparse
import importlib.util
import json
import os
import subprocess
import tempfile
import threading
from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer
from pathlib import Path
from xml.etree import ElementTree

ROOT = Path(__file__).resolve().parent.parent
GUIDE = ROOT / "docs/guides/FIRST_MODEL.md"
INSTALL = ["./mvnw", "-B", "-ntp", "-pl", ":longo-bom,:longo-core,:longo-deepseek", "-am", "install"]
COMPILE = ["mvn", "-B", "-ntp", "compile"]
RUN = ["mvn", "-q", "exec:java"]
MODEL = "deepseek-guide-fixture"
KEY = "synthetic-local-guide-key"
ANSWER = "Hello from the recorded model."


def examples() -> tuple[str, str]:
    spec = importlib.util.spec_from_file_location(
        "localization", ROOT / "scripts/verify-documentation-localization.py"
    )
    if spec is None or spec.loader is None:
        raise RuntimeError("Cannot load documentation parser")
    localization = importlib.util.module_from_spec(spec)
    spec.loader.exec_module(localization)
    english = localization.fenced_examples(GUIDE.read_text(encoding="utf-8"))
    chinese = localization.fenced_examples(GUIDE.with_name("FIRST_MODEL.zh.md").read_text(encoding="utf-8"))
    if english != chinese:
        raise RuntimeError("The tutorial examples must match in both languages")
    if [language for language, _ in english] != ["bash", "xml", "java", "bash", "bash"]:
        raise RuntimeError("Review the tutorial verifier when changing its example structure")
    commands = [" ".join(lines) for language, lines in english if language == "bash"]
    if commands != [" ".join(command) for command in (INSTALL, COMPILE, RUN)]:
        raise RuntimeError("Review the tutorial verifier when changing its commands")
    pom, java = ("\n".join(lines) + "\n" for language, lines in english if language in {"xml", "java"})
    ns = {"m": "http://maven.apache.org/POM/4.0.0"}
    version = ElementTree.parse(ROOT / "pom.xml").findtext("m:version", namespaces=ns)
    example_version = ElementTree.fromstring(pom).findtext("m:properties/m:longo.version", namespaces=ns)
    if not version or example_version != version:
        raise RuntimeError("Tutorial BOM must match the repository version")
    return pom, java


def run(command, cwd, env, offline, timeout=180):
    args = [command[0], *(["-o"] if offline else []), *command[1:]]
    return subprocess.run(args, cwd=cwd, env=env, capture_output=True, text=True, timeout=timeout)


def require_success(result, label):
    if result.returncode != 0:
        raise RuntimeError(f"{label} failed:\n{result.stdout[-4000:]}\n{result.stderr[-2000:]}")


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--offline", action="store_true", help="Resolve dependencies from the existing Maven cache")
    args = parser.parse_args()
    pom, java = examples()
    env = os.environ.copy()
    # The model endpoint and credential are always owned by this test.
    for name in tuple(env):
        if name.lower() in {"http_proxy", "https_proxy", "all_proxy", "no_proxy"}:
            env.pop(name)
    env["NO_PROXY"] = env["no_proxy"] = "127.0.0.1,localhost"
    env.update(DEEPSEEK_API_KEY=KEY, DEEPSEEK_MODEL=MODEL, DEEPSEEK_BASE_URL="http://127.0.0.1:1")
    # The normal CI reactor already runs the module tests.
    require_success(run([*INSTALL, "-DskipTests"], ROOT, env, args.offline, timeout=300), "Source install")
    observed = []

    class Fixture(BaseHTTPRequestHandler):
        def do_POST(self):
            data = json.loads(self.rfile.read(int(self.headers["Content-Length"])))
            observed.append((self.path, self.headers.get("Authorization"), data))
            self.send_response(200)
            self.send_header("Content-Type", "text/event-stream; charset=utf-8")
            event = {
                "id": "guide-fixture",
                "model": MODEL,
                "choices": [{"index": 0, "delta": {"content": ANSWER}, "finish_reason": "stop"}],
                "usage": {"prompt_tokens": 8, "completion_tokens": 6},
            }
            body = ("data: " + json.dumps(event) + "\n\n").encode("utf-8")
            if len(observed) == 1:
                body += b"data: [DONE]\n\n"
            self.send_header("Content-Length", str(len(body)))
            self.end_headers()
            self.wfile.write(body)

        def log_message(self, *_):
            pass

    with ThreadingHTTPServer(("127.0.0.1", 0), Fixture) as server:
        worker = threading.Thread(target=server.serve_forever, daemon=True)
        worker.start()
        try:
            with tempfile.TemporaryDirectory(prefix="longo-first-model-guide-") as directory:
                work = Path(directory)
                source = work / "src/main/java/example"
                source.mkdir(parents=True)
                (work / "pom.xml").write_text(pom, encoding="utf-8")
                (source / "FirstAgent.java").write_text(java, encoding="utf-8")
                env["DEEPSEEK_BASE_URL"] = f"http://127.0.0.1:{server.server_port}"
                require_success(run(COMPILE, work, env, args.offline), "Standalone compile")
                if observed:
                    raise RuntimeError("Compilation contacted the model fixture")
                good = run(RUN, work, env, args.offline)
                require_success(good, "Successful SSE example")
                if ANSWER not in good.stdout or len(observed) != 1:
                    raise RuntimeError("Tutorial did not print the accepted answer after exactly one request")
                bad = run(RUN, work, env, args.offline)
                output = bad.stdout + bad.stderr
                if bad.returncode == 0 or "MODEL_OUTCOME_UNKNOWN" not in output or ANSWER in output:
                    raise RuntimeError("Truncated SSE did not preserve the unknown outcome")
                if len(observed) != 2:
                    raise RuntimeError("Tutorial repeated a model request")
                for path, authorization, body in observed:
                    if (path != "/chat/completions" or authorization != "Bearer " + KEY
                            or body.get("model") != MODEL or body.get("max_tokens") != 256
                            or body.get("tools") or KEY in json.dumps(body)):
                        raise RuntimeError("Unexpected model request from the tutorial")
        finally:
            server.shutdown()
            worker.join()
    print("First model guide verified: standalone compile, one successful response, one unknown response, no live calls.")


if __name__ == "__main__":
    main()
