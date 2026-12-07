#!/usr/bin/env python3
"""Bind two Git working trees, freshly installed upstream JARs and gate reports.

This is build evidence, not a build runner or a substitute for the Durable gates.
Git-visible dirty and untracked files are included; ignored build outputs are not.
Symlinks are fingerprinted by their link text and permissions, without following them.
"""

import argparse
from datetime import datetime, timezone
import hashlib
import importlib.util
import json
import os
from pathlib import Path
import re
import shutil
import stat
import subprocess
import tempfile
import sys
import time
import xml.etree.ElementTree as ET


SCHEMA = "compileflow-agent-paired-sources/v1"
VERSION = "2.0.0-SNAPSHOT"
GROUP = Path("com/alibaba/compileflow")
REQUIRED = {"compileflow-api", "compileflow-durable-runtime",
            "compileflow-durable-postgresql", "compileflow-tbbpm"}


def gate(name):
    spec = importlib.util.spec_from_file_location(name, Path(__file__).with_name(name + ".py"))
    module = importlib.util.module_from_spec(spec)
    spec.loader.exec_module(module)
    return module


DURABLE = gate("verify-durable-conformance")
REPORT_LOCATIONS = {
    "compileflow-agent-durable-conformance/v1": (
        DURABLE.REPORTS, {**{DURABLE.PACKAGE + name: methods for name, methods in DURABLE.REQUIRED.items()},
                          DURABLE.SESSION_CLASS: DURABLE.SESSION_REQUIRED,
                          DURABLE.CLOSE_DRAIN_CLASS: DURABLE.CLOSE_DRAIN_REQUIRED,
                          **{name: methods for name, (_, methods) in DURABLE.SHARED_REQUEST_REQUIRED.items()}}),
}


def report_directory(schema, class_name):
    if schema == "compileflow-agent-durable-conformance/v1" and class_name == DURABLE.SESSION_CLASS:
        return DURABLE.SESSION_REPORTS
    if schema == "compileflow-agent-durable-conformance/v1" and class_name == DURABLE.CLOSE_DRAIN_CLASS:
        return DURABLE.CLOSE_DRAIN_REPORTS
    if schema == "compileflow-agent-durable-conformance/v1" and class_name in DURABLE.SHARED_REQUEST_REQUIRED:
        return DURABLE.SHARED_REQUEST_REQUIRED[class_name][0]
    return REPORT_LOCATIONS[schema][0]


def sha256(content):
    return hashlib.sha256(content).hexdigest()


def digest(path):
    with path.open("rb") as stream:
        result = hashlib.sha256()
        for chunk in iter(lambda: stream.read(1024 * 1024), b""):
            result.update(chunk)
        return result.hexdigest()


def timestamp():
    return datetime.now(timezone.utc).isoformat()


def git(root, *args):
    return subprocess.check_output(["git", "--no-replace-objects", "-C", str(root), *args], stderr=subprocess.PIPE)


def git_root(path):
    root = path.resolve(strict=True)
    actual = Path(os.fsdecode(git(root, "rev-parse", "--show-toplevel")).strip()).resolve()
    if actual != root:
        raise ValueError(f"requested directory is not the Git root: {root}")
    return root


def commit_crlf_paths(root, head, names):
    """Only the original tree may declare a deterministic checkout conversion."""
    if not names:
        return set()
    info = Path(os.fsdecode(git(root, "rev-parse", "--git-path", "info/attributes")).strip())
    if not info.is_absolute():
        info = root / info
    if info.exists() or info.is_symlink():
        return set()  # local attribute overrides are not commit evidence
    with tempfile.TemporaryDirectory(prefix="longo-git-index-") as directory:
        env = dict(os.environ, GIT_INDEX_FILE=str(Path(directory) / "index"), GIT_ATTR_NOSYSTEM="1")
        command = ["git", "--no-replace-objects", "-C", str(root),
                   "-c", "core.attributesFile=" + os.devnull]
        subprocess.run(command + ["read-tree", head], env=env, check=True,
                       stdout=subprocess.DEVNULL)
        names_input = b"".join(os.fsencode(name) + b"\0" for name in names)
        fields = subprocess.run(command + ["check-attr", "--cached", "-z", "--stdin",
                                           "text", "eol", "filter", "ident", "working-tree-encoding"],
                                env=env, input=names_input, stdout=subprocess.PIPE, check=True).stdout.split(b"\0")
    if fields[-1:] != [b""] or (len(fields) - 1) % 3:
        raise ValueError("invalid original upstream Git attributes")
    attributes = {}
    for index in range(0, len(fields) - 1, 3):
        name, key, value = fields[index:index + 3]
        attributes.setdefault(os.fsdecode(name), {})[key] = value
    inactive = {b"unspecified", b"unset"}
    return {name for name in names
            if attributes.get(name, {}).get(b"text") == b"set"
            and attributes[name].get(b"eol") == b"crlf"
            and all(attributes[name].get(key) in inactive for key in
                    (b"filter", b"ident", b"working-tree-encoding"))}


