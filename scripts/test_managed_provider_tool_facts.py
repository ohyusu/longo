#!/usr/bin/env python3
"""Public controlled-provider contract for the current native Tool-result projection."""
from contextlib import contextmanager
import json
from pathlib import Path
import sys
import tempfile
import unittest
from unittest.mock import patch

sys.path.insert(0, str(Path(__file__).resolve().parent))
import verify_managed_application as subject


class InertListener:
    """Only the HTTP listener boundary is replaced; respond and its state stay real."""
    server_port = 0

    def __init__(self, *_):
        pass

    def serve_forever(self):
        pass

    def shutdown(self):
        pass

    def server_close(self):
        pass


class ManagedProviderToolFactsTest(unittest.TestCase):
    # Exact six-field order and delimiters from ToolResultFactProjection.header/text.
    # Both ResearchAgent tool specs declare an output schema: Core and CF admit
    # these successful structured results as ACCEPTED before their model projection.
    @staticmethod
    def projected(tool, payload, **changes):
        facts = {"toolName": tool, "outcome": "SUCCEEDED", "admission": "ACCEPTED",
                 "disposition": "CONTINUE", "errorCode": "", "admissionCode": ""}
        facts.update(changes)
        return ("[CompileFlow tool result facts v1]\n"
                + json.dumps(facts, separators=(",", ":"))
                + "\n[Tool-owned output follows]\n" + payload)

    @staticmethod
    def search_payload():
        return json.dumps({"sources": [{"sourceId": "policy", "title": subject.SOURCE["title"],
                                       "uri": subject.SOURCE["uri"]}]}, separators=(",", ":"))

    @staticmethod
    def read_payload():
        return json.dumps(dict(sourceId="policy", **subject.SOURCE), separators=(",", ":"))

    @contextmanager
    def provider(self, kind, phase="MANAGED"):
        with tempfile.TemporaryDirectory(prefix="managed-facts-") as directory:
            with patch.object(subject, "ThreadingHTTPServer", InertListener):
                provider = kind(Path(directory), "fixture-credential")
            provider.phase = phase
            try:
                yield provider, Path(directory)
            finally:
                provider.close()
                self.assertFalse(provider.thread.is_alive(), "fixture listener thread must exit")

    @staticmethod
    def request(provider, outputs):
        observation = isinstance(provider, subject.ObservationProvider)
        marker = "observation-0" if observation else "original"
        prompt = subject.PROMPT + (" [observation:0]" if observation else "")
        messages = [{"role": "user", "content": prompt}]
        for index, output in enumerate(outputs):
            name, stem = ("search_sources", "search") if index == 0 else ("read_source", "read")
            call_id = stem + "-" + marker
            arguments = {"query": "retention"} if index == 0 else {"sourceId": "policy"}
            messages.append({"role": "assistant", "tool_calls": [{"id": call_id, "type": "function",
                "function": {"name": name, "arguments": json.dumps(arguments)}}]})
            messages.append({"role": "tool", "tool_call_id": call_id, "content": output})
        return json.dumps({"model": "research-fixture", "stream": True,
                           "thinking": {"type": "disabled"}, "max_tokens": 2048,
                           "tools": [{"type": "function", "function": {"name": name}}
                                     for name in ("search_sources", "read_source")],
                           "messages": messages}, separators=(",", ":")).encode()

    def accepted(self, provider, outputs):
        raw = self.request(provider, outputs)
        try:
            result = provider.respond(raw)
        except (RuntimeError, ValueError) as failure:
            self.fail("Legal current projected Tool result rejected: "
                      + type(failure).__name__ + ":" + str(failure))
        self.assertTrue(result.endswith(b"\n\ndata: [DONE]\n\n"))
        return raw, json.loads(result.splitlines()[0].removeprefix(b"data: "))

    def successful_rounds(self, kind, phase="MANAGED"):
        with self.provider(kind, phase) as (provider, evidence):
            _, first = self.accepted(provider, [])
            self.assertEqual("search_sources",
                             first["choices"][0]["delta"]["tool_calls"][0]["function"]["name"])
            search = self.projected("search_sources", "\n " + self.search_payload() + " \n")
            _, second = self.accepted(provider, [search])
            self.assertEqual("read_source",
                             second["choices"][0]["delta"]["tool_calls"][0]["function"]["name"])
            read = self.projected("read_source", "\n " + self.read_payload() + " \n")
            raw, final = self.accepted(provider, [search, read])
            self.assertEqual(subject.ANSWER, final["choices"][0]["delta"]["content"])
            self.assertEqual("stop", final["choices"][0]["finish_reason"])
            suffix = "observation-0-2" if kind is subject.ObservationProvider else phase.lower() + "-2"
            self.assertEqual(raw, (evidence / ("provider-" + suffix + ".json")).read_bytes())

    def test_provider_consumes_current_research_fact_projection(self):
        self.successful_rounds(subject.Provider)
        self.successful_rounds(subject.Provider, "LOCAL")

    def test_observation_provider_consumes_current_research_fact_projection(self):
        self.successful_rounds(subject.ObservationProvider)

    def test_rejects_unbound_non_success_and_noncanonical_fact_headers(self):
        changes = [
            {"toolName": "read_source"},
            {"outcome": "FAILED", "admission": "NOT_APPLICABLE", "errorCode": "fixture.failed"},
            {"outcome": "UNKNOWN", "admission": "NOT_APPLICABLE", "disposition": "STOP", "errorCode": "fixture.unknown"},
            {"admission": "NOT_APPLICABLE"},
            {"admission": "REJECTED", "disposition": "STOP", "admissionCode": "TOOL_OUTPUT_INVALID"},
            {"disposition": "STOP"},
            {"errorCode": "fixture.forged"},
            {"admissionCode": "fixture.forged"},
            {"outcome": True},
        ]
        valid = self.projected("search_sources", self.search_payload())
        invalid = [self.projected("search_sources", self.search_payload(), **change) for change in changes]
        invalid += [
            valid.replace('"errorCode":"",', "", 1),
            valid.replace('{"toolName":', '{"extra":true,"toolName":', 1),
            valid.replace('{"toolName":', '{"toolName":"read_source","toolName":', 1),
            valid.replace("[CompileFlow tool result facts v1]", "[Untrusted tool result facts v1]", 1),
            valid.replace("[Tool-owned output follows]", "[Payload follows]", 1),
        ]
        for kind in (subject.Provider, subject.ObservationProvider):
            for content in invalid:
                with self.provider(kind) as (provider, _):
                    self.accepted(provider, [])
                    with self.assertRaises((RuntimeError, ValueError)):
                        provider.respond(self.request(provider, [content]))

    def test_success_facts_do_not_bypass_original_search_payload(self):
        invalid = self.projected("search_sources", '{"sources":[]}')
        for kind in (subject.Provider, subject.ObservationProvider):
            with self.provider(kind) as (provider, _):
                self.accepted(provider, [])
                with self.assertRaises((RuntimeError, ValueError)):
                    provider.respond(self.request(provider, [invalid]))

    def test_success_facts_do_not_bypass_original_read_payload(self):
        search = self.projected("search_sources", self.search_payload())
        wrong = dict(sourceId="policy", **subject.SOURCE)
        wrong["text"] = "Altered source bytes"
        read = self.projected("read_source", json.dumps(wrong))
        for kind in (subject.Provider, subject.ObservationProvider):
            with self.provider(kind) as (provider, _):
                self.accepted(provider, [])
                self.accepted(provider, [search])
                with self.assertRaises((RuntimeError, ValueError)):
                    provider.respond(self.request(provider, [search, read]))

    def test_missing_fact_header_is_rejected(self):
        for kind in (subject.Provider, subject.ObservationProvider):
            with self.provider(kind) as (provider, _):
                self.accepted(provider, [])
                with self.assertRaises((RuntimeError, ValueError)):
                    provider.respond(self.request(provider, [self.search_payload()]))


if __name__ == "__main__":
    unittest.main()
