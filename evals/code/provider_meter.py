#!/usr/bin/env python3
"""Loopback-only, content-free Provider-boundary usage meter for code evals."""

from __future__ import annotations

import contextlib
import copy
import hashlib
import re
import uuid
import datetime as dt
import http.server
import json
import math
import ssl
import threading
import time
import urllib.error
import urllib.parse
import urllib.request
from dataclasses import dataclass
from decimal import Decimal, InvalidOperation
from pathlib import Path
from typing import Any, Iterator


MAX_REQUEST_BYTES = 8 * 1024 * 1024
MAX_RESPONSE_BYTES = 16 * 1024 * 1024
MAX_SSE_LINE_BYTES = 2 * 1024 * 1024
HOP_BY_HOP_HEADERS = frozenset({
    "connection", "keep-alive", "proxy-authenticate", "proxy-authorization",
    "te", "trailer", "transfer-encoding", "upgrade", "host", "content-length",
})
METER_CONTROLLED_REQUEST_HEADERS = frozenset({"accept-encoding"})


class MeterError(RuntimeError):
    pass


class _NoRedirect(urllib.request.HTTPRedirectHandler):
    def redirect_request(self, req: Any, fp: Any, code: int, msg: str, headers: Any, newurl: str) -> None:
        return None


@dataclass(frozen=True)
class Pricing:
    uncached_input_per_million: Decimal
    cache_hit_per_million: Decimal
    output_per_million: Decimal
    currency: str
    source: str
    schedule: str

    @staticmethod
    def create(
        uncached_input: str,
        cache_hit: str,
        output: str,
        currency: str,
        source: str = "https://api-docs.deepseek.com/quick_start/pricing",
        schedule: str = "explicit",
    ) -> "Pricing":
        try:
            values = tuple(Decimal(value) for value in (uncached_input, cache_hit, output))
        except InvalidOperation as error:
            raise MeterError("Provider prices must be finite non-negative decimals") from error
        if any(not value.is_finite() or value < 0 for value in values):
            raise MeterError("Provider prices must be finite non-negative decimals")
        if not currency or len(currency.encode("utf-8")) > 16 or any(char in currency for char in "\r\n\0"):
            raise MeterError("Provider price currency must be bounded single-line text")
        parsed_source = urllib.parse.urlsplit(source)
        if parsed_source.scheme != "https" or not parsed_source.netloc or parsed_source.username or parsed_source.password:
            raise MeterError("Provider price source must be a credential-free HTTPS URL")
        if not schedule or len(schedule) > 64 or any(char not in "abcdefghijklmnopqrstuvwxyz0123456789._-" for char in schedule):
            raise MeterError("Provider price schedule must be a lowercase stable identifier")
        return Pricing(values[0], values[1], values[2], currency, source, schedule)


@dataclass(frozen=True)
class UsageSample:
    prompt_tokens: int
    output_tokens: int
    cache_hit_tokens: int | None
    cache_miss_tokens: int | None
    reasoning_tokens: int | None


@dataclass(frozen=True)
class RequestShape:
    messages: int
    tool_definitions: int
    system_message_bytes: int
    user_message_bytes: int
    assistant_message_bytes: int
    tool_result_message_bytes: int
    other_message_bytes: int
    tool_definition_bytes: int
    largest_message_bytes: int


def _canonical_json_bytes(value: Any) -> int:
    return len(json.dumps(value, ensure_ascii=False, separators=(",", ":")).encode("utf-8"))


def request_shape(body: bytes) -> RequestShape | None:
    """Returns content-free OpenAI-compatible request-shape facts.

    These are normalized JSON byte counts, not tokens and not exact wire-byte
    partitions. They exist only to attribute a measured prompt regression
    before purchasing another model experiment.
    """
    try:
        payload = json.loads(body)
    except (UnicodeError, json.JSONDecodeError):
        return None
    if not isinstance(payload, dict) or not isinstance(payload.get("messages"), list):
        return None
    messages = payload["messages"]
    tools = payload.get("tools", [])
    if not isinstance(tools, list) or any(not isinstance(item, dict) for item in tools):
        return None
    buckets = {
        "system": 0,
        "user": 0,
        "assistant": 0,
        "tool": 0,
        "other": 0,
    }
    largest = 0
    for message in messages:
        if not isinstance(message, dict):
            return None
        size = _canonical_json_bytes(message)
        role = message.get("role")
        bucket = role if role in {"system", "user", "assistant", "tool"} else "other"
        buckets[bucket] += size
        largest = max(largest, size)
    return RequestShape(
        messages=len(messages),
        tool_definitions=len(tools),
        system_message_bytes=buckets["system"],
        user_message_bytes=buckets["user"],
        assistant_message_bytes=buckets["assistant"],
        tool_result_message_bytes=buckets["tool"],
        other_message_bytes=buckets["other"],
        tool_definition_bytes=sum(_canonical_json_bytes(item) for item in tools),
        largest_message_bytes=largest,
    )


