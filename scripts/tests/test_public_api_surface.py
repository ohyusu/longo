"""Real JDK 17/JAR counterexamples for reviewed public API boundaries."""
import os
from pathlib import Path
import shutil
import subprocess
import tempfile
import unittest


SCRIPTS = Path(__file__).resolve().parents[1]
ACTOR = "example.internal.Values$Actor"
MEMBER = ("member|example.Api|public java.util.function.Consumer<example.internal.Hidden> "
          "bind(java.util.function.Consumer<example.internal.Hidden>);\n")
POLICY = "example.internal.\ntype|" + ACTOR + "\n"
BIND = ("public java.util.function.Consumer<example.internal.Hidden> bind("
        "java.util.function.Consumer<example.internal.Hidden> value) { return value; }")
VALUES = """
package example.internal;
public final class Values {
    public record Actor(String name) { public static class Child {} }
    public static class ActorSuffix {}
}
"""


class PublicApiSurfaceTest(unittest.TestCase):
    @classmethod
    def setUpClass(cls):
        java_home = os.environ.get("JAVA_HOME")
        cls.javac = str(Path(java_home) / "bin/javac") if java_home else shutil.which("javac")
        cls.jar = str(Path(java_home) / "bin/jar") if java_home else shutil.which("jar")
        cls.javap = str(Path(java_home) / "bin/javap") if java_home else shutil.which("javap")
        if not all((cls.javac, cls.jar, cls.javap)):
            raise unittest.SkipTest("Real JDK 17 tools are required")
        version = subprocess.run([cls.javap, "-version"], check=True, capture_output=True,
                                 text=True).stdout.strip()
        if not (version == "17" or version.startswith("17.")):
            raise unittest.SkipTest("Real JDK 17 required; found " + version)

    def invoke(self, body="", policy=POLICY, extra=None, declaration="public class Api",
               existing_baseline="preserved-before-review\n", check_again=False):
        with tempfile.TemporaryDirectory(prefix="public api fixture ") as temporary:
            root = Path(temporary)
            (root / "scripts").mkdir()
            (root / "docs/reference").mkdir(parents=True)
            for name in ("verify-public-api.sh", "public_api_surface.py"):
                shutil.copy2(SCRIPTS / name, root / "scripts" / name)
            (root / "scripts/unsupported-public-api-prefixes.txt").write_text(policy, encoding="utf-8")
            (root / "scripts/release-modules.txt").write_text(
                "fixture-api|example.fixture|fixture-api\n", encoding="utf-8")
            baseline = root / "docs/reference/PUBLIC_API_BASELINE.txt"
            baseline.write_text(existing_baseline, encoding="utf-8")
            source = {
                "example/Api.java": (
                    "package example;\n" + declaration + " {\n"
                    "public example.internal.Values.Actor actor() { return null; }\n"
                    + body + "\n}\n"),
                "example/internal/Hidden.java": "package example.internal; public class Hidden {}",
                "example/internal/HiddenOther.java": "package example.internal; public class HiddenOther {}",
                "example/internal/Values.java": VALUES,
            }
            if extra:
                source.update(extra)
            paths = []
            for relative, content in source.items():
                path = root / "src" / relative
                path.parent.mkdir(parents=True, exist_ok=True)
                path.write_text(content, encoding="utf-8")
                paths.append(str(path))
            classes = root / "classes"
            classes.mkdir()
            subprocess.run([self.javac, "--release", "17", "-d", str(classes)] + paths,
                           check=True, capture_output=True, text=True, timeout=30)
            jar = root / "fixture-api/target/fixture-api-fixture-1.jar"
            jar.parent.mkdir(parents=True)
            subprocess.run([self.jar, "--create", "--file", str(jar), "-C", str(classes), "."],
                           check=True, capture_output=True, text=True, timeout=15)
            temporary_parent = root / "temporary"
            temporary_parent.mkdir()
            runtime_temporary = root / "runtime-temporary"
            runtime_temporary.mkdir()
            environment = dict(os.environ, LONGO_PROJECT_VERSION="fixture-1",
                               TMPDIR=str(runtime_temporary), LANG="C", LC_ALL="C")
            command = ["/bin/sh", str(root / "scripts/verify-public-api.sh")]
            result = subprocess.run(command + ["--update"], cwd=root, env=environment,
                                    capture_output=True, text=True, timeout=30)
            generated = baseline.read_text(encoding="utf-8")
            if result.returncode != 0:
                self.assertEqual(existing_baseline, generated,
                                 "A failed API review must not replace the reviewed baseline")
            if check_again and result.returncode == 0:
                checked = subprocess.run(command + ["--check"], cwd=root, env=environment,
                                         capture_output=True, text=True, timeout=30)
                self.assertEqual(0, checked.returncode, checked.stdout + checked.stderr)
            self.assertEqual([], list(temporary_parent.iterdir()))
            return result.returncode, result.stdout + result.stderr, generated

    def reject(self, *args, contains=None, **kwargs):
        code, output, _ = self.invoke(*args, **kwargs)
        self.assertNotEqual(0, code, output)
        if contains:
            self.assertIn(contains, output)
        return output

    def test_exact_supported_value_and_exact_generic_member_are_reviewable(self):
        code, output, baseline = self.invoke(BIND, POLICY + MEMBER, check_again=True)
        self.assertEqual(0, code, output)
        self.assertIn("type " + ACTOR + "\n", baseline)
        self.assertIn("example.internal.Values$Actor actor();", baseline)
        self.assertNotIn(" bind(", baseline)
        self.assertNotIn("type example.internal.Values\n", baseline)

    def test_unlisted_internal_field_is_rejected_and_baseline_preserved(self):
        self.reject("public example.internal.Hidden leaked;", contains="example.internal.Hidden")

    def test_exact_value_does_not_allow_suffix_or_nested_child(self):
        for leaked in ("example.internal.Values.ActorSuffix", "example.internal.Values.Actor.Child"):
            with self.subTest(leaked=leaked):
                self.reject("public " + leaked + " leaked;", contains="unsupported collaboration type")

    def test_generic_change_with_same_erasure_invalidates_member_rule(self):
        changed = BIND.replace("example.internal.Hidden", "example.internal.HiddenOther")
        self.reject(changed, POLICY + MEMBER, contains="Stale exact internal member")

    def test_same_declaration_on_another_owner_is_not_excluded(self):
        self.reject(BIND, POLICY + MEMBER, extra={
            "example/Other.java": "package example; public class Other {" + BIND + "}" },
            contains="example.Other -> example.internal.Hidden")

    def test_new_overload_does_not_inherit_member_exception(self):
        overload = BIND.replace("Hidden> value)", "Hidden> value, int selector)")
        self.reject(BIND + "\n" + overload, POLICY + MEMBER, contains="unsupported collaboration type")

    def test_changed_throws_clause_invalidates_member_rule(self):
        changed = BIND.replace(" value) {", " value) throws java.io.IOException {")
        self.reject(changed, POLICY + MEMBER, contains="Stale exact internal member")

    def test_missing_supported_value_is_stale(self):
        self.reject(policy=POLICY + "type|example.internal.Removed\n",
                    contains="Stale exact supported type")

    def test_missing_internal_family_is_stale(self):
        self.reject(policy=POLICY + "internal|example.Removed\n",
                    contains="Stale exact internal type family")

    def test_removed_member_is_stale(self):
        self.reject(policy=POLICY + MEMBER, contains="Stale exact internal member")

    def test_inheritance_and_generic_bound_leaks_are_rejected(self):
        for declaration in (
                "public class Api extends example.internal.Hidden",
                "public class Api<T extends example.internal.Hidden>"):
            with self.subTest(declaration=declaration):
                self.reject(declaration=declaration, contains="unsupported collaboration type")

    def test_internal_family_is_exact_and_includes_only_its_nested_classes(self):
        code, output, baseline = self.invoke(policy=POLICY + "internal|example.Spi\n", extra={
            "example/Spi.java": "package example; public class Spi { public static class Child {} }",
            "example/SpiCompatible.java": "package example; public class SpiCompatible {}",
        })
        self.assertEqual(0, code, output)
        self.assertNotIn("type example.Spi\n", baseline)
        self.assertNotIn("type example.Spi$Child\n", baseline)
        self.assertIn("type example.SpiCompatible\n", baseline)

    def test_public_nested_type_inside_any_non_public_outer_remains_excluded(self):
        code, output, baseline = self.invoke(extra={
            "example/HiddenOuter.java": (
                "package example; class HiddenOuter { public static class Child {"
                "public example.internal.Hidden leaked; }}"),
            "example/VisibleOuter.java": (
                "package example; public class VisibleOuter { static class Middle {"
                "public static class Child { public example.internal.Hidden leaked; }}}"),
        })
        self.assertEqual(0, code, output)
        self.assertIn("type example.VisibleOuter\n", baseline)
        self.assertNotIn("HiddenOuter", baseline)
        self.assertNotIn("VisibleOuter$Middle", baseline)

    def test_top_level_dollar_name_is_checked_as_a_public_owner(self):
        for owner, extra in (
                ("Missing$Extra", {}),
                ("HiddenOwner$Extra", {
                    "example/HiddenOwner.java": "package example; class HiddenOwner {}"})):
            with self.subTest(owner=owner):
                sources = dict(extra)
                sources["example/" + owner + ".java"] = (
                    "package example; public class " + owner
                    + " { public example.internal.Hidden leaked; }")
                self.reject(extra=sources, contains="unsupported collaboration type")

    def test_internal_family_does_not_hide_a_top_level_dollar_sibling(self):
        self.reject(policy=POLICY + "internal|example.Spi\n", extra={
            "example/Spi.java": "package example; public class Spi {}",
            "example/Spi$Sibling.java": (
                "package example; public class Spi$Sibling { "
                "public example.internal.Hidden leaked; }"),
        }, contains="unsupported collaboration type")

    def test_duplicate_boundary_rule_is_rejected(self):
        self.reject(policy=POLICY + "type|" + ACTOR + "\n", contains="Duplicate API boundary rule")


if __name__ == "__main__":
    unittest.main()
