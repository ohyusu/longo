from __future__ import annotations

import concurrent.futures
import contextlib
import http.server
import json
import threading
import unittest
import urllib.error
import urllib.request

from provider_meter import MeterError, Pricing, ProviderMeter, ProviderRequestBudget


BODY = {"model": "deepseek-flash", "messages": [{"role": "user", "content": "fixture"}]}
USAGE = {"prompt_tokens": 8, "completion_tokens": 2,
         "prompt_cache_hit_tokens": 0, "prompt_cache_miss_tokens": 8}


@contextlib.contextmanager
def upstream(reply=None):
    observed = []
    class Handler(http.server.BaseHTTPRequestHandler):
        def do_POST(self):
            body = self.rfile.read(int(self.headers["Content-Length"]))
            observed.append((self.path, json.loads(body)))
            if reply is not None:
                reply(self)
                return
            payload = json.dumps({
                "choices": [{"finish_reason": "stop"}], "usage": USAGE,
            }).encode()
            self.send_response(200)
            self.send_header("Content-Type", "application/json")
            self.send_header("Content-Length", str(len(payload)))
            self.end_headers()
            self.wfile.write(payload)
        def log_message(self, *args):
            return
    server = http.server.ThreadingHTTPServer(("127.0.0.1", 0), Handler)
    thread = threading.Thread(target=server.serve_forever, daemon=True)
    thread.start()
    try:
        yield f"http://127.0.0.1:{server.server_port}", observed
    finally:
        server.shutdown()
        server.server_close()
        thread.join(5)
        if thread.is_alive():
            raise AssertionError("owned fixture server did not stop")


def send(base, body=None, path="/chat/completions"):
    request = urllib.request.Request(
        base + path, data=json.dumps(BODY if body is None else body).encode(),
        headers={"Content-Type": "application/json"}, method="POST",
    )
    try:
        with urllib.request.urlopen(request, timeout=10) as response:
            response.read()
            return response.status
    except urllib.error.HTTPError as error:
        error.read()
        return error.code


