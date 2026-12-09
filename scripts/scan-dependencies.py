#!/usr/bin/env python3
"""Scan resolved dependency inputs without hiding scanner failures."""

import argparse
import hashlib
import json
from pathlib import Path, PurePosixPath
import shutil
import subprocess
import sys


ROOT = Path(__file__).resolve().parents[1]
OUTPUT = Path("target/dependency-scan")
IMAGE = ("ghcr.io/google/osv-scanner-action:v2.3.8@"
         "sha256:48406c58197201fe55e56615ad9d414f85063da320e204d0b0ed460fb3908dba")
JS_LOCKFILES = {"bun.lock", "bun.lockb", "package-lock.json", "npm-shrinkwrap.json",
                "pnpm-lock.yaml", "yarn.lock"}


def write_json(path, value):
    path.write_text(json.dumps(value, indent=2, sort_keys=True) + "\n", encoding="utf-8")


def fingerprint(path):
    data = path.read_bytes()
    if not data:
        raise ValueError(f"Dependency input is empty: {path}")
    return {"bytes": len(data), "sha256": hashlib.sha256(data).hexdigest()}


def tracked_locks(root):
    tracked = subprocess.check_output(["git", "ls-files", "-z"], cwd=root).decode("utf-8")
    paths = sorted(Path(path) for path in tracked.split("\0")
                   if path and PurePosixPath(path).name in JS_LOCKFILES)
    if not paths:
        raise ValueError("No tracked JavaScript lockfiles found")
    for path in paths:
        full = root / path
        if full.is_symlink() or not full.is_file() or not full.resolve().is_relative_to(root):
            raise ValueError(f"Tracked lockfile is missing or outside the checkout: {path}")
    return paths


def scan_inputs(root, pattern, javascript):
    matches = sorted(root.glob(pattern))
    if len(matches) != 1 or not matches[0].is_file() or matches[0].is_symlink():
        raise ValueError(f"Expected exactly one resolved SDK BOM: {pattern}")
    bom = matches[0]
    if not bom.resolve().is_relative_to(root):
        raise ValueError("Resolved SDK BOM is outside the checkout")
    data = json.loads(bom.read_text(encoding="utf-8"))
    if (not isinstance(data, dict) or data.get("bomFormat") != "CycloneDX"
            or data.get("specVersion") != "1.6" or not data.get("components")
            or not isinstance(data["components"], list)):
        raise ValueError("Expected a nonempty CycloneDX 1.6 SDK BOM")
    for component in data["components"]:
        if (not isinstance(component, dict) or not component.get("version")
                or not str(component.get("purl", "")).startswith("pkg:maven/")):
            raise ValueError("SDK BOM contains an unresolved or non-Maven component")
    output = root / OUTPUT
    # OSV recognizes bom.json or *.cdx.json, not Maven's *-bom.json name.
    copied_bom = output / "bom.json"
    shutil.copyfile(bom, copied_bom)
    original = fingerprint(bom)
    if fingerprint(copied_bom) != original:
        raise ValueError("Copied SDK BOM differs from the resolved input")
    paths = [OUTPUT / "bom.json"]
    if javascript:
        paths.extend(tracked_locks(root))
    records = [{"path": path.as_posix(), **fingerprint(root / path)} for path in paths]
    return paths, {"sbomSource": bom.relative_to(root).as_posix(),
                   "sbomComponents": len(data["components"]), "inputs": records}


def docker_command(root, entrypoint, arguments):
    return ["docker", "run", "--rm", "--workdir", "/workspace",
            "--mount", f"type=bind,source={root},target=/workspace,readonly",
            "--mount", f"type=bind,source={root / OUTPUT},target=/workspace/{OUTPUT}",
            "--entrypoint", entrypoint, IMAGE, *arguments]


def run_logged(command, root, name):
    output = root / OUTPUT
    with (output / f"{name}.stdout.log").open("wb") as stdout, \
            (output / f"{name}.stderr.log").open("wb") as stderr:
        try:
            result = subprocess.run(command, cwd=root, stdout=stdout, stderr=stderr, check=False)
            code = result.returncode
        except OSError as error:
            stderr.write(str(error).encode("utf-8"))
            code = 127
    for stream in ("stdout", "stderr"):
        content = (output / f"{name}.{stream}.log").read_text(encoding="utf-8", errors="replace")
        if content:
            print(content, end="" if content.endswith("\n") else "\n", file=sys.stderr)
    (output / f"{name}.exit-code").write_text(str(code) + "\n", encoding="utf-8")
    return code


