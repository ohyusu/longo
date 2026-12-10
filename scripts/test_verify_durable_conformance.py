"""Negative contracts for the release evidence gate (no database required)."""

import importlib.util
import os
from pathlib import Path
import tempfile
import unittest
from unittest.mock import patch
import xml.etree.ElementTree as ET

SPEC = importlib.util.spec_from_file_location("durable_evidence", Path(__file__).with_name("verify-durable-conformance.py"))
EVIDENCE = importlib.util.module_from_spec(SPEC)
SPEC.loader.exec_module(EVIDENCE)


class EvidenceGateTest(unittest.TestCase):
    def setUp(self):
        self.directory = tempfile.TemporaryDirectory()
        self.addCleanup(self.directory.cleanup)
        self.path = Path(self.directory.name) / "TEST-contract.xml"
        self.suite = ET.Element("testsuite", name="Contract", tests="2", failures="0", errors="0", skipped="0")
        for index in (1, 2):
            ET.SubElement(self.suite, "testcase", classname="Contract", name=f"matrix(Mode)[{index}]")

    def check(self):
        ET.ElementTree(self.suite).write(self.path)
        return EVIDENCE.verify_report(self.path, "Contract", {"matrix": 2}, 1)

    def test_complete_matrix_passes(self):
        self.assertEqual(self.check()[0]["tests"], 2)

    def test_missing_backend_rejected(self):
        self.suite.remove(self.suite[-1])
        self.suite.set("tests", "1")
        with self.assertRaisesRegex(ValueError, "expected 2"):
            self.check()

    def test_wrong_parameter_index_rejected(self):
        self.suite[-1].set("name", "matrix(Mode)[3]")
        with self.assertRaisesRegex(ValueError, "incomplete parameter"):
            self.check()

    def test_skip_failure_and_flake_rejected_even_with_zero_summary(self):
        for tag in ("skipped", "failure", "error", "flakyFailure", "rerunError"):
            with self.subTest(tag=tag):
                marker = ET.SubElement(self.suite[0], tag)
                with self.assertRaisesRegex(ValueError, "failed, skipped or retried"):
                    self.check()
                self.suite[0].remove(marker)

    def test_duplicate_or_foreign_case_rejected(self):
        self.suite[-1].set("name", self.suite[0].get("name"))
        with self.assertRaisesRegex(ValueError, "duplicate or foreign"):
            self.check()

    def test_summary_mismatch_rejected(self):
        self.suite.set("tests", "3")
        with self.assertRaisesRegex(ValueError, "inconsistent"):
            self.check()

    def test_zero_test_success_report_rejected(self):
        self.suite.clear()
        self.suite.attrib.update(name="Contract", tests="0", failures="0", errors="0", skipped="0")
        with self.assertRaisesRegex(ValueError, "empty testcase count"):
            self.check()

    def test_stale_report_rejected(self):
        self.check()
        os.utime(self.path, (1, 1))
        with self.assertRaisesRegex(ValueError, "stale"):
            EVIDENCE.verify_report(self.path, "Contract", {"matrix": 2}, 2)

    def test_missing_report_rejected(self):
        with self.assertRaisesRegex(ValueError, "missing"):
            EVIDENCE.verify_report(self.path, "Contract", {"matrix": 2}, 1)

    def test_recovery_authority_matrix_cannot_be_missing_skipped_or_replaced(self):
        methods = EVIDENCE.REQUIRED["BusinessToolRecoveryConformanceTest"]
        required = "revokedRecoveryAuthorityPreservesCommittedFactsAndRetriesOriginalResult"
        self.assertEqual(methods[required], 2)
        for fault in ("missing", "skipped", "replaced"):
            with self.subTest(fault=fault):
                suite = ET.Element("testsuite", name="Recovery", tests=str(sum(methods.values())),
                                   failures="0", errors="0", skipped="0")
                for name, count in methods.items():
                    for index in range(1, count + 1):
                        ET.SubElement(suite, "testcase", classname="Recovery", name=f"{name}(Mode)[{index}]")
                ET.ElementTree(suite).write(self.path)
                EVIDENCE.verify_report(self.path, "Recovery", methods, 1)
                case = next(case for case in suite.findall("testcase")
                            if case.get("name") == required + "(Mode)[2]")
                if fault == "missing":
                    suite.remove(case)
                    suite.set("tests", str(sum(methods.values()) - 1))
                elif fault == "skipped":
                    ET.SubElement(case, "skipped")
                else:
                    case.set("name", "unrelatedPassingCase(Mode)[2]")
                ET.ElementTree(suite).write(self.path)
                with self.assertRaises(ValueError):
                    EVIDENCE.verify_report(self.path, "Recovery", methods, 1)

    def test_fault_matrix_requires_every_original_receipt_restoration_case(self):
        methods = EVIDENCE.REQUIRED["DurableAgentEvidenceFaultConformanceTest"]
        required = "restoredOriginalReceiptContentCanConfirmTheOriginalEffect"
        self.assertEqual(methods[required], 8)
        self.assertEqual(methods["faultInjectorLosesOnlyCommittedReceiptAcknowledgement"], 1)
        self.assertEqual(sum(methods.values()), 36)
        suite = ET.Element("testsuite", name="FaultContract", tests=str(sum(methods.values())),
                           failures="0", errors="0", skipped="0")
        for name, count in methods.items():
            for index in range(1, count + 1):
                case = name + ("()" if count == 1 else f"(Mode)[{index}]")
                ET.SubElement(suite, "testcase", classname="FaultContract", name=case)
        ET.ElementTree(suite).write(self.path)
        EVIDENCE.verify_report(self.path, "FaultContract", methods, 1)
        restored = next(case for case in suite.findall("testcase")
                        if case.get("name").startswith(required) and case.get("name").endswith("[8]"))
        ET.SubElement(restored, "skipped")
        ET.ElementTree(suite).write(self.path)
        with self.assertRaises(ValueError):
            EVIDENCE.verify_report(self.path, "FaultContract", methods, 1)
        suite.remove(restored)
        suite.set("tests", str(sum(methods.values()) - 1))
        ET.ElementTree(suite).write(self.path)
        with self.assertRaises(ValueError):
            EVIDENCE.verify_report(self.path, "FaultContract", methods, 1)

    def test_accounting_rejection_contract_cannot_be_missing_or_skipped(self):
        methods = EVIDENCE.REQUIRED["ModelAttemptAccountingConformanceTest"]
        required = "rejectedUsageChargeDoesNotChangeThePersistentBillingView"
        self.assertEqual(methods[required], 1)
        suite = ET.Element("testsuite", name="Accounting", tests=str(sum(methods.values())),
                           failures="0", errors="0", skipped="0")
        for name, count in methods.items():
            for index in range(1, count + 1):
                case_name = name + ("()" if count == 1 else f"(Mode)[{index}]")
                case = ET.SubElement(suite, "testcase", classname="Accounting", name=case_name)
                if name == required:
                    rejection = case
        ET.ElementTree(suite).write(self.path)
        EVIDENCE.verify_report(self.path, "Accounting", methods, 1)
        skipped = ET.SubElement(rejection, "skipped")
        ET.ElementTree(suite).write(self.path)
        with self.assertRaisesRegex(ValueError, "failed, skipped or retried"):
            EVIDENCE.verify_report(self.path, "Accounting", methods, 1)
        rejection.remove(skipped)
        suite.remove(rejection)
        suite.set("tests", str(sum(methods.values()) - 1))
        ET.ElementTree(suite).write(self.path)
        with self.assertRaisesRegex(ValueError, "expected 1"):
            EVIDENCE.verify_report(self.path, "Accounting", methods, 1)