def _non_negative_integer(value: Any) -> int | None:
    return value if type(value) is int and value >= 0 else None


def usage_sample(payload: bytes) -> UsageSample | None:
    try:
        document = json.loads(payload)
    except (UnicodeError, json.JSONDecodeError):
        return None
    usage = document.get("usage") if isinstance(document, dict) else None
    if not isinstance(usage, dict):
        return None
    prompt = _non_negative_integer(usage.get("prompt_tokens"))
    output = _non_negative_integer(usage.get("completion_tokens"))
    if prompt is None or output is None:
        return None
    hit = _non_negative_integer(usage.get("prompt_cache_hit_tokens"))
    miss = _non_negative_integer(usage.get("prompt_cache_miss_tokens"))
    details = usage.get("prompt_tokens_details")
    if hit is None and isinstance(details, dict):
        hit = _non_negative_integer(details.get("cached_tokens"))
        if hit is not None and hit <= prompt:
            miss = prompt - hit
    if (hit is None) != (miss is None) or (hit is not None and hit + miss != prompt):
        hit = None
        miss = None
    completion_details = usage.get("completion_tokens_details")
    reasoning = (
        _non_negative_integer(completion_details.get("reasoning_tokens"))
        if isinstance(completion_details, dict)
        else None
    )
    return UsageSample(prompt, output, hit, miss, reasoning)


def request_with_usage(body: bytes) -> bytes:
    try:
        payload = json.loads(body)
    except (UnicodeError, json.JSONDecodeError):
        return body
    if not isinstance(payload, dict) or payload.get("stream") is not True:
        return body
    options = payload.get("stream_options")
    if options is None:
        payload["stream_options"] = {"include_usage": True}
    elif isinstance(options, dict) and "include_usage" not in options:
        options["include_usage"] = True
    else:
        return body
    return json.dumps(payload, ensure_ascii=False, separators=(",", ":")).encode("utf-8")


def _upstream_url(value: str) -> urllib.parse.SplitResult:
    parsed = urllib.parse.urlsplit(value.rstrip("/"))
    loopback = parsed.hostname in {"127.0.0.1", "::1", "localhost"}
    if not parsed.scheme or not parsed.netloc or parsed.username or parsed.password:
        raise MeterError("Provider meter upstream must be an absolute credential-free URL")
    if parsed.scheme != "https" and not (parsed.scheme == "http" and loopback):
        raise MeterError("Provider meter upstream must use HTTPS or loopback HTTP")
    if parsed.query or parsed.fragment:
        raise MeterError("Provider meter upstream must not contain query or fragment")
    return parsed


