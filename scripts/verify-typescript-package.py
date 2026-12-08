#!/usr/bin/env python3
"""Build, pack and consume the SDK outside the checkout; never publish or start services."""
from pathlib import Path
import argparse
import datetime
import hashlib
import json
import os
import re
import shutil
import subprocess
import tempfile


def digest(path):
    return hashlib.sha256(path.read_bytes()).hexdigest()


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--output", help="Retain verification evidence in a new directory outside the checkout")
    parser.add_argument("--offline", action="store_true", help="Use only the existing npm cache for dependency install")
    args = parser.parse_args()
    repository = Path(__file__).resolve().parent.parent
    os.umask(0o077)
    if args.output:
        output = Path(args.output).resolve()
        if output.is_relative_to(repository.resolve()):
            raise SystemExit("Consumer evidence must be outside the checkout")
        output.mkdir(mode=0o700)
        return verify(repository, output, args)
    with tempfile.TemporaryDirectory(prefix="longo-typescript-package-") as directory:
        return verify(repository, Path(directory).resolve(), args)


def verify(repository, output, args):
    client = repository / "product/clients/typescript"
    consumer = output / "consumer"
    shutil.copytree(repository / "scripts/typescript-package-consumer-src", consumer)
    fixed_source_files = [client / name for name in ("package.json", "bun.lock", "tsconfig.json", "tsconfig.build.json", "README.md", "README.zh.md")]
    for path in fixed_source_files:
        if not path.is_file():
            raise RuntimeError("Required package source input is missing: " + str(path))

    def fingerprints():
        # Membership is an input: declarations include every matching source file.
        # Rediscover both trees at each boundary; an absent former input is a
        # deletion in the report, not an exception that discards the evidence.
        source_files = set(fixed_source_files)
        for directory in (client / "src", repository / "product/clients/protocol/generated"):
            source_files.update(path for path in directory.rglob("*") if path.is_file())
        return {str(path.relative_to(repository)): digest(path)
                for path in sorted(source_files) if path.is_file()}

    report = {"scope": "Installed package imports and types only; no Managed or production qualification",
              "startedAt": datetime.datetime.now().astimezone().isoformat(),
              "verifierSha256": digest(Path(__file__)),
              "consumerFixtureSha256": {path.name: digest(path) for path in sorted(consumer.iterdir()) if path.is_file()},
              "sourcesBefore": fingerprints(), "commands": [], "passed": False}

    def run(name, command, cwd, timeout=180):
        result = subprocess.run(command, cwd=cwd, capture_output=True, text=True, timeout=timeout,
                                env=dict(os.environ, NODE_DISABLE_COMPILE_CACHE="1"))
        (output / (name + ".stdout")).write_text(result.stdout)
        (output / (name + ".stderr")).write_text(result.stderr)
        report["commands"].append({"command": command, "cwd": str(cwd), "exitCode": result.returncode})
        if result.returncode:
            raise RuntimeError(name + " failed" + ("; see " + str(output) if args.output else "; use --output to retain logs"))
        return result.stdout

    try:
        bun = ["npx", "--yes", "bun@1.3.14"]
        if run("bun-version", [*bun, "--version"], client).strip() != "1.3.14":
            raise RuntimeError("Bun 1.3.14 is required")
        run("node-version", ["node", "--version"], client)
        run("build", [*bun, "run", "build"], client)
        packed = json.loads(run("pack", ["npm", "pack", "--ignore-scripts", "--json",
                                         "--pack-destination", str(output)], client))
        if len(packed) != 1:
            raise RuntimeError("Expected exactly one SDK package")
        archive = output / packed[0]["filename"]
        (consumer / "package.json").write_text(json.dumps({"name": "longo-installed-typescript-consumer",
                "version": "0.0.0", "private": True, "type": "module"}, indent=2) + "\n")
        command = ["npm", "install", "--ignore-scripts", "--omit=dev", "--no-audit", "--no-fund",
                   "--registry=https://registry.npmjs.org"]
        if args.offline:
            command.append("--offline")
        run("install", [*command, str(archive)], consumer)
        installed = consumer / "node_modules/@ohyusu/longo-app-client"
        if installed.is_symlink() or not installed.resolve().is_relative_to(consumer.resolve()):
            raise RuntimeError("Installed SDK must be a standalone copy")
        for name in ("README.md", "README.zh.md"):
            path = installed / name
            if not path.is_file() or path.is_symlink() or path.read_bytes() != (client / name).read_bytes():
                raise RuntimeError("Installed SDK README differs from source: " + name)
        package = json.loads((installed / "package.json").read_text())
        expected = {".", "./approval-evidence", "./approval-inspection", "./artifact-viewer", "./client",
                    "./delivery-evidence", "./platform", "./projection", "./prompt"}
        if set(package["exports"]) != expected or package.get("dependencies") != {"@types/node": "26.2.0"}:
            raise RuntimeError("Package export or Node type dependency contract changed")
        for conditions in package["exports"].values():
            for entry in conditions.values():
                target = (installed / entry).resolve(strict=True)
                if not target.is_relative_to(installed.resolve()):
                    raise RuntimeError("Export escapes installed package")
        for declaration in installed.rglob("*.d.ts"):
            for reference in re.findall(r'["\'](\.[^"\']+)["\']', declaration.read_text()):
                if not (declaration.parent / reference).resolve().is_relative_to(installed.resolve()):
                    raise RuntimeError("Declaration reference escapes installed package")
        run("node-import", ["node", "import-smoke.mjs"], consumer)
        run("bun-import", [*bun, "import-smoke.mjs"], consumer)
        compiler = client / "node_modules/typescript/bin/tsc"
        run("external-types", ["node", str(compiler), "-p", "tsconfig.json"], consumer)
        run("browser-build", [*bun, "build", "browser.ts", "--target", "browser",
                              "--outfile", str(output / "browser.js")], consumer)
        # Inspect the installed browser entry and every imported shared chunk.
        pending = [installed / package["exports"]["./client"]["import"]]
        visited = set()
        while pending:
            path = pending.pop().resolve(strict=True)
            if path in visited:
                continue
            if not path.is_relative_to(installed.resolve()):
                raise RuntimeError("Browser chunk escapes installed package")
            visited.add(path)
            text = path.read_text()
            imports = re.findall(r'(?:from\s*|import\s*\(\s*|import\s*)["\']([^"\']+)["\']', text)
            for reference in imports:
                if not reference.startswith("."):
                    raise RuntimeError("Browser entry has an external runtime dependency: " + reference)
                pending.append(path.parent / reference)
            if "node:child_process" in text:
                raise RuntimeError("Browser entry reached child_process")
        report.update(packageSha256=digest(archive), packageIntegrity=packed[0]["integrity"],
                      installedFiles={str(path.relative_to(installed)): digest(path)
                                      for path in sorted(installed.rglob("*")) if path.is_file()},
                      browserClosure=sorted(str(path.relative_to(installed)) for path in visited),
                      dependencyTree=json.loads(run("dependencies", ["npm", "ls", "--all", "--json"], consumer)))
        report["passed"] = True
    finally:
        report["sourcesAfter"] = fingerprints()
        report["sourceChanged"] = sorted(
            name for name in report["sourcesBefore"].keys() | report["sourcesAfter"].keys()
            if report["sourcesBefore"].get(name) != report["sourcesAfter"].get(name))
        if report["sourceChanged"]:
            report["passed"] = False
        report["finishedAt"] = datetime.datetime.now().astimezone().isoformat()
        (output / "result.json").write_text(json.dumps(report, indent=2) + "\n")
        if args.output:
            print(output / "result.json")
        else:
            print("TypeScript package verification " + ("passed" if report["passed"] else "failed"))
    if not report["passed"]:
        raise RuntimeError("Package source changed during verification")


if __name__ == "__main__":
    main()