class ApplicationEvidenceGateTest(unittest.TestCase):
    def setUp(self):
        self.directory = tempfile.TemporaryDirectory()
        self.addCleanup(self.directory.cleanup)
        self.root = Path(self.directory.name)
        self.environment = patch.dict(os.environ, {
            "LONGO_DURABLE_TEST_URL": "jdbc:postgresql://localhost:5432/contracts",
            "LONGO_PROTOCOL_TEST_URL": "jdbc:postgresql://localhost:5432/protocol",
            "LONGO_ADMISSION_CRASH_TEST_URL": "jdbc:postgresql://localhost:5432/admission_crash",
            "LONGO_DURABLE_APPLICATION_TEST_URL": "jdbc:postgresql://localhost:5432/application",
            "LONGO_SCOPED_TEST_URL": "jdbc:postgresql://localhost:5432/scoped",
            **{variable: f"jdbc:postgresql://localhost:5432/managed_{index}"
               for index, variable in enumerate((*EVIDENCE.MANAGED_DATABASE_CONTRACTS.values(),
                                                 *EVIDENCE.CLOSE_DRAIN_DATABASES))},
        })
        self.environment.start()
        self.addCleanup(self.environment.stop)
        jars = []
        for name in ("compileflow-durable-runtime", "compileflow-durable-postgresql", "compileflow-tbbpm"):
            jar = self.root / (name + "-2.0.0-SNAPSHOT.jar")
            jar.write_bytes(name.encode())
            jars.append(str(jar))
        self.classpath = os.pathsep.join(jars)
        for name, methods in EVIDENCE.REQUIRED.items():
            self.write_suite(name, methods)
        self.write_session_suite()
        self.write_close_drain_suite()
        for class_name, (_, methods) in EVIDENCE.SHARED_REQUEST_REQUIRED.items():
            self.write_shared_suite(class_name, methods)

    def write_close_drain_suite(self):
        class_name = EVIDENCE.CLOSE_DRAIN_CLASS
        path = self.root / EVIDENCE.CLOSE_DRAIN_REPORTS / ("TEST-" + class_name + ".xml")
        path.parent.mkdir(parents=True, exist_ok=True)
        suite = ET.Element("testsuite", name=class_name, tests=str(sum(EVIDENCE.CLOSE_DRAIN_REQUIRED.values())),
                           failures="0", errors="0", skipped="0")
        properties = ET.SubElement(suite, "properties")
        ET.SubElement(properties, "property", name="java.class.path", value=self.classpath)
        for method in EVIDENCE.CLOSE_DRAIN_REQUIRED:
            ET.SubElement(suite, "testcase", classname=class_name, name=method)
        ET.ElementTree(suite).write(path)
        return path, suite

    def write_shared_suite(self, class_name, methods):
        path = self.root / EVIDENCE.SHARED_REQUEST_REQUIRED[class_name][0] / ("TEST-" + class_name + ".xml")
        path.parent.mkdir(parents=True, exist_ok=True)
        suite = ET.Element("testsuite", name=class_name, tests=str(sum(methods.values())),
                           failures="0", errors="0", skipped="0")
        for method in methods:
            ET.SubElement(suite, "testcase", classname=class_name, name=method)
        ET.ElementTree(suite).write(path)
        return path, suite

    def write_session_suite(self):
        path = self.root / EVIDENCE.SESSION_REPORTS / ("TEST-" + EVIDENCE.SESSION_CLASS + ".xml")
        path.parent.mkdir(parents=True, exist_ok=True)
        suite = ET.Element("testsuite", name=EVIDENCE.SESSION_CLASS,
                           tests=str(sum(EVIDENCE.SESSION_REQUIRED.values())),
                           failures="0", errors="0", skipped="0")
        properties = ET.SubElement(suite, "properties")
        for name, value in {
            "longo.test.postgres.allowClean": "true",
            "longo.test.postgres.url": "jdbc:postgresql://localhost:5432/session",
            "longo.test.postgres.database": "session",
        }.items():
            ET.SubElement(properties, "property", name=name, value=value)
        for method in EVIDENCE.SESSION_REQUIRED:
            ET.SubElement(suite, "testcase", classname=EVIDENCE.SESSION_CLASS, name=method)
        ET.ElementTree(suite).write(path)
        return path, suite

    def write_suite(self, name, methods):
        identity = EVIDENCE.PACKAGE + name
        path = self.root / EVIDENCE.REPORTS / ("TEST-" + identity + ".xml")
        path.parent.mkdir(parents=True, exist_ok=True)
        suite = ET.Element("testsuite", name=identity, tests=str(sum(methods.values())),
                           failures="0", errors="0", skipped="0")
        properties = ET.SubElement(suite, "properties")
        ET.SubElement(properties, "property", name="java.class.path", value=self.classpath)
        for method, count in methods.items():
            for index in range(1, count + 1):
                case_name = method + ("()" if count == 1 else f"(Mode)[{index}]")
                ET.SubElement(suite, "testcase", classname=identity, name=case_name)
        ET.ElementTree(suite).write(path)
        return path, suite

    def test_application_history_queue_and_background_are_required_with_original_contracts(self):
        self.assertEqual(set(EVIDENCE.REQUIRED_APPLICATION), {
            "PostgresDurableAgentHistoryConformanceTest", "PostgresDurableApplicationConformanceTest",
            "SubmissionQueueConformanceTest", "BackgroundDeliveryConformanceTest",
            "PostgresAdmissionRetryConformanceTest"})
        self.assertEqual(sum(sum(methods.values()) for methods in EVIDENCE.REQUIRED_APPLICATION.values()), 56)
        self.assertEqual(EVIDENCE.REQUIRED_APPLICATION["PostgresDurableApplicationConformanceTest"][
            "queuedInputsSurviveRestartAndEachUsesHistoryOfThePrecedingAppliedRun"], 2)
        result = EVIDENCE.verify(self.root, 1)
        self.assertEqual(result["tests"], sum(sum(methods.values()) for methods in EVIDENCE.REQUIRED.values())
                         + sum(EVIDENCE.SESSION_REQUIRED.values()) + sum(EVIDENCE.CLOSE_DRAIN_REQUIRED.values())
                         + sum(sum(methods.values()) for _, methods in EVIDENCE.SHARED_REQUEST_REQUIRED.values()))
        self.assertEqual(result["databaseTests"], sum(sum(methods.values()) for methods in EVIDENCE.REQUIRED.values())
                         + sum(EVIDENCE.SESSION_REQUIRED.values()) + sum(EVIDENCE.CLOSE_DRAIN_REQUIRED.values()))
        self.assertEqual(result["sharedRequestTests"], 28)
        self.assertEqual(sum(EVIDENCE.SESSION_REQUIRED.values()), 16)
        self.assertIn("AtomicAdmissionProjectionConformanceTest", EVIDENCE.REQUIRED)
        self.assertIn("PostgresRestoreDrillConformanceTest", EVIDENCE.REQUIRED)

    def test_approved_business_recovery_requires_both_backends(self):
        name = "EnterpriseBusinessWorkflowConformanceTest"
        methods = EVIDENCE.REQUIRED[name]
        required = "approvedSqlMutationReconcilesAfterCommitAcknowledgementLossWithoutAnotherDispatch"
        self.assertEqual(methods[required], 2)
        for mutation in ("remove", "skip"):
            with self.subTest(mutation=mutation):
                path, suite = self.write_suite(name, methods)
                case = next(case for case in suite.findall("testcase")
                            if case.get("name", "").startswith(required) and case.get("name").endswith("[2]"))
                if mutation == "remove":
                    suite.remove(case)
                    suite.set("tests", str(int(suite.get("tests")) - 1))
                else:
                    ET.SubElement(case, "skipped")
                ET.ElementTree(suite).write(path)
                with self.assertRaises(ValueError):
                    EVIDENCE.verify(self.root, 1)

    def test_every_shared_request_contract_is_required_and_cannot_be_skipped(self):
        self.assertEqual(28, sum(sum(methods.values()) for _, methods in EVIDENCE.SHARED_REQUEST_REQUIRED.values()))
        for class_name, (_, methods) in EVIDENCE.SHARED_REQUEST_REQUIRED.items():
            for method in methods:
                for mutation in ("remove", "skip"):
                    with self.subTest(suite=class_name, method=method, mutation=mutation):
                        path, suite = self.write_shared_suite(class_name, methods)
                        case = next(case for case in suite.findall("testcase") if case.get("name") == method)
                        if mutation == "remove":
                            suite.remove(case)
                            suite.set("tests", str(len(methods) - 1))
                        else:
                            ET.SubElement(case, "skipped")
                            suite.set("skipped", "1")
                        ET.ElementTree(suite).write(path)
                        with self.assertRaisesRegex(ValueError, "expected 1|failed, skipped or retried"):
                            EVIDENCE.verify(self.root, 1)
                        self.write_shared_suite(class_name, methods)

    def test_foreign_prepared_rejection_must_run_and_not_skip(self):
        name = "AtomicAdmissionProjectionConformanceTest"
        methods = EVIDENCE.REQUIRED[name]
        required = "foreignEnginePreparedIsRejectedBeforeAnyReceiptOrInputWrite"
        for skipped in (False, True):
            with self.subTest(skipped=skipped):
                path, suite = self.write_suite(name, methods)
                case = next(case for case in suite.findall("testcase") if case.get("name") == required + "()")
                if skipped:
                    ET.SubElement(case, "skipped")
                    suite.set("skipped", "1")
                else:
                    suite.remove(case)
                    suite.set("tests", str(sum(methods.values()) - 1))
                ET.ElementTree(suite).write(path)
                with self.assertRaises(ValueError):
                    EVIDENCE.verify_report(path, EVIDENCE.PACKAGE + name, methods, 1)

    def test_retry_winner_requires_both_settlement_states_and_history_policies(self):
        methods = EVIDENCE.REQUIRED_APPLICATION["PostgresAdmissionRetryConformanceTest"]
        self.assertEqual(methods["concurrentOriginalCommandReturnsWinnerBeforeOrAfterSettlement"], 4)

    def test_invalid_history_head_requires_both_positive_and_zero_history_budget(self):
        name = "PostgresDurableApplicationConformanceTest"
        methods = EVIDENCE.REQUIRED_APPLICATION[name]
        required = "fixedHeadInsideSettledRunIsRejectedAndNextQueuedInputProceedsEvenWithoutHistoryBudget"
        self.assertEqual(methods[required], 2)
        path, suite = self.write_suite(name, methods)
        cases = [case for case in suite.findall("testcase") if case.get("name").startswith(required + "(")]
        suite.remove(cases[-1])
        suite.set("tests", str(sum(methods.values()) - 1))
        ET.ElementTree(suite).write(path)
        with self.assertRaisesRegex(ValueError, "expected 2 passed invocations"):
            EVIDENCE.verify_report(path, EVIDENCE.PACKAGE + name, methods, 1)

    def test_no_new_required_suite_can_be_missing(self):
        for name, methods in EVIDENCE.REQUIRED_APPLICATION.items():
            with self.subTest(suite=name):
                path, _ = self.write_suite(name, methods)
                path.unlink()
                with self.assertRaisesRegex(ValueError, "missing or stale report"):
                    EVIDENCE.verify(self.root, 1)
                self.write_suite(name, methods)

    def test_no_required_application_case_can_be_replaced_by_unrelated_passing_count(self):
        for name, methods in EVIDENCE.REQUIRED_APPLICATION.items():
            for method in methods:
                with self.subTest(suite=name, method=method):
                    path, suite = self.write_suite(name, methods)
                    next(case for case in suite.findall("testcase") if case.get("name").startswith(method + "(")) \
                        .set("name", "unrelatedPassingReplacement()")
                    ET.ElementTree(suite).write(path)
                    with self.assertRaisesRegex(ValueError, "expected .* passed invocations"):
                        EVIDENCE.verify_report(path, EVIDENCE.PACKAGE + name, methods, 1)
            self.write_suite(name, methods)

    def test_conditional_application_skip_is_not_release_credit(self):
        for name, methods in EVIDENCE.REQUIRED_APPLICATION.items():
            with self.subTest(suite=name):
                path, suite = self.write_suite(name, methods)
                ET.SubElement(suite.find("testcase"), "skipped", message="environment unavailable")
                suite.set("skipped", "1")
                ET.ElementTree(suite).write(path)
                with self.assertRaisesRegex(ValueError, "failed, skipped or retried"):
                    EVIDENCE.verify(self.root, 1)
                self.write_suite(name, methods)

    def test_dedicated_application_database_is_mandatory_and_cannot_alias_by_query_parameters(self):
        for value, message in [
            ("", "LONGO_DURABLE_APPLICATION_TEST_URL"),
            ("jdbc:postgresql://localhost:5432/contracts", "must be separate"),
            ("jdbc:postgresql://localhost:5432/protocol?sslmode=disable", "must be separate"),
        ]:
            with self.subTest(value=value), patch.dict(os.environ, {"LONGO_DURABLE_APPLICATION_TEST_URL": value}):
                with self.assertRaisesRegex(ValueError, message):
                    EVIDENCE.verify(self.root, 1)

    def test_scoped_host_database_is_mandatory_and_separate_from_every_other_test_domain(self):
        for value, message in [
            ("", "LONGO_SCOPED_TEST_URL"),
            ("jdbc:mysql://localhost:3306/scoped", "LONGO_SCOPED_TEST_URL"),
            ("jdbc:postgresql://localhost:5432/contracts", "must be separate"),
            ("jdbc:postgresql://localhost:5432/protocol?sslmode=disable", "must be separate"),
            ("jdbc:postgresql://localhost:5432/application/", "must be separate"),
        ]:
            with self.subTest(value=value), patch.dict(os.environ, {"LONGO_SCOPED_TEST_URL": value}):
                with self.assertRaisesRegex(ValueError, message):
                    EVIDENCE.verify(self.root, 1)

    def test_admission_crash_database_is_mandatory_and_cannot_share_another_contract_database(self):
        for value, message in [
            ("", "LONGO_ADMISSION_CRASH_TEST_URL"),
            ("jdbc:mysql://localhost:3306/admission_crash", "LONGO_ADMISSION_CRASH_TEST_URL"),
            ("jdbc:postgresql://localhost:5432/contracts", "must be separate"),
            ("jdbc:postgresql://localhost:5432/protocol?sslmode=disable", "must be separate"),
            ("jdbc:postgresql://localhost:5432/application/", "must be separate"),
            ("jdbc:postgresql://localhost:5432/scoped", "must be separate"),
        ]:
            with self.subTest(value=value), patch.dict(os.environ, {"LONGO_ADMISSION_CRASH_TEST_URL": value}):
                with self.assertRaisesRegex(ValueError, message):
                    EVIDENCE.verify(self.root, 1)

    def test_managed_contract_databases_are_required_and_independent(self):
        variables = tuple(EVIDENCE.MANAGED_DATABASE_CONTRACTS.values())
        self.assertEqual(10, len(variables))
        self.assertEqual(10, len(set(variables)))
        for variable in variables:
            for value in ("", "jdbc:mysql://localhost:3306/managed",
                          os.environ["LONGO_DURABLE_TEST_URL"] + "?sslmode=disable"):
                with self.subTest(variable=variable, url=value), patch.dict(os.environ, {variable: value}):
                    with self.assertRaisesRegex(ValueError, variable):
                        EVIDENCE.verify(self.root, 1)
        with patch.dict(os.environ, {variables[1]: os.environ[variables[0]] + "?sslmode=disable"}):
            with self.assertRaisesRegex(ValueError, "must be separate"):
                EVIDENCE.verify(self.root, 1)

    def test_close_drain_requires_both_independent_databases_and_all_six_cases(self):
        self.assertEqual(6, sum(EVIDENCE.CLOSE_DRAIN_REQUIRED.values()))
        for variable in EVIDENCE.CLOSE_DRAIN_DATABASES:
            with patch.dict(os.environ, {variable: ""}):
                with self.assertRaisesRegex(ValueError, variable):
                    EVIDENCE.verify(self.root, 1)
        first, second = EVIDENCE.CLOSE_DRAIN_DATABASES
        with patch.dict(os.environ, {second: os.environ[first] + "?sslmode=disable"}):
            with self.assertRaisesRegex(ValueError, "must be separate"):
                EVIDENCE.verify(self.root, 1)
        path, suite = self.write_close_drain_suite()
        path.unlink()
        with self.assertRaisesRegex(ValueError, "missing or stale report"):
            EVIDENCE.verify(self.root, 1)
        path, suite = self.write_close_drain_suite()
        ET.SubElement(suite.find("testcase"), "skipped", message="database unavailable")
        suite.set("skipped", "1")
        ET.ElementTree(suite).write(path)
        with self.assertRaisesRegex(ValueError, "failed, skipped or retried"):
            EVIDENCE.verify(self.root, 1)

    def test_managed_contracts_cannot_be_omitted_or_skipped(self):
        classes = EVIDENCE.MANAGED_DATABASE_CONTRACTS
        self.assertEqual(30, sum(sum(EVIDENCE.REQUIRED[name].values()) for name in classes))
        for name in classes:
            methods = EVIDENCE.REQUIRED[name]
            with self.subTest(suite=name):
                path, suite = self.write_suite(name, methods)
                path.unlink()
                with self.assertRaisesRegex(ValueError, "missing or stale report"):
                    EVIDENCE.verify(self.root, 1)
                path, suite = self.write_suite(name, methods)
                ET.SubElement(suite.find("testcase"), "skipped", message="environment unavailable")
                suite.set("skipped", "1")
                ET.ElementTree(suite).write(path)
                with self.assertRaisesRegex(ValueError, "failed, skipped or retried"):
                    EVIDENCE.verify(self.root, 1)
                self.write_suite(name, methods)

    def test_ci_job_contract_requires_both_execution_modes(self):
        name = "CiJobToolConformanceTest"
        methods = EVIDENCE.REQUIRED[name]
        self.assertEqual(4, len(methods))
        self.assertEqual({2}, set(methods.values()))
        path, suite = self.write_suite(name, methods)
        case = next(case for case in suite.findall("testcase") if "[2]" in case.get("name", ""))
        suite.remove(case)
        suite.set("tests", "7")
        ET.ElementTree(suite).write(path)
        with self.assertRaises(ValueError):
            EVIDENCE.verify(self.root, 1)

    def test_both_admission_commit_crash_cuts_must_run_without_skip(self):
        name = "AtomicAdmissionCrashConformanceTest"
        methods = EVIDENCE.REQUIRED[name]
        self.assertEqual(methods, {
            "forcedDeathBeforeOrAfterCommitRecoversOriginalIntentWithoutDuplicateAdmission": 2,
        })
        for index in (1, 2):
            for mutation in ("remove", "skip"):
                with self.subTest(index=index, mutation=mutation):
                    path, suite = self.write_suite(name, methods)
                    case = next(case for case in suite.findall("testcase")
                                if case.get("name").endswith(f"[{index}]"))
                    if mutation == "remove":
                        suite.remove(case)
                        suite.set("tests", "1")
                    else:
                        ET.SubElement(case, "skipped")
                        suite.set("skipped", "1")
                    ET.ElementTree(suite).write(path)
                    with self.assertRaises(ValueError):
                        EVIDENCE.verify(self.root, 1)

    def test_disabled_session_profile_cannot_pass_by_omitting_its_report(self):
        path, _ = self.write_session_suite()
        path.unlink()
        with self.assertRaisesRegex(ValueError, "missing or stale report"):
            EVIDENCE.verify(self.root, 1)

    def test_every_session_contract_is_required_and_cannot_be_skipped(self):
        for method in EVIDENCE.SESSION_REQUIRED:
            with self.subTest(method=method):
                path, suite = self.write_session_suite()
                case = next(case for case in suite.findall("testcase") if case.get("name") == method)
                marker = ET.SubElement(case, "skipped", message="profile unavailable")
                ET.ElementTree(suite).write(path)
                with self.assertRaisesRegex(ValueError, "failed, skipped or retried"):
                    EVIDENCE.verify(self.root, 1)
                case.remove(marker)
                case.set("name", "unrelatedPassingReplacement")
                ET.ElementTree(suite).write(path)
                with self.assertRaisesRegex(ValueError, "expected .* passed invocations"):
                    EVIDENCE.verify(self.root, 1)

    def test_session_report_must_record_explicit_isolated_database_configuration(self):
        for name, value in [
            ("longo.test.postgres.allowClean", "false"),
            ("longo.test.postgres.url", "jdbc:h2:mem:session"),
            ("longo.test.postgres.database", ""),
        ]:
            with self.subTest(name=name):
                path, suite = self.write_session_suite()
                prop = next(prop for prop in suite.findall("properties/property") if prop.get("name") == name)
                prop.set("value", value)
                ET.ElementTree(suite).write(path)
                with self.assertRaises(ValueError):
                    EVIDENCE.verify(self.root, 1)


