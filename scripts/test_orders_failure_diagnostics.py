"""Closed diagnostic interpretation tests; these do not claim real Orders execution."""
import copy
import json
import unittest
import subprocess
import sys
import tempfile
from pathlib import Path
from orders_failure_diagnostics import (capture_admission, first_admission_outcome,
                                        read_failure, require_fresh_databases)
from verify_managed_orders_package import require_diagnostic_source, require_diagnostic_target_unchanged


OLD = "c6d832fa-5135-4d87-8e93-c3750d2cc281"
NEW = "11111111-1111-4111-8111-111111111111"
FIRST = "22222222-2222-4222-8222-222222222222"
SECOND = "33333333-3333-4333-8333-333333333333"


def envelope(effect=SECOND, operation="DISPATCH", summary="java.lang.IllegalStateException at example.Adapter.prepare:120"):
    return (b"CFD\x01" + json.dumps({"schema": "cf.effect-failure/1", "effectId": effect,
        "attemptRef": "sha256:" + "a" * 64, "operation": operation,
        "summary": summary}, separators=(",", ":")).encode()).hex()


def snapshot():
    return {"runId": NEW, "effects": [
        {"effectId": FIRST, "elementId": "admission", "occurrenceSequence": 3, "unknownSince": None},
        {"effectId": SECOND, "elementId": "admission", "occurrenceSequence": 6, "unknownSince": "2026-10-26T00:00:00Z"}],
        "journal": [{"runId": NEW, "sequence": 9, "occurredAt": "2026-10-26T00:00:00Z", "envelopeHex": envelope()}],
        "activeWaits": 0, "approvalWaits": 0, "toolReceipts": 1}


