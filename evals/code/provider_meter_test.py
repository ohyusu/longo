from __future__ import annotations

import http.server
import json
import threading
import unittest
import urllib.request
from decimal import Decimal
from unittest.mock import patch

from provider_meter import (
    MeterError, Pricing, ProviderMeter, request_shape, request_with_usage, usage_sample,
)


class ProviderMeterTest(unittest.TestCase):
    def test_interrupted_stream_does_not_complete_usage(self) -> None:
        class Upstream(http.server.BaseHTTPRequestHandler):
            def do_POST(self) -> None:
                self.rfile.read(int(self.headers["Content-Length"]))
                self.send_response(200)
                self.send_header("Content-Type", "text/event-stream")
                self.end_headers()
                self.wfile.write(
                    b'data: {"usage":{"prompt_tokens":100,"completion_tokens":20,'
                    b'"prompt_cache_hit_tokens":50,"prompt_cache_miss_tokens":50}}\n\n'
                )
                self.wfile.write(b"data: " + b"x" * 512 + b"\n\n")
                self.wfile.write(b"data: [DONE]\n\n")

            def log_message(self, *args: object) -> None:
                return

        upstream = http.server.ThreadingHTTPServer(("127.0.0.1", 0), Upstream)
        thread = threading.Thread(target=upstream.serve_forever, daemon=True)
        thread.start()
        try:
            meter = ProviderMeter(
                f"http://127.0.0.1:{upstream.server_port}/v1",
                Pricing.create("2", "0.5", "8", "CNY"),
            )
            with patch("provider_meter.MAX_SSE_LINE_BYTES", 256):
                with meter.serving() as base:
                    request = urllib.request.Request(
                        base + "/chat/completions",
                        data=b'{"model":"local-fixture","stream":true,"messages":[]}',
                        headers={"Content-Type": "application/json"},
                    )
                    with urllib.request.urlopen(request, timeout=5) as response:
                        body = response.read()
            evidence = meter.snapshot()
        finally:
            upstream.shutdown()
            upstream.server_close()
            thread.join(timeout=5)

        self.assertNotIn(b"[DONE]", body)
        self.assertTrue(evidence["requestsSettled"])
        self.assertEqual(1, evidence["transportFailures"])
        self.assertEqual(0, evidence["responsesWithUsage"])
        self.assertFalse(evidence["cacheSplitReported"])
        self.assertFalse(evidence["cost"]["reported"])
        self.assertIsNone(evidence["cost"]["value"])

    def test_stream_is_forwarded_and_usage_is_committed_once(self) -> None:
        requests: list[dict[str, object]] = []
        encodings: list[str | None] = []

        class Upstream(http.server.BaseHTTPRequestHandler):
            def do_POST(self) -> None:
                body = self.rfile.read(int(self.headers["Content-Length"]))
                requests.append(json.loads(body))
                encodings.append(self.headers.get("Accept-Encoding"))
                self.send_response(200)
                self.send_header("Content-Type", "text/event-stream")
                self.end_headers()
                self.wfile.write(b'data: {"choices":[{"delta":{"content":"private-fixture-phrase"}}]}\n\n')
                self.wfile.write(b'data: {"usage":{"prompt_tokens":100,"completion_tokens":20,'
                                 b'"prompt_cache_hit_tokens":75,"prompt_cache_miss_tokens":25,'
                                 b'"completion_tokens_details":{"reasoning_tokens":12}}}\n\n')
                self.wfile.write(b'data: [DONE]\n\n')

            def log_message(self, format: str, *args: object) -> None:
                return

        upstream = http.server.ThreadingHTTPServer(("127.0.0.1", 0), Upstream)
        thread = threading.Thread(target=upstream.serve_forever, daemon=True)
        thread.start()
        try:
            pricing = Pricing.create("2", "0.5", "8", "CNY")
            meter = ProviderMeter(f"http://127.0.0.1:{upstream.server_port}/v1", pricing)
            with meter.serving() as base:
                request = urllib.request.Request(
                    base + "/chat/completions",
                    data=(
                        b'{"model":"fixture","stream":true,"messages":['
                        b'{"role":"system","content":"stable-system"},'
                        b'{"role":"user","content":"private-user"},'
                        b'{"role":"assistant","content":"private-assistant"},'
                        b'{"role":"tool","content":"private-tool"}],'
                        b'"tools":[{"type":"function","function":{"name":"read_file"}}]}'
                    ),
                    headers={"Content-Type": "application/json"},
                    method="POST",
                )
                with urllib.request.urlopen(request) as response:
                    body = response.read()
            evidence = meter.snapshot()
        finally:
            upstream.shutdown()
            upstream.server_close()
            thread.join(timeout=5)

        self.assertIn(b"[DONE]", body)
        self.assertEqual(True, requests[0]["stream_options"]["include_usage"])
        self.assertEqual(["identity"], encodings)
        self.assertEqual(1, evidence["requests"])
        self.assertTrue(evidence["requestsSettled"])
        self.assertTrue(evidence["startedAt"].endswith("Z"))
        self.assertTrue(evidence["finishedAt"].endswith("Z"))
        self.assertEqual(100, evidence["promptTokens"])
        self.assertEqual(75, evidence["cacheHitTokens"])
        self.assertEqual(25, evidence["cacheMissTokens"])
        self.assertEqual(12, evidence["reasoningTokens"])
        self.assertTrue(evidence["cacheSplitReported"])
        self.assertEqual("0.0002475", evidence["cost"]["value"])
        self.assertEqual("python-stdlib-urllib", evidence["transport"]["implementation"])
        self.assertFalse(evidence["transport"]["connectionReuse"])
        self.assertFalse(evidence["transport"]["absoluteLatencyAdmissible"])
        self.assertEqual(4, evidence["schemaVersion"])
        self.assertEqual(1, evidence["responsesWithFinalUsage"])
        self.assertTrue(evidence["usageComplete"])
        self.assertEqual(1, evidence["requestShape"]["analyzedRequests"])
        self.assertEqual(4, evidence["requestShape"]["messages"])
        self.assertEqual(1, evidence["requestShape"]["toolDefinitions"])
        self.assertGreater(evidence["requestShape"]["toolResultMessageBytes"], 0)
        self.assertGreater(evidence["requestShape"]["toolDefinitionBytes"], 0)
        self.assertFalse(evidence["requestShape"]["tokenEstimate"])
        self.assertFalse(evidence["contentRetained"])
        self.assertNotIn("private-fixture-phrase", json.dumps(evidence))

    def test_missing_cache_split_and_usage_remain_unreported(self) -> None:
        sample = usage_sample(b'{"usage":{"prompt_tokens":10,"completion_tokens":2}}')
        self.assertIsNotNone(sample)
        self.assertIsNone(sample.cache_hit_tokens)
        self.assertIsNone(usage_sample(b'{"choices":[]}'))

    def test_openai_cached_tokens_are_normalized_without_double_counting(self) -> None:
        sample = usage_sample(
            b'{"usage":{"prompt_tokens":90,"completion_tokens":5,'
            b'"prompt_tokens_details":{"cached_tokens":30}}}'
        )
        self.assertEqual(30, sample.cache_hit_tokens)
        self.assertEqual(60, sample.cache_miss_tokens)

    def test_usage_opt_in_preserves_explicit_stream_options(self) -> None:
        injected = json.loads(request_with_usage(b'{"stream":true}'))
        self.assertTrue(injected["stream_options"]["include_usage"])
        explicit = b'{"stream":true,"stream_options":{"include_usage":false}}'
        self.assertEqual(explicit, request_with_usage(explicit))

    def test_request_shape_attributes_bytes_without_retaining_content(self) -> None:
        shape = request_shape(
            b'{"messages":[{"role":"system","content":"authority"},'
            b'{"role":"tool","content":"large-private-result"}],'
            b'"tools":[{"type":"function","function":{"name":"search"}}]}'
        )
        self.assertIsNotNone(shape)
        self.assertEqual(2, shape.messages)
        self.assertEqual(1, shape.tool_definitions)
        self.assertGreater(shape.system_message_bytes, 0)
        self.assertGreater(shape.tool_result_message_bytes, shape.system_message_bytes)
        self.assertGreater(shape.tool_definition_bytes, 0)
        self.assertIsNone(request_shape(b'{"messages":"not-an-array"}'))

    def test_upstream_and_pricing_are_strict(self) -> None:
        with self.assertRaisesRegex(MeterError, "HTTPS"):
            ProviderMeter("http://provider.invalid/v1")
        with self.assertRaisesRegex(MeterError, "credential-free"):
            ProviderMeter("https://user:password@provider.invalid/v1")
        with self.assertRaisesRegex(MeterError, "prices"):
            Pricing.create("NaN", "1", "1", "USD")
        self.assertEqual(Decimal("1"), Pricing.create("1", "2", "3", "USD").uncached_input_per_million)


if __name__ == "__main__":
    unittest.main()