class LocalSandboxEvidenceGateTest(unittest.TestCase):
    def setUp(self):
        self.directory = tempfile.TemporaryDirectory()
        self.addCleanup(self.directory.cleanup)
        self.root = Path(self.directory.name)
        self.path = self.root / EVIDENCE.LOCAL_SANDBOX_REPORTS / ("TEST-" + EVIDENCE.LOCAL_SANDBOX_CLASS + ".xml")
        self.path.parent.mkdir(parents=True)

    def platform_report(self, platform):
        suite = ET.Element("testsuite", name=EVIDENCE.LOCAL_SANDBOX_CLASS,
                           tests="11", failures="0", errors="0", skipped="1")
        properties = ET.SubElement(suite, "properties")
        ET.SubElement(properties, "property", name="os.name", value="Linux" if platform == "Linux" else "Mac OS X")
        ET.SubElement(properties, "property", name="longo.test.requireLocalSandbox", value="true")
        for method, count in EVIDENCE.LOCAL_SANDBOX_COMMON.items():
            for index in range(1, count + 1):
                name = method if count == 1 else f"{method}(String)[{index}]"
                ET.SubElement(suite, "testcase", classname=EVIDENCE.LOCAL_SANDBOX_CLASS, name=name)
        for target, method in EVIDENCE.LOCAL_SANDBOX_PLATFORM_METHODS.items():
            case = ET.SubElement(suite, "testcase", classname=EVIDENCE.LOCAL_SANDBOX_CLASS, name=method)
            if target != platform:
                ET.SubElement(case, "skipped", message="opposite platform")
        return suite

    def check(self, suite, platform):
        ET.ElementTree(suite).write(self.path)
        return EVIDENCE.verify_local_sandbox(self.root, 1, platform)

    def test_each_platform_requires_its_exact_methods_and_only_allows_opposite_skip(self):
        for platform in EVIDENCE.LOCAL_SANDBOX_PLATFORM_METHODS:
            with self.subTest(platform=platform):
                result = self.check(self.platform_report(platform), platform)
                self.assertEqual((result["tests"], result["passed"], result["skipped"]), (11, 10, 1))
                self.assertIn(EVIDENCE.LOCAL_SANDBOX_PLATFORM_METHODS[platform], result["reports"][0]["passedCases"])

    def test_missing_report_is_rejected(self):
        with self.assertRaisesRegex(ValueError, "missing or stale"):
            EVIDENCE.verify_local_sandbox(self.root, 1, "Linux")

    def test_every_applicable_method_is_required_independent_of_total_count(self):
        for platform, own in EVIDENCE.LOCAL_SANDBOX_PLATFORM_METHODS.items():
            for method in [*EVIDENCE.LOCAL_SANDBOX_COMMON, own]:
                with self.subTest(platform=platform, method=method):
                    suite = self.platform_report(platform)
                    case = next(case for case in suite.findall("testcase") if case.get("name").startswith(method))
                    case.set("name", "unrelatedReplacement")
                    with self.assertRaisesRegex(ValueError, "expected .* passed invocations"):
                        self.check(suite, platform)

    def test_skipping_any_applicable_method_is_rejected(self):
        for platform, own in EVIDENCE.LOCAL_SANDBOX_PLATFORM_METHODS.items():
            for method in [*EVIDENCE.LOCAL_SANDBOX_COMMON, own]:
                with self.subTest(platform=platform, method=method):
                    suite = self.platform_report(platform)
                    case = next(case for case in suite.findall("testcase") if case.get("name").startswith(method))
                    ET.SubElement(case, "skipped")
                    suite.set("skipped", "2")
                    with self.assertRaisesRegex(ValueError, "failed, skipped or retried"):
                        self.check(suite, platform)

    def test_opposite_platform_method_cannot_claim_to_have_passed(self):
        for platform in EVIDENCE.LOCAL_SANDBOX_PLATFORM_METHODS:
            with self.subTest(platform=platform):
                suite = self.platform_report(platform)
                case = next(case for case in suite.findall("testcase") if case.find("skipped") is not None)
                case.remove(case.find("skipped"))
                suite.set("skipped", "0")
                with self.assertRaisesRegex(ValueError, "opposite-platform"):
                    self.check(suite, platform)

    def test_runtime_os_and_required_backend_properties_must_match(self):
        for name, value, message in [("os.name", "Darwin", "does not match platform"),
                                     ("longo.test.requireLocalSandbox", "false", "did not require")]:
            with self.subTest(name=name):
                suite = self.platform_report("Linux")
                prop = next(prop for prop in suite.findall("properties/property") if prop.get("name") == name)
                prop.set("value", value)
                with self.assertRaisesRegex(ValueError, message):
                    self.check(suite, "Linux")

    def test_skip_summary_must_match_the_original_raw_cases(self):
        suite = self.platform_report("Linux")
        suite.set("skipped", "0")
        with self.assertRaisesRegex(ValueError, "inconsistent skipped"):
            self.check(suite, "Linux")

    def test_platform_exception_does_not_relax_default_durable_gate(self):
        suite = self.platform_report("Linux")
        self.check(suite, "Linux")
        with self.assertRaisesRegex(ValueError, "failed, skipped or retried"):
            EVIDENCE.verify_report(self.path, EVIDENCE.LOCAL_SANDBOX_CLASS, EVIDENCE.LOCAL_SANDBOX_COMMON, 1)


