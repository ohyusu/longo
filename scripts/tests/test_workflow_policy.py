"""Guard the free hosted verification boundary and explicit external usage."""

from pathlib import Path
import importlib.util
import re
import tempfile
import unittest


ROOT = Path(__file__).resolve().parents[2]
WORKFLOWS = ROOT / ".github" / "workflows"
PUBLIC = "github.event.repository.visibility == 'public'"
STANDARD_RUNNERS = {"ubuntu-latest", "macos-latest", "windows-latest"}
MACOS_RUNNER = "${{ inputs.macos_runner == 'macos-15' && 'macos-15' || 'macos-latest' }}"
DESKTOP_MATRIX = f'        os: ["{MACOS_RUNNER}", ubuntu-latest, windows-latest]'


def job_blocks(text):
    jobs = text.partition("\njobs:\n")[2]
    return dict(re.findall(r"(?ms)^  ([a-zA-Z][\w-]*):\n(.*?)(?=^  [^ \n#]|^\S|\Z)", jobs))


def trigger_names(text):
    trigger = text.partition("\non:\n")[2].split("\n\n", 1)[0]
    return set(re.findall(r"(?m)^  ([a-z_]+):", trigger))


def violations(text):
    result = []
    if "pull_request_target" in trigger_names(text):
        result.append("privileged pull request trigger")
    for name, body in job_blocks(text).items():
        condition = re.search(r"(?m)^    if: (.+)$", body)
        # All jobs, including reusable calls, start with the public boundary.
        if not condition or not (condition[1] == PUBLIC or condition[1].startswith(PUBLIC + " && ")):
            result.append(name + ": missing public boundary")
        elif "||" in condition[1] and not (
            condition[1].startswith(PUBLIC + " && (") and condition[1].endswith(")")
            and condition[1].count("(") == 1 and condition[1].count(")") == 1
        ):
            result.append(name + ": public boundary can be bypassed")
        for step in re.split(r"(?m)^      - ", body)[1:]:
            if re.search(r"(?m)^(?:        )?uses: actions/checkout@", step) and not re.search(
                r"(?m)^          persist-credentials: false$", step
            ):
                result.append(name + ": checkout persists credentials")
        runner = re.search(r"(?m)^    runs-on: (.+)$", body)
        if runner and runner[1] not in STANDARD_RUNNERS:
            if runner[1] != "${{ matrix.os }}" or DESKTOP_MATRIX not in body.splitlines():
                result.append(name + ": unapproved hosted runner")
    return result


def literal_upload_files(step, root):
    """Resolve literal paths without relying on outputs from a successful step."""
    setting = re.search(r"(?m)^          path: (.+)$", step)
    if not setting:
        return set()
    patterns = [setting[1]]
    if setting[1] == "|":
        patterns = []
        for line in step[setting.end():].lstrip("\n").splitlines():
            if not line.startswith("            "):
                break
            patterns.append(line.strip())
    files = set()
    for pattern in patterns:
        if "${{" in pattern:
            continue
        for path in root.glob(pattern):
            if path.is_dir():
                files.update(item for item in path.rglob("*") if item.is_file())
            elif path.is_file():
                files.add(path)
    return files


