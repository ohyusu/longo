"""Offline namespace migration checks; inert JARs never prove execution qualification."""
import importlib.util
from pathlib import Path
import sys
import tempfile
import unittest
import zipfile

SCRIPTS = Path(__file__).resolve().parents[1]
sys.path.insert(0, str(SCRIPTS))
try:
    import verify_local_package as local
    import verify_managed_binary_cutover as cutover
finally:
    sys.path.remove(str(SCRIPTS))


class NamespaceOwnershipTest(unittest.TestCase):
    def setUp(self):
        temporary = tempfile.TemporaryDirectory(prefix="longo-namespace-test-")
        self.addCleanup(temporary.cleanup)
        self.root = Path(temporary.name)

    def jar(self, filename, entries):
        path = self.root / filename
        with zipfile.ZipFile(path, "w") as archive:
            for name, value in entries.items():
                archive.writestr(name, value)
        return path

    def test_cutover_compares_longo_and_compileflow_resources(self):
        longo = self.jar("longo-durable-1.jar", {"db/longo/V1.sql": "CREATE TABLE own_record(id int);"})
        upstream = self.jar("compileflow-durable-2.jar", {"db/compileflow/V1.sql": "CREATE TABLE upstream_record(id int);"})
        unrelated = self.jar("third-party-1.jar", {"db/third-party/V1.sql": "fixture"})
        result = cutover.resources([longo, upstream, unrelated])
        self.assertEqual({"longo-durable-1.jar!/db/longo/V1.sql",
                          "compileflow-durable-2.jar!/db/compileflow/V1.sql"}, set(result))
        self.assertTrue(all(len(digest) == 64 for digest in result.values()))

    def test_local_runtime_keeps_upstream_exclusion_after_namespace_split(self):
        own = self.jar("longo-api-1.jar", {"io/github/ohyusu/longo/api/Agent.class": b"inert"})
        local.check_jars([own], direct=True)
        foreign = self.jar("renamed-runtime-1.jar", {"com/alibaba/compileflow/api/Process.class": b"inert"})
        with self.assertRaisesRegex(RuntimeError, "CF_CLASS_IN_LOCAL_RUNTIME"):
            local.check_jars([own, foreign], direct=True)


if __name__ == "__main__":
    unittest.main()