def matches_commit_tree(root, head, files):
    """Compare captured membership, modes and bytes to original Git objects.

    The only nonliteral bytes admitted are the committed explicit text/CRLF
    checkout rule, needed by Windows launchers. No local filters are executed.
    """
    tree = {}
    for record in git(root, "ls-tree", "-r", "-l", "-z", "--full-tree", head).split(b"\0"):
        if not record:
            continue
        header, name = record.split(b"\t", 1)
        mode, kind, oid, length = header.split()
        if kind != b"blob" or mode not in (b"100644", b"100755", b"120000"):
            return False
        tree[os.fsdecode(name)] = (mode, oid, int(length))
    if tree.keys() != files.keys():
        return False
    converted = []
    for name, (mode, oid, length) in tree.items():
        entry = files[name]
        if mode == b"120000":
            if entry["kind"] != "symlink" or entry["bytes"] != length:
                return False
        elif (entry["kind"] != "file"
              or bool(int(entry["mode"], 8) & stat.S_IXUSR) != (mode == b"100755")):
            return False
        elif entry["bytes"] != length:
            if entry["bytes"] < length:
                return False
            converted.append(name)
    crlf = commit_crlf_paths(root, head, converted)
    if crlf != set(converted):
        return False
    # One Git process, one blob at a time; never materialize the entire tree.
    blobs = {}
    with subprocess.Popen(["git", "--no-replace-objects", "-C", str(root), "cat-file", "--batch"],
                          stdin=subprocess.PIPE, stdout=subprocess.PIPE) as process:
        try:
            for name, (_, oid, length) in tree.items():
                entry = files[name]
                convert = name in crlf
                cache_key = (oid, convert)
                if cache_key not in blobs:
                    process.stdin.write(oid + b"\n")
                    process.stdin.flush()
                    fields = process.stdout.readline().split()
                    if fields != [oid, b"blob", str(length).encode("ascii")]:
                        raise ValueError("cannot inspect original upstream Git blob")
                    remaining = length
                    size = 0
                    previous_cr = False
                    hashed = hashlib.sha256()
                    while remaining:
                        chunk = process.stdout.read(min(remaining, 1024 * 1024))
                        if not chunk:
                            raise ValueError("incomplete original upstream Git blob")
                        remaining -= len(chunk)
                        if convert:
                            starts_with_continuation = previous_cr and chunk.startswith(b"\n")
                            previous_cr = chunk.endswith(b"\r")
                            if starts_with_continuation:
                                chunk = b"\n" + chunk[1:].replace(b"\r\n", b"\n").replace(b"\n", b"\r\n")
                            else:
                                chunk = chunk.replace(b"\r\n", b"\n").replace(b"\n", b"\r\n")
                        hashed.update(chunk)
                        size += len(chunk)
                    if process.stdout.read(1) != b"\n":
                        raise ValueError("invalid original upstream Git blob boundary")
                    blobs[cache_key] = (size, hashed.hexdigest())
                if blobs[cache_key] != (entry["bytes"], entry["sha256"]):
                    return False
        finally:
            process.stdin.close()
            process.stdout.close()
        if process.wait() != 0:
            raise ValueError("failed to inspect original upstream Git tree")
    return True


