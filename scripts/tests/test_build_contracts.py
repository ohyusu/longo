"""Offline executable contracts for the dependency gate and release launch steps."""
from pathlib import Path
import json
import os
import subprocess
import sys
import tempfile
import textwrap
import unittest
from xml.etree import ElementTree

ROOT = Path(__file__).resolve().parents[2]


class BuildContracts(unittest.TestCase):
    def setUp(self):
        self.temporary = tempfile.TemporaryDirectory()
        self.addCleanup(self.temporary.cleanup)
        self.root = Path(self.temporary.name)

    def run_command(self, argv, **kwargs):
        return subprocess.run(argv, cwd=self.root, text=True, capture_output=True, **kwargs)

    def test_release_version_uses_the_script_project_from_another_directory(self):
        project = self.root / "release fixture"
        scripts = project / "scripts"
        scripts.mkdir(parents=True)
        script = scripts / "check-release-version.sh"
        script.write_bytes((ROOT / "scripts" / script.name).read_bytes())
        (self.root / "fixture-version").write_text("8.7.6\n")
        (project / "fixture-version").write_text("0.1.0-alpha.1\n")
        wrapper = project / "mvnw"
        wrapper.write_text("#!/bin/sh\ncat fixture-version\n")
        wrapper.chmod(0o755)

        release = self.run_command(["sh", str(script), "0.1.0-alpha.1"])
        self.assertEqual(release.returncode, 0, release.stderr)
        unrelated = self.run_command(["sh", str(script), "8.7.6"])
        self.assertNotEqual(unrelated.returncode, 0)
        self.assertIn("POM has 0.1.0-alpha.1", unrelated.stderr)

    def test_release_metadata_plugin_version_is_owned_by_the_root_model(self):
        # Resolve the exact Maven plugin coordinate from the project's version
        # management, without depending on a successful plugin-prefix lookup.
        # Keep reading the effective Maven model rather than parsing a possibly
        # indirect project version.
        ns = {"m": "http://maven.apache.org/POM/4.0.0"}
        root = ElementTree.parse(ROOT / "pom.xml").getroot()
        plugins = root.findall("m:build/m:pluginManagement/m:plugins/m:plugin", ns)
        selected = [plugin for plugin in plugins
                    if plugin.findtext("m:artifactId", namespaces=ns) == "maven-help-plugin"]
        self.assertEqual(len(selected), 1)
        self.assertEqual(selected[0].findtext("m:groupId", namespaces=ns), "org.apache.maven.plugins")
        self.assertEqual(selected[0].findtext("m:version", namespaces=ns), "${maven-help-plugin.version}")
        version = root.findtext("m:properties/m:maven-help-plugin.version", namespaces=ns)
        self.assertRegex(version or "", r"^[0-9]+\.[0-9]+\.[0-9]+$")
        goal = "org.apache.maven.plugins:maven-help-plugin:evaluate"
        for script in (ROOT / "scripts").iterdir():
            if script.is_file() and script.suffix in {".sh", ".ts"}:
                source = script.read_text()
                if "help:evaluate" in source:
                    self.fail(f"Unqualified Maven help goal: {script.name}")
        self.assertIn(goal, (ROOT / "scripts/check-release-version.sh").read_text())
        self.assertEqual(
            [line for line in (ROOT / ".mvn/maven.config").read_text().splitlines()
             if line and not line.startswith("#")],
            ["-Daether.connector.http.retryHandler.count=5",
             "-Daether.connector.http.retryHandler.interval=15000",
             "-Daether.connector.http.retryHandler.intervalMax=120000"],
        )

    def test_failed_maven_version_lookup_preserves_diagnostics_and_exit_status(self):
        scripts = self.root / "scripts"
        scripts.mkdir()
        script = scripts / "check-release-version.sh"
        script.write_bytes((ROOT / "scripts" / script.name).read_bytes())
        wrapper = self.root / "mvnw"
        wrapper.write_text("#!/bin/sh\nprintf '%s\\n' 'first diagnostic' 'second diagnostic'\n"
                           "echo 'wrapper stderr' >&2\nexit 23\n")
        wrapper.chmod(0o755)

        result = self.run_command(["sh", str(script)])
        self.assertEqual(result.returncode, 23)
        self.assertEqual(result.stdout, "")
        self.assertIn("wrapper stderr", result.stderr)
        self.assertIn("first diagnostic\nsecond diagnostic\n", result.stderr)
        self.assertIn("Maven project version", result.stderr)

    def dependency_gate(self, added_owner=None, added_artifact=None, added_group=None):
        owner = "io.github.ohyusu.longo"
        dependencies = {
            "pom.xml": [],
            "longo-api": [],
            "longo-core": [(owner, "longo-api"), (owner, "longo-protocol")],
            "longo-harness": [(owner, "longo-api"), (owner, "longo-core")],
            "longo-protocol": [(owner, "longo-api"), ("tools.jackson.core", "jackson-core")],
        }
        if added_owner:
            dependencies[added_owner].append((added_group or owner, added_artifact))
        paths = []
        for artifact, edges in dependencies.items():
            path = self.root / artifact if artifact == "pom.xml" else self.root / artifact / "pom.xml"
            path.parent.mkdir(exist_ok=True)
            entries = "".join("<dependency><groupId>" + group + "</groupId><artifactId>" + name
                              + "</artifactId></dependency>" for group, name in edges)
            path.write_text('<project xmlns="http://maven.apache.org/POM/4.0.0"><dependencies>'
                            + entries + "</dependencies></project>")
            paths.append(str(path.relative_to(self.root)))
        gate = (ROOT / "scripts/verify-repository-boundaries.sh").read_text()
        program = gate.split("<<'PY_PRODUCTION_DEPENDENCIES'\n", 1)[1].split("\nPY_PRODUCTION_DEPENDENCIES", 1)[0]
        return self.run_command([sys.executable, "-c", program, "\n".join(paths), "\n".join(paths)])

    def test_core_protocol_leaf_is_allowed_but_upper_edges_remain_rejected(self):
        valid = self.dependency_gate()
        self.assertEqual(valid.returncode, 0, valid.stderr)
        for owner, artifact in [
            ("pom.xml", "longo-product-host"),
            ("longo-api", "longo-protocol"),
            ("longo-core", "longo-harness"),
            ("longo-core", "longo-product-host"),
            ("longo-api", "longo-diagnostics"),
            ("longo-core", "longo-diagnostics"),
            ("longo-harness", "longo-diagnostics"),
            ("longo-protocol", "longo-core"),
        ]:
            with self.subTest(owner=owner, artifact=artifact):
                result = self.dependency_gate(owner, artifact)
                self.assertNotEqual(result.returncode, 0, result.stdout)

    def test_spring_dependencies_cannot_enter_kernel_or_harness(self):
        for module in ["pom.xml", "longo-api", "longo-core", "longo-harness"]:
            with self.subTest(module=module):
                for group, artifact in [("org.springframework", "spring-core"),
                                        ("org.springframework.ai", "spring-ai-model")]:
                    result = self.dependency_gate(module, artifact, group)
                    self.assertNotEqual(result.returncode, 0)
                    self.assertIn("Spring dependencies belong to explicit optional integration edges",
                                  result.stderr)

    def source_scope_fixture(self):
        modules = ["longo-sample", "models/longo-profile"]
        (self.root / "pom.xml").write_text(
            '<project xmlns="http://maven.apache.org/POM/4.0.0">\n<modules>\n'
            f"<module>{modules[0]}</module>\n</modules>\n<profiles><profile><modules>\n"
            f"<module>{modules[1]}</module>\n</modules></profile></profiles>\n</project>\n"
        )
        for module in modules:
            directory = self.root / module
            directory.mkdir(parents=True)
            (directory / "pom.xml").write_text(
                "<project><artifactId>" + directory.name + "</artifactId></project>\n"
            )
        for name in ["product/clients", "testing/fixtures", "evals", "scripts", ".github/workflows", "docs"]:
            directory = self.root / name
            directory.mkdir(parents=True, exist_ok=True)
            (directory / ".keep").touch()
        (self.root / "README.md").write_text("Current repository\n")
        (self.root / "scripts/verify-documentation.py").write_bytes(
            (ROOT / "scripts/verify-documentation.py").read_bytes()
        )
        archive = self.root / "docs/greenfield/evidence/sealed/old-module"
        (archive / "src/main/java/io/github/ohyusu/longo/old/internal").mkdir(parents=True)
        (archive / "src/main/java/io/github/ohyusu/longo/old/internal/Old.java").write_text(
            "package io.github.ohyusu.longo.old.internal;\n" + "// archived\n" * 1500
        )
        (archive / "pom.xml").write_text("<project><artifactId>historical-name</artifactId></project>\n")
        (archive / "empty").mkdir()
        return modules

    def boundary_scope_program(self, suffix=""):
        gate = (ROOT / "scripts/verify-repository-boundaries.sh").read_text()
        prefix = gate.split("require_java_owner() {", 1)[0]
        script = self.root / "scripts/verify-repository-boundaries.sh"
        script.write_text(prefix + suffix)
        return self.run_command(["sh", str(script)])

    def test_source_namespace_scope_excludes_archives_but_keeps_current_owners(self):
        modules = self.source_scope_fixture()
        valid = self.boundary_scope_program()
        self.assertEqual(valid.returncode, 0, valid.stderr)
        for generated in [".app-client", ".app-client-cache", ".app-client-stage-fixture", "dist"]:
            path = self.root / "product/clients" / generated / "internal"
            path.mkdir(parents=True, exist_ok=True)
            (path / "Generated.java").write_text("package io.github.ohyusu.longo.generated.internal;\n")
        generated = self.boundary_scope_program()
        self.assertEqual(generated.returncode, 0, generated.stderr)
        for owner in [*modules, "product/clients", "testing/fixtures", "evals"]:
            with self.subTest(owner=owner):
                bad = self.root / owner / "internal/Bad.java"
                bad.parent.mkdir()
                bad.write_text("package io.github.ohyusu.longo.current.internal;\n")
                result = self.boundary_scope_program()
                self.assertNotEqual(result.returncode, 0, result.stdout)
                self.assertIn("semantic owners", result.stderr)
                bad.unlink()
                bad.parent.rmdir()

    def test_pom_scope_checks_declared_profile_modules_without_archived_consumers(self):
        modules = self.source_scope_fixture()
        consumer = self.root / "testing/fixtures/external-consumer/pom.xml"
        consumer.parent.mkdir()
        consumer.write_text("<project><artifactId>independent-consumer</artifactId></project>\n")
        gate = (ROOT / "scripts/verify-repository-boundaries.sh").read_text()
        checks = "for module_pom in $module_poms; do" + gate.split(
            "for module_pom in $module_poms; do", 1
        )[1].split("for forbidden_aggregator in", 1)[0]
        valid = self.boundary_scope_program(checks)
        self.assertEqual(valid.returncode, 0, valid.stderr)
        profile_pom = self.root / modules[1] / "pom.xml"
        profile_pom.write_text("<project><artifactId>wrong-current-name</artifactId></project>\n")
        invalid = self.boundary_scope_program(checks)
        self.assertNotEqual(invalid.returncode, 0, invalid.stdout)
        self.assertIn("leaf must match artifactId", invalid.stderr)

    def test_java_owner_uses_module_source_roots_without_nested_probe_fixtures(self):
        modules = self.source_scope_fixture()
        namespace = "io.github.ohyusu.longo.sample"
        module = self.root / modules[0]
        (module / "pom.xml").write_text(
            "<project>\n<artifactId>" + module.name + "</artifactId>\n<properties>\n"
            "<longo.module.name>" + namespace
            + "</longo.module.name>\n</properties>\n</project>\n"
        )
        for root in ["src/main/java", "src/test/java"]:
            source = module / root / namespace.replace(".", "/") / "Owned.java"
            source.parent.mkdir(parents=True)
            source.write_text("package " + namespace + ";\n")
        # This explicitly compiled probe is not a source of the enclosing Maven module.
        probe = module / "src/test/fixtures/probe/src/main/java/example/probe/Probe.java"
        probe.parent.mkdir(parents=True)
        probe.write_text("package example.probe;\n")
        gate = (ROOT / "scripts/verify-repository-boundaries.sh").read_text()
        checks = "for module_pom in $module_poms; do" + gate.split(
            "for module_pom in $module_poms; do", 1
        )[1].split("for forbidden_aggregator in", 1)[0]
        valid = self.boundary_scope_program(checks)
        self.assertEqual(valid.returncode, 0, valid.stderr)
        for root in ["src/main/java", "src/test/java"]:
            with self.subTest(source_root=root):
                bad = module / root / "example/probe/Bad.java"
                bad.parent.mkdir(parents=True)
                bad.write_text("package example.probe;\n")
                rejected = self.boundary_scope_program(checks)
                self.assertNotEqual(rejected.returncode, 0, rejected.stdout)
                self.assertIn("package must be owned by its module namespace", rejected.stderr)
                bad.unlink()
                bad.parent.rmdir()
                bad.parent.parent.rmdir()

    def test_java_package_path_requires_exact_directory_even_in_nested_fixtures(self):
        modules = self.source_scope_fixture()
        module = self.root / modules[0]
        probe = module / "src/test/fixtures/probe space/src/main/java/example/probe/Probe.java"
        probe.parent.mkdir(parents=True)
        probe.write_text("package example.probe;\n")
        gate = (ROOT / "scripts/verify-repository-boundaries.sh").read_text()
        checks = "for module_pom in $module_poms; do" + gate.split(
            "for module_pom in $module_poms; do", 1
        )[1].split("for forbidden_aggregator in", 1)[0]
        valid = self.boundary_scope_program(checks)
        self.assertEqual(valid.returncode, 0, valid.stderr)
        wrong = probe.parent / "extra/Bad.java"
        wrong.parent.mkdir()
        wrong.write_text("package example.probe;\n")
        rejected = self.boundary_scope_program(checks)
        self.assertNotEqual(rejected.returncode, 0, rejected.stdout)
        self.assertIn("Java source path does not match its package", rejected.stderr)

    def test_size_budget_handles_paths_with_spaces_without_losing_growth_check(self):
        self.source_scope_fixture()
        script = self.root / "scripts/verify-source-size-budgets.sh"
        script.write_bytes((ROOT / "scripts/verify-source-size-budgets.sh").read_bytes())
        relative = "testing/fixtures/probe space/src/main/java/example/Probe.java"
        source = self.root / relative
        source.parent.mkdir(parents=True)
        source.write_text("// fixture\n" * 1500)
        valid = self.run_command(["sh", str(script)])
        self.assertEqual(valid.returncode, 0, valid.stderr)
        source.write_text("// fixture\n" * 1501)
        rejected = self.run_command(["sh", str(script)])
        self.assertNotEqual(rejected.returncode, 0, rejected.stdout)
        self.assertIn(relative + " has 1501 lines; limit is 1500", rejected.stderr)

    def test_size_budget_excludes_archives_and_enforces_current_modules_and_clients(self):
        modules = self.source_scope_fixture()
        script = self.root / "scripts/verify-source-size-budgets.sh"
        script.write_bytes((ROOT / "scripts/verify-source-size-budgets.sh").read_bytes())
        valid = self.run_command(["sh", str(script)])
        self.assertEqual(valid.returncode, 0, valid.stderr)
        for name in [
            *(module + "/src/main/java/Current.java" for module in modules),
            "product/clients/web/src/current.ts",
            "testing/fixtures/current/src/main/java/Fixture.java",
            "evals/current/src/main/java/Evaluation.java",
        ]:
            with self.subTest(source=name):
                source = self.root / name
                source.parent.mkdir(parents=True, exist_ok=True)
                source.write_text("// current\n" * 1501)
                invalid = self.run_command(["sh", str(script)])
                self.assertNotEqual(invalid.returncode, 0, invalid.stdout)
                self.assertIn(name + " has 1501 lines; limit is 1500", invalid.stderr)
                source.write_text("// current\n" * 1500)
                self.assertEqual(self.run_command(["sh", str(script)]).returncode, 0)

    def assert_size_budget_rejects_missing_tree(self, relative):
        self.source_scope_fixture()
        script = self.root / "scripts/verify-source-size-budgets.sh"
        script.write_bytes((ROOT / "scripts/verify-source-size-budgets.sh").read_bytes())
        tree = self.root / relative
        (tree / ".keep").unlink()
        tree.rmdir()
        result = self.run_command(["sh", str(script)], timeout=10)
        self.assertNotEqual(result.returncode, 0, result.stdout + result.stderr)
        self.assertNotIn("Source size budgets verified:", result.stdout)

    def test_size_budget_rejects_missing_client_tree(self):
        self.assert_size_budget_rejects_missing_tree("product/clients")

    def test_size_budget_rejects_missing_fixture_tree(self):
        self.assert_size_budget_rejects_missing_tree("testing/fixtures")

    def test_size_budget_rejects_missing_evaluation_tree(self):
        self.assert_size_budget_rejects_missing_tree("evals")

    def test_size_budget_rejects_unreadable_production_source(self):
        modules = self.source_scope_fixture()
        script = self.root / "scripts/verify-source-size-budgets.sh"
        script.write_bytes((ROOT / "scripts/verify-source-size-budgets.sh").read_bytes())
        source = self.root / modules[0] / "src/main/java/Unreadable.java"
        source.parent.mkdir(parents=True)
        source.write_text("// actual unreadable input\n")
        source.chmod(0)
        try:
            with self.assertRaises(PermissionError, msg="Fixture requires a real source read failure"):
                source.read_bytes()
            result = self.run_command(["sh", str(script)], timeout=10)
            self.assertNotEqual(result.returncode, 0, result.stdout + result.stderr)
            self.assertNotIn("Source size budgets verified:", result.stdout)
        finally:
            source.chmod(0o600)

    def test_selector_scope_preserves_history_and_checks_all_current_document_roots(self):
        self.source_scope_fixture()
        invalid_selector = "./mvnw -pl longo-sample test\n"
        for archive in ["evidence/sealed", "execution-notes", "history/h14"]:
            source = self.root / "docs/greenfield" / archive / "record.md"
            source.parent.mkdir(parents=True, exist_ok=True)
            source.write_text(invalid_selector)
        gate = (ROOT / "scripts/verify-repository-boundaries.sh").read_text()
        checks = "invalid_reactor_selectors=$(" + gate.split(
            "invalid_reactor_selectors=$(", 1
        )[1].split("sh scripts/verify-source-size-budgets.sh", 1)[0]
        valid = self.boundary_scope_program(checks)
        self.assertEqual(valid.returncode, 0, valid.stderr)
        for name in ["docs/current-guide.md", "scripts/current.sh", ".github/workflows/current.yml",
                     ".github/pull_request_template.md", "README.md"]:
            with self.subTest(source=name):
                source = self.root / name
                source.write_text(invalid_selector)
                invalid = self.boundary_scope_program(checks)
                self.assertNotEqual(invalid.returncode, 0, invalid.stdout)
                self.assertIn("unambiguous :artifactId selectors", invalid.stderr)
                source.write_text("./mvnw -pl :longo-sample test\n")

    def test_reviewed_value_and_authority_budgets_remain_exact_growth_limits(self):
        self.source_scope_fixture()
        script = self.root / "scripts/verify-source-size-budgets.sh"
        script.write_bytes((ROOT / "scripts/verify-source-size-budgets.sh").read_bytes())
        cases = [
            ("longo-api", "io/github/ohyusu/longo/api/profile/EffectiveProfile.java", 1815),
            ("integrations/compileflow/longo-durable",
             "io/github/ohyusu/longo/durable/postgres/PostgresSessionAuthority.java", 1948),
            ("longo-core", "io/github/ohyusu/longo/core/interpreter/AgentLoopRunner.java", 1607),
            ("integrations/compileflow/longo-durable",
             "io/github/ohyusu/longo/durable/runtime/DurableAgentActionBridge.java", 1508),
            ("product/longo-app-server",
             "io/github/ohyusu/longo/appserver/protocol/AppProtocol.java", 4225),
            ("product/longo-app-server",
             "io/github/ohyusu/longo/appserver/runtime/AppServerRuntime.java", 2259),
            ("longo-unreviewed", "example/OrdinaryProductionUnit.java", 1500),
        ]
        pom = self.root / "pom.xml"
        pom.write_text(pom.read_text().replace("<modules>", "<modules>\n" + "\n".join(
            "<module>" + module + "</module>" for module in dict.fromkeys(case[0] for case in cases)), 1))
        for module, source_path, limit in cases:
            directory = self.root / module
            directory.mkdir(parents=True, exist_ok=True)
            (directory / "pom.xml").write_text("<project><artifactId>" + directory.name + "</artifactId></project>")
            source = directory / "src/main/java" / source_path
            source.parent.mkdir(parents=True, exist_ok=True)
            source.write_text("// reviewed unit\n" * limit)
        self.assertEqual(self.run_command(["sh", str(script)]).returncode, 0)
        for module, source_path, limit in cases:
            with self.subTest(module=module):
                source = self.root / module / "src/main/java" / source_path
                source.write_text("// growth\n" * (limit + 1))
                rejected = self.run_command(["sh", str(script)])
                self.assertNotEqual(rejected.returncode, 0, rejected.stdout)
                self.assertIn(f"has {limit + 1} lines; limit is {limit}", rejected.stderr)
                source.write_text("// reviewed unit\n" * limit)

    def test_publication_bom_tracks_all_declared_java_artifacts(self):
        for name in ["pom.xml", "longo-bom/pom.xml", "scripts/release-modules.txt"]:
            target = self.root / name
            target.parent.mkdir(parents=True, exist_ok=True)
            target.write_bytes((ROOT / name).read_bytes())
        gate = (ROOT / "scripts/verify-publication-scope.sh").read_text()
        program = gate.split("<<'PYCONFIG'\n", 1)[1].split("\nPYCONFIG", 1)[0]
        valid = self.run_command([sys.executable, "-c", program])
        self.assertEqual(valid.returncode, 0, valid.stderr)
        path = self.root / "longo-bom/pom.xml"
        original = path.read_bytes()
        namespace = {"m": "http://maven.apache.org/POM/4.0.0"}
        for mutation in ["missing-client", "wrong-client-version", "duplicate-client", "unpublished-owned"]:
            with self.subTest(mutation=mutation):
                bom = ElementTree.fromstring(original)
                dependencies = bom.find("m:dependencyManagement/m:dependencies", namespace)
                client = next(d for d in dependencies
                              if d.findtext("m:artifactId", namespaces=namespace) == "longo-client")
                if mutation == "missing-client":
                    dependencies.remove(client)
                elif mutation == "wrong-client-version":
                    client.find("m:version", namespace).text = "0.0.0-unreviewed"
                elif mutation == "duplicate-client":
                    dependencies.append(ElementTree.fromstring(ElementTree.tostring(client)))
                else:
                    unexpected = ElementTree.fromstring(ElementTree.tostring(client))
                    unexpected.find("m:artifactId", namespace).text = "longo-unpublished"
                    dependencies.append(unexpected)
                path.write_bytes(ElementTree.tostring(bom))
                rejected = self.run_command([sys.executable, "-c", program])
                self.assertNotEqual(rejected.returncode, 0, rejected.stdout)
                self.assertIn("BOM and published Java artifacts have drifted", rejected.stderr)


        for mutation, message in [
            ("inherited-parent", "independent of the build parent"),
            ("unrelated-third-party", "BOM and published Java artifacts have drifted"),
            ("version-drift", "version and group must match"),
            ("profile-dependencies", "profiles cannot change dependency management"),
        ]:
            with self.subTest(boundary=mutation):
                bom = ElementTree.fromstring(original)
                ns = "{"+namespace["m"]+"}"
                if mutation == "inherited-parent":
                    ElementTree.SubElement(bom, ns+"parent")
                elif mutation == "unrelated-third-party":
                    dependencies = bom.find("m:dependencyManagement/m:dependencies", namespace)
                    dependency = ElementTree.SubElement(dependencies, ns+"dependency")
                    for key, value in [("groupId", "org.junit.jupiter"), ("artifactId", "junit-jupiter"),
                                       ("version", "6.1.3")]:
                        ElementTree.SubElement(dependency, ns+key).text = value
                elif mutation == "version-drift":
                    bom.find("m:version", namespace).text = "0.0.0-stale"
                else:
                    profile = bom.find("m:profiles/m:profile", namespace)
                    ElementTree.SubElement(profile, ns+"dependencyManagement")
                path.write_bytes(ElementTree.tostring(bom))
                rejected = self.run_command([sys.executable, "-c", program])
                self.assertNotEqual(rejected.returncode, 0, rejected.stdout)
                self.assertIn(message, rejected.stderr)

    def test_release_consumer_receives_verified_candidate_version(self):
        workflow = (ROOT / ".github/workflows/release-evidence.yml").read_text()
        step, = (part for part in workflow.split("\n      - ") if "sh scripts/verify-release-consumer.sh" in part)
        self.assertNotIn("\n        if:", step, "Branch candidates must reach the consumer check")
        command = textwrap.dedent(step.split("\n        run: |\n", 1)[1])
        consumer = self.root / "scripts/verify-release-consumer.sh"
        consumer.parent.mkdir()
        consumer.write_text('test "$#" -eq 1 || exit 2\nprintf "%s" "$1" > consumer-version\n')
        staged = self.root / "target/release-staging/longo-fixture-bom.json"
        staged.parent.mkdir(parents=True)
        received = self.root / "consumer-version"
        cases = [
            ("1.2.3", "", True, True),
            ("1.2.3", "v1.2.3", True, True),
            ("1.2.3", "v1.2.4", False, False),
            ("1.2.3-SNAPSHOT", "", True, False),
            (None, "", False, False),
        ]
        for version, tag, succeeds, invokes in cases:
            with self.subTest(version=version, tag=tag):
                staged.write_text(json.dumps({"metadata": {"component": {"version": version}}}))
                received.unlink(missing_ok=True)
                result = self.run_command(["sh", "-e", "-c", command], env={**os.environ, "RELEASE_TAG": tag})
                self.assertEqual(result.returncode == 0, succeeds, result.stderr)
                self.assertEqual(received.exists(), invokes)
                if invokes:
                    self.assertEqual(received.read_text(), version)

    def test_reactor_assemblies_do_not_resolve_omitted_current_modules(self):
        namespace = {"m": "http://maven.apache.org/POM/4.0.0"}
        original = (ROOT / "pom.xml").read_bytes()
        project = ElementTree.fromstring(original)
        (self.root / "pom.xml").write_bytes(original)
        for module in project.findall("m:modules/m:module", namespace) + project.findall(
                "m:profiles/m:profile/m:modules/m:module", namespace):
            target = self.root / module.text / "pom.xml"
            target.parent.mkdir(parents=True, exist_ok=True)
            target.write_bytes((ROOT / module.text / "pom.xml").read_bytes())
        command = [sys.executable, str(ROOT / "scripts/verify-reactor-closure.py"), "--root", str(self.root)]
        for profiles in ["", "managed-product", "compileflow-durable", "live-providers",
                         "managed-product,desktop-product-providers,compileflow-durable-conformance",
                         "compileflow-durable,compileflow-durable-conformance"]:
            with self.subTest(profiles=profiles):
                result = self.run_command([*command, "--profiles", profiles])
                self.assertEqual(result.returncode, 0, result.stderr)
        for profiles in ["managed-produc", "managed-product,desktop-product-provider",
                         "compileflow-durable,compileflow-durable-conformanc", "desktop-product-providers"]:
            with self.subTest(unknown_profiles=profiles):
                rejected = self.run_command([*command, "--profiles", profiles])
                self.assertNotEqual(rejected.returncode, 0, rejected.stdout)
                self.assertIn("Unknown reactor profile", rejected.stderr)
        incompatible = self.run_command([*command, "--profiles", "managed-product,compileflow-durable"])
        self.assertNotEqual(incompatible.returncode, 0)
        self.assertIn("Choose one assembly", incompatible.stderr)
        for mutation in ["default-host", "managed-without-service"]:
            project = ElementTree.fromstring(original)
            if mutation == "default-host":
                module = ElementTree.SubElement(project.find("m:modules", namespace),
                                                "{http://maven.apache.org/POM/4.0.0}module")
                module.text = "product/longo-product-host"
                profiles = ""
            else:
                profile = next(p for p in project.findall("m:profiles/m:profile", namespace)
                               if p.findtext("m:id", namespaces=namespace) == "managed-product")
                modules = profile.find("m:modules", namespace)
                modules.remove(next(m for m in modules if m.text == "services/longo-service"))
                # Preserve the inventory under the independent Service assembly.
                profiles = "managed-product"
            (self.root / "pom.xml").write_bytes(ElementTree.tostring(project))
            rejected = self.run_command([*command, "--profiles", profiles])
            self.assertNotEqual(rejected.returncode, 0, rejected.stdout)
            self.assertIn("requires current reactor module", rejected.stderr)


        # A selected module is not enough: the dependency must name its current artifact
        # and version rather than resolving a stale or misspelled coordinate from Maven.
        (self.root / "pom.xml").write_bytes(original)
        http = self.root / "services/longo-http/pom.xml"
        saved = http.read_bytes()
        for mutation, message in [
            ("unknown-artifact", "unknown Longo artifact"),
            ("stale-version", "non-current version"),
            ("stale-aliased-group", "non-current version"),
            ("stale-parent", "current reactor parent"),
            ("missing-parent", "current reactor parent"),
            ("wrong-parent-path", "current reactor root POM"),
            ("disabled-parent-path", "current reactor root POM"),
        ]:
            with self.subTest(identity=mutation):
                candidate = ElementTree.fromstring(saved)
                dependency = next(d for d in candidate.findall("m:dependencies/m:dependency", namespace)
                                  if d.findtext("m:artifactId", namespaces=namespace) == "longo-harness")
                if mutation == "unknown-artifact":
                    dependency.find("m:artifactId", namespace).text = "longo-harnes"
                elif mutation in {"stale-parent", "missing-parent"}:
                    parent = candidate.find("m:parent", namespace)
                    if mutation == "stale-parent":
                        parent.find("m:version", namespace).text = "0.0.0-stale"
                    else:
                        candidate.remove(parent)
                        ElementTree.SubElement(candidate, "{"+namespace["m"]+"}groupId").text = "io.github.ohyusu.longo"
                    ElementTree.SubElement(candidate, "{"+namespace["m"]+"}version").text = (
                        ElementTree.fromstring(original).findtext("m:version", namespaces=namespace))
                elif mutation in {"wrong-parent-path", "disabled-parent-path"}:
                    relative = candidate.find("m:parent/m:relativePath", namespace)
                    relative.text = "../stale/pom.xml" if mutation == "wrong-parent-path" else ""
                else:
                    if mutation == "stale-aliased-group":
                        dependency.find("m:groupId", namespace).text = "${project.groupId}"
                    old_version = dependency.find("m:version", namespace)
                    if old_version is None:
                        old_version = ElementTree.SubElement(dependency, "{"+namespace["m"]+"}version")
                    old_version.text = "0.0.0-stale"
                http.write_bytes(ElementTree.tostring(candidate))
                rejected = self.run_command([*command, "--profiles", ""])
                self.assertNotEqual(rejected.returncode, 0, rejected.stdout)
                self.assertIn(message, rejected.stderr)
        http.write_bytes(saved)
        for mutation, message in [("removed", "missing a managed version"),
                                  ("stale", "non-current version")]:
            with self.subTest(management=mutation):
                candidate = ElementTree.fromstring(original)
                managed = candidate.find("m:dependencyManagement/m:dependencies", namespace)
                entry = next(d for d in managed
                             if d.findtext("m:artifactId", namespaces=namespace) == "longo-harness")
                if mutation == "removed":
                    managed.remove(entry)
                else:
                    entry.find("m:version", namespace).text = "0.0.0-stale"
                (self.root / "pom.xml").write_bytes(ElementTree.tostring(candidate))
                rejected = self.run_command([*command, "--profiles", ""])
                self.assertNotEqual(rejected.returncode, 0, rejected.stdout)
                self.assertIn(message, rejected.stderr)
        (self.root / "pom.xml").write_bytes(original)
        self.assertEqual(self.run_command([*command, "--profiles", ""]).returncode, 0)

    def test_desktop_asset_manifest_is_complete_and_verifies_without_self_hash(self):
        workflow = (ROOT / ".github/workflows/desktop-platform.yml").read_text()
        body = workflow.split("          (\n            cd release-assets\n", 1)[1].split("\n          )", 1)[0]
        assets = self.root / "release-assets"
        assets.mkdir()
        for name in ["application.AppImage", "application with spaces.zip", "SHA256SUMS"]:
            (assets / name).write_text("old manifest" if name == "SHA256SUMS" else name)
        result = subprocess.run(["bash", "-c", textwrap.dedent(body)], cwd=assets, text=True, capture_output=True)
        self.assertEqual(result.returncode, 0, result.stderr)
        manifest = (assets / "SHA256SUMS").read_text()
        self.assertEqual(len(manifest.splitlines()), 2)
        self.assertNotIn("SHA256SUMS", manifest)
        self.assertIn("application with spaces.zip", manifest)

    def test_golden_launcher_uses_only_the_bundled_jre_and_fixture_host(self):
        runtime = self.root / "runtime"
        (runtime / "bin").mkdir(parents=True)
        (runtime / "lib").mkdir()
        (runtime / "jre/bin").mkdir(parents=True)
        launcher = runtime / "bin/longo-app-server"
        launcher.write_bytes((ROOT / "testing/fixtures/terminal-distribution/longo-app-server").read_bytes())
        java = runtime / "jre/bin/java"
        java.write_text('#!/bin/sh\nprintf "%s\\n" "$@"\n')
        java.chmod(0o700)
        result = self.run_command(["sh", str(launcher)], env={"PATH": "/usr/bin:/bin", "JAVA_HOME": "/not-a-jdk"})
        self.assertEqual(result.returncode, 0, result.stderr)
        self.assertIn("-Dlongo.appserver.host=io.github.ohyusu.longo.appserver.AppServerGoldenProductHost", result.stdout)
        self.assertIn(str(runtime / "lib/*"), result.stdout)
        self.assertTrue(result.stdout.rstrip().endswith("io.github.ohyusu.longo.appserver.LongoAppServerMain"))
        java.unlink()
        self.assertEqual(self.run_command(["sh", str(launcher)]).returncode, 126)


if __name__ == "__main__":
    unittest.main(verbosity=2)
