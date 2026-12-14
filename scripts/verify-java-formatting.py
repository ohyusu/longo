#!/usr/bin/env python3
"""Verify that the configured Java formatter preserves executed literal values."""
from __future__ import annotations

import argparse
import copy
import hashlib
import json
import os
from pathlib import Path
import shutil
import subprocess
import tempfile
import xml.etree.ElementTree as ET

ROOT = Path(__file__).resolve().parents[1]
NS = "{http://maven.apache.org/POM/4.0.0}"
PROPERTY_PREFIX = "$" + "{"
ET.register_namespace("", NS[1:-1])

# A cold formatter download needs a separate budget from the small Java probe.
MAVEN_TIMEOUT_SECONDS = 300

# The first input reproduces a long escaped literal changed by PrinceOfSpace 2.2.0.
# Values are compared as UTF-16 code units, including escaped/unpaired Unicode.
PROBE = r'''public final class FormatterLiteralProbe {
    private static String request(String value) { return value; }
    public static void main(String[] args) {
        String[] values = {
            request("{\"input\":{\"content\":[{\"type\":\"text\",\"text\":\"cancel before model; preserve every original quote and backslash in this deliberately long protocol fixture\"}]}}"),
            request("{\"unexpected\":\"\\ud800\",\"literalBackslash\":\"\\\\\",\"newline\":\"\\n\",\"quoted\":\"\\\"quoted\\\"\"}"),
            "C:\\workspace\\quoted\\file.json\n\t\"original\" and Unicode \u03b1 with literal \\u03b1",
            """
                {"text":"an original text block","path":"C:\\workspace\\document"}
                significant space\s
                continued \
                line
                """,
            Character.toString('\\') + Character.toString('"') + Character.toString('\u03b1')
        };
        for (String value : values) {
            System.out.println(value.length() + ":" + value.chars().mapToObj(Integer::toHexString)
                    .collect(java.util.stream.Collectors.joining(",")));
        }
    }
}
'''


def sha(path: Path) -> str:
    return hashlib.sha256(path.read_bytes()).hexdigest()


def formatter_plugin(root: Path) -> ET.Element:
    tree = ET.parse(root / "pom.xml").getroot()
    active = next(plugin for plugin in tree.findall(NS + "build/" + NS + "plugins/" + NS + "plugin")
                  if plugin.findtext(NS + "artifactId") == "spotless-maven-plugin")
    managed = next(plugin for plugin in tree.findall(
        NS + "build/" + NS + "pluginManagement/" + NS + "plugins/" + NS + "plugin")
        if plugin.findtext(NS + "artifactId") == "spotless-maven-plugin")
    version = active.findtext(NS + "version") or managed.findtext(NS + "version")
    if version and version.startswith(PROPERTY_PREFIX) and version.endswith("}"):
        version = tree.findtext(NS + "properties/" + NS + version[2:-1])
    if not version or PROPERTY_PREFIX in version:
        raise ValueError("Spotless version must resolve from the root POM")
    configuration = active.find(NS + "configuration")
    if configuration is None or configuration.find(NS + "java") is None:
        raise ValueError("The default Java formatting configuration is required")
    if PROPERTY_PREFIX in ET.tostring(configuration, encoding="unicode"):
        raise ValueError("Resolve formatter properties explicitly before running the literal probe")
    result = ET.Element(NS + "plugin")
    for name, value in (("groupId", "com.diffplug.spotless"), ("artifactId", "spotless-maven-plugin"),
                        ("version", version)):
        ET.SubElement(result, NS + name).text = value
    result.append(copy.deepcopy(configuration))
    return result


def probe_pom(root: Path, destination: Path) -> None:
    project = ET.Element(NS + "project")
    for name, value in (("modelVersion", "4.0.0"), ("groupId", "local.longo.validation"),
                        ("artifactId", "java-formatting-literals"), ("version", "1")):
        ET.SubElement(project, NS + name).text = value
    plugins = ET.SubElement(ET.SubElement(project, NS + "build"), NS + "plugins")
    plugins.append(formatter_plugin(root))
    ET.ElementTree(project).write(destination, encoding="utf-8", xml_declaration=True)


def main() -> int:
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--root", type=Path, default=ROOT)
    parser.add_argument("--maven", default=str(ROOT / "mvnw"))
    parser.add_argument("--java-home", type=Path, default=os.environ.get("JAVA_HOME"))
    parser.add_argument("--settings", type=Path)
    parser.add_argument("--global-settings", type=Path)
    parser.add_argument("--local-repository", type=Path)
    parser.add_argument("--offline", action="store_true")
    parser.add_argument("--evidence", type=Path)
    args = parser.parse_args()
    if args.java_home is None:
        parser.error("An explicit --java-home or JAVA_HOME is required")
    java_home = args.java_home.resolve()
    for binary in ("java", "javac"):
        if not (java_home / "bin" / binary).is_file():
            parser.error("The selected JDK must provide java and javac")
    maven = shutil.which(args.maven)
    if maven is None:
        parser.error("Maven executable not found: " + args.maven)
    if args.evidence:
        evidence = args.evidence.resolve()
        evidence.mkdir(parents=True, exist_ok=False)
        return verify(args, maven, java_home, evidence)
    with tempfile.TemporaryDirectory(prefix="longo-java-formatting-") as directory:
        return verify(args, maven, java_home, Path(directory))


