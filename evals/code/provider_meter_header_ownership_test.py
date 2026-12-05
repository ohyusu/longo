from __future__ import annotations

import http.client
import http.server
import io
import json
import sys
import threading
import unittest
import urllib.error
import urllib.parse
from unittest.mock import Mock, patch

from provider_meter import Pricing, ProviderMeter


class ProviderMeterHeaderOwnershipTest(unittest.TestCase):
    def test_header_broken_pipe_closes_upstream_without_committing_usage(self) -> None:
        closed, opened, snapshot, errors = self.exchange(BrokenPipeError("fixture disconnect"))
        self.assertEqual(1, closed, "upstream ownership must end after header failure")
        self.assertEqual(1, opened)
        self.assertEqual([], errors)
        self.assert_interrupted(snapshot)

    def test_error_response_header_reset_closes_upstream(self) -> None:
        closed, opened, snapshot, errors = self.exchange(
            ConnectionResetError("fixture reset"), upstream_error=True,
        )
        self.assertEqual(1, closed, "HTTPError response ownership must end after header failure")
        self.assertEqual(1, opened)
        self.assertEqual([], errors)
        self.assert_interrupted(snapshot)

    def test_complete_response_closes_once_and_commits_usage(self) -> None:
        closed, opened, snapshot, errors = self.exchange(None)
        self.assertEqual(1, closed)
        self.assertEqual(1, opened)
        self.assertEqual([], errors)
        self.assertTrue(snapshot["requestsSettled"])
        self.assertEqual(0, snapshot["transportFailures"])
        self.assertEqual(1, snapshot["responsesWithUsage"])
        self.assertEqual(10, snapshot["promptTokens"])
        self.assertTrue(snapshot["cost"]["reported"])

    def assert_interrupted(self, snapshot: dict) -> None:
        self.assertTrue(snapshot["requestsSettled"])
        self.assertEqual(1, snapshot["transportFailures"])
        self.assertEqual(0, snapshot["responsesWithUsage"])
        self.assertEqual(0, snapshot["responsesWithoutUsage"])
        self.assertEqual(0, snapshot["promptTokens"])
        self.assertFalse(snapshot["cost"]["reported"])

    def exchange(self, failure: Exception | None, upstream_error: bool = False) -> tuple:
        payload = json.dumps({"usage": {
            "prompt_tokens": 10, "completion_tokens": 2,
            "prompt_cache_hit_tokens": 3, "prompt_cache_miss_tokens": 7,
        }}).encode()

        class Response(io.BytesIO):
            status = 200
            headers = {"Content-Type": "application/json"}
            close_count = 0

            def close(self) -> None:
                self.close_count += 1
                super().close()

        body = Response(payload)
        opener = Mock()
        if upstream_error:
            opener.open.side_effect = urllib.error.HTTPError(
                "https://provider.invalid/v1/chat/completions",
                503, "synthetic fixture", body.headers, body,
            )
        else:
            opener.open.return_value = body
        completed = threading.Event()
        errors: list[str] = []
        original_end = http.server.BaseHTTPRequestHandler.end_headers
        original_finish = http.server.BaseHTTPRequestHandler.finish

        def end_headers(handler) -> None:
            if failure is not None:
                raise failure
            original_end(handler)

        def finish(handler) -> None:
            try:
                original_finish(handler)
            finally:
                completed.set()

        def handle_error(server, request, address) -> None:
            errors.append(type(sys.exc_info()[1]).__name__)

        meter = ProviderMeter("https://provider.invalid/v1", Pricing.create("2", "0.5", "8", "CNY"))
        try:
            with patch("provider_meter.urllib.request.build_opener", return_value=opener), \
                    patch.object(http.server.BaseHTTPRequestHandler, "end_headers", end_headers), \
                    patch.object(http.server.BaseHTTPRequestHandler, "finish", finish), \
                    patch.object(http.server.ThreadingHTTPServer, "handle_error", handle_error):
                with meter.serving() as base:
                    address = urllib.parse.urlsplit(base)
                    connection = http.client.HTTPConnection(address.hostname, address.port, timeout=5)
                    try:
                        connection.request("POST", "/chat/completions",
                                           body=b'{"model":"fixture","messages":[]}',
                                           headers={"Content-Type": "application/json"})
                        if failure is not None:
                            with self.assertRaises(http.client.RemoteDisconnected):
                                connection.getresponse()
                        else:
                            with connection.getresponse() as result:
                                self.assertEqual(200, result.status)
                                self.assertEqual(payload, result.read())
                    finally:
                        connection.close()
                    self.assertTrue(completed.wait(5), "handler did not finish")
            return body.close_count, opener.open.call_count, meter.snapshot(), errors
        finally:
            body.close()


if __name__ == "__main__":
    unittest.main()
