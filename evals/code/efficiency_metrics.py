"""Provider-neutral, completeness-gated efficiency derivation."""

from __future__ import annotations

import decimal

DECIMAL_DERIVATION_PRECISION = 2_048


def efficiency_metrics(*, runs: int, solved: int, input_tokens: int, cached_tokens: int,
                       output_tokens: int, cost: decimal.Decimal, tool_calls: int,
                       model_calls: int, wall_clock_ms: int | decimal.Decimal,
                       input_reported_runs: int, cached_reported_runs: int,
                       output_reported_runs: int, cost_reported_runs: int,
                       model_calls_reported_runs: int | None = None) -> dict[str, str | None]:
    """Derives comparable ratios without turning missing evidence into zero."""
    if runs < 1 or solved < 0 or solved > runs:
        raise ValueError("efficiency run/solution counts are invalid")
    counts = (input_tokens, cached_tokens, output_tokens, tool_calls, model_calls)
    if model_calls_reported_runs is None:
        model_calls_reported_runs = runs
    reported = (input_reported_runs, cached_reported_runs, output_reported_runs, cost_reported_runs,
                model_calls_reported_runs)
    if any(type(value) is not int or value < 0 for value in counts):
        raise ValueError("efficiency counters must be non-negative integers")
    if any(type(value) is not int or value < 0 or value > runs for value in reported):
        raise ValueError("efficiency reported-run counts are invalid")
    if cached_tokens > input_tokens:
        raise ValueError("cached input cannot exceed total input")
    if not cost.is_finite() or cost < 0:
        raise ValueError("efficiency cost must be finite and non-negative")
    wall_clock = decimal.Decimal(wall_clock_ms)
    if not wall_clock.is_finite() or wall_clock < 0:
        raise ValueError("efficiency wall clock must be finite and non-negative")
    return {
        "cacheHitRatePercent": derived_ratio(cached_tokens * 100, input_tokens)
        if input_reported_runs == runs and cached_reported_runs == runs and input_tokens > 0 else None,
        "inputTokensPerSolved": derived_ratio(input_tokens, solved)
        if input_reported_runs == runs else None,
        "outputTokensPerSolved": derived_ratio(output_tokens, solved)
        if output_reported_runs == runs else None,
        "totalTokensPerSolved": derived_ratio(input_tokens + output_tokens, solved)
        if input_reported_runs == runs and output_reported_runs == runs else None,
        "costPerSolved": derived_ratio(cost, solved) if cost_reported_runs == runs else None,
        "toolCallsPerSolved": derived_ratio(tool_calls, solved),
        "modelCallsPerSolved": derived_ratio(model_calls, solved)
        if model_calls_reported_runs == runs else None,
        # Failed attempts consume real user time. Dividing the complete suite wall
        # clock by verified solves prevents a fast failure from looking efficient.
        "wallClockMsPerSolved": derived_ratio(wall_clock, solved),
        "solvedPerHour": derived_ratio(solved * 3_600_000, wall_clock),
    }


def derived_ratio(numerator: int | decimal.Decimal,
                  denominator: int | decimal.Decimal) -> str | None:
    if denominator <= 0:
        return None
    with decimal.localcontext() as context:
        context.prec = DECIMAL_DERIVATION_PRECISION
        value = decimal.Decimal(numerator) / decimal.Decimal(denominator)
        rounded = value.quantize(decimal.Decimal("0.000001"))
        return decimal_text(rounded)


def decimal_difference(baseline: str | None, candidate: str | None) -> str | None:
    if baseline is None or candidate is None:
        return None
    with decimal.localcontext() as context:
        context.prec = DECIMAL_DERIVATION_PRECISION
        return decimal_text(decimal.Decimal(candidate) - decimal.Decimal(baseline))


def decimal_sum(values: list[decimal.Decimal]) -> decimal.Decimal:
    with decimal.localcontext() as context:
        context.prec = DECIMAL_DERIVATION_PRECISION
        return sum(values, start=decimal.Decimal(0))


def decimal_text(value: decimal.Decimal) -> str:
    encoded = format(value, "f")
    if "." in encoded:
        encoded = encoded.rstrip("0").rstrip(".")
    return "0" if encoded in {"", "-0"} else encoded
