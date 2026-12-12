"""Small offline checks of the original managed-package and recovery verifiers."""
from pathlib import Path
import hashlib
import importlib.util
import json
import subprocess
import sys
import tempfile
import unittest
from unittest.mock import patch

SCRIPTS = Path(__file__).resolve().parents[1]
sys.path.insert(0, str(SCRIPTS))
import verify_managed_package as support
import verify_managed_orders_package as orders
import verify_managed_binary_cutover as cutover


def item(identity, result):
    if isinstance(result, str):
        return (dict(kind="MESSAGE", outputId=identity),
                dict(schema="compileflow-agent.message-payload/v1", content=[dict(type="text", text=result)]))
    structured = support.canonical(result).decode()
    return (dict(kind="TOOL_RESULT", outputId=identity),
            dict(schema="compileflow-agent.tool-result-payload/v1", parts=[dict(type="text", text=structured)],
                 structuredJson=structured))


class ManagedReviewContracts(unittest.TestCase):
    def test_public_read_then_refund_requires_both_original_materials_and_a_real_answer(self):
        self.assertEqual(orders.REFUND_AMOUNT, "CNY 1.00")
        expected = [orders.ORIGINAL_READ, dict(receiptRef="receipt", resultRef="result",
                    amountMinor=str(orders.REFUND_MINOR), orderVersionAfter="8")]
        marker = "ORDERS_PACKAGE_REFUND_VERIFIED"
        read, write, answer = item("a", expected[0]), item("b", expected[1]), item("c", marker)
        support.verify_public_outputs([read, write, answer], expected, marker)
        for changed in ([read, item("b", expected[0]), answer], [write, read, answer],
                        [read, item("b", dict(expected[1], receiptRef="other")), answer],
                        [read, item("a", expected[1]), answer], [read, answer, write],
                        [read, write, item("c", {"text": marker})]):
            with self.assertRaises(RuntimeError):
                support.verify_public_outputs(changed, expected, marker)

    def test_function_only_placeholders_are_allowed_but_the_answer_must_be_exact_and_last(self):
        expected = [dict(documentId=name, **support.DOCUMENTS[name]) for name in ("shipping", "returns")]
        marker = "PACKAGED_DOCUMENTS_VERIFIED PACKAGE_TEST"
        read, second, answer = item("a", expected[0]), item("b", expected[1]), item("c", marker)
        support.verify_public_outputs([item("d", ""), read, item("e", ""), second, answer], expected, marker)
        conflicting = item("c", marker)
        conflicting[1]["content"].append(dict(type="text", text="Failed"))
        for changed in ([read, second, answer, item("d", "Failed")], [read, second, conflicting],
                        [item("d", "Failed"), read, second, answer], [read, second, item("d", ""), answer]):
            with self.assertRaises(RuntimeError):
                support.verify_public_outputs(changed, expected, marker)

    def test_refund_tool_material_requires_original_display_parts_as_well_as_structured_json(self):
        expected = [orders.ORIGINAL_READ, dict(receiptRef="receipt", resultRef="result")]
        marker = "ORDERS_PACKAGE_REFUND_VERIFIED"
        for parts in (None, {}, [], [dict(type="text", text="Refund failed")]):
            with self.subTest(parts=parts):
                write = item("b", expected[1])
                if parts is None:
                    del write[1]["parts"]
                else:
                    write[1]["parts"] = parts
                with self.assertRaisesRegex(RuntimeError, "TOOL_CONTENT_SCHEMA"):
                    support.verify_public_outputs([item("a", expected[0]), write, item("c", marker)], expected, marker)

    def test_orders_input_cannot_request_one_hundred_yuan_for_a_one_yuan_fixture(self):
        original = dict(model="orders-package-model", input=[dict(role="user",
                content="ORDERS_PACKAGE Read original-order and refund CNY 100 after approval.")])
        with self.assertRaisesRegex(RuntimeError, "ORIGINAL_INPUT_REQUIRED"):
            orders.OrdersProtocol.respond(orders.OrdersProtocol.__new__(orders.OrdersProtocol), original, b"")

    def test_cutover_requires_the_frozen_order_even_if_both_installations_are_reordered(self):
        with tempfile.TemporaryDirectory() as directory:
            root = Path(directory)
            (root / "lib").mkdir()
            names = ["lib/artifact-%02d.jar" % n for n in range(41)]
            manifest = root / "before.json"
            facts = []
            for name in names:
                data = name.encode()
                (root / name).write_bytes(data)
                facts.append(dict(path=name, sha256=hashlib.sha256(data).hexdigest(), bytes=len(data)))
            manifest.write_text(json.dumps(facts))
            cp = root / "managed.classpath"
            cp.write_text("\n".join(names))
            self.assertEqual(len(cutover.frozen(root, manifest)), 41)
            cp.write_text("\n".join(reversed(names)))
            with self.assertRaisesRegex(RuntimeError, "EXACT_FROZEN_SERVICE41"):
                cutover.frozen(root, manifest)

    def test_snapshot_queries_are_scoped_and_distinguish_retention_from_expiry(self):
        with patch.object(support, "db_query", side_effect=lambda p, e, sql: sql):
            query = support.db_snapshot("unused", {})
        self.assertEqual(query.count("FROM cfa_session_output_snapshot"), 2)
        self.assertEqual(query.count("FROM cfa_session_view_snapshot"), 2)
        self.assertEqual(query.count("WHERE scope_id='package-read-execution' AND parent_snapshot_ref IS NULL"), 2)
        self.assertEqual(query.count("cfa_session_view_snapshot WHERE scope_id='package-read-execution'"), 2)
        self.assertIn("liveSnapshotCuts", query)
        self.assertEqual(query.count("expires_at>statement_timestamp()"), 2)

    def test_shutdown_failure_is_not_success_and_preserves_the_unconfirmed_cluster(self):
        source = (SCRIPTS / "run-postgres-physical-recovery-conformance.sh").read_text()
        cleanup = source[source.index("stop_owned_cluster() {"):source.index("now_seconds() {")]
        with tempfile.TemporaryDirectory(prefix="longo-postgres-recovery.", dir="/tmp") as directory:
            root = Path(directory)
            (root / "PG_VERSION").write_text("17")
            script = """
set -eu
recovery_root=$1
ha_primary_data=$1
ha_standby_data=$1/standby
pitr_primary_data=$1/pitr
pitr_restore_data=$1/restore
pg_ctl() {
    if [ "$3" = status ]; then return 0; fi
    if [ "$3" = stop ]; then return 1; fi
    return 4
}
rm() { exit 90; }
""" + cleanup + "\nexit 0\n"
            result = subprocess.run(["sh", "-c", script, "test", str(root)], capture_output=True)
            self.assertEqual(result.returncode, 1)
            self.assertIn(b"Retaining", result.stderr)
            self.assertTrue((root / "PG_VERSION").is_file())

