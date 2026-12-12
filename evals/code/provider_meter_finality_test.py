"""Final-usage evidence through the real meter and comparison paths; no network or subprocess."""
from __future__ import annotations

import copy
import io
import json
import tempfile
import time
import unittest
from pathlib import Path
from unittest.mock import Mock

import deepseek_pair as pair
from provider_meter import Pricing, ProviderMeter, request_shape


USAGE = {
    "prompt_tokens": 100, "completion_tokens": 20,
    "prompt_cache_hit_tokens": 50, "prompt_cache_miss_tokens": 50,
    "completion_tokens_details": {"reasoning_tokens": 5},
}
JSON_BODY = json.dumps({"usage": USAGE}).encode()
SSE_USAGE = b"data: " + JSON_BODY + b"\n\n"
SSE_COMPLETE = SSE_USAGE + b"data: [DONE]\n\n"
REQUEST_BODY = b'{"model":"fixture","messages":[]}'


class MeterFinalityTest(unittest.TestCase):
    def exchange(
        self, payload: bytes, *, stream: bool = False, status: int = 200,
        content_length: str | None = None, read_failure: bool = False,
        close_failure: bool = False,
    ) -> tuple[dict, bytes, int]:
        class Response(io.BytesIO):
            close_count = 0

            def readline(self, limit: int = -1) -> bytes:
                if read_failure and self.tell() == len(payload):
                    raise OSError("synthetic read failure after terminal")
                return super().readline(limit)

            def close(self) -> None:
                self.close_count += 1
                super().close()
                if close_failure:
                    raise OSError("synthetic close failure after terminal")

        response = Response(payload)
        response.status = status
        response.headers = {
            "Content-Type": "text/event-stream" if stream else "application/json",
        }
        if content_length is not None:
            response.headers["Content-Length"] = content_length
        handler = Mock()
        handler.wfile = io.BytesIO()
        opener = Mock()
        opener.open.return_value = response
        meter = ProviderMeter("https://provider.invalid/v1", Pricing.create("1", "0.1", "2", "USD"))
        if close_failure:
            with self.assertRaisesRegex(OSError, "close failure"):
                meter._forward(handler, None, opener, REQUEST_BODY, request_shape(REQUEST_BODY),
                               time.monotonic(), None)
        else:
            meter._forward(handler, None, opener, REQUEST_BODY, request_shape(REQUEST_BODY),
                           time.monotonic(), None)
        self.assertEqual(1, opener.open.call_count)
        value = meter.snapshot()
        # This fixture calls the transport directly and supplies fixed lifecycle timestamps.
        value["startedAt"] = "2026-11-19T00:00:00Z"
        value["finishedAt"] = "2026-11-19T00:00:01Z"
        return value, handler.wfile.getvalue(), response.close_count

    def assert_incomplete(self, value: dict) -> None:
        self.assertFalse(value["usageComplete"])
        self.assertFalse(value["cacheSplitReported"])
        self.assertFalse(value["reasoningTokensReported"])
        self.assertFalse(value["cost"]["reported"])
        self.assertFalse(value["cost"]["calculatedFromUsage"])
        self.assertIsNone(value["cost"]["value"])

    def test_partial_sse_length_mismatch_and_http_error_keep_observations_incomplete(self) -> None:
        cases = [
            (SSE_USAGE, {"stream": True}),
            (JSON_BODY, {"content_length": str(len(JSON_BODY) + 1)}),
            (JSON_BODY, {"status": 503}),
        ]
        for payload, arguments in cases:
            with self.subTest(arguments=arguments):
                value, forwarded, closed = self.exchange(payload, **arguments)
                self.assertEqual(payload, forwarded)
                self.assertEqual(1, closed)
                self.assertEqual(1, value["requests"])
                self.assertEqual(1, value["responsesWithUsage"])
                self.assertEqual(0, value["responsesWithFinalUsage"])
                self.assertTrue(value["requestsSettled"])
                self.assertEqual(100, value["promptTokens"])
                self.assertEqual(20, value["outputTokens"])
                self.assertEqual(50, value["cacheHitTokens"])
                self.assertEqual(5, value["reasoningTokens"])
                self.assert_incomplete(value)
                self.assertFalse(pair.provider_meter_usage_complete(value))

    def test_final_usage_must_follow_all_output_and_precede_a_unique_done(self) -> None:
        for trailing in (b'data: {"choices":[{}]}', b'data: {"usage":null}', b'data: [DONE]'):
            payload = SSE_USAGE + trailing + b"\n\ndata: [DONE]\n\n"
            value, forwarded, _ = self.exchange(payload, stream=True)
            self.assertEqual(payload, forwarded)
            self.assertEqual(20, value["outputTokens"])
            self.assertEqual(0, value["responsesWithFinalUsage"])
            self.assert_incomplete(value)
        value, _, _ = self.exchange(SSE_USAGE + b'data: {"choices":[{}]}\n\n' + SSE_COMPLETE, stream=True)
        self.assertTrue(value["usageComplete"])

    def test_complete_sse_and_json_are_final_only_after_response_close(self) -> None:
        cases = [
            (SSE_COMPLETE, {"stream": True}),
            (JSON_BODY, {}),
            (JSON_BODY, {"content_length": str(len(JSON_BODY))}),
        ]
        for payload, arguments in cases:
            with self.subTest(arguments=arguments):
                value, forwarded, closed = self.exchange(payload, **arguments)
                self.assertEqual(payload, forwarded)
                self.assertEqual(1, closed)
                self.assertEqual(4, value["schemaVersion"])
                self.assertEqual(1, value["responsesWithFinalUsage"])
                self.assertTrue(value["usageComplete"])
                self.assertTrue(value["cacheSplitReported"])
                self.assertTrue(value["reasoningTokensReported"])
                self.assertTrue(value["cost"]["reported"])
                self.assertTrue(pair.provider_meter_usage_complete(value))

    def test_body_or_close_failure_after_done_cannot_confirm_final_usage(self) -> None:
        for failure in ("read_failure", "close_failure"):
            with self.subTest(failure=failure):
                value, _, closed = self.exchange(SSE_COMPLETE, stream=True, **{failure: True})
                self.assertEqual(1, closed)
                self.assertEqual(1, value["requests"])
                self.assertEqual(0, value["responsesWithFinalUsage"])
                self.assert_incomplete(value)
                self.assertEqual(failure == "read_failure", value["requestsSettled"])
                self.assertEqual(int(failure == "read_failure"), value["transportFailures"])
                self.assertFalse(pair.provider_meter_usage_complete(value))

    def test_zero_requests_and_mixed_results_never_reduce_the_denominator(self) -> None:
        empty = ProviderMeter("https://provider.invalid/v1").snapshot()
        self.assertEqual(0, empty["requests"])
        self.assertTrue(empty["requestsSettled"])
        self.assert_incomplete(empty)
        self.assertFalse(pair.provider_meter_usage_complete(empty))
        self.assertFalse(pair.aggregate_provider_meter([empty])["usageComplete"])
        with self.assertRaisesRegex(pair.PairError, "empty"):
            pair.aggregate_provider_meter([])

        complete, _, _ = self.exchange(SSE_COMPLETE, stream=True)
        partial, _, _ = self.exchange(SSE_USAGE, stream=True)
        aggregate = pair.aggregate_provider_meter([complete, partial])
        self.assertEqual(2, aggregate["runs"])
        self.assertEqual(2, aggregate["requests"])
        self.assertEqual(2, aggregate["responsesWithUsage"])
        self.assertEqual(1, aggregate["responsesWithFinalUsage"])
        self.assertEqual(1, aggregate["usageCompleteRuns"])
        self.assertEqual(200, aggregate["promptTokens"])
        self.assertEqual(40, aggregate["outputTokens"])
        self.assertFalse(aggregate["usageComplete"])
        self.assertFalse(aggregate["cacheSplitReported"])
        self.assertFalse(aggregate["reasoningTokensReported"])
        self.assertFalse(aggregate["cost"]["reported"])
        self.assertIsNone(aggregate["cost"]["value"])

    def test_loader_and_direct_aggregation_reject_missing_or_inconsistent_finality(self) -> None:
        complete, _, _ = self.exchange(JSON_BODY)
        mutations = [
            {"schemaVersion": 3},
            {"responsesWithFinalUsage": None},
            {"responsesWithFinalUsage": True},
            {"responsesWithFinalUsage": 2},
            {"responsesWithFinalUsage": 0},
            {"requestsSettled": False},
            {"usageComplete": False},
            {"usageComplete": None},
        ]
        with tempfile.TemporaryDirectory() as directory:
            path = Path(directory) / "meter.json"
            path.write_bytes(pair.canonical(complete) + b"\n")
            self.assertEqual(complete, pair.load_provider_meter(path))
            for mutation in mutations:
                with self.subTest(mutation=mutation):
                    invalid = {**complete, **mutation}
                    if mutation.get("responsesWithFinalUsage", 1) is None:
                        invalid.pop("responsesWithFinalUsage")
                    if mutation.get("usageComplete", True) is None:
                        invalid.pop("usageComplete")
                    path.write_bytes(pair.canonical(invalid) + b"\n")
                    with self.assertRaises(pair.PairError):
                        pair.load_provider_meter(path)
                    with self.assertRaises(pair.PairError):
                        pair.aggregate_provider_meter([invalid])

    def test_paired_admission_rejects_partial_even_when_all_observed_totals_match(self) -> None:
        complete, _, _ = self.exchange(SSE_COMPLETE, stream=True)
        partial, _, _ = self.exchange(SSE_USAGE, stream=True)
        plan = {
            "manifest": {"tasks": ["task-one", "task-two"]},
            "execution": {
                "providerBoundaryMeter": {
                    "enabled": True,
                    "pricing": {
                        "uncachedInputPerMillion": "1", "cacheHitPerMillion": "0.1",
                        "outputPerMillion": "2", "currency": "USD",
                        "source": "https://api-docs.deepseek.com/quick_start/pricing",
                        "schedule": "explicit",
                    },
                },
                "armOrderByTask": {
                    "task-one": ["baseline", "candidate"],
                    "task-two": ["candidate", "baseline"],
                },
            },
        }
        harness = {
            "runs": 2, "inputTokens": 200, "outputTokens": 40, "cachedInputTokens": 100,
            "inputTokensReportedRuns": 2, "outputTokensReportedRuns": 2,
            "cachedInputTokensReportedRuns": 2,
        }
        comparison = {"baseline": copy.deepcopy(harness), "candidate": copy.deepcopy(harness)}
        with tempfile.TemporaryDirectory() as directory:
            root = Path(directory)
            for arm in ("baseline", "candidate"):
                for task in plan["manifest"]["tasks"]:
                    path = root / "provider-meter" / arm / f"{task}.json"
                    path.parent.mkdir(parents=True, exist_ok=True)
                    path.write_bytes(pair.canonical(complete) + b"\n")
            admitted = pair.provider_meter_comparison(root, plan, comparison)
            self.assertEqual({"tokenEvidence": True, "cacheEvidence": True, "costEvidence": True},
                             admitted["admission"])
            path = root / "provider-meter" / "candidate" / "task-two.json"
            path.write_bytes(pair.canonical(partial) + b"\n")
            rejected = pair.provider_meter_comparison(root, plan, comparison)
        self.assertEqual({"tokenEvidence": False, "cacheEvidence": False, "costEvidence": False},
                         rejected["admission"])
        self.assertEqual(2, rejected["candidate"]["runs"])
        self.assertEqual(2, rejected["candidate"]["requests"])
        self.assertEqual(200, rejected["candidate"]["promptTokens"])
        self.assertEqual(1, rejected["candidate"]["usageCompleteRuns"])
        self.assertIsNone(rejected["candidateMinusBaseline"]["cost"])
        self.assertIsNone(rejected["selfReportDivergence"]["candidate"]["inputTokensHarnessMinusMeter"])


if __name__ == "__main__":
    unittest.main()
