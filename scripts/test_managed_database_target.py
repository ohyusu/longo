"""Offline libpq boundary checks; never execute psql or open a database connection."""
import ctypes
import ctypes.util
import importlib.util
import json
import os
from pathlib import Path
import subprocess
import sys
import unittest
from unittest import mock


_SPEC = importlib.util.spec_from_file_location(
    "managed_database_target_subject", Path(__file__).with_name("verify_managed_package.py"))
subject = importlib.util.module_from_spec(_SPEC)
_SPEC.loader.exec_module(subject)
_DIRECTORY = str(Path(__file__).resolve().parent)
sys.path.insert(0, _DIRECTORY)
try:
    import verify_managed_orders_package as orders
finally:
    sys.path.remove(_DIRECTORY)

ROUTES = ("package", "orders-source", "orders-target")


class ConninfoOption(ctypes.Structure):
    _fields_ = [
        ("keyword", ctypes.c_char_p), ("envvar", ctypes.c_char_p),
        ("compiled", ctypes.c_char_p), ("val", ctypes.c_char_p),
        ("label", ctypes.c_char_p), ("dispchar", ctypes.c_char_p),
        ("dispsize", ctypes.c_int),
    ]


class ManagedDatabaseTargetTest(unittest.TestCase):
    @classmethod
    def setUpClass(cls):
        library = os.environ.get("LONGO_TEST_LIBPQ") or ctypes.util.find_library("pq")
        if library is None:
            raise unittest.SkipTest("libpq is required for the offline connection parser oracle")
        cls.libpq = ctypes.CDLL(library)
        cls.libpq.PQconninfoParse.argtypes = [ctypes.c_char_p, ctypes.POINTER(ctypes.c_char_p)]
        cls.libpq.PQconninfoParse.restype = ctypes.POINTER(ConninfoOption)
        cls.libpq.PQconninfoFree.argtypes = [ctypes.POINTER(ConninfoOption)]
        cls.libpq.PQconninfoFree.restype = None
        cls.libpq.PQfreemem.argtypes = [ctypes.c_void_p]
        cls.libpq.PQfreemem.restype = None

    def database_options(self, argument):
        # libpq expands a CLI dbname only for '=' or a recognized URI prefix.
        if "=" not in argument and not argument.startswith(("postgresql://", "postgres://")):
            return {"dbname": argument}
        error = ctypes.c_char_p()
        options = self.libpq.PQconninfoParse(argument.encode("utf-8"), ctypes.byref(error))
        if not options:
            message = error.value.decode("utf-8") if error.value else "no parser diagnostic"
            if error.value is not None:
                self.libpq.PQfreemem(error)
            self.fail("The actual libpq parser rejected the database argument: " + message)
        try:
            values = {}
            index = 0
            while options[index].keyword is not None:
                option = options[index]
                if option.val is not None:
                    values[option.keyword.decode("ascii")] = option.val.decode("utf-8")
                index += 1
            return values
        finally:
            self.libpq.PQconninfoFree(options)

    def fixture_environment(self, database, host, route):
        environment = {
            "PATH": os.defpath,
            "LANG": "C",
            "LONGO_PACKAGE_TEST_URL": "jdbc:postgresql://localhost:6554/unselected_source",
            "LONGO_PACKAGE_TEST_USER": "fixture-reader",
            "LONGO_PACKAGE_TEST_PASSWORD": "fixture-password",
            "LONGO_PACKAGE_TARGET_TEST_URL": "jdbc:postgresql://127.0.0.1:6555/unselected_target",
            "LONGO_PACKAGE_TARGET_USER": "fixture-target-user",
            "LONGO_PACKAGE_TARGET_PASSWORD": "fixture-target-password",
            "LONGO_PACKAGE_ADMIN_USER": "fixture-admin",
            "LONGO_PACKAGE_ADMIN_PASSWORD": "fixture-admin-password",
        }
        prefix = "LONGO_PACKAGE_TARGET" if route == "orders-target" else "LONGO_PACKAGE"
        environment[prefix + "_TEST_URL"] = "jdbc:postgresql://" + host + ":5449/" + database
        return environment

    def invoke(self, route, environment, sql):
        if route == "package":
            return subject.db_query("__never_execute_psql__", environment, sql)
        return orders.psql("__never_execute_psql__", environment, route == "orders-target", sql)

    def query(self, database, host="localhost", inherited=None, route="package"):
        self.assertIn(route, ROUTES)
        environment = self.fixture_environment(database, host, route)
        environment.update(inherited or {})
        before = dict(environment)
        sql = "SELECT json_build_object('database',current_database());"
        reply = json.dumps({"database": database}).encode("utf-8")
        with mock.patch.object(subject.subprocess, "run",
                               return_value=subprocess.CompletedProcess([], 0, reply, b"")) as launch:
            observed = self.invoke(route, environment, sql)
        launch.assert_called_once()
        command = launch.call_args.args[0]
        options = launch.call_args.kwargs
        expected_user = "fixture-admin" if route == "orders-target" else "fixture-reader"
        expected_password = "fixture-admin-password" if route == "orders-target" else "fixture-password"
        self.assertEqual({"database": database}, observed)
        self.assertEqual(before, environment, "The caller's environment must retain its identity")
        self.assertEqual("__never_execute_psql__", command[0])
        self.assertEqual(host, command[command.index("-h") + 1])
        self.assertEqual("5449", command[command.index("-p") + 1])
        self.assertEqual(expected_user, command[command.index("-U") + 1])
        self.assertEqual(sql.encode(), options["input"])
        self.assertEqual(expected_password, options["env"]["PGPASSWORD"])
        self.assertEqual(os.defpath, options["env"]["PATH"])
        self.assertEqual("C", options["env"]["LANG"])
        if route != "package":
            self.assertEqual({"PATH": os.defpath, "LANG": "C", "PGPASSWORD": expected_password},
                             options["env"], "Orders must retain its restricted child environment")
        return command[command.index("-d") + 1], options["env"]

    def assert_literal_database(self, database, host="localhost", route="package"):
        argument, _ = self.query(database, host=host, route=route)
        self.assertEqual({"dbname": database}, self.database_options(argument),
                         "A database name must not become host, user, service or other connection authority")

    def test_keyword_database_name_remains_one_literal_value(self):
        for route in ROUTES:
            with self.subTest(route=route):
                self.assert_literal_database("host=remote.invalid dbname=x", route=route)

    def test_uri_database_name_remains_one_literal_value(self):
        for route in ROUTES:
            for database in ("postgresql://remote.invalid/x", "postgres://remote.invalid/x"):
                with self.subTest(route=route, database=database):
                    self.assert_literal_database(database, route=route)

    def test_quotes_and_backslashes_preserve_the_original_database_name(self):
        for route in ROUTES:
            with self.subTest(route=route):
                self.assert_literal_database("o'reilly\\archive=2026", route=route)

    def test_loopback_identity_and_statement_are_preserved(self):
        for route in ROUTES:
            for host in ("127.0.0.1", "localhost"):
                with self.subTest(route=route, host=host):
                    self.assert_literal_database("plain_db", host=host, route=route)

    def test_ambient_libpq_settings_cannot_change_the_declared_target(self):
        for route in ROUTES:
            with self.subTest(route=route):
                _, environment = self.query("plain_db", route=route, inherited={
                    "PGHOSTADDR": "203.0.113.99",
                    "PGSERVICE": "unread-fixture-service",
                    "PGSERVICEFILE": "/__fixture_service_must_not_be_read__",
                    "PGDATABASE": "different_database",
                    "PGOPTIONS": "-c role=other_role",
                    "PGPASSWORD": "different_password",
                })
                expected = "fixture-admin-password" if route == "orders-target" else "fixture-password"
                self.assertEqual({"PGPASSWORD": expected},
                                 {key: value for key, value in environment.items() if key.startswith("PG")})

    def test_nonlocal_outer_target_is_rejected_before_any_process(self):
        for route in ROUTES:
            with self.subTest(route=route):
                environment = self.fixture_environment("plain_db", "remote.invalid", route)
                with mock.patch.object(subject.subprocess, "run") as launch:
                    with self.assertRaisesRegex(RuntimeError, "^ISOLATED_LOCAL_POSTGRES_REQUIRED$"):
                        self.invoke(route, environment, "SELECT 1")
                launch.assert_not_called()


if __name__ == "__main__":
    unittest.main()