def verify_sources(result, paths):
    if not isinstance(result, dict) or not isinstance(result.get("results"), list):
        raise ValueError("Scanner did not produce a valid package report")
    expected = {path.as_posix() for path in paths}
    counts = {}
    bom = (OUTPUT / "bom.json").as_posix()
    for group in result["results"]:
        if not isinstance(group, dict) or not isinstance(group.get("source"), dict):
            raise ValueError("Scanner report contains an invalid source")
        path = group["source"].get("path", "")
        if not isinstance(path, str) or not path.startswith("/workspace/"):
            raise ValueError("Scanner report contains an invalid source path")
        path = path.removeprefix("/workspace/")
        # CycloneDX may append a component evidence location to the BOM path.
        if group["source"].get("type") == "sbom" and path.startswith(bom + ":"):
            path = bom
        packages = group.get("packages")
        expected_type = "sbom" if path == bom else "lockfile"
        if (path not in expected or group["source"].get("type") != expected_type
                or not isinstance(packages, list) or not packages):
            raise ValueError(f"Scanner source is unexpected or has no packages: {path}")
        for record in packages:
            package = record.get("package") if isinstance(record, dict) else None
            if not isinstance(package, dict):
                raise ValueError(f"Scanner source contains an invalid package: {path}")
            named = all(isinstance(package.get(key), str) and package[key].strip()
                        for key in ("ecosystem", "name"))
            commit = package.get("commit")
            if not named and not (isinstance(commit, str) and commit.strip()):
                raise ValueError(f"Scanner package has no identifiable coordinate: {path}")
        counts[path] = counts.get(path, 0) + len(packages)
    if set(counts) != expected:
        raise ValueError(f"Scanner omitted dependency inputs: {sorted(expected - set(counts))}")
    return counts


def scan(root, pattern, javascript=False, offline=False):
    output = root / OUTPUT
    output.mkdir(parents=True, exist_ok=False)
    receipt = {"schemaVersion": 1, "scannerImage": IMAGE,
               "scope": "resolved SDK runtime BOM" + (" and tracked JavaScript lockfiles" if javascript else ""),
               "offlineDatabase": offline}
    code = None
    try:
        receipt["sourceCommit"] = subprocess.check_output(
            ["git", "rev-parse", "HEAD"], cwd=root, text=True).strip()
        paths, inputs = scan_inputs(root, pattern, javascript)
        receipt.update(inputs)
        write_json(output / "scan.json", receipt)
        arguments = ["scan", "source", "--all-packages", "--format=json",
                     f"--output-file={OUTPUT}/results.json"]
        if offline:
            arguments += ["--offline", "--download-offline-databases"]
        arguments += [f"--lockfile={path.as_posix()}" for path in paths]
        command = docker_command(root, "/root/osv-scanner", arguments)
        receipt["command"] = command
        write_json(output / "scan.json", receipt)
        code = run_logged(command, root, "scanner")
        receipt["scannerExitCode"] = code
        result = json.loads((output / "results.json").read_text(encoding="utf-8"))
        receipt["result"] = fingerprint(output / "results.json")
        receipt["packageOccurrencesByInput"] = verify_sources(result, paths)
        for record in receipt["inputs"]:
            if fingerprint(root / record["path"]) != {key: record[key] for key in ("bytes", "sha256")}:
                raise ValueError(f"Dependency input changed while scanning: {record['path']}")
    except (OSError, ValueError, subprocess.CalledProcessError) as error:
        receipt["error"] = str(error)
        print(str(error), file=sys.stderr)
    receipt["complete"] = code in (0, 1) and "error" not in receipt
    write_json(output / "scan.json", receipt)
    if code:
        return code if code > 0 else 128 - code
    return 0 if receipt["complete"] else 2


def report(root):
    output = root / OUTPUT
    (output / "results.sarif").unlink(missing_ok=True)
    receipt = json.loads((output / "scan.json").read_text(encoding="utf-8"))
    if not receipt.get("complete") or receipt.get("scannerExitCode") not in (0, 1):
        raise ValueError("Scan did not complete; preserve raw diagnostics without publishing SARIF")
    if fingerprint(output / "results.json") != receipt.get("result"):
        raise ValueError("Scanner report differs from the recorded result")
    paths = [Path(item["path"]) for item in receipt["inputs"]]
    verify_sources(json.loads((output / "results.json").read_text(encoding="utf-8")), paths)
    command = docker_command(root, "/root/osv-reporter", [
        f"--new={OUTPUT}/results.json", f"--output-files=sarif:{OUTPUT}/results.sarif",
        "--fail-on-vuln=true"])
    code = run_logged(command, root, "reporter")
    if code:
        return code if code > 0 else 128 - code
    sarif = json.loads((output / "results.sarif").read_text(encoding="utf-8"))
    if not isinstance(sarif, dict) or sarif.get("version") != "2.1.0" or not sarif.get("runs"):
        raise ValueError("Reporter did not produce a valid SARIF report")
    return 0


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    subparsers = parser.add_subparsers(dest="command", required=True)
    scanner = subparsers.add_parser("scan")
    scanner.add_argument("--sbom", required=True, help="Checkout-relative path or glob matching exactly one BOM")
    scanner.add_argument("--javascript", action="store_true", help="Include every tracked JavaScript lockfile")
    scanner.add_argument("--offline", action="store_true", help="Download and use OSV's offline databases")
    subparsers.add_parser("report")
    args = parser.parse_args()
    try:
        if args.command == "scan":
            return scan(ROOT, args.sbom, args.javascript, args.offline)
        return report(ROOT)
    except (OSError, ValueError, KeyError, subprocess.CalledProcessError) as error:
        print(str(error), file=sys.stderr)
        return 2


if __name__ == "__main__":
    sys.exit(main())