class WorkflowPolicyTest(unittest.TestCase):
    def test_all_jobs_use_free_public_runner_boundary(self):
        for path in sorted([*WORKFLOWS.glob("*.yml"), *WORKFLOWS.glob("*.yaml")]):
            with self.subTest(workflow=path.name):
                text = path.read_text()
                self.assertTrue(job_blocks(text))
                self.assertEqual([], violations(text))

    def test_macos_input_cannot_select_a_runner_outside_the_free_matrix(self):
        workflow = (WORKFLOWS / "desktop-platform.yml").read_text()
        for selection in (
            "${{ inputs.macos_runner }}",
            MACOS_RUNNER.replace("'macos-15' ||", "inputs.macos_runner ||"),
            MACOS_RUNNER.replace("'macos-latest'", "'macos-latest-xlarge'"),
            MACOS_RUNNER.replace("'macos-15' ||", "'macos-15-xlarge' ||"),
        ):
            with self.subTest(selection=selection):
                changed = workflow.replace(MACOS_RUNNER, selection, 1)
                self.assertIn("packaged-clean-room: unapproved hosted runner", violations(changed))

    def test_expensive_workflows_are_not_automatic(self):
        for name in ("desktop-platform", "provider-conformance", "soak",
                     "otel-collector", "persistent-audit", "postgres-physical-recovery",
                     "central-validation"):
            text = (WORKFLOWS / (name + ".yml")).read_text()
            self.assertEqual({"workflow_dispatch"}, trigger_names(text), name)
        for name in ("ci", "security"):
            self.assertNotIn("pull_request_target", trigger_names((WORKFLOWS / (name + ".yml")).read_text()))

    def test_release_runs_full_verification_and_provider_calls_require_opt_in(self):
        release = job_blocks((WORKFLOWS / "release-evidence.yml").read_text())
        self.assertIn("uses: ./.github/workflows/ci.yml", release["verification"])
        self.assertIn("full_validation: true", release["verification"])
        self.assertIn("needs: verification", release["candidate"])
        ci = job_blocks((WORKFLOWS / "ci.yml").read_text())
        for name in ("evaluation", "session-postgres"):
            self.assertIn("inputs.full_validation == true", ci[name])
        self.assertIn("if: matrix.java == '17' && inputs.full_validation != true\n"
                      "        run: python3 evals/evaluation_baseline.py --validate-only", ci["core"])
        provider = (WORKFLOWS / "provider-conformance.yml").read_text()
        self.assertIn("inputs.use_free_provider_quota == true", provider)
        self.assertIn("default: false", provider)
        self.assertNotIn("secrets: inherit", provider)

    def test_extended_reactor_retries_downloads_without_replaying_tests(self):
        jobs = job_blocks((WORKFLOWS / "ci.yml").read_text())
        steps = re.split(r"(?m)^      - ", jobs["core"])[1:]
        reactor = [step for step in steps if step.startswith("name: Verify reactor\n")]
        self.assertEqual(len(reactor), 1)
        step = reactor[0]
        self.assertIn("if: matrix.java != '17'", step)
        command = step.split("        run: >-\n", 1)[1].split()
        self.assertEqual(command, [
            "./mvnw", "-B", "-ntp",
            "-Daether.connector.http.retryHandler.count=5",
            "-Daether.connector.http.retryHandler.interval=15000",
            "-Daether.connector.http.retryHandler.intervalMax=120000",
            "verify",
        ])

        postgres_steps = re.split(r"(?m)^      - ", jobs["session-postgres"])[1:]
        postgres = [step for step in postgres_steps
                    if step.startswith("name: Verify Session schema, concurrency and recovery\n")]
        self.assertEqual(len(postgres), 1)
        postgres_command = postgres[0].split("        run: >-\n", 1)[1].split()
        self.assertEqual(postgres_command[:8], command[:3] + ["-Psession-postgres"] + command[3:])
        self.assertEqual(postgres_command.count("verify"), 1)

    def test_security_cache_keys_follow_the_build_purpose(self):
        jobs = job_blocks((WORKFLOWS / "security.yml").read_text())
        def cache_inputs(job):
            match = re.search(r"(?m)^          cache-dependency-path: \|\n((?: {12}[^\n]+\n)+)", job)
            self.assertIsNotNone(match)
            self.assertIn("cache: maven", job)
            return set(line.strip() for line in match.group(1).splitlines())
        sdk = jobs["codeql-sdk"]
        scan = cache_inputs(jobs["dependency-scan"])
        # Match ordinary SDK CI; an unrelated workflow edit must not cold-start Maven.
        self.assertIn("cache: maven", sdk)
        self.assertNotIn("cache-dependency-path:", sdk)
        self.assertEqual(scan, {"**/pom.xml", "**/.mvn/wrapper/maven-wrapper.properties",
                               "**/.mvn/extensions.xml", "**/.mvn/maven.config",
                               "scripts/release-modules.txt", "scripts/release-artifact-variants.json"})
        scan_steps = re.split(r"(?m)^      - ", jobs["dependency-scan"])[1:]
        fallback = [step for step in scan_steps
                    if step.startswith("name: Reuse matching SDK dependencies on an inventory cache miss\n")]
        self.assertEqual(len(fallback), 1)
        self.assertIn("if: steps.inventory-java.outputs.cache-hit != 'true'", fallback[0])
        self.assertIn("uses: actions/setup-java@", fallback[0])
        self.assertIn("java-version: '17'", fallback[0])
        self.assertIn("cache: maven", fallback[0])
        self.assertNotIn("cache-dependency-path:", fallback[0])
        self.assertNotIn("restore-keys:", jobs["dependency-scan"])
        self.assertIn("-Prelease-artifacts -DskipTests clean package", jobs["dependency-scan"])
        self.assertNotIn("continue-on-error:", jobs["dependency-scan"])
        self.assertNotIn("cache: maven", jobs["codeql"])

    def test_automatic_runs_do_not_cancel_explicit_or_scheduled_validation(self):
        ci = (WORKFLOWS / "ci.yml").read_text()
        security = (WORKFLOWS / "security.yml").read_text()
        for name, workflow in (("ci", ci), ("security", security)):
            with self.subTest(workflow=name):
                routine = "github.event_name == 'pull_request' || (github.event_name == 'push' && github.ref_type != 'tag')"
                self.assertIn("group: " + name + "-${{ github.workflow }}-${{ github.event_name }}-${{ (" + routine + ") && github.ref || github.run_id }}", workflow)
                self.assertIn("cancel-in-progress: ${{ " + routine + " }}", workflow)

    def test_license_exception_is_exact_and_does_not_disable_other_checks(self):
        security = job_blocks((WORKFLOWS / "security.yml").read_text())["dependency-review"]
        self.assertIn("fail-on-severity: moderate", security)
        self.assertIn("fail-on-scopes: runtime, development, unknown", security)
        self.assertIn("license-check: true", security)
        self.assertNotIn("continue-on-error:", security)
        self.assertNotIn("warn-only:", security)
        self.assertNotIn("allow-ghsas:", security)
        self.assertIn("allow-dependencies-licenses: pkg:maven/org.apache.maven.plugins/maven-javadoc-plugin@3.12.0", security)
        self.assertIn("DEPENDENCY_CHANGES: ${{ steps.dependency-review.outputs.dependency-changes }}", security)
        self.assertIn("run: python3 scripts/verify-dependency-license-exceptions.py", security)
        spec = importlib.util.spec_from_file_location("license_exceptions", ROOT / "scripts/verify-dependency-license-exceptions.py")
        guard = importlib.util.module_from_spec(spec)
        spec.loader.exec_module(guard)
        reviewed = {"change_type": "added", "name": guard.COORDINATE,
                    "package_url": guard.PACKAGE + "@" + guard.VERSION, "version": guard.VERSION,
                    "manifest": "pom.xml", "license": guard.LICENSE}
        guard.verify([])
        guard.verify([reviewed])
        guard.verify([dict(reviewed, change_type="removed", version="3.11.2", package_url=guard.PACKAGE)])
        guard.verify([dict(reviewed, name="other:package", package_url="pkg:maven/other/package@1.0")])
        for changed in ({"version": "3.12.1"}, {"package_url": guard.PACKAGE + "@3.12.1"},
                        {"license": "GPL-3.0-only"}, {"manifest": "other/pom.xml"},
                        {"package_url": guard.PACKAGE.upper() + "@3.12.0", "name": ""},
                        {"package_url": "pkg:maven/org.apache.maven.plugins%2Fmaven-javadoc-plugin@4.0", "name": ""}):
            with self.subTest(changed=changed), self.assertRaises(ValueError):
                guard.verify([dict(reviewed, **changed)])
        with self.assertRaises(ValueError):
            guard.verify({})
        with self.assertRaises(ValueError):
            guard.verify([{}])

    def test_project_workflows_consume_the_checkout_upstream_revision(self):
        for file in WORKFLOWS.glob("*.yml"):
            with self.subTest(file=file.name):
                self.assertNotIn("vars.COMPILEFLOW_UPSTREAM_REF", file.read_text())
        for file in ("desktop-platform.yml", "security.yml", "provider-conformance.yml"):
            with self.subTest(file=file):
                workflow = (WORKFLOWS / file).read_text()
                self.assertNotRegex(workflow, r"(?m)^ +compileflow_ref:")
        for file in ("compileflow-upstream.yml", "evaluation-baseline.yml"):
            with self.subTest(file=file):
                workflow = (WORKFLOWS / file).read_text()
                self.assertIn("scripts/verify-paired-sources.py upstream-ref", workflow)
                self.assertIn("ref: ${{ steps.upstream.outputs.ref }}", workflow)

    def test_java_analysis_covers_routine_changes_and_preserves_full_release_scan(self):
        security = job_blocks((WORKFLOWS / "security.yml").read_text())
        sdk = security["codeql-sdk"]
        full = security["codeql"]
        paired = security["paired-product"]
        self.assertIn("    if: " + PUBLIC + "\n", sdk)
        self.assertNotRegex(sdk, r"(?m)^    needs:")
        self.assertIn("build-mode: manual", sdk)
        self.assertIn("./mvnw -B -ntp -DskipTests clean compile", sdk)
        self.assertIn("category: /language:java-kotlin/sdk\n", sdk)
        self.assertIn("    if: " + PUBLIC + "\n", full)
        self.assertNotRegex(full, r"(?m)^    needs:")
        self.assertIn("scripts/verify-paired-sources.py upstream-ref", full)
        self.assertIn("ref: ${{ steps.upstream.outputs.ref }}", full)
        self.assertIn("scripts/verify-paired-sources.py capture", full)
        self.assertIn("scripts/ci/run-paired-maven.sh", full)
        self.assertIn("scripts/verify-paired-sources.py bind", full)
        self.assertIn('-Dmaven.repo.local="$CODEQL_M2"', full)
        self.assertLess(full.index("scripts/verify-paired-sources.py bind"), full.index("name: Initialize CodeQL"))
        self.assertLess(full.index("name: Initialize CodeQL"), full.index("name: Compile Core"))
        self.assertIn("-Pcompileflow-integration,acp,mcp,managed-product,desktop-product-providers", full)
        self.assertIn("category: /language:java-kotlin\n", full)
        for trigger in ("github.event_name == 'schedule'",
                        "github.event_name == 'workflow_dispatch'", "github.ref_type == 'tag'"):
            self.assertIn(trigger, paired)
        self.assertNotIn("github.event_name == 'pull_request'", paired)

    def test_paired_workflow_provisions_separate_close_drain_databases(self):
        body = job_blocks((WORKFLOWS / "compileflow-upstream.yml").read_text())["process-and-durable"]
        for variable, database in (("LONGO_CLOSE_DRAIN_JDBC_URL", "longo_ci_close_drain"),
                                   ("LONGO_CLOSE_DRAIN_APPLICATION_JDBC_URL", "longo_ci_close_drain_application")):
            self.assertIn(f"{variable}: jdbc:postgresql://127.0.0.1:5432/{database}\n", body)
            self.assertIn(f'createdb" -h 127.0.0.1 -U postgres {database}\n', body)
        self.assertIn("LONGO_CLOSE_DRAIN_USER: postgres", body)
        self.assertIn("LONGO_CLOSE_DRAIN_PASSWORD: postgres", body)

    def test_rejects_private_override_and_nonstandard_runner(self):
        text = (WORKFLOWS / "ci.yml").read_text()
        self.assertTrue(violations(text.replace(PUBLIC, "true", 1)))
        self.assertTrue(violations(text.replace(PUBLIC, PUBLIC + " && false || true", 1)))
        self.assertTrue(violations(text.replace("runs-on: ubuntu-latest", "runs-on: self-hosted", 1)))
        self.assertTrue(violations(text.replace("runs-on: ubuntu-latest", "runs-on: ubuntu-32-core", 1)))
        self.assertTrue(violations(text.replace("  pull_request:", "  pull_request_target:", 1)))

    def test_paired_archive_includes_the_xml_paths_from_the_verified_manifest(self):
        body = job_blocks((WORKFLOWS / "compileflow-upstream.yml").read_text())["process-and-durable"]
        steps = re.split(r"(?m)^      - ", body)
        verify = next(step for step in steps if "--output target/paired-source-evidence.json" in step)
        upload = next(step for step in steps if "name: Preserve CompileFlow integration evidence" in step)
        self.assertIn("id: verified_evidence", verify)
        self.assertIn("echo 'reports<<EOF'", verify)
        self.assertIn("jq -er '.evidence[].reports[].path' target/paired-source-evidence.json", verify)
        self.assertIn('} >> "$GITHUB_OUTPUT"', verify)
        self.assertIn("${{ steps.verified_evidence.outputs.reports }}", upload.split("path: |", 1)[1])
        self.assertIn("if: always()", upload)

    def test_paired_archive_retains_required_xml_without_verified_outputs(self):
        body = job_blocks((WORKFLOWS / "compileflow-upstream.yml").read_text())["process-and-durable"]
        upload = next(step for step in re.split(r"(?m)^      - ", body)
                      if "name: Preserve CompileFlow integration evidence" in step)
        spec = importlib.util.spec_from_file_location("paired_archive", ROOT / "scripts/verify-paired-sources.py")
        paired = importlib.util.module_from_spec(spec)
        spec.loader.exec_module(paired)
        with tempfile.TemporaryDirectory() as directory:
            root = Path(directory)
            expected = set()
            for schema, (_, required) in paired.REPORT_LOCATIONS.items():
                for name in required:
                    report = root / paired.report_directory(schema, name) / ("TEST-" + name + ".xml")
                    report.parent.mkdir(parents=True, exist_ok=True)
                    report.write_text("<testsuite/>")
                    expected.add(report)
            unrelated = root / "longo-api/target/private-settings.xml"
            unrelated.write_text("not a test report")
            archived = literal_upload_files(upload, root)
            self.assertEqual(expected, archived & expected)
            self.assertNotIn(unrelated, archived)

    def test_release_consumer_archive_is_uploaded_on_success_and_failure(self):
        body = job_blocks((WORKFLOWS / "release-evidence.yml").read_text())["candidate"]
        steps = re.split(r"(?m)^      - ", body)
        consumer = next(i for i, step in enumerate(steps) if "sh scripts/verify-release-consumer.sh" in step)
        uploads = [step for step in steps[consumer + 1:] if "uses: actions/upload-artifact@" in step]
        candidate = next(step for step in uploads if "name: longo-${{ github.run_id }}\n" in step)
        self.assertNotRegex(candidate, r"(?m)^        if:")
        spec = importlib.util.spec_from_file_location("consumer_archive", ROOT / "scripts/release_artifacts.py")
        artifacts = importlib.util.module_from_spec(spec)
        spec.loader.exec_module(artifacts)
        for exit_code in (0, 7):
            with self.subTest(consumer_exit=exit_code), tempfile.TemporaryDirectory() as directory:
                root = Path(directory)
                source = root / "consumer-source"
                source.mkdir()
                (source / "minimal-runtime.exit").write_text(str(exit_code))
                (source / "minimal-runtime.stdout").write_text("consumer output")
                result = artifacts.export_consumer_evidence(root, source, "1.2.3", exit_code)
                receipt = Path(result["archiveReceipt"])
                expected = {path for path in receipt.parent.rglob("*") if path.is_file()}
                archived = set()
                for upload in uploads:
                    condition = re.search(r"(?m)^        if: (.+)$", upload)
                    if ((condition is None and exit_code == 0)
                            or (condition and condition[1] in {"always()", "${{ always() }}"})):
                        archived.update(literal_upload_files(upload, root))
                self.assertIn(receipt, archived)
                self.assertEqual(expected, archived & expected)

    def test_tagged_source_is_packaged_uploaded_and_attested(self):
        candidate = job_blocks((WORKFLOWS / "release-evidence.yml").read_text())["candidate"]
        steps = re.split(r"(?m)^      - ", candidate)
        package = next(step for step in steps if "scripts/package-source-release.sh" in step)
        upload = next(step for step in steps if "name: longo-source-${{ github.run_id }}" in step)
        attest = next(step for step in steps if "uses: actions/attest@" in step)
        for step in (package, upload, attest):
            self.assertIn("if: github.ref_type == 'tag'", step)
        self.assertIn("ALLOW_SNAPSHOT_RELEASE: '0'", package)
        self.assertIn('RELEASE_TAG: ${{ github.ref_name }}', package)
        self.assertIn('"$RUNNER_TEMP/release-source/longo-${RELEASE_TAG#v}-source.tar.gz" "$RELEASE_TAG"', package)
        self.assertIn("uses: actions/upload-artifact@", upload)
        self.assertIn("path: ${{ runner.temp }}/release-source/", upload)
        self.assertIn("if-no-files-found: error", upload)
        subjects = attest.split("subject-path: |", 1)[1].strip().splitlines()
        self.assertEqual(["target/release-staging/*", "${{ runner.temp }}/release-source/*"],
                         [line.strip() for line in subjects])

    def test_release_and_central_compare_the_tested_candidate_before_consumption(self):
        for workflow, job in (("release-evidence.yml", "candidate"), ("central-validation.yml", "verify")):
            with self.subTest(workflow=workflow):
                body = job_blocks((WORKFLOWS / workflow).read_text())[job]
                steps = re.split(r"(?m)^      - ", body)
                gate = next(i for i, step in enumerate(steps)
                            if "run: sh scripts/verify-release-reproducibility.sh --compare-tested-candidate\n" in step)
                self.assertIn("-Prelease-artifacts clean verify", steps[gate - 1])
                for action in ("sh scripts/verify-release-consumer.sh", "uses: actions/upload-artifact@"):
                    self.assertLess(gate, next(i for i, step in enumerate(steps) if action in step))
                if workflow == "release-evidence.yml":
                    self.assertIn("ALLOW_SNAPSHOT_RELEASE: ${{ github.ref_type == 'tag' && '0' || '1' }}", steps[gate])
                    self.assertLess(gate, next(i for i, step in enumerate(steps) if "uses: actions/attest@" in step))


if __name__ == "__main__":
    unittest.main()