def snapshot(root, manifest, *, compare_commit=False):
    head = git(root, "rev-parse", "HEAD").decode("ascii").strip()
    names = set(git(root, "ls-files", "-z", "--cached", "--others", "--exclude-standard").split(b"\0"))
    files = {}
    for name in sorted(names - {b""}):
        relative = os.fsdecode(name)
        path = root / relative
        if path.absolute() == manifest.absolute():
            continue
        try:
            before = path.lstat()
        except FileNotFoundError:
            continue  # A tracked deletion is represented by absence from this map.
        if stat.S_ISLNK(before.st_mode):
            kind, content = "symlink", os.fsencode(os.readlink(path))
            value, size = sha256(content), len(content)
        elif stat.S_ISREG(before.st_mode):
            kind, value, size = "file", digest(path), before.st_size
        else:
            raise ValueError(f"unsupported Git-visible source type: {path}")
        after = path.lstat()
        if (before.st_ino, before.st_mode, before.st_size, before.st_mtime_ns) != (
                after.st_ino, after.st_mode, after.st_size, after.st_mtime_ns):
            raise ValueError(f"source changed while fingerprinting: {path}")
        files[relative] = {"kind": kind, "mode": oct(stat.S_IMODE(before.st_mode)),
                           "bytes": size, "sha256": value}
    if head != git(root, "rev-parse", "HEAD").decode("ascii").strip():
        raise ValueError(f"HEAD changed while fingerprinting: {root}")
    encoded = json.dumps(files, sort_keys=True, separators=(",", ":")).encode()
    result = {"path": str(root), "head": head, "filesSha256": sha256(encoded), "files": files}
    if compare_commit:
        result["matchesCommitTree"] = matches_commit_tree(root, head, files)
    return result


def artifacts(repository):
    result = {}
    for directory in sorted((repository / GROUP).glob(f"*/{VERSION}")):
        path = directory / f"{directory.parent.name}-{VERSION}.jar"
        if path.exists():
            if not path.is_file() or path.is_symlink() or not path.resolve().is_relative_to(repository):
                raise ValueError(f"upstream artifact is not a repository file: {path}")
            result[path.name] = digest(path)
    return result


def repository_files(repository):
    """Keep Maven descriptors and main/test classifiers in separate transfer inventories."""
    result = {"runtime": {}, "tests": {}}
    for directory in sorted((repository / GROUP).glob(f"*/{VERSION}")):
        artifact = directory.parent.name
        for path in sorted(directory.iterdir()):
            if path.suffix not in (".jar", ".pom"):
                continue
            if path.name in (f"{artifact}-{VERSION}.jar", f"{artifact}-{VERSION}.pom"):
                scope = "runtime"
            elif path.name == f"{artifact}-{VERSION}-tests.jar":
                scope = "tests"
            else:
                continue  # Sources and Javadoc are not runtime/test consumption inputs.
            if not path.is_file() or path.is_symlink() or not path.resolve().is_relative_to(repository.resolve()):
                raise ValueError(f"upstream artifact is not a repository file: {path}")
            result[scope][path.relative_to(repository).as_posix()] = digest(path)
    return result


def artifact_path(repository, name):
    suffix = f"-{VERSION}.jar"
    if not name.endswith(suffix) or "/" in name or "\\" in name:
        raise ValueError(f"invalid upstream artifact name: {name}")
    return repository / GROUP / name.removesuffix(suffix) / VERSION / name


def load(path):
    value = json.loads(path.read_text(encoding="utf-8"))
    if not isinstance(value, dict):
        raise ValueError(f"expected a JSON object: {path}")
    return value


def write(path, value, replace=False):
    path.parent.mkdir(parents=True, exist_ok=True)
    with path.open("w" if replace else "x", encoding="utf-8") as stream:
        json.dump(value, stream, ensure_ascii=True, indent=2, sort_keys=True)
        stream.write("\n")


def capture(root, upstream, repository, manifest):
    root, upstream = git_root(root), git_root(upstream)
    if root == upstream:
        raise ValueError("root and upstream must be distinct Git roots")
    repository = repository.resolve()
    if artifacts(repository):
        raise ValueError("capture requires a repository without upstream 2.0.0-SNAPSHOT main JARs")
    captured_ns = time.time_ns()
    value = {"schema": SCHEMA, "phase": "captured", "capturedAt": timestamp(),
             "capturedAtNs": captured_ns, "repository": str(repository),
             "root": snapshot(root, manifest),
             "upstream": snapshot(upstream, manifest, compare_commit=True)}
    write(manifest, value)
    return value


def unchanged_sources(value, manifest):
    if value.get("schema") != SCHEMA:
        raise ValueError("unsupported paired source manifest")
    roots = [git_root(Path(value[label]["path"])) for label in ("root", "upstream")]
    if roots[0] == roots[1]:
        raise ValueError("root and upstream must be distinct Git roots")
    for label, root in zip(("root", "upstream"), roots):
        actual = snapshot(root, manifest, compare_commit=label == "upstream")
        expected = value[label]
        if actual != expected:
            changed = sorted(name for name in actual["files"].keys() | expected["files"].keys()
                             if actual["files"].get(name) != expected["files"].get(name))
            detail = ", ".join(changed[:8]) or "HEAD"
            raise ValueError(f"{label} source changed since capture: {detail}")


