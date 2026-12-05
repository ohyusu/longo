"""Read one new Orders admission failure without resuming, approving, or replaying work.

Used only by the external package consumer. The native journal is the evidence source;
this module neither invokes an engine nor derives execution authority from diagnostics.
"""
from __future__ import annotations

import hashlib
import json
import re
import time
import uuid
from pathlib import Path
from urllib.parse import urlparse

SCHEMA = "cf.effect-failure/1"
MAX_PAYLOAD = 16 * 1024
MAX_JOURNAL_ROWS = 64
FIELDS = {"schema", "effectId", "attemptRef", "operation", "summary"}


def require(condition: bool, code: str) -> None:
    if not condition:
        raise RuntimeError(code)


def exact_uuid(value: str) -> str:
    require(isinstance(value, str), "DIAGNOSTIC_ID_REQUIRED")
    try:
        parsed = str(uuid.UUID(value))
    except (ValueError, AttributeError):
        raise RuntimeError("DIAGNOSTIC_ID_INVALID") from None
    require(parsed == value, "DIAGNOSTIC_ID_NONCANONICAL")
    return parsed


def _closed_object(pairs):
    result = {}
    for key, value in pairs:
        require(key not in result, "DIAGNOSTIC_DUPLICATE_FIELD")
        result[key] = value
    return result


def _invalid_constant(_):
    raise RuntimeError("DIAGNOSTIC_NON_JSON_NUMBER")


def read_failure(envelope_hex: str) -> dict:
    """Decode the exact bounded CFD/1 envelope; never print parser input on failure."""
    # The producer bounds the complete CFD header plus JSON envelope to 16 KiB.
    require(isinstance(envelope_hex, str) and len(envelope_hex) <= 2 * MAX_PAYLOAD
            and re.fullmatch(r"(?:[0-9a-f]{2})+", envelope_hex) is not None,
            "DIAGNOSTIC_ENVELOPE_INVALID")
    original = bytes.fromhex(envelope_hex)
    require(original.startswith(b"CFD\x01"), "DIAGNOSTIC_ENVELOPE_VERSION")
    try:
        value = json.loads(original[4:].decode("utf-8", errors="strict"),
                           object_pairs_hook=_closed_object, parse_constant=_invalid_constant)
    except (ValueError, UnicodeError, RecursionError):
        raise RuntimeError("DIAGNOSTIC_JSON_INVALID") from None
    require(isinstance(value, dict) and set(value) == FIELDS
            and all(isinstance(item, str) for item in value.values()), "DIAGNOSTIC_SHAPE_INVALID")
    require(value["schema"] == SCHEMA, "DIAGNOSTIC_SCHEMA_UNSUPPORTED")
    exact_uuid(value["effectId"])
    require(re.fullmatch(r"sha256:[0-9a-f]{64}", value["attemptRef"]) is not None,
            "DIAGNOSTIC_ATTEMPT_REFERENCE_INVALID")
    require(value["operation"] in {"DISPATCH", "RECONCILE"}, "DIAGNOSTIC_OPERATION_INVALID")
    summary = value["summary"]
    require(len(summary) <= 4096 and not any(0xD800 <= ord(c) <= 0xDFFF for c in summary),
            "DIAGNOSTIC_SUMMARY_INVALID")
    return {**value, "envelopeSha256": hashlib.sha256(original).hexdigest(),
            "envelopeBytes": len(original)}


