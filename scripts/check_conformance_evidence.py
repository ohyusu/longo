"""Read exact signal and paid-boundary facts from completed local reports."""
from pathlib import Path
import math
import re
import sys
import xml.etree.ElementTree as ET


def require(condition, message):
    if not condition:
        raise ValueError(message)


def collector(log):
    for marker in ("collector-prompt-secret-64bd", "collector-instruction-secret-48ac",
                   "collector-output-secret-15f2"):
        require(marker not in log, "collector leaked private content")
    metrics, spans = set(), []
    for block in re.split(r"(?m)(?=^[ \t]*(?:Span|Metric) #\d+[ \t]*$)", log):
        if block.lstrip().startswith("Metric #"):
            # Only the descriptor names the metric. Data point attributes have their own keys.
            descriptor = re.match(r"\s*Metric #\d+\s+(?:Descriptor:\s+)?->[ \t]*Name:[ \t]*([^\n]+)", block)
            if descriptor:
                metrics.add(descriptor[1].strip())
        elif block.lstrip().startswith("Span #"):
            # Collector debug output nests SpanEvent and link records inside the span.
            # Their names and IDs must neither replace nor supply a missing header field.
            fields = {}
            for line in block.strip().splitlines()[1:]:
                match = re.fullmatch(r"[ \t]*(Name|Trace ID|Parent ID|ID)[ \t]*:[ \t]*(.*)", line)
                if not match:
                    break
                require(match[1] not in fields, "duplicate span header field")
                fields[match[1]] = match[2].strip()
            spans.append(fields)
    require({"longo.run.duration", "longo.model.duration"} <= metrics, "missing duration metrics")
    for run in spans:
        if run.get("Name") != "longo.run":
            continue
        trace, parent = run.get("Trace ID", ""), run.get("ID", "")
        if (re.fullmatch("[0-9a-f]{32}", trace) and int(trace, 16)
                and re.fullmatch("[0-9a-f]{16}", parent) and int(parent, 16)):
            if any(model.get("Name") == "longo.model" and model.get("Trace ID") == trace
                   and model.get("Parent ID") == parent and re.fullmatch("[0-9a-f]{16}", model.get("ID", ""))
                   and model["ID"] not in (parent, "0" * 16) for model in spans):
                return
    raise ValueError("no linked run and model spans in a common trace")


def deepseek(path, model, execution, not_before):
    require(math.isfinite(not_before) and path.stat().st_mtime >= not_before, "stale report")
    suite = ET.parse(path).getroot()
    identity = "io.github.ohyusu.longo.producthost.DeepSeekProductLiveIT"
    require(suite.tag == "testsuite" and suite.get("name") == identity
            and suite.get("tests") == "2" and all(suite.get(k) == "0" for k in ("skipped", "errors", "failures")),
            "invalid, skipped or failed suite")
    require([item.get("value") for item in suite.findall("properties/property")
             if item.get("name") == "longo.live.execution"] == [execution], "wrong execution")
    required = {"liveThinkingTextBoundary": "thinking-text",
                "liveThinkingToolContinuationBoundary": "thinking-tool-loop"}
    for case in suite.findall("testcase"):
        expected = required.pop(case.get("name"), None)
        require(expected and case.get("classname") == identity
                and all(case.find(k) is None for k in ("skipped", "error", "failure")), "invalid test case")
        marker = "DeepSeek live evidence:"
        output = "\n".join(node.text or "" for node in case.findall("system-out"))
        rows = [line for line in output.splitlines() if marker in line]
        require(len(rows) == 1, "missing or duplicate boundary evidence")
        match = re.fullmatch(
            re.escape(f"{marker} provider=deepseek model={model} boundary={expected}")
            + r" elapsedMillis=\d+ inputTokens=(\d+) cacheReadInputTokens=(\d+) "
            + r"cacheReadInputTokensReported=true outputTokens=(\d+) reasoningOutputTokens=(\d+) "
            + r"reasoningOutputTokensReported=(true|false) streamEvents=(\d+)", rows[0])
        require(match, "incorrect boundary or usage fields")
        inp, cached, output_tokens, reasoning, reported, events = match.groups()
        require(0 <= int(cached) <= int(inp) and int(inp) > 0 and int(output_tokens) > 0
                and int(events) > 0 and int(reasoning) <= int(output_tokens)
                and (reported == "true" or int(reasoning) == 0), "contradictory usage")
    require(not required, "missing boundary")


if __name__ == "__main__":
    try:
        if sys.argv[1] == "collector":
            collector(Path(sys.argv[2]).read_text(encoding="utf-8"))
        elif sys.argv[1] == "deepseek":
            deepseek(Path(sys.argv[2]), sys.argv[3], sys.argv[4], float(sys.argv[5]))
        else:
            raise ValueError("unsupported evidence type")
    except (OSError, ValueError, ET.ParseError) as error:
        raise SystemExit(f"Rejected conformance evidence: {error}")