def bind(manifest):
    value = load(manifest)
    if value.get("phase") != "captured":
        raise ValueError("bind requires a captured, not previously bound manifest")
    unchanged_sources(value, manifest)
    repository = Path(value["repository"])
    bound = artifacts(repository)
    required = {f"{name}-{VERSION}.jar" for name in REQUIRED}
    if not required.issubset(bound):
        raise ValueError(f"missing required upstream artifacts: {sorted(required - bound.keys())}")
    for name in bound:
        if artifact_path(repository, name).stat().st_mtime_ns < value["capturedAtNs"]:
            raise ValueError(f"upstream artifact predates source capture: {name}")
    inventory = repository_files(repository)
    source_poms = {entry["sha256"] for name, entry in value["upstream"]["files"].items()
                   if name == "pom.xml" or name.endswith("/pom.xml")}
    for files in inventory.values():
        for name in files:
            path = repository / name
            # Maven preserves the source POM's modification time when installing it.
            # Bind descriptors to the captured source bytes, and JARs to this build.
            if path.suffix == ".pom" and files[name] not in source_poms:
                raise ValueError(f"upstream POM does not match captured source: {name}")
            if path.suffix == ".jar" and path.stat().st_mtime_ns < value["capturedAtNs"]:
                raise ValueError(f"upstream repository file predates source capture: {name}")
    for name in bound:
        if not artifact_path(repository, name).with_suffix(".pom").is_file():
            raise ValueError(f"missing upstream artifact POM: {name}")
    started_ns = time.time_ns()
    value.update(phase="bound", boundAt=timestamp(), upstreamArtifacts=bound,
                 upstreamRepositoryFiles=inventory,
                 reportsNotBefore=started_ns / 1_000_000_000, reportsNotBeforeNs=started_ns)
    write(manifest, value, replace=True)
    return value


def verify_evidence(path, value):
    evidence = load(path)
    schema = evidence.get("schema")
    if schema not in REPORT_LOCATIONS:
        raise ValueError(f"unsupported gate evidence schema: {schema}")
    upstream = evidence.get("upstreamArtifacts")
    if not isinstance(upstream, dict) or not upstream:
        raise ValueError(f"missing upstream artifact evidence: {path}")
    for name, identity in upstream.items():
        if value["upstreamArtifacts"].get(name) != identity:
            raise ValueError(f"foreign upstream artifact in gate evidence: {name}")
    if any(evidence.get(field) != 0 for field in ("failures", "errors", "skipped")):
        raise ValueError(f"gate evidence is not a clean pass: {path}")
    reports = evidence.get("reports")
    if not isinstance(reports, list) or not reports:
        raise ValueError(f"missing gate reports: {path}")
    root, repository = Path(value["root"]["path"]), Path(value["repository"])
    directory, required = REPORT_LOCATIONS[schema]
    classes = [report.get("class") for report in reports if isinstance(report, dict)]
    if len(classes) != len(reports) or len(classes) != len(set(classes)) or set(classes) != set(required):
        raise ValueError(f"gate reports differ from the required class set: {path}")
    observed_artifacts, verified = {}, []
    for report in reports:
        class_name = report["class"]
        xml = root / report_directory(schema, class_name) / f"TEST-{class_name}.xml"
        if (not xml.is_file() or not xml.resolve().is_relative_to(root)
                or xml.stat().st_mtime_ns < value["reportsNotBeforeNs"]):
            raise ValueError(f"missing or stale report: {xml}")
        actual, properties = DURABLE.verify_report(
            xml, class_name, required[class_name], value["reportsNotBefore"])
        if actual["xmlSha256"] != report.get("xmlSha256"):
            raise ValueError(f"report digest changed: {xml}")
        if any(report.get(key) != expected for key, expected in actual.items()):
            raise ValueError(f"gate report summary differs from XML: {xml}")
        if schema == "compileflow-agent-durable-conformance/v1" and class_name == DURABLE.SESSION_CLASS:
            DURABLE.verify_session_store(root, value["reportsNotBefore"])
            verified.append({**report, "path": str(xml), "mtimeNs": xml.stat().st_mtime_ns})
            continue
        shared_request_unit = (schema == "compileflow-agent-durable-conformance/v1"
                               and class_name in DURABLE.SHARED_REQUEST_REQUIRED)
        jars = {Path(entry) for entry in properties.get("java.class.path", "").split(os.pathsep)
                if Path(entry).name.startswith("compileflow-")
                and Path(entry).name.endswith(f"-{VERSION}.jar")}
        required_jars = {f"{name}-{VERSION}.jar" for name in REQUIRED - {"compileflow-api"}}
        if not shared_request_unit and not required_jars.issubset({jar.name for jar in jars}):
            raise ValueError(f"report lacks required upstream artifact classpath: {xml}")
        for jar in jars:
            expected = artifact_path(repository, jar.name)
            if (not jar.is_absolute() or jar.resolve() != expected.resolve()
                    or jar.name not in upstream or digest(jar) != upstream[jar.name]):
                raise ValueError(f"foreign upstream artifact in report classpath: {jar}")
            observed_artifacts[jar.name] = upstream[jar.name]
        verified.append({**report, "path": str(xml), "mtimeNs": xml.stat().st_mtime_ns})
    if observed_artifacts != upstream:
        raise ValueError(f"gate upstream artifacts differ from actual report classpaths: {path}")
    if schema == "compileflow-agent-durable-conformance/v1":
        shared = sum(report["tests"] for report in verified if report["class"] in DURABLE.SHARED_REQUEST_REQUIRED)
        database = sum(report["tests"] for report in verified) - shared
        if evidence.get("sharedRequestTests") != shared or evidence.get("databaseTests") != database:
            raise ValueError(f"gate database and shared request counts differ from reports: {path}")
    if evidence.get("tests") != sum(report["tests"] for report in verified):
        raise ValueError(f"gate test count differs from reports: {path}")
    return {"path": str(path.resolve()), "sha256": digest(path), "schema": schema,
            "tests": evidence["tests"], "reports": verified}