def first_admission_outcome(snapshot: dict, original_run: str) -> dict | None:
    """Select the earliest original DISPATCH fact, not a later reconciliation failure."""
    original_run = exact_uuid(original_run)
    run = snapshot.get("runId")
    if run is None:
        return None
    exact_uuid(run)
    require(run != original_run, "DIAGNOSTIC_MUST_NOT_RESUME_HISTORICAL_RUN")
    effects, journal = snapshot.get("effects"), snapshot.get("journal")
    require(isinstance(effects, list) and isinstance(journal, list)
            and len(effects) <= MAX_JOURNAL_ROWS and len(journal) <= MAX_JOURNAL_ROWS,
            "DIAGNOSTIC_SOURCE_BOUND")
    require(all(isinstance(item, dict) for item in effects), "DIAGNOSTIC_SOURCE_SHAPE_INVALID")
    admissions = [item for item in effects if item.get("elementId") == "admission"]
    if len(admissions) < 2:
        return None
    # This controlled Orders trajectory contains exactly one READ and one approval
    # admission. Extra or ambiguous native occurrences invalidate this diagnosis;
    # selecting the second sorted row would hide an unexpected additional action.
    require(len(admissions) == 2 and all(
        type(item.get("occurrenceSequence")) is int and item["occurrenceSequence"] > 0
        and isinstance(item.get("effectId"), str) for item in admissions)
        and len({item["occurrenceSequence"] for item in admissions}) == 2
        and len({item["effectId"] for item in admissions}) == 2,
        "DIAGNOSTIC_ADMISSION_FACTS_INVALID")
    admissions.sort(key=lambda item: item["occurrenceSequence"])
    exact_uuid(admissions[0]["effectId"])
    second = admissions[1]
    exact_uuid(second["effectId"])
    common = {"comparisonToOriginalRunId": original_run, "diagnosticRunId": run,
              "diagnosticEffectId": second["effectId"],
              "historicalExceptionRecovered": False,
              "comparison": "RELATED_SCENARIO_ON_EXPLICIT_NEW_RUNTIME"}
    selected = None
    previous_sequence = -1
    for row in journal:
        sequence = row.get("sequence")
        require(type(sequence) is int and sequence > previous_sequence, "DIAGNOSTIC_JOURNAL_ORDER")
        previous_sequence = sequence
        require(row.get("runId") == run, "DIAGNOSTIC_JOURNAL_RUN_MISMATCH")
        if row.get("envelopeHex") is None:
            continue  # Old NULL facts remain absent; they do not acquire invented diagnostics.
        fact = read_failure(row["envelopeHex"])
        if selected is None and fact["effectId"] == second["effectId"] and fact["operation"] == "DISPATCH":
            selected = {**common, "outcome": "ADMISSION_DISPATCH_FAILURE_CAPTURED",
                    "journalSequence": sequence, "occurredAt": row.get("occurredAt"),
                    "diagnostic": fact, "rawEnvelopeHex": row["envelopeHex"]}
    if selected is not None:
        return selected
    if second.get("unknownSince") is not None:
        return {**common, "outcome": "ADMISSION_UNKNOWN_WITHOUT_DISPATCH_DIAGNOSTIC"}
    # An arbitrary native Wait cannot prove the second admission produced an
    # approval. Require an exact Inbox-to-native-Wait reference from one source cut.
    active_waits, approval_waits = snapshot.get("activeWaits"), snapshot.get("approvalWaits")
    require(type(active_waits) is int and type(approval_waits) is int
            and 0 <= approval_waits <= active_waits and approval_waits <= 1,
            "DIAGNOSTIC_APPROVAL_WAIT_COUNTS_INVALID")
    if approval_waits == 1:
        # A joined Wait is not proof that this specific second admission has committed.
        require(second.get("status") == "COMPLETED", "DIAGNOSTIC_APPROVAL_EFFECT_NOT_COMPLETED")
        require(snapshot.get("toolReceipts") == 1, "DIAGNOSTIC_REQUIRES_ONE_REAL_READ")
        return {**common, "outcome": "ADMISSION_SUCCEEDED_ON_NEW_RUNTIME"}
    return None


def require_fresh_databases(psql, binary, environment) -> dict:
    """Read catalog facts before the installer; never migrate an existing diagnostic/old Run database."""
    identities = {}
    # An empty relation catalog is not an empty database: user functions, types,
    # extensions or non-default schemas can remain with no pg_class relation.
    # Even this read-only inventory cannot attest creation provenance/ownership.
    sql = """WITH user_namespaces AS (
      SELECT oid,nspname FROM pg_catalog.pg_namespace
      WHERE nspname NOT IN ('pg_catalog','information_schema')
        AND nspname NOT LIKE 'pg_toast%' AND nspname NOT LIKE 'pg_temp_%'
    ), user_objects AS (
      SELECT c.oid FROM pg_catalog.pg_class c JOIN user_namespaces n ON n.oid=c.relnamespace
      UNION ALL SELECT p.oid FROM pg_catalog.pg_proc p JOIN user_namespaces n ON n.oid=p.pronamespace
      UNION ALL SELECT t.oid FROM pg_catalog.pg_type t JOIN user_namespaces n ON n.oid=t.typnamespace
      UNION ALL SELECT n.oid FROM user_namespaces n WHERE n.nspname <> 'public'
      UNION ALL SELECT e.oid FROM pg_catalog.pg_extension e WHERE e.extname <> 'plpgsql'
    ) SELECT json_build_object('database',pg_catalog.current_database(),
      'ordinaryObjects',(SELECT count(*) FROM user_objects))"""
    expected = {}
    for target, prefix in [(False, "LONGO_PACKAGE"), (True, "LONGO_PACKAGE_TARGET")]:
        url = environment.get(prefix + "_TEST_URL", "")
        require(url.startswith("jdbc:postgresql://"), "DIAGNOSTIC_DATABASE_URL_REQUIRED")
        address = urlparse(url[5:])
        require(address.hostname in {"127.0.0.1", "localhost"} and not address.query
                and not address.username and re.fullmatch(r"/[A-Za-z0-9_]+", address.path) is not None,
                "DIAGNOSTIC_DATABASE_IDENTITY_INVALID")
        expected["target" if target else "source"] = (address.hostname, address.port or 5432, address.path[1:])
    require(expected["source"][1:] != expected["target"][1:], "DIAGNOSTIC_DATABASES_MUST_BE_DISTINCT")
    for target, name in [(False, "source"), (True, "target")]:
        observed = psql(binary, environment, target, sql)
        require(isinstance(observed, dict) and set(observed) == {"database", "ordinaryObjects"}
                and observed["database"] == expected[name][2]
                and type(observed["ordinaryObjects"]) is int and observed["ordinaryObjects"] == 0,
                "DIAGNOSTIC_REQUIRES_EMPTY_DATABASES_BEFORE_INSTALL")
        identities[name] = observed
    return identities