class ProviderRequestBudgetTest(unittest.TestCase):
    def budget(self, url, per_arm=1, total=2, arms=None):
        return ProviderRequestBudget(
            url, "deepseek-flash",
            arms or [("task-one", "baseline"), ("task-one", "candidate")],
            per_arm, total,
        )

    def test_second_physical_request_is_rejected_before_upstream(self):
        with upstream() as (url, calls):
            budget = self.budget(url)
            meter = ProviderMeter(url, budget=budget, task="task-one", arm="baseline")
            with meter.serving() as base:
                self.assertEqual(200, send(base))
                self.assertEqual(429, send(base))
            self.assertEqual(1, len(calls))
            self.assertEqual(1, meter.snapshot()["requests"])
            self.assertEqual(1, budget.snapshot()["retainedRequests"])
            self.assertEqual(0, budget.snapshot()["refunds"])

    def test_concurrent_admissions_share_one_total_and_per_arm_boundary(self):
        with upstream() as (url, calls):
            budget = self.budget(url, per_arm=3, total=4)
            first = ProviderMeter(url, budget=budget, task="task-one", arm="baseline")
            second = ProviderMeter(url, budget=budget, task="task-one", arm="candidate")
            with first.serving() as a, second.serving() as b:
                with concurrent.futures.ThreadPoolExecutor(max_workers=12) as pool:
                    statuses = list(pool.map(send, [a, b] * 10))
            self.assertEqual(4, statuses.count(200))
            self.assertEqual(16, statuses.count(429))
            self.assertEqual(4, len(calls))
            snapshot = budget.snapshot()
            self.assertTrue(all(row["admitted"] <= 3 for row in snapshot["arms"]))
            self.assertEqual(4, snapshot["retainedRequests"])
            self.assertEqual(4, snapshot["observedFinalUsage"])

    def test_same_per_arm_limit_includes_main_retry_title_and_summary(self):
        with upstream() as (url, calls):
            budget = self.budget(url, per_arm=3, total=6)
            for arm in ("baseline", "candidate"):
                meter = ProviderMeter(url, budget=budget, task="task-one", arm=arm)
                with meter.serving() as base:
                    statuses = [
                        send(base, {**BODY, "messages": [{"role": "user", "content": label}]})
                        for label in ("main", "retry", "title", "summary")
                    ]
                self.assertEqual([200, 200, 200, 429], statuses)
            self.assertEqual(6, len(calls))
            self.assertEqual([3, 3], [row["admitted"] for row in budget.snapshot()["arms"]])

    def test_unknown_transport_outcome_is_retained_across_arms(self):
        def fail(handler):
            handler.connection.shutdown(2)
            handler.connection.close()
        with upstream(fail) as (url, calls):
            budget = self.budget(url, per_arm=2, total=1)
            first = ProviderMeter(url, budget=budget, task="task-one", arm="baseline")
            with first.serving() as base:
                self.assertEqual(502, send(base))
            second = ProviderMeter(url, budget=budget, task="task-one", arm="candidate")
            with second.serving() as base:
                self.assertEqual(429, send(base))
            self.assertEqual(1, len(calls))
            self.assertEqual(1, budget.snapshot()["unknown"])
            self.assertEqual(1, budget.snapshot()["retainedRequests"])

    def test_arm_close_retires_observation_without_refunding_or_late_upgrade(self):
        entered, release = threading.Event(), threading.Event()
        def held(handler):
            entered.set()
            if not release.wait(5):
                raise AssertionError("fixture release was not delivered")
            payload = json.dumps({"choices": [{"finish_reason": "stop"}], "usage": USAGE}).encode()
            handler.send_response(200)
            handler.send_header("Content-Length", str(len(payload)))
            handler.end_headers()
            handler.wfile.write(payload)
        with upstream(held) as (url, calls):
            budget = self.budget(url)
            meter = ProviderMeter(url, budget=budget, task="task-one", arm="baseline")
            with concurrent.futures.ThreadPoolExecutor(max_workers=1) as pool:
                try:
                    with meter.serving() as base:
                        result = pool.submit(send, base)
                        self.assertTrue(entered.wait(3))
                    before = budget.snapshot()
                    self.assertEqual(1, before["unknown"])
                    self.assertEqual(0, before["inFlight"])
                    self.assertEqual(1, before["retainedRequests"])
                finally:
                    release.set()
                self.assertEqual(200, result.result(5))
            self.assertEqual(1, budget.snapshot()["unknown"])
            self.assertEqual(0, budget.snapshot()["observedFinalUsage"])
            with self.assertRaisesRegex(MeterError, "reopened"):
                with ProviderMeter(url, budget=budget, task="task-one", arm="baseline").serving():
                    pass

    def test_usage_without_sse_terminal_retains_observations_without_complete_cost(self):
        def partial(handler):
            payload = b"data: " + json.dumps({"usage": USAGE}).encode() + b"\n\n"
            handler.send_response(200)
            handler.send_header("Content-Type", "text/event-stream")
            handler.send_header("Content-Length", str(len(payload)))
            handler.end_headers()
            handler.wfile.write(payload)
        with upstream(partial) as (url, _):
            budget = self.budget(url)
            meter = ProviderMeter(url, Pricing.create("1", "0.1", "2", "USD"),
                                  budget=budget, task="task-one", arm="baseline")
            with meter.serving() as base:
                self.assertEqual(200, send(base))
            evidence = meter.snapshot()
            self.assertEqual(1, evidence["responsesWithUsage"])
            self.assertEqual(0, evidence["responsesWithFinalUsage"])
            self.assertEqual(8, evidence["promptTokens"])
            self.assertFalse(evidence["usageComplete"])
            self.assertFalse(evidence["cacheSplitReported"])
            self.assertFalse(evidence["cost"]["reported"])
            self.assertFalse(evidence["cost"]["calculatedFromUsage"])
            self.assertIsNone(evidence["cost"]["value"])
            self.assertFalse(evidence["cost"]["providerDebitVerified"])
            self.assertFalse(evidence["cost"]["feeBoundTrusted"])
            self.assertEqual(1, budget.snapshot()["unknown"])
            self.assertEqual("UNVERIFIED", budget.snapshot()["budgetComparability"])
            self.assertEqual(1, budget.snapshot()["retainedRequests"])

    def test_fixed_model_path_and_function_tool_profile_reject_before_upstream(self):
        with upstream() as (url, calls):
            budget = self.budget(url, per_arm=5, total=5)
            meter = ProviderMeter(url, budget=budget, task="task-one", arm="baseline")
            with meter.serving() as base:
                self.assertEqual(400, send(base, {**BODY, "model": "other-model"}))
                self.assertEqual(400, send(base, path="/responses"))
                self.assertEqual(400, send(base, path="/chat/completions?bypass=1"))
                self.assertEqual(400, send(base, {**BODY, "tools": [{"type": "web_search"}]}))
                self.assertEqual(400, send(base, {
                    **BODY, "messages": [{"role": "user", "content": [{"type": "image_url"}]}],
                }))
            self.assertEqual([], calls)
            self.assertEqual(0, budget.snapshot()["admitted"])

    def test_owner_endpoint_identity_and_explicit_limits_cannot_be_substituted(self):
        with upstream() as (url, _):
            budget = self.budget(url)
            with self.assertRaisesRegex(MeterError, "owner"):
                with ProviderMeter(url + "/v1", budget=budget, task="task-one", arm="baseline").serving():
                    pass
            with self.assertRaisesRegex(MeterError, "owner"):
                with ProviderMeter(url, budget=budget, task="unknown-task", arm="baseline").serving():
                    pass
            for limit in (None, 0, -1, True):
                with self.assertRaisesRegex(MeterError, "explicit positive"):
                    self.budget(url, per_arm=limit)

    def test_upstream_redirect_cannot_leak_location_or_refresh_or_refund(self):
        received = []
        class Receiver(http.server.BaseHTTPRequestHandler):
            def do_GET(self):
                received.append(self.command)
                self.send_response(200)
                self.send_header("Content-Length", "0")
                self.end_headers()
            def do_POST(self):
                self.rfile.read(int(self.headers.get("Content-Length", "0")))
                self.do_GET()
            def log_message(self, *args):
                return
        receiver = http.server.ThreadingHTTPServer(("127.0.0.1", 0), Receiver)
        thread = threading.Thread(target=receiver.serve_forever, daemon=True)
        thread.start()
        try:
            for status in (301, 302, 303, 307, 308):
                with self.subTest(status=status):
                    def redirect(handler):
                        handler.send_response(status)
                        handler.send_header("Location", f"http://127.0.0.1:{receiver.server_port}/chat/completions")
                        handler.send_header("Refresh", "0")
                        handler.send_header("Content-Length", "0")
                        handler.end_headers()
                    with upstream(redirect) as (url, calls):
                        budget = self.budget(url, per_arm=1, total=1)
                        meter = ProviderMeter(url, budget=budget, task="task-one", arm="baseline")
                        with meter.serving() as base:
                            request = urllib.request.Request(base + "/chat/completions",
                                                             data=json.dumps(BODY).encode())
                            with self.assertRaises(urllib.error.HTTPError) as failure:
                                urllib.request.urlopen(request, timeout=5)
                            error = failure.exception
                            try:
                                self.assertEqual(502, error.code)
                                self.assertNotIn("Location", error.headers)
                                self.assertNotIn("Refresh", error.headers)
                                error.read()
                            finally:
                                error.close()
                            self.assertEqual(429, send(base))
                        self.assertEqual(1, len(calls))
                        self.assertEqual(1, budget.snapshot()["unknown"])
                        self.assertEqual(1, budget.snapshot()["retainedRequests"])
            self.assertEqual([], received)
        finally:
            receiver.shutdown()
            receiver.server_close()
            thread.join(5)
            self.assertFalse(thread.is_alive())

    def test_legacy_meter_does_not_claim_a_request_or_fee_budget(self):
        with upstream() as (url, _):
            meter = ProviderMeter(url)
            with meter.serving() as base:
                self.assertEqual(200, send(base))
            snapshot = meter.snapshot()
            self.assertIsNone(snapshot["physicalBudget"])
            self.assertFalse(snapshot["cost"]["feeBoundTrusted"])


if __name__ == "__main__":
    unittest.main()