def verify(manifest, evidence_paths, output):
    value = load(manifest)
    if value.get("phase") != "bound":
        raise ValueError("verify requires a bound manifest")
    unchanged_sources(value, manifest)
    if artifacts(Path(value["repository"])) != value["upstreamArtifacts"]:
        raise ValueError("upstream artifacts changed since bind")
    if repository_files(Path(value["repository"])) != value["upstreamRepositoryFiles"]:
        raise ValueError("upstream repository files changed since bind")
    if not evidence_paths or len({path.resolve() for path in evidence_paths}) != len(evidence_paths):
        raise ValueError("at least one distinct gate evidence file is required")
    evidence = [verify_evidence(path, value) for path in evidence_paths]
    # Recheck after report verification, so hashing reports does not silently
    # straddle a source edit or artifact replacement.
    unchanged_sources(value, manifest)
    if artifacts(Path(value["repository"])) != value["upstreamArtifacts"]:
        raise ValueError("upstream artifacts changed during verification")
    if repository_files(Path(value["repository"])) != value["upstreamRepositoryFiles"]:
        raise ValueError("upstream repository files changed during verification")
    result = {**value, "phase": "verified", "verifiedAt": timestamp(), "evidence": evidence}
    write(output, result)
    return result


def checked_ref(value):
    if not re.fullmatch(r"[0-9a-f]{40}", value):
        raise ValueError("expected a full lowercase CompileFlow commit SHA")
    return value


def require_transfer_ref(value, compileflow_ref):
    checked_ref(compileflow_ref)
    if value.get("schema") != SCHEMA or value.get("phase") != "verified":
        raise ValueError("upstream transfer requires a verified paired source manifest")
    if value["upstream"]["head"] != compileflow_ref:
        raise ValueError("upstream transfer commit differs from the configured CompileFlow ref")
    if value["upstream"].get("matchesCommitTree") is not True:
        raise ValueError("upstream transfer requires the exact upstream commit tree; dirty inputs are local evidence only")


def export_upstream(manifest, output, compileflow_ref):
    value = load(manifest)
    require_transfer_ref(value, compileflow_ref)
    unchanged_sources(value, manifest)
    repository = Path(value["repository"])
    inventory = repository_files(repository)
    if inventory != value["upstreamRepositoryFiles"] or artifacts(repository) != value["upstreamArtifacts"]:
        raise ValueError("upstream transfer artifacts changed since bind")
    if output.exists() or output.is_symlink():
        raise ValueError("upstream transfer requires a new output directory")
    output.mkdir(parents=True)
    for files in inventory.values():
        for name in files:
            destination = output / "repository" / name
            destination.parent.mkdir(parents=True, exist_ok=True)
            shutil.copyfile(repository / name, destination)
    shutil.copyfile(manifest, output / "paired-sources.json")
    write(output / "transfer.json", {"schema": "compileflow-upstream-transfer/v1",
          "compileflowRef": compileflow_ref, "pairedManifestSha256": digest(manifest),
          "repositoryFiles": inventory})
    return verify_upstream_transfer(output, compileflow_ref)