class OrdersFailureDiagnosticTest(unittest.TestCase):
    def test_original_fact_and_raw_digest_are_preserved(self):
        source = snapshot(); before = copy.deepcopy(source)
        result = first_admission_outcome(source, OLD)
        self.assertEqual(result["outcome"], "ADMISSION_DISPATCH_FAILURE_CAPTURED")
        self.assertEqual(result["diagnosticRunId"], NEW)
        self.assertEqual(result["rawEnvelopeHex"], source["journal"][0]["envelopeHex"])
        self.assertFalse(result["historicalExceptionRecovered"])
        self.assertEqual(source, before)

    def test_later_reconciliation_does_not_replace_original_dispatch(self):
        source = snapshot()
        source["journal"].append({"runId": NEW, "sequence": 12, "envelopeHex": envelope(operation="RECONCILE", summary="Later")})
        self.assertEqual(first_admission_outcome(source, OLD)["journalSequence"], 9)

    def test_old_null_diagnostic_is_not_invented(self):
        source = snapshot(); source["journal"][0]["envelopeHex"] = None
        self.assertEqual(first_admission_outcome(source, OLD)["outcome"], "ADMISSION_UNKNOWN_WITHOUT_DISPATCH_DIAGNOSTIC")

    def test_new_wait_is_not_historical_recovery_or_business_success(self):
        source = snapshot(); source["journal"] = []
        source["effects"][1]["unknownSince"] = None; source["effects"][1]["status"] = "COMPLETED"; source["activeWaits"] = 1
        source["approvalWaits"] = 1
        result = first_admission_outcome(source, OLD)
        self.assertEqual(result["outcome"], "ADMISSION_SUCCEEDED_ON_NEW_RUNTIME")
        self.assertFalse(result["historicalExceptionRecovered"])
        source["toolReceipts"] = 0
        with self.assertRaisesRegex(RuntimeError, "ONE_REAL_READ"):
            first_admission_outcome(source, OLD)

    def test_unrelated_native_wait_is_not_approval_success(self):
        source = snapshot(); source["journal"] = []
        source["effects"][1]["unknownSince"] = None
        source["effects"][1]["status"] = "COMPLETED"
        source["activeWaits"] = 1
        # Native Wait without an original Inbox/PreparedCall is not this approval.
        self.assertIsNone(first_admission_outcome(source, OLD))
        source["toolReceipts"] = 1; source["approvalWaits"] = 1
        self.assertEqual(first_admission_outcome(source, OLD)["outcome"],
                         "ADMISSION_SUCCEEDED_ON_NEW_RUNTIME")

    def test_wait_projection_does_not_complete_an_inflight_second_admission(self):
        for status in ("PENDING", "RUNNING", "UNKNOWN", None):
            with self.subTest(effect_status=status):
                source = snapshot()
                source["journal"] = []
                source["effects"][1].update(unknownSince=None, status=status)
                source.update(activeWaits=1, approvalWaits=1, toolReceipts=1)
                with self.assertRaisesRegex(RuntimeError, "^DIAGNOSTIC_APPROVAL_EFFECT_NOT_COMPLETED$"):
                    first_admission_outcome(source, OLD)

    def test_contradictory_or_ambiguous_approval_wait_counts_fail_closed(self):
        for active, approved in ((0, 1), (1, 2), (1, -1), (True, 1), (1, True), (1, None)):
            with self.subTest(active=active, approved=approved):
                source = snapshot(); source["journal"] = []
                source["effects"][1]["unknownSince"] = None
                source.update(activeWaits=active, approvalWaits=approved)
                with self.assertRaisesRegex(RuntimeError, "^DIAGNOSTIC_APPROVAL_WAIT_COUNTS_INVALID$"):
                    first_admission_outcome(source, OLD)

    def test_capture_requires_original_inbox_and_native_wait_in_one_read_only_query(self):
        source = snapshot(); source["journal"] = []
        source["effects"][1]["unknownSince"] = None
        source["effects"][1]["status"] = "COMPLETED"
        source["activeWaits"] = 1; source["approvalWaits"] = 1
        queries = []
        def read(_binary, _environment, target, sql):
            self.assertFalse(target)
            queries.append(sql)
            for original_relation in ("i.source_wait_id", "w.wait_id", "i.binding_run_id",
                                      "w.run_id", "i.source_occurrence_sequence=w.occurrence_sequence",
                                      "i.source_element_id=w.element_id", "i.interaction_state='OPEN'",
                                      "i.interaction_kind='TOOL_APPROVAL'",
                                      "i.prepared_call_ref IS NOT NULL", "w.status='ACTIVE'"):
                self.assertIn(original_relation, sql)
            for forbidden in ("INSERT INTO", "UPDATE ", "DELETE FROM"):
                self.assertNotIn(forbidden, sql)
            return source
        with tempfile.TemporaryDirectory() as directory:
            result = capture_admission(read, "psql", {}, "orders-diagnostic-abc012abc012",
                                       "44444444-4444-4444-8444-444444444444", OLD,
                                       Path(directory), timeout_seconds=1)
            self.assertEqual(result["outcome"], "ADMISSION_SUCCEEDED_ON_NEW_RUNTIME")
            self.assertEqual(len(queries), 1)
            self.assertEqual(json.loads((Path(directory) / "admission-native-snapshot.json").read_text()), source)
            self.assertEqual(json.loads((Path(directory) / "admission-diagnosis.json").read_text()), result)

    def test_extra_duplicate_or_malformed_admission_occurrences_refuse_success(self):
        source = snapshot()
        source["journal"] = []
        source["effects"][1].update(unknownSince=None, status="COMPLETED")
        source.update(activeWaits=1, approvalWaits=1, toolReceipts=1)
        for name, mutation in (
                ("unexpected-third-admission", lambda s: s["effects"].append({
                    "effectId": "55555555-5555-4555-8555-555555555555", "elementId": "admission",
                    "occurrenceSequence": 9, "unknownSince": None})),
                ("same-occurrence", lambda s: s["effects"][1].update(occurrenceSequence=3)),
                ("same-effect-id", lambda s: s["effects"][1].update(effectId=FIRST)),
                ("boolean-occurrence", lambda s: s["effects"][1].update(occurrenceSequence=True))):
            with self.subTest(case=name):
                candidate = copy.deepcopy(source)
                mutation(candidate)
                with self.assertRaisesRegex(RuntimeError, "^DIAGNOSTIC_ADMISSION_FACTS_INVALID$"):
                    first_admission_outcome(candidate, OLD)

    def test_historical_run_and_cross_run_journal_rejected(self):
        for change in (lambda x: x.update(runId=OLD), lambda x: x["journal"][0].update(runId=OLD)):
            source = snapshot(); change(source)
            with self.assertRaises(RuntimeError): first_admission_outcome(source, OLD)

    def test_reordered_or_duplicate_native_sequence_rejected(self):
        source = snapshot(); source["journal"][0]["envelopeHex"] = envelope(operation="RECONCILE")
        source["journal"].append({"runId": NEW, "sequence": 8, "envelopeHex": envelope()})
        with self.assertRaisesRegex(RuntimeError, "JOURNAL_ORDER"):
            first_admission_outcome(source, OLD)

    def test_matching_dispatch_does_not_hide_invalid_later_journal_rows(self):
        for label, sequence, run_id, code in (
                ("reversed", 8, NEW, "DIAGNOSTIC_JOURNAL_ORDER"),
                ("duplicate", 9, NEW, "DIAGNOSTIC_JOURNAL_ORDER"),
                ("cross-run", 12, OLD, "DIAGNOSTIC_JOURNAL_RUN_MISMATCH")):
            with self.subTest(trailing_row=label):
                source = snapshot()  # Its first row is already a matching DISPATCH.
                source["journal"].append({"runId": run_id, "sequence": sequence,
                                          "envelopeHex": envelope(operation="RECONCILE")})
                with self.assertRaisesRegex(RuntimeError, "^" + code + "$"):
                    first_admission_outcome(source, OLD)

    def test_malformed_versions_utf8_shapes_bounds_and_duplicates_rejected(self):
        raw = bytes.fromhex(envelope())
        value = json.loads(raw[4:])
        cases = ["", "00", raw.hex().upper(), (b"CFD\x02" + raw[4:]).hex(),
                 (b"CFD\x01\xff").hex(), (b"CFD\x01" + b" " * 16385).hex(),
                 (b"CFD\x01" + raw[4:-1] + b',"schema":"cf.effect-failure/1"}').hex()]
        for key, replacement in [("operation", "RETRY"), ("attemptRef", "token"),
                                 ("effectId", "not-a-uuid"), ("summary", "x" * 4097),
                                 ("schema", "cf.effect-failure/2")]:
            changed = {**value, key: replacement}
            cases.append((b"CFD\x01" + json.dumps(changed).encode()).hex())
        cases.append((b"CFD\x01" + json.dumps({**value, "rawToken": "must-not-be-read"}).encode()).hex())
        for case in cases:
            with self.subTest(length=len(case)):
                with self.assertRaises(RuntimeError): read_failure(case)

    def test_complete_cfd_envelope_rejects_16k_plus_one_through_four_bytes(self):
        # The producer bounds the entire envelope (including CFD\x01), not only JSON.
        # Escaped BMP characters make this reachable while the decoded summary stays <4096.
        payload = {"schema": "cf.effect-failure/1", "effectId": SECOND,
                   "attemptRef": "sha256:" + "a" * 64, "operation": "DISPATCH",
                   "summary": ""}
        def encoded():
            return b"CFD\x01" + json.dumps(payload, separators=(",", ":")).encode()
        base_size = len(encoded())
        from orders_failure_diagnostics import MAX_PAYLOAD
        count = (MAX_PAYLOAD + 1 - base_size) // 6
        payload["summary"] = "中" * count
        delta = MAX_PAYLOAD + 1 - len(encoded())
        self.assertGreaterEqual(delta, 0)
        payload["summary"] += "x" * delta
        oversized_summary = payload["summary"]
        payload["summary"] = "中" * ((MAX_PAYLOAD - base_size) // 6)
        payload["summary"] += "x" * (MAX_PAYLOAD - len(encoded()))
        self.assertEqual(len(encoded()), MAX_PAYLOAD)
        self.assertEqual(read_failure(encoded().hex())["envelopeBytes"], MAX_PAYLOAD)
        payload["summary"] = oversized_summary
        for extra in range(4):
            raw = encoded()
            self.assertEqual(len(raw), MAX_PAYLOAD + 1 + extra)
            self.assertLessEqual(len(payload["summary"]), 4096)
            with self.subTest(whole_envelope_bytes=len(raw)):
                with self.assertRaisesRegex(RuntimeError, "^DIAGNOSTIC_ENVELOPE_INVALID$"):
                    read_failure(raw.hex())
            payload["summary"] += "x"

    def test_empty_source_and_target_catalogs_are_checked_before_installation(self):
        env = {"LONGO_PACKAGE_TEST_URL": "jdbc:postgresql://127.0.0.1:55000/new_source",
               "LONGO_PACKAGE_TARGET_TEST_URL": "jdbc:postgresql://127.0.0.1:55000/new_target"}
        calls = []
        def observe(binary, environment, target, sql):
            self.assertNotIn("INSERT", sql); self.assertNotIn("UPDATE", sql); self.assertNotIn("CREATE", sql)
            calls.append(target)
            return {"database": "new_target" if target else "new_source", "ordinaryObjects": 0}
        result = require_fresh_databases(observe, "psql", env)
        self.assertEqual(calls, [False, True])
        self.assertEqual(result["source"]["database"], "new_source")

    def test_fresh_database_catalog_includes_functions_types_extensions_and_schemas(self):
        environment = {"LONGO_PACKAGE_TEST_URL": "jdbc:postgresql://127.0.0.1:55000/fresh_source",
                       "LONGO_PACKAGE_TARGET_TEST_URL": "jdbc:postgresql://127.0.0.1:55000/fresh_target"}
        def inspect(_binary, _environment, target, sql):
            for catalog in ("pg_catalog.pg_class", "pg_catalog.pg_proc", "pg_catalog.pg_type",
                            "pg_catalog.pg_extension", "pg_catalog.pg_namespace"):
                self.assertIn(catalog, sql)
            self.assertIn("extname <> 'plpgsql'", sql)
            self.assertIn("nspname <> 'public'", sql)
            return {"database": "fresh_target" if target else "fresh_source", "ordinaryObjects": 0}
        require_fresh_databases(inspect, "psql", environment)

    def test_existing_objects_wrong_identity_and_same_database_are_refused(self):
        env = {"LONGO_PACKAGE_TEST_URL": "jdbc:postgresql://127.0.0.1:55000/new_source",
               "LONGO_PACKAGE_TARGET_TEST_URL": "jdbc:postgresql://127.0.0.1:55000/new_target"}
        for value in ({"database": "new_source", "ordinaryObjects": 1},
                      {"database": "old_orders", "ordinaryObjects": 0},
                      {"database": "new_source", "ordinaryObjects": False}):
            with self.subTest(value=value):
                with self.assertRaisesRegex(RuntimeError, "EMPTY_DATABASES"):
                    require_fresh_databases(lambda *args: value, "psql", env)
        env["LONGO_PACKAGE_TARGET_TEST_URL"] = env["LONGO_PACKAGE_TEST_URL"]
        with self.assertRaisesRegex(RuntimeError, "DISTINCT"):
            require_fresh_databases(lambda *args: self.fail("must reject before SQL"), "psql", env)

    def test_diagnostic_source_oracle_requires_exact_session_turn_run_and_original_commands(self):
        session = {"sessionId": "s1", "scope": "scope1"}
        turn = {"turnId": "t1"}
        diagnosis = {"diagnosticRunId": NEW, "outcome": "ADMISSION_DISPATCH_FAILURE_CAPTURED"}
        correct = {"sessions": [{"sessionId": "s1", "scope": "scope1"}],
                   "turns": [{"turnId": "t1", "runId": NEW}],
                   "commands": [{"kind": "CREATE_SESSION", "key": "orders-create"},
                                {"kind": "SUBMIT", "key": "orders-submit"}],
                   "interactions": [], "nativeToolReceipts": 1, "nativeApprovalReceipts": 0}
        require_diagnostic_source(correct, session, turn, diagnosis)
        changes = [
            lambda x: x.update(sessions=[]),
            lambda x: x["sessions"][0].update(sessionId="other"),
            lambda x: x["sessions"][0].update(scope="other"),
            lambda x: x.update(turns=[]),
            lambda x: x["turns"][0].update(runId=OLD),
            lambda x: x["commands"][1].update(kind="RESPOND"),
            lambda x: x.update(commands=[]),
            lambda x: x.update(nativeToolReceipts=0),
            lambda x: x.update(nativeApprovalReceipts=1),
            lambda x: x.update(interactions=[{"state": "OPEN"}]),
        ]
        for corrupt in changes:
            candidate = copy.deepcopy(correct)
            corrupt(candidate)
            with self.subTest(corrupt=corrupt):
                with self.assertRaisesRegex(RuntimeError, "^DIAGNOSIS_"):
                    require_diagnostic_source(candidate, session, turn, diagnosis)
        adopted = copy.deepcopy(correct)
        adopted["interactions"] = [{"runId": NEW, "state": "OPEN", "waitId": "w1",
                                    "preparedRef": "p1", "viewRef": "v1"}]
        require_diagnostic_source(adopted, session, turn,
                                  {**diagnosis, "outcome": "ADMISSION_SUCCEEDED_ON_NEW_RUNTIME"})
        adopted["interactions"][0]["runId"] = OLD
        with self.assertRaisesRegex(RuntimeError, "^DIAGNOSIS_ORIGINAL_APPROVAL_NOT_OBSERVED$"):
            require_diagnostic_source(adopted, session, turn,
                                      {**diagnosis, "outcome": "ADMISSION_SUCCEEDED_ON_NEW_RUNTIME"})

    def test_diagnostic_target_oracle_requires_unchanged_original_order_and_one_request(self):
        correct = {"orders": [{"orderId": "original-order", "balance": 500, "version": 7}],
                   "requests": 1, "refunds": 0, "receipts": None, "approvals": None}
        require_diagnostic_target_unchanged(correct)
        changes = [
            lambda x: x.update(orders=[]),
            lambda x: x["orders"][0].update(balance=400),
            lambda x: x["orders"][0].update(version=8),
            lambda x: x.update(requests=0),
            lambda x: x.update(requests=2),
            lambda x: x.update(refunds=1),
            lambda x: x.update(receipts=[{"receiptRef": "unexpected"}]),
            lambda x: x.update(approvals=[{"approvalRef": "unexpected"}]),
        ]
        for corrupt in changes:
            candidate = copy.deepcopy(correct)
            corrupt(candidate)
            with self.subTest(corrupt=corrupt):
                with self.assertRaisesRegex(RuntimeError, "^DIAGNOSIS_TARGET_BUSINESS_FACTS_CHANGED$"):
                    require_diagnostic_target_unchanged(candidate)

    def test_cli_cannot_combine_diagnosis_and_prepared_run_resume(self):
        with tempfile.TemporaryDirectory() as directory:
            root = Path(directory)
            result = subprocess.run([sys.executable, "-B", str(Path(__file__).with_name("verify_managed_orders_package.py")),
                "--runtime", str(root / "runtime"), "--output", str(root / "out"),
                "--diagnose-admission-of", OLD, "--resume-prepared-run", str(root / "old")],
                capture_output=True, text=True, timeout=10)
            self.assertEqual(result.returncode, 1)
            self.assertIn("DIAGNOSIS_CANNOT_RESUME_ORIGINAL_WORK", result.stderr)
            self.assertEqual(list(root.iterdir()), [])

    def test_cli_refuses_noncanonical_comparison_run_before_any_side_effect(self):
        with tempfile.TemporaryDirectory() as directory:
            root = Path(directory)
            result = subprocess.run([sys.executable, "-B", str(Path(__file__).with_name("verify_managed_orders_package.py")),
                "--runtime", str(root / "runtime"), "--output", str(root / "out"),
                "--diagnose-admission-of", OLD.upper()], capture_output=True, text=True, timeout=10)
            self.assertEqual(result.returncode, 1)
            self.assertIn("DIAGNOSTIC_ID_NONCANONICAL", result.stderr)
            self.assertEqual(list(root.iterdir()), [])

    def test_empty_or_first_admission_only_not_classified_as_second_failure(self):
        self.assertIsNone(first_admission_outcome({"runId": None}, OLD))
        source = snapshot(); source["effects"].pop()
        self.assertIsNone(first_admission_outcome(source, OLD))


if __name__ == "__main__":
    unittest.main()