def peer(relative):
    spec = importlib.util.spec_from_file_location("managed_peer", SCRIPTS.parent / "examples" / relative)
    module = importlib.util.module_from_spec(spec)
    spec.loader.exec_module(module)
    return module


class ManagedExamplePeers(unittest.TestCase):
    def test_history_only_requires_original_message_and_no_explicit_claim(self):
        memory = peer("managed-memory-standalone/host/tools/memory_model_peer.py")

        def message(identity, role, text):
            return dict(id=identity, role=role, content=[dict(kind="TEXT", text=text)], toolCalls=[], metadata={})

        def request(number, *messages):
            return json.dumps(dict(schema="example.memory-model-request/1", runId="r", providerTurnId=str(number),
                                   singlePhysicalAttempt=True, deadline="unused", tools=["read_memory_fact"],
                                   messages=[*messages, message("user", "USER", memory.INPUTS[number - 1])],
                                   options={})).encode()

        claim = message("claim", "SYSTEM", "CLAIM_A:source-P")
        for answer_id, include_claim, error in (("answer_2", False, None), ("answer_2", True, "UNEXPECTED_CLAIM"),
                                                ("other", False, "A_MISSING")):
            with self.subTest(answer=answer_id, claim=include_claim), tempfile.TemporaryDirectory() as tmp:
                root = Path(tmp)
                token = root / "credential"
                token.write_text("fixture")
                model = memory.Peer(dict(schema="example.memory-model-peer/1", port=0, credentialFile=token,
                                         evidenceDirectory=root / "evidence"))
                model.response(request(1, message("system", "SYSTEM", "system")))
                model.response(request(2, claim))
                third = request(3, message(answer_id, "ASSISTANT", "MEMORY_A"), *([claim] if include_claim else []))
                if error:
                    with self.assertRaisesRegex(ValueError, error):
                        model.response(third)
                else:
                    self.assertEqual(json.loads(model.response(third))["text"], "MEMORY_B")

    def test_original_child_collect_survives_followup_and_fork(self):
        for path in ("managed-child-standalone/host/tools", "session-fork-standalone/managed/tools"):
            child = peer(path + "/child_model_peer.py")

            def observe(call="collect_original_1", **change):
                delivery = dict(schema="cfa.child-delivery/1", workCommand="original", goalRevision="1",
                                outputText="CHILD_RESULT_ONE", deliveryRef="sha256:" + "a" * 64,
                                source=dict(turn="original"), outputs=[dict(id="output1")])
                delivery.update(change)
                tool = dict(role="TOOL", id="message", inResponseTo=call,
                            toolResultPayload=dict(structuredJson=json.dumps(delivery)))
                return dict(one=child.collect_payload([tool], "original", 1, "CHILD_RESULT_ONE"))

            originals = {}
            child.verify_original_collects(originals, observe())
            child.verify_original_collects(originals, observe())
            for change in (dict(deliveryRef="sha256:" + "b" * 64), dict(source=dict(turn="other")),
                           dict(outputs=[dict(id="output2")])):
                with self.subTest(path=path, change=change), self.assertRaisesRegex(ValueError, "ORIGINAL_COLLECT_CHANGED"):
                    child.verify_original_collects(originals, observe(**change))
            for change in (dict(call="other"), dict(outputText="prefix CHILD_RESULT_ONE")):
                with self.assertRaisesRegex(ValueError, "EXACT_ORIGINAL_DELIVERY"):
                    observe(**change)