def capture_admission(psql, binary, environment, execution_scope: str, turn_id: str,
                      original_run: str, evidence: Path, timeout_seconds: float = 150) -> dict:
    """Read a fresh isolated source domain until its first useful outcome; no mutation."""
    exact_uuid(original_run)
    exact_uuid(turn_id)
    require(re.fullmatch(r"orders-diagnostic-[0-9a-f]{12}", execution_scope) is not None,
            "DISTINCT_DIAGNOSTIC_SCOPE_REQUIRED")
    require(0 < timeout_seconds <= 150, "DIAGNOSTIC_OBSERVATION_WINDOW_INVALID")
    # Both interpolated values above use closed alphabets; no credential or caller SQL is accepted.
    sql = f"""WITH chosen AS (
      SELECT run_id FROM public.cfa_durable_submission
      WHERE scope_id='{execution_scope}' AND turn_id='{turn_id}'
    ), effects AS (
      SELECT effect_id,element_id,occurrence_sequence,status,running_operation,
             dispatch_attempts,reconcile_attempts,unknown_since
      FROM public.cf_durable_effect WHERE run_id=(SELECT run_id FROM chosen)
      ORDER BY occurrence_sequence LIMIT {MAX_JOURNAL_ROWS + 1}
    ), facts AS (
      SELECT run_id,sequence,occurred_at,fact_envelope FROM public.cf_durable_journal
      WHERE run_id=(SELECT run_id FROM chosen) AND fact_type='EFFECT_OUTCOME_UNKNOWN'
      ORDER BY sequence LIMIT {MAX_JOURNAL_ROWS + 1}
    ) SELECT json_build_object(
      'runId',(SELECT run_id FROM chosen),
      'effects',COALESCE((SELECT json_agg(json_build_object(
        'effectId',effect_id,'elementId',element_id,'occurrenceSequence',occurrence_sequence,
        'status',status,'operation',running_operation,'dispatchAttempts',dispatch_attempts,
        'reconcileAttempts',reconcile_attempts,'unknownSince',unknown_since)
        ORDER BY occurrence_sequence) FROM effects),'[]'::json),
      'journal',COALESCE((SELECT json_agg(json_build_object(
        'runId',run_id,'sequence',sequence,'occurredAt',occurred_at,
        'envelopeHex',encode(fact_envelope,'hex')) ORDER BY sequence) FROM facts),'[]'::json),
      'activeWaits',(SELECT count(*) FROM public.cf_durable_wait
        WHERE run_id=(SELECT run_id FROM chosen) AND status='ACTIVE'),
      'approvalWaits',(SELECT count(*) FROM public.cfa_durable_inbox i
        JOIN public.cf_durable_wait w ON w.wait_id=i.source_wait_id AND w.run_id=i.binding_run_id
          AND i.source_occurrence_sequence=w.occurrence_sequence
          AND i.source_element_id=w.element_id
        WHERE i.scope_id='{execution_scope}' AND i.turn_id='{turn_id}'
          AND i.binding_run_id=(SELECT run_id FROM chosen)
          AND i.interaction_kind='TOOL_APPROVAL' AND i.interaction_state='OPEN'
          AND i.source_element_id='toolApproval' AND i.prepared_call_ref IS NOT NULL
          AND i.prepared_call_view_ref IS NOT NULL AND w.element_id='toolApproval'
          AND w.kind='EXTERNAL' AND w.status='ACTIVE'),
      'toolReceipts',(SELECT count(*) FROM public.cfa_durable_receipt
        WHERE run_id=(SELECT run_id::text FROM chosen) AND operation='tool'))"""
    deadline = time.monotonic() + timeout_seconds
    while True:
        snapshot = psql(binary, environment, False, sql)
        outcome = first_admission_outcome(snapshot, original_run)
        if outcome is not None or time.monotonic() >= deadline:
            (evidence / "admission-native-snapshot.json").write_text(
                json.dumps(snapshot, ensure_ascii=True, sort_keys=True, indent=2) + "\n", encoding="utf-8")
            require(outcome is not None, "DIAGNOSTIC_ADMISSION_OUTCOME_NOT_OBSERVED")
            (evidence / "admission-diagnosis.json").write_text(
                json.dumps(outcome, ensure_ascii=True, sort_keys=True, indent=2) + "\n", encoding="utf-8")
            return outcome
        time.sleep(1)
