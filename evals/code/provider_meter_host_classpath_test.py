"""Literal Java classpath admission through the real Host builder; no tools execute."""
from __future__ import annotations

import argparse
import json
import os
import tempfile
import unittest
from pathlib import Path
from types import SimpleNamespace
from unittest.mock import patch

import deepseek_pair as pair


class ProviderMeterHostClasspathTest(unittest.TestCase):
    def assert_preflight_rejected(self, output: Path, classpath: str | None) -> None:
        output.mkdir()
        with patch.object(pair.subprocess, "run",
                          side_effect=AssertionError("No build command may execute")) as execute:
            with self.assertRaises(pair.PairError):
                pair.bundle_provider_meter_host(output, classpath)
        execute.assert_not_called()
        self.assertEqual([], list(output.iterdir()))

    def test_output_artifact_is_checked_before_explicit_or_default_build(self) -> None:
        with tempfile.TemporaryDirectory() as directory:
            root = Path(directory).resolve()
            runtime = root / "runtime"
            runtime.mkdir()
            for index, classpath in enumerate((None, str(runtime))):
                self.assert_preflight_rejected(
                    root / f"output{os.pathsep}{index}", classpath,
                )

    def test_empty_classpath_components_are_rejected_before_mkdir(self) -> None:
        with tempfile.TemporaryDirectory() as directory:
            root = Path(directory).resolve()
            runtime = root / "runtime"
            runtime.mkdir()
            entry = str(runtime)
            values = ("", os.pathsep + entry, entry + os.pathsep,
                      entry + os.pathsep * 2 + entry)
            for index, value in enumerate(values):
                with self.subTest(classpath=value):
                    self.assert_preflight_rejected(root / f"output-{index}", value)

    def test_resolved_delimiter_and_terminal_wildcard_paths_are_rejected(self) -> None:
        with tempfile.TemporaryDirectory() as directory:
            root = Path(directory).resolve()
            names = [f"runtime{os.pathsep}split"]
            if os.name != "nt":
                names.append("*")
            for index, name in enumerate(names):
                target = root / name
                target.mkdir()
                alias = root / f"alias-{index}"
                alias.symlink_to(target, target_is_directory=True)
                self.assert_preflight_rejected(root / f"alias-output-{index}", str(alias))
                if name == "*":
                    self.assert_preflight_rejected(root / "direct-wildcard-output", str(target))

    def test_canonical_duplicate_entries_are_rejected_before_mkdir(self) -> None:
        with tempfile.TemporaryDirectory() as directory:
            root = Path(directory).resolve()
            runtime = root / "runtime"
            runtime.mkdir()
            alias = root / "runtime-alias"
            alias.symlink_to(runtime, target_is_directory=True)
            self.assert_preflight_rejected(
                root / "output", os.pathsep.join((str(runtime), str(alias))),
            )

    def test_literal_entries_keep_order_and_java_executable_has_independent_rules(self) -> None:
        with tempfile.TemporaryDirectory() as directory:
            root = Path(directory).resolve()
            embedded = "*" if os.name != "nt" else "-"
            classes = root / f"runtime{embedded}classes"
            classes.mkdir()
            (classes / "Main.class").write_bytes(b"synthetic class identity")
            dependency = root / f"dependency {embedded} stable.jar"
            dependency.write_bytes(b"synthetic jar identity")
            output = root / "output"
            output.mkdir()
            java_home = root / f"jdk{os.pathsep}executable"
            binary = java_home / "bin"
            binary.mkdir(parents=True)
            for name in ("java", "javac", "jar"):
                (binary / name).write_bytes(b"synthetic executable identity")
            commands = []

            def execute(command, **_kwargs):
                commands.append(command)
                if command[0] == str(binary / "jar"):
                    Path(command[command.index("--file") + 1]).write_bytes(b"synthetic Host jar")
                return SimpleNamespace(returncode=0)

            with patch.object(pair, "build_environment", return_value={"JAVA_HOME": str(java_home)}), \
                    patch.object(pair.subprocess, "run", side_effect=execute):
                runtime = pair.bundle_provider_meter_host(
                    output, os.pathsep.join((str(classes), str(dependency))),
                )
            expected = os.pathsep.join((str(classes), str(dependency)))
            self.assertEqual(2, len(commands))
            self.assertEqual(str(binary / "javac"), commands[0][0])
            self.assertEqual(expected, commands[0][commands[0].index("-cp") + 1])
            self.assertEqual(str(binary / "java"), runtime["command"])
            argument_file = Path(runtime["arguments"][0][1:])
            artifact = output / "adapters" / "provider-meter-host.jar"
            self.assertIn('"' + os.pathsep.join((str(artifact), expected)) + '"',
                          argument_file.read_text(encoding="utf-8").splitlines())
            manifest = json.loads(Path(runtime["manifest"]).read_text(encoding="utf-8"))
            self.assertEqual([str(classes), str(dependency)],
                             [entry["path"] for entry in manifest["inputs"][:2]])
            pair.verify_provider_meter_host(argparse.Namespace(_provider_meter_runtime=runtime))

    def test_default_generated_classpath_is_rejected_before_compilation(self) -> None:
        with tempfile.TemporaryDirectory() as directory:
            root = Path(directory).resolve()
            repository = root / "repository"
            classes = repository / "product/longo-product-host/target/classes"
            classes.mkdir(parents=True)
            target = root / f"runtime{os.pathsep}split"
            target.mkdir()
            alias = root / "safe-input-alias"
            alias.symlink_to(target, target_is_directory=True)
            output = root / "output"
            output.mkdir()
            commands = []

            def execute(command, **_kwargs):
                commands.append(command)
                self.assertEqual("mvn", command[0])
                destination = next(value.split("=", 1)[1] for value in command
                                   if value.startswith("-Dmdep.outputFile="))
                Path(destination).write_text(str(alias), encoding="utf-8")
                return SimpleNamespace(returncode=0)

            with patch.object(pair, "ROOT", repository), \
                    patch.object(pair.subprocess, "run", side_effect=execute):
                with self.assertRaisesRegex(pair.PairError, "represented literally"):
                    pair.bundle_provider_meter_host(output)
            self.assertEqual(1, len(commands), "Default dependency generation is a separate boundary")
            self.assertFalse((output / "adapters/provider-meter-host-classes").exists())
            self.assertFalse((output / "adapters/provider-meter-host.json").exists())


if __name__ == "__main__":
    unittest.main()