class ProviderRequestBudget:
    """One evaluation's cumulative physical-dispatch admission, not a billing authority.

    Counts are never refunded, including after observed usage, an arm closing, or
    an unknown transport outcome. No resume or fee-bound claim is made.
    """

    def __init__(
        self, upstream: str, model: str, arms: list[tuple[str, str]],
        per_arm_limit: int, total_limit: int,
    ) -> None:
        for value in (per_arm_limit, total_limit):
            if type(value) is not int or value < 1:
                raise MeterError("Provider request limits must be explicit positive integers")
        if not isinstance(model, str) or not model or len(model) > 256:
            raise MeterError("Provider budget requires one bounded exact model")
        if not arms or len(set(arms)) != len(arms):
            raise MeterError("Provider budget requires unique task/arm identities")
        for task, arm in arms:
            if any(not isinstance(part, str) or re.fullmatch(r"[a-zA-Z0-9][a-zA-Z0-9._:/-]{0,255}", part) is None
                   for part in (task, arm)):
                raise MeterError("Provider budget task/arm identity is invalid")
        self._upstream = _upstream_url(upstream).geturl()
        self._model = model
        self._per_arm_limit = per_arm_limit
        self._total_limit = total_limit
        self._lock = threading.Lock()
        self._owner = uuid.uuid4().hex
        self._arms = {
            key: {"opened": False, "closed": False, "admitted": 0, "rejected": 0,
                  "inFlight": 0, "observedFinalUsage": 0, "unknown": 0}
            for key in sorted(arms)
        }
        self._admitted = 0
        self._pending: dict[int, tuple[str, str]] = {}
        policy = {
            "upstream": self._upstream, "model": self._model,
            "requestPath": "/chat/completions",
            "requestProfile": "deepseek-chat-text-function-tools",
            "perArmRequestLimit": per_arm_limit, "totalRequestLimit": total_limit,
            "arms": [{"taskId": task, "arm": arm} for task, arm in sorted(arms)],
        }
        self._policy = policy
        self._policy_sha256 = hashlib.sha256(json.dumps(
            policy, sort_keys=True, separators=(",", ":"),
        ).encode("utf-8")).hexdigest()

    def bind(self, task: str, arm: str, upstream: str) -> None:
        key = (task, arm)
        with self._lock:
            if _upstream_url(upstream).geturl() != self._upstream or key not in self._arms:
                raise MeterError("Provider meter does not match its budget owner")
            state = self._arms[key]
            if state["opened"]:
                raise MeterError("Provider budget task/arm cannot be reopened")
            state["opened"] = True

    def validate_request(self, path: str, body: bytes) -> None:
        def unique(pairs: list[tuple[str, Any]]) -> dict[str, Any]:
            result: dict[str, Any] = {}
            for key, value in pairs:
                if key in result:
                    raise MeterError("Provider budget request has duplicate JSON keys")
                result[key] = value
            return result
        if path != "/chat/completions":
            raise MeterError("Provider budget is bound to Chat Completions")
        try:
            value = json.loads(body, object_pairs_hook=unique)
        except (UnicodeError, json.JSONDecodeError) as error:
            raise MeterError("Provider budget requires a JSON Chat request") from error
        allowed = {"model", "messages", "tools", "max_tokens", "reasoning_effort",
                   "stream", "stream_options", "thinking"}
        if (not isinstance(value, dict) or set(value) - allowed
                or value.get("model") != self._model
                or not isinstance(value.get("messages"), list)):
            raise MeterError("Provider budget request does not match its fixed model/profile")
        if "max_tokens" in value and (type(value["max_tokens"]) is not int or value["max_tokens"] < 1):
            raise MeterError("Provider budget max_tokens must be a positive integer")
        tools = value.get("tools", [])
        if not isinstance(tools, list) or any(
            not isinstance(tool, dict) or tool.get("type") != "function"
            or set(tool) != {"type", "function"} or not isinstance(tool["function"], dict)
            for tool in tools
        ):
            raise MeterError("Provider budget permits only client function tools")
        allowed_message = {"role", "content", "reasoning_content", "tool_calls", "tool_call_id", "name"}
        for message in value["messages"]:
            if (not isinstance(message, dict) or set(message) - allowed_message
                    or message.get("role") not in {"system", "user", "assistant", "tool"}
                    or any(message.get(field) is not None and not isinstance(message[field], str)
                           for field in ("content", "reasoning_content", "tool_call_id", "name"))):
                raise MeterError("Provider budget permits only text Chat messages")
            calls = message.get("tool_calls", [])
            if not isinstance(calls, list) or any(
                not isinstance(call, dict) or call.get("type") != "function"
                or not isinstance(call.get("function"), dict)
                for call in calls
            ):
                raise MeterError("Provider budget permits only client function calls")

    def reserve(self, task: str, arm: str) -> int:
        key = (task, arm)
        with self._lock:
            state = self._arms[key]
            if (not state["opened"] or state["closed"]
                    or state["admitted"] >= self._per_arm_limit
                    or self._admitted >= self._total_limit):
                state["rejected"] += 1
                raise MeterError("Provider physical request quota exhausted or arm closed")
            self._admitted += 1
            token = self._admitted
            state["admitted"] += 1
            state["inFlight"] += 1
            self._pending[token] = key
            return token

    def finish(self, token: int, final_usage_observed: bool) -> None:
        with self._lock:
            key = self._pending.pop(token, None)
            if key is None:
                return
            state = self._arms[key]
            state["inFlight"] -= 1
            state["observedFinalUsage" if final_usage_observed else "unknown"] += 1

    def close_arm(self, task: str, arm: str) -> None:
        key = (task, arm)
        with self._lock:
            state = self._arms[key]
            state["closed"] = True
            for token in [token for token, owner in self._pending.items() if owner == key]:
                del self._pending[token]
                state["inFlight"] -= 1
                state["unknown"] += 1

    def snapshot(self) -> dict[str, Any]:
        with self._lock:
            rows = [{"taskId": task, "arm": arm, **state} for (task, arm), state in self._arms.items()]
            return {
                "schemaVersion": 1, "kind": "compileflow.provider-request-budget",
                "ownerId": self._owner, "policySha256": self._policy_sha256,
                "policy": copy.deepcopy(self._policy),
                "scope": "opener.open-admissions-in-this-evaluation-process",
                "admitted": self._admitted, "retainedRequests": self._admitted,
                "rejected": sum(row["rejected"] for row in rows),
                "inFlight": sum(row["inFlight"] for row in rows),
                "unknown": sum(row["unknown"] for row in rows),
                "observedFinalUsage": sum(row["observedFinalUsage"] for row in rows),
                "arms": rows, "refunds": 0, "restartResumeSupported": False,
                "feeBoundTrusted": False, "providerDebitVerified": False,
                "budgetComparability": "UNVERIFIED",
            }