def verify_upstream_transfer(directory, compileflow_ref):
    directory = directory.resolve()
    transfer = load(directory / "transfer.json")
    manifest = directory / "paired-sources.json"
    value = load(manifest)
    require_transfer_ref(value, compileflow_ref)
    if transfer.get("schema") != "compileflow-upstream-transfer/v1" or transfer.get("compileflowRef") != compileflow_ref:
        raise ValueError("unsupported or foreign upstream transfer")
    if digest(manifest) != transfer.get("pairedManifestSha256"):
        raise ValueError("upstream transfer paired manifest hash mismatch")
    repository = directory / "repository"
    inventory = repository_files(repository)
    listed = set(inventory["runtime"]) | set(inventory["tests"])
    actual = {path.relative_to(repository).as_posix() for path in repository.rglob("*") if not path.is_dir()}
    if actual != listed:
        raise ValueError("upstream transfer contains unlisted repository inputs")
    if inventory != transfer.get("repositoryFiles") or inventory != value["upstreamRepositoryFiles"]:
        raise ValueError("upstream transfer repository file hash mismatch")
    if artifacts(repository) != value["upstreamArtifacts"]:
        raise ValueError("upstream transfer main artifact hash mismatch")
    return {"phase": "transfer-verified", "compileflowRef": compileflow_ref,
            "runtimeFiles": len(inventory["runtime"]), "testFiles": len(inventory["tests"])}


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    commands = parser.add_subparsers(dest="command", required=True)
    ref_args = commands.add_parser("upstream-ref", help="print this checkout's paired CompileFlow commit")
    ref_args.add_argument("--candidate", help="a different commit for an explicit conformance check")
    capture_args = commands.add_parser("capture", help="before clean upstream build/install")
    for name in ("root", "upstream", "repository"):
        capture_args.add_argument("--" + name, type=Path, required=True)
    bind_args = commands.add_parser("bind", help="after upstream install, before Agent tests")
    verify_args = commands.add_parser("verify", help="after the existing evidence gates")
    export_args = commands.add_parser("export-upstream", help="transfer only this run's verified CF Maven inputs")
    transfer_args = commands.add_parser("verify-upstream-transfer", help="verify an isolated downstream CF repository")
    for command in (capture_args, bind_args, verify_args, export_args):
        command.add_argument("--manifest", type=Path, required=True)
    verify_args.add_argument("--evidence", type=Path, action="extend", nargs="+", required=True)
    verify_args.add_argument("--output", type=Path, required=True)
    export_args.add_argument("--output", type=Path, required=True)
    transfer_args.add_argument("--directory", type=Path, required=True)
    for command in (export_args, transfer_args):
        command.add_argument("--compileflow-ref", required=True)
    args = parser.parse_args()
    try:
        if args.command == "upstream-ref":
            pin = Path(__file__).resolve().parents[1] / "integrations/compileflow/upstream.ref"
            print(checked_ref(args.candidate or pin.read_text(encoding="ascii").removesuffix("\n")))
            return 0
        if args.command == "capture":
            result = capture(args.root, args.upstream, args.repository, args.manifest)
        elif args.command == "bind":
            result = bind(args.manifest)
        elif args.command == "export-upstream":
            result = export_upstream(args.manifest, args.output, args.compileflow_ref)
        elif args.command == "verify-upstream-transfer":
            result = verify_upstream_transfer(args.directory, args.compileflow_ref)
        else:
            result = verify(args.manifest, args.evidence, args.output)
        print(json.dumps({"phase": result["phase"],
                          **({"manifest": str(args.manifest.resolve())} if hasattr(args, "manifest") else {}),
                          **({"reportsNotBefore": result["reportsNotBefore"]} if "reportsNotBefore" in result else {})}))
    except (ValueError, OSError, KeyError, TypeError, subprocess.CalledProcessError, ET.ParseError) as failure:
        print(f"Paired source evidence rejected: {failure}", file=sys.stderr)
        return 1
    return 0


if __name__ == "__main__":
    sys.exit(main())