class NativeAdmissionEvidenceTest(unittest.TestCase):
    def setUp(self):
        self.directory = tempfile.TemporaryDirectory()
        self.addCleanup(self.directory.cleanup)
        self.root = Path(self.directory.name)

    def reports(self, platform):
        operating_system = {"Linux": "Linux", "macOS": "Mac OS X", "Windows": "Windows Server 2025"}[platform]
        reports = []
        for module, identity, methods in EVIDENCE.NATIVE_ADMISSION_REPORTS:
            path = self.root / "product" / module / "target/surefire-reports" / ("TEST-" + identity + ".xml")
            path.parent.mkdir(parents=True, exist_ok=True)
            suite = ET.Element("testsuite", name=identity, tests=str(sum(methods.values())),
                               failures="0", errors="0", skipped="0")
            properties = ET.SubElement(suite, "properties")
            for name, value in {"os.name": operating_system, "java.specification.version": "21",
                                "longo.test.productProviders": "true"}.items():
                ET.SubElement(properties, "property", name=name, value=value)
            for method, count in methods.items():
                for index in range(1, count + 1):
                    case_name = method + ("()" if count == 1 else f"(String)[{index}]")
                    ET.SubElement(suite, "testcase", classname=identity, name=case_name)
            ET.ElementTree(suite).write(path)
            reports.append((path, suite))
        return reports

    def test_all_three_platforms_require_the_complete_47_case_matrix(self):
        for platform in EVIDENCE.NATIVE_ADMISSION_PLATFORMS:
            with self.subTest(platform=platform):
                self.reports(platform)
                result = EVIDENCE.verify_native_admission(self.root, 1, platform)
                self.assertEqual(result["platform"], platform)
                self.assertEqual((result["tests"], result["passed"], result["skipped"]), (47, 47, 0))
                self.assertEqual([report["tests"] for report in result["reports"]], [14, 33])

    def test_every_required_invocation_is_checked_independent_of_total_count(self):
        for report_index, (_, _, methods) in enumerate(EVIDENCE.NATIVE_ADMISSION_REPORTS):
            for method, count in methods.items():
                for invocation in range(count):
                    with self.subTest(method=method, invocation=invocation):
                        path, suite = self.reports("Linux")[report_index]
                        case = [c for c in suite.findall("testcase") if c.get("name").startswith(method + "(")][invocation]
                        case.set("name", "unrelatedPassingTest()")
                        ET.ElementTree(suite).write(path)
                        with self.assertRaisesRegex(ValueError, "expected .* passed invocations"):
                            EVIDENCE.verify_native_admission(self.root, 1, "Linux")

    def test_report_missing_stale_skipped_or_failed_is_rejected(self):
        for report_index in range(2):
            for fault in ("missing", "stale", "skipped", "failure", "error"):
                with self.subTest(report=report_index, fault=fault):
                    path, suite = self.reports("Windows")[report_index]
                    if fault == "missing":
                        path.unlink()
                    elif fault == "stale":
                        os.utime(path, (1, 1))
                    else:
                        ET.SubElement(suite.find("testcase"), fault)
                        ET.ElementTree(suite).write(path)
                    with self.assertRaises(ValueError):
                        EVIDENCE.verify_native_admission(self.root, 2, "Windows")

    def test_os_jdk_and_product_provider_activation_cannot_be_forgone(self):
        for report_index, property_name, value in (
                (0, "os.name", "Windows 11"), (1, "os.name", "Mac OS X"),
                (0, "java.specification.version", "17"), (1, "java.specification.version", "17"),
                (0, "longo.test.productProviders", "false")):
            with self.subTest(report=report_index, property=property_name):
                path, suite = self.reports("Linux")[report_index]
                next(prop for prop in suite.findall("properties/property") if prop.get("name") == property_name).set("value", value)
                ET.ElementTree(suite).write(path)
                with self.assertRaises(ValueError):
                    EVIDENCE.verify_native_admission(self.root, 1, "Linux")


if __name__ == "__main__":
    unittest.main()