class ProviderMeter:
    def __init__(
        self, upstream: str, pricing: Pricing | None = None, *,
        budget: ProviderRequestBudget | None = None,
        task: str | None = None, arm: str | None = None,
    ) -> None:
        self._upstream = _upstream_url(upstream)
        if (budget is None) != (task is None and arm is None) or (
            budget is not None and (task is None or arm is None)
        ):
            raise MeterError("Provider budget requires its exact task and arm")
        self._budget = budget
        self._task = task
        self._arm = arm
        self._pricing = pricing
        self._lock = threading.Lock()
        self._server: http.server.ThreadingHTTPServer | None = None
        self._thread: threading.Thread | None = None
        self._started_at: str | None = None
        self._finished_at: str | None = None
        self._requests = 0
        self._responses_with_usage = 0
        self._responses_with_final_usage = 0
        self._responses_without_usage = 0
        self._transport_failures = 0
        self._prompt_tokens = 0
        self._output_tokens = 0
        self._cache_hit_tokens = 0
        self._cache_miss_tokens = 0
        self._cache_split_reported = 0
        self._reasoning_tokens = 0
        self._reasoning_reported = 0
        self._first_cache_hit: int | None = None
        self._first_cache_miss: int | None = None
        self._header_latencies: list[int] = []
        self._first_byte_latencies: list[int] = []
        self._completion_latencies: list[int] = []
        self._request_body_bytes = 0
        self._request_shapes = 0
        self._request_shape_failures = 0
        self._message_count = 0
        self._tool_definition_count = 0
        self._system_message_bytes = 0
        self._user_message_bytes = 0
        self._assistant_message_bytes = 0
        self._tool_result_message_bytes = 0
        self._other_message_bytes = 0
        self._tool_definition_bytes = 0
        self._largest_message_bytes = 0

    @contextlib.contextmanager
    def serving(self) -> Iterator[str]:
        if self._server is not None:
            raise MeterError("Provider meter is already serving")
        if self._budget is not None:
            self._budget.bind(self._task, self._arm, self._upstream.geturl())
        owner = self

        class Handler(http.server.BaseHTTPRequestHandler):
            protocol_version = "HTTP/1.1"

            def do_POST(self) -> None:
                owner._handle(self)

            def do_GET(self) -> None:
                self.send_error(405)

            def log_message(self, format: str, *args: object) -> None:
                return

        server = http.server.ThreadingHTTPServer(("127.0.0.1", 0), Handler)
        server.daemon_threads = True
        thread = threading.Thread(target=server.serve_forever, name="compileflow-provider-meter", daemon=True)
        self._server = server
        self._thread = thread
        self._started_at = _utc_now()
        thread.start()
        try:
            yield f"http://127.0.0.1:{server.server_port}"
        finally:
            if self._budget is not None:
                self._budget.close_arm(self._task, self._arm)
            server.shutdown()
            server.server_close()
            thread.join(timeout=5)
            self._finished_at = _utc_now()
            self._server = None
            self._thread = None

    def snapshot(self) -> dict[str, Any]:
        with self._lock:
            requests_settled = (
                self._responses_with_usage
                + self._responses_without_usage
                + self._transport_failures
                == self._requests
            )
            usage_complete = (
                self._requests > 0
                and self._responses_with_final_usage == self._requests
                and requests_settled
            )
            cache_complete = usage_complete and (
                self._cache_split_reported == self._responses_with_usage
            )
            reasoning_complete = usage_complete and (
                self._reasoning_reported == self._responses_with_usage
            )
            cost_reported = cache_complete and self._pricing is not None
            cost = None
            if cost_reported:
                cost = (
                    Decimal(self._cache_miss_tokens) * self._pricing.uncached_input_per_million
                    + Decimal(self._cache_hit_tokens) * self._pricing.cache_hit_per_million
                    + Decimal(self._output_tokens) * self._pricing.output_per_million
                ) / Decimal(1_000_000)
            return {
                "schemaVersion": 4,
                "kind": "compileflow.provider-boundary-meter",
                "upstreamOrigin": f"{self._upstream.scheme}://{self._upstream.netloc}",
                "startedAt": self._started_at,
                "finishedAt": self._finished_at,
                "requests": self._requests,
                "responsesWithUsage": self._responses_with_usage,
                "responsesWithFinalUsage": self._responses_with_final_usage,
                "usageComplete": usage_complete,
                "responsesWithoutUsage": self._responses_without_usage,
                "transportFailures": self._transport_failures,
                "requestsSettled": requests_settled,
                "promptTokens": self._prompt_tokens,
                "outputTokens": self._output_tokens,
                "cacheHitTokens": self._cache_hit_tokens,
                "cacheMissTokens": self._cache_miss_tokens,
                "cacheSplitReported": cache_complete,
                "reasoningTokens": self._reasoning_tokens,
                "reasoningTokensReported": reasoning_complete,
                "firstRequestCacheHitTokens": self._first_cache_hit,
                "firstRequestCacheMissTokens": self._first_cache_miss,
                "requestBodyBytes": self._request_body_bytes,
                "requestShape": {
                    "measurement": "normalized-json-item-bytes",
                    "tokenEstimate": False,
                    "analyzedRequests": self._request_shapes,
                    "unanalyzedRequests": self._request_shape_failures,
                    "messages": self._message_count,
                    "toolDefinitions": self._tool_definition_count,
                    "systemMessageBytes": self._system_message_bytes,
                    "userMessageBytes": self._user_message_bytes,
                    "assistantMessageBytes": self._assistant_message_bytes,
                    "toolResultMessageBytes": self._tool_result_message_bytes,
                    "otherMessageBytes": self._other_message_bytes,
                    "toolDefinitionBytes": self._tool_definition_bytes,
                    "largestMessageBytes": self._largest_message_bytes,
                },
                "latencyMs": {
                    "upstreamHeadersP95": _percentile(self._header_latencies, 0.95),
                    "firstByteP95": _percentile(self._first_byte_latencies, 0.95),
                    "completeP95": _percentile(self._completion_latencies, 0.95),
                },
                "transport": {
                    "implementation": "python-stdlib-urllib",
                    "upstreamHttpVersion": "http/1.1",
                    "connectionReuse": False,
                    "absoluteLatencyAdmissible": False,
                    "latencyPurpose": "meter-path-diagnostics-only",
                },
                "physicalBudget": None if self._budget is None else {
                    "taskId": self._task, "arm": self._arm, **self._budget.snapshot(),
                },
                "cost": {
                    "reported": cost_reported,
                    "calculatedFromUsage": cost_reported,
                    "providerDebitVerified": False,
                    "feeBoundTrusted": False,
                    "priceSource": None if self._pricing is None else self._pricing.source,
                    "value": None if cost is None else format(cost, "f"),
                    "currency": None if self._pricing is None else self._pricing.currency,
                    "pricesPerMillion": None if self._pricing is None else {
                        "uncachedInput": format(self._pricing.uncached_input_per_million, "f"),
                        "cacheHit": format(self._pricing.cache_hit_per_million, "f"),
                        "output": format(self._pricing.output_per_million, "f"),
                    },
                    "source": None if self._pricing is None else self._pricing.source,
                    "schedule": None if self._pricing is None else self._pricing.schedule,
                },
                "contentRetained": False,
            }

    def write_snapshot(self, path: Path) -> None:
        with path.open("x", encoding="utf-8") as output:
            output.write(json.dumps(
                self.snapshot(),
                ensure_ascii=False,
                sort_keys=True,
                separators=(",", ":"),
            ) + "\n")

    def _handle(self, handler: http.server.BaseHTTPRequestHandler) -> None:
        started = time.monotonic()
        raw_length = handler.headers.get("Content-Length")
        try:
            length = int(raw_length or "")
        except ValueError:
            handler.send_error(411)
            return
        if length < 1 or length > MAX_REQUEST_BYTES:
            handler.send_error(413)
            return
        body = handler.rfile.read(length)
        if len(body) != length:
            handler.send_error(400)
            return
        if self._budget is not None:
            try:
                self._budget.validate_request(handler.path, body)
            except MeterError:
                handler.send_error(400, explain="Request outside fixed Provider budget profile")
                return
        body = request_with_usage(body)
        shape = request_shape(body)
        path = urllib.parse.urlsplit(handler.path)
        if path.scheme or path.netloc or path.fragment:
            handler.send_error(400)
            return
        upstream_path = self._upstream.path.rstrip("/") + "/" + path.path.lstrip("/")
        target = urllib.parse.urlunsplit((
            self._upstream.scheme,
            self._upstream.netloc,
            upstream_path,
            path.query,
            "",
        ))
        headers = {
            key: value for key, value in handler.headers.items()
            if key.lower() not in HOP_BY_HOP_HEADERS
            and key.lower() not in METER_CONTROLLED_REQUEST_HEADERS
        }
        headers["Accept-Encoding"] = "identity"
        request = urllib.request.Request(target, data=body, headers=headers, method="POST")
        opener = urllib.request.build_opener(
            _NoRedirect(),
            urllib.request.HTTPSHandler(context=ssl.create_default_context()),
        )
        reservation = None
        if self._budget is not None:
            try:
                reservation = self._budget.reserve(self._task, self._arm)
            except MeterError:
                handler.send_error(429, explain="Provider physical request quota unavailable")
                return
        try:
            self._forward(handler, request, opener, body, shape, started, reservation)
        finally:
            if reservation is not None:
                # Idempotent: every unconfirmed path retains its request reservation.
                self._budget.finish(reservation, False)

    def _forward(
        self, handler: http.server.BaseHTTPRequestHandler, request: urllib.request.Request,
        opener: Any, body: bytes, shape: RequestShape | None, started: float,
        reservation: int | None,
    ) -> None:
        with self._lock:
            self._requests += 1
            request_index = self._requests
            self._request_body_bytes += len(body)
            if shape is None:
                self._request_shape_failures += 1
            else:
                self._request_shapes += 1
                self._message_count += shape.messages
                self._tool_definition_count += shape.tool_definitions
                self._system_message_bytes += shape.system_message_bytes
                self._user_message_bytes += shape.user_message_bytes
                self._assistant_message_bytes += shape.assistant_message_bytes
                self._tool_result_message_bytes += shape.tool_result_message_bytes
                self._other_message_bytes += shape.other_message_bytes
                self._tool_definition_bytes += shape.tool_definition_bytes
                self._largest_message_bytes = max(self._largest_message_bytes, shape.largest_message_bytes)
        try:
            response = opener.open(request, timeout=600)
        except urllib.error.HTTPError as error:
            response = error
        except (OSError, urllib.error.URLError) as error:
            with self._lock:
                self._transport_failures += 1
            handler.send_error(502, explain=type(error).__name__)
            return
        if self._budget is not None and 300 <= response.status < 400:
            # _NoRedirect protects this opener; do not let a downstream fetch
            # follow Location/Refresh outside the original meter owner either.
            response.close()
            with self._lock:
                self._transport_failures += 1
            handler.send_error(502, explain="Provider redirect outside fixed budget endpoint")
            return
        sample: UsageSample | None = None
        first_byte_ms: int | None = None
        final_response = False
        try:
            header_ms = int((time.monotonic() - started) * 1000)
            content_type = response.headers.get("Content-Type", "")
            response_headers = [
                (key, value) for key, value in response.headers.items()
                if key.lower() not in HOP_BY_HOP_HEADERS
            ]
            handler.send_response(response.status)
            for key, value in response_headers:
                handler.send_header(key, value)
            handler.send_header("Connection", "close")
            handler.end_headers()
            if "text/event-stream" in content_type.lower():
                total = 0
                usage_at_tail = False
                done_seen = False
                while True:
                    line = response.readline(MAX_SSE_LINE_BYTES + 1)
                    if len(line) > MAX_SSE_LINE_BYTES:
                        raise MeterError("Provider SSE line exceeded the meter limit")
                    if not line:
                        break
                    total += len(line)
                    if total > MAX_RESPONSE_BYTES:
                        raise MeterError("Provider stream exceeded the meter limit")
                    if first_byte_ms is None:
                        first_byte_ms = int((time.monotonic() - started) * 1000)
                    handler.wfile.write(line)
                    handler.wfile.flush()
                    stripped = line.strip()
                    if stripped.startswith(b"data:"):
                        data = stripped[5:].strip()
                        if done_seen:
                            final_response = False
                        elif data == b"[DONE]":
                            done_seen = True
                            final_response = usage_at_tail
                        else:
                            # A cumulative sample is only a floor until it directly
                            # precedes DONE. Never revive it after output or invalid usage.
                            observed = usage_sample(data)
                            usage_at_tail = observed is not None
                            if observed is not None:
                                sample = observed
            else:
                payload = response.read(MAX_RESPONSE_BYTES + 1)
                if len(payload) > MAX_RESPONSE_BYTES:
                    raise MeterError("Provider response exceeded the meter limit")
                if payload:
                    first_byte_ms = int((time.monotonic() - started) * 1000)
                handler.wfile.write(payload)
                sample = usage_sample(payload)
                expected_length = response.headers.get("Content-Length")
                final_response = expected_length is None or expected_length == str(len(payload))
        except (OSError, http.client.HTTPException, MeterError):
            # An interrupted observation cannot establish final cumulative usage.
            with self._lock:
                self._transport_failures += 1
            return
        finally:
            response.close()
        complete_ms = int((time.monotonic() - started) * 1000)
        final_usage_observed = final_response and 200 <= response.status < 300 and sample is not None
        self._commit(sample, request_index, header_ms, first_byte_ms, complete_ms, final_usage_observed)
        if reservation is not None:
            self._budget.finish(reservation, final_usage_observed)

    def _commit(
        self,
        sample: UsageSample | None,
        request_index: int,
        header_ms: int,
        first_byte_ms: int | None,
        complete_ms: int,
        final_usage_observed: bool,
    ) -> None:
        with self._lock:
            self._header_latencies.append(header_ms)
            if first_byte_ms is not None:
                self._first_byte_latencies.append(first_byte_ms)
            self._completion_latencies.append(complete_ms)
            if sample is None:
                self._responses_without_usage += 1
                return
            self._responses_with_usage += 1
            if final_usage_observed:
                self._responses_with_final_usage += 1
            self._prompt_tokens += sample.prompt_tokens
            self._output_tokens += sample.output_tokens
            if sample.cache_hit_tokens is not None:
                self._cache_split_reported += 1
                self._cache_hit_tokens += sample.cache_hit_tokens
                self._cache_miss_tokens += sample.cache_miss_tokens or 0
                if request_index == 1:
                    self._first_cache_hit = sample.cache_hit_tokens
                    self._first_cache_miss = sample.cache_miss_tokens
            if sample.reasoning_tokens is not None:
                self._reasoning_reported += 1
                self._reasoning_tokens += sample.reasoning_tokens


def _percentile(values: list[int], ratio: float) -> int | None:
    if not values:
        return None
    ordered = sorted(values)
    return ordered[max(0, math.ceil(len(ordered) * ratio) - 1)]


def _utc_now() -> str:
    return dt.datetime.now(dt.timezone.utc).isoformat().replace("+00:00", "Z")
