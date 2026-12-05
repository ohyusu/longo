"""Local consumer admission and result checks independent of Maven or PostgreSQL."""
from copy import deepcopy
from pathlib import Path
import os
import sys
import tempfile
import unittest
from unittest.mock import patch

_SCRIPT_DIRECTORY = str(Path(__file__).resolve().parent)
sys.path.insert(0, _SCRIPT_DIRECTORY)
try:
    import verify_managed_application as subject
finally:
    sys.path.remove(_SCRIPT_DIRECTORY)


class LocalApplicationConsumptionTest(unittest.TestCase):
    def test_local_mode_needs_no_postgres_configuration(self):
        with tempfile.TemporaryDirectory(prefix="longo-local-entry-") as temporary:
            output = Path(temporary) / "new-consumer"
            with patch.dict(os.environ, {}, clear=True), patch.object(subject, "run_local") as run, \
                    patch.object(sys, "argv", ["verify", "--local-only", "--output", str(output)]):
                subject.main()
            run.assert_called_once()
            self.assertEqual(output.parent.resolve() / output.name, run.call_args.args[2])
            self.assertFalse(output.exists(), "Admission must leave materialization to the selected runner")

    def test_managed_mode_still_requires_explicit_postgres_configuration(self):
        with tempfile.TemporaryDirectory(prefix="longo-managed-entry-") as temporary:
            output = Path(temporary) / "new-consumer"
            with patch.dict(os.environ, {}, clear=True), patch.object(subject, "run_local") as run, \
                    patch.object(sys, "argv", ["verify", "--output", str(output)]):
                with self.assertRaisesRegex(RuntimeError, "EXTERNAL_POSTGRES_CONFIGURATION_REQUIRED"):
                    subject.main()
            run.assert_not_called()
            self.assertFalse(output.exists())

    def test_mixed_scenarios_refused_before_materialization(self):
        with tempfile.TemporaryDirectory(prefix="longo-mixed-entry-") as temporary:
            output = Path(temporary) / "new-consumer"
            with patch.object(subject, "run_local") as run, \
                    patch.object(sys, "argv", ["verify", "--local-only", "--pause-only", "--output", str(output)]):
                with self.assertRaisesRegex(RuntimeError, "SELECT_ONE_SCENARIO"):
                    subject.main()
            run.assert_not_called()
            self.assertFalse(output.exists())

    def test_local_graph_cannot_hide_managed_dependency_by_filtering(self):
        local = [Path("io.github.ohyusu.longo.longo-deepseek-0.1.0-SNAPSHOT.jar"),
                 Path("io.github.ohyusu.longo.examples.research-application-1.0.0.jar")]
        self.assertEqual(local, subject.local_runtime_jars(local, complete=True))
        mixed = [*local, Path("io.github.ohyusu.longo.longo-service-0.1.0-SNAPSHOT.jar")]
        with self.assertRaisesRegex(RuntimeError, "LOCAL_BUILD_HAS_NON_LOCAL_DEPENDENCIES"):
            subject.local_runtime_jars(mixed, complete=True)

    def test_business_result_requires_original_key_and_exact_tool_material(self):
        result = {"driver": "LOCAL", "originalKeyPreserved": True, "messages": [subject.ANSWER],
                  "toolResults": [{"sources": [{"sourceId": "policy", "title": subject.SOURCE["title"],
                                               "uri": subject.SOURCE["uri"]}]},
                                  dict(sourceId="policy", **subject.SOURCE)]}
        subject.validate_local_result(result)
        changed = deepcopy(result)
        changed["toolResults"][1]["text"] = "A substituted source"
        with self.assertRaisesRegex(RuntimeError, "REAL_APPLICATION_RESULT_REQUIRED"):
            subject.validate_local_result(changed)
        changed = deepcopy(result)
        changed["originalKeyPreserved"] = False
        with self.assertRaisesRegex(RuntimeError, "LOCAL_ORIGINAL_WORK"):
            subject.validate_local_result(changed)


if __name__ == "__main__":
    unittest.main()