def verify(args, maven, java_home, evidence):
    source = evidence / "src/main/java/FormatterLiteralProbe.java"
    source.parent.mkdir(parents=True)
    # Trailing whitespace and absent final LF exercise both configured lexical steps.
    source.write_text(PROBE.rstrip("\n") + "   ", encoding="utf-8")
    before = evidence / "before.java"
    shutil.copy2(source, before)
    probe_pom(args.root.resolve(), evidence / "pom.xml")
    env = dict(os.environ, JAVA_HOME=str(java_home))
    env["PATH"] = str(java_home / "bin") + os.pathsep + env.get("PATH", "")
    report = {"passed": False, "rootPomSha256": sha(args.root / "pom.xml"), "javaHome": str(java_home),
              "cases": ["escaped JSON", "literal backslash and escaped surrogate", "Unicode escape",
                        "text block whitespace and line continuation", "character literals"],
              "beforeSha256": sha(before), "commands": []}

    def run(label: str, command: list[str], timeout: int = 90) -> bytes:
        try:
            result = subprocess.run(command, cwd=evidence, env=env, capture_output=True, timeout=timeout)
        except subprocess.TimeoutExpired as failure:
            stdout, stderr = failure.stdout or b"", failure.stderr or b""
            (evidence / (label + ".stdout")).write_bytes(stdout)
            (evidence / (label + ".stderr")).write_bytes(stderr)
            report["commands"].append({"label": label, "argv": command, "exitCode": None,
                                       "timeoutSeconds": timeout, "timedOut": True})
            report["diagnostics"] = {"label": label, "stdoutTail": stdout[-4096:].decode("utf-8", "replace"),
                                     "stderrTail": stderr[-4096:].decode("utf-8", "replace")}
            raise
        (evidence / (label + ".stdout")).write_bytes(result.stdout)
        (evidence / (label + ".stderr")).write_bytes(result.stderr)
        report["commands"].append({"label": label, "argv": command, "exitCode": result.returncode,
                                   "timeoutSeconds": timeout})
        if result.returncode:
            report["diagnostics"] = {"label": label, "stdoutTail": result.stdout[-4096:].decode("utf-8", "replace"),
                                     "stderrTail": result.stderr[-4096:].decode("utf-8", "replace")}
            raise RuntimeError(label + " failed")
        return result.stdout

    def values(label: str) -> bytes:
        classes = evidence / (label + "-classes")
        classes.mkdir()
        run(label + "-compile", [str(java_home / "bin/javac"), "-encoding", "UTF-8", "--release", "17",
                                "-d", str(classes), str(source)])
        return run(label + "-execute", [str(java_home / "bin/java"), "-cp", str(classes), "FormatterLiteralProbe"])

    try:
        original_values = values("before")
        command = [maven, "-B", "-ntp", "-f", str(evidence / "pom.xml")]
        if args.offline:
            command.append("-o")
        for flag, value in (("-s", args.settings), ("-gs", args.global_settings)):
            if value:
                command += [flag, str(value.resolve())]
        if args.local_repository:
            command.append("-Dmaven.repo.local=" + str(args.local_repository.resolve()))
        run("format-apply", command + ["spotless:apply"], timeout=MAVEN_TIMEOUT_SECONDS)
        shutil.copy2(source, evidence / "after.java")
        formatted_values = values("after")
        report["literalValuesEqual"] = original_values == formatted_values
        report["afterSha256"] = sha(source)
        if not report["literalValuesEqual"]:
            raise RuntimeError("Java formatting changed executed literal values")
        if not source.read_bytes().endswith(b"\n"):
            raise RuntimeError("Java formatting did not enforce a final newline")
        run("format-check", command + ["spotless:check"], timeout=MAVEN_TIMEOUT_SECONDS)
        report["passed"] = True
    except (OSError, ValueError, subprocess.SubprocessError, RuntimeError) as failure:
        report["failure"] = str(failure)
    finally:
        (evidence / "result.json").write_text(json.dumps(report, indent=2) + "\n", encoding="utf-8")
    summary = {"passed": report["passed"], "literalValuesEqual": report.get("literalValuesEqual")}
    if args.evidence:
        summary["evidence"] = str(evidence)
    if "failure" in report:
        summary["failure"] = report["failure"]
    if "diagnostics" in report:
        summary["diagnostics"] = report["diagnostics"]
    print(json.dumps(summary))
    return 0 if report["passed"] else 1


if __name__ == "__main__":
    raise SystemExit(main())
