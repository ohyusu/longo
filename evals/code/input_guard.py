"""Internal, opt-in HarnessBench input binding. No business scoring or OS sandbox."""
from __future__ import annotations

import difflib
import hashlib
import json
import os
import sys
import platform
import stat
import time
import uuid
from pathlib import Path, PurePosixPath

MIB = 1024 * 1024
BASE_ENV = ("PATH", "JAVA_HOME", "LANG", "LC_ALL", "SYSTEMROOT", "WINDIR", "COMSPEC", "PATHEXT")
STAGES = ("PRE_ADAPTER", "PRE_VERIFIER", "POST_VERIFIER")
RAW = ("artifacts/model-observations.jsonl", "artifacts/tool-invocations.jsonl",
       "artifacts/turn-results.json", "artifacts/resource-lifecycle.json")
EVIDENCE_IDS = ("modelObservations", "toolInvocations", "turnResults", "resourceLifecycle", "trajectory")


class GuardError(RuntimeError):
    def __init__(self, code, message, object_id="preparation"):
        super().__init__(message)
        self.code, self.object_id = code, object_id


def canonical(value):
    return json.dumps(value, ensure_ascii=False, sort_keys=True, separators=(",", ":"), allow_nan=False).encode("utf-8")


def sha(data):
    return hashlib.sha256(data).hexdigest()


def require(condition, message, code="LOCK_INVALID"):
    if not condition:
        raise GuardError(code, message)


def closed(value, keys):
    require(type(value) is dict and set(value) == set(keys), "invalid closed object: " + ",".join(keys))


def digest(value):
    return isinstance(value, str) and len(value) == 64 and all(c in "0123456789abcdef" for c in value)


def number(value, low, high):
    return type(value) is int and low <= value <= high


def strings(value, nonempty=True):
    return isinstance(value, list) and (bool(value) or not nonempty) and all(isinstance(x, str) and x for x in value)


def decode(data):
    def pairs(items):
        out = {}
        for k, v in items:
            require(k not in out, "duplicate JSON key")
            out[k] = v
        return out
    def constant(_):
        raise GuardError("LOCK_INVALID", "nonfinite JSON")
    try:
        value = json.loads(data.decode("utf-8"), object_pairs_hook=pairs, parse_constant=constant)
    except (ValueError, UnicodeError, RecursionError) as error:
        raise GuardError("LOCK_INVALID", "invalid bounded JSON") from error
    def depth(v, level=0):
        require(level <= 32, "JSON nesting exceeds 32", "LIMIT_EXCEEDED")
        if isinstance(v, dict):
            for item in v.values():
                depth(item, level + 1)
        elif isinstance(v, list):
            for item in v:
                depth(item, level + 1)
    depth(value)
    return value


def safe_relative(value):
    require(isinstance(value, str) and value and "\\" not in value and "\0" not in value, "invalid relative path")
    p = PurePosixPath(value)
    require(not p.is_absolute() and p.as_posix() == value and all(x not in (".", "..", "") for x in p.parts), "unsafe relative path")
    require(len(p.parts) <= 16 and len(value.encode("utf-8")) <= 1024, "path limit", "LIMIT_EXCEEDED")
    return p


def no_links(path):
    path = Path(path)
    require(path.is_absolute(), "expected absolute path")
    for item in reversed((path, *path.parents)):
        try:
            mode = item.lstat().st_mode
        except FileNotFoundError as error:
            raise GuardError("NOT_FOUND", str(path)) from error
        if stat.S_ISLNK(mode):
            raise GuardError("SYMLINK", str(item))


class ReadBudget:
    """Charge opened-file attempts and consumed bytes even when their read later fails."""
    def __init__(self, max_bytes=2*1024*MIB, max_files=8192):
        self.max_bytes, self.max_files = max_bytes, max_files
        self.bytes, self.files = 0, 0

    def start(self):
        require(self.files < self.max_files and self.bytes < self.max_bytes, "checkpoint total bound", "LIMIT_EXCEEDED")
        self.files += 1

    def remaining(self):
        return max(0, self.max_bytes-self.bytes)

    def charge(self, size):
        self.bytes += size
        require(self.bytes <= self.max_bytes, "checkpoint total byte bound", "LIMIT_EXCEEDED")


def regular(path, cap, *, keep=False, prefix=None, consume=None, budget=None):
    """Read at most cap+1 bytes from one opened ordinary POSIX file."""
    path = Path(path)
    if budget is not None:
        budget.start()
        cap = min(cap, budget.remaining())
    require(os.name == "posix" and hasattr(os, "O_NOFOLLOW"), "unsupported guarded file profile")
    no_links(path)
    fd = os.open(path, os.O_RDONLY | os.O_NOFOLLOW | os.O_NONBLOCK)
    try:
        first = os.fstat(fd)
        require(stat.S_ISREG(first.st_mode), "not ordinary file: " + str(path), "NOT_REGULAR")
        require(first.st_size <= cap, "file exceeds bound: " + str(path), "LIMIT_EXCEEDED")
        if prefix:
            prefix(first.st_size)
        h, legacy, size, chunks = hashlib.sha256(), hashlib.sha256(b"F\0"), 0, []
        while True:
            request = min(65536, cap + 1 - size)
            if budget is not None:
                request = min(request, budget.remaining())
            part = os.read(fd, request)
            if not part:
                break
            size += len(part)
            if budget is not None:
                budget.charge(len(part))
            require(size <= cap, "file grew beyond bound", "LIMIT_EXCEEDED")
            h.update(part)
            legacy.update(part)
            if consume:
                consume(part)
            if keep:
                chunks.append(part)
        last = os.fstat(fd)
        current = path.lstat()
        signature = lambda x: (x.st_dev, x.st_ino, x.st_size, x.st_mtime_ns, x.st_ctime_ns)
        require(size == first.st_size and signature(first) == signature(last) == signature(current),
                "file changed while reading", "UNSTABLE_READ")
        fact = {"algorithm": "FILE_SHA256", "sha256": h.hexdigest(), "bytes": size, "fileCount": 1}
        return fact, b"".join(chunks) if keep else None, legacy.hexdigest()
    finally:
        os.close(fd)


def tree(path, *, max_files=4096, max_file_bytes=16*MIB, max_bytes=256*MIB, keep=False, exclude=(), budget=None):
    path = Path(path)
    no_links(path)
    require(path.is_dir(), "tree root is not directory", "NOT_REGULAR")
    files, dirs, nodes = [], [], 0
    stack = [(path, 0)]
    while stack:
        directory, depth = stack.pop()
        require(depth <= 16, "tree depth", "LIMIT_EXCEEDED")
        no_links(directory)
        with os.scandir(directory) as entries:
            for entry in entries:
                nodes += 1
                require(nodes <= min(8192, 2*max_files), "tree node cap", "LIMIT_EXCEEDED")
                child = Path(entry.path)
                rel = child.relative_to(path).as_posix()
                safe_relative(rel)
                mode = entry.stat(follow_symlinks=False).st_mode
                if stat.S_ISLNK(mode):
                    raise GuardError("SYMLINK", rel)
                if stat.S_ISDIR(mode):
                    dirs.append(rel)
                    stack.append((child, depth+1))
                elif stat.S_ISREG(mode):
                    files.append((rel, child))
                    require(len(files) <= max_files, "tree file cap", "LIMIT_EXCEEDED")
                else:
                    raise GuardError("NOT_REGULAR", rel)
    h, total, identities, contents = hashlib.sha256(), 0, {}, {}
    for rel, child in sorted(files):
        if rel in exclude:
            continue
        encoded = rel.encode("utf-8")
        def prefix(size):
            h.update(b"F" + len(encoded).to_bytes(4, "big") + encoded + size.to_bytes(8, "big"))
        fact, data, legacy = regular(child, min(max_file_bytes, max_bytes-total), keep=keep, prefix=prefix, consume=h.update, budget=budget)
        total += fact["bytes"]
        identities[rel] = legacy
        if keep:
            contents[rel] = data
    return {"fact": {"algorithm": "TREE_SNAPSHOT_V1", "sha256": h.hexdigest(), "bytes": total,
                     "fileCount": len(identities)}, "files": identities, "contents": contents, "dirs": dirs}


def expected(spec):
    return {"algorithm": "FILE_SHA256" if spec["kind"] == "FILE" else "TREE_SNAPSHOT_V1",
            "sha256": spec.get("sha256", spec.get("treeSha256")), "bytes": spec["bytes"],
            "fileCount": 1 if spec["kind"] == "FILE" else spec["fileCount"]}


def projection(inputs, scope):
    return [{"id": x["id"], "kind": x["kind"], "digest": expected(x)["sha256"],
             "bytes": x["bytes"], "fileCount": expected(x)["fileCount"]}
            for x in sorted(inputs, key=lambda x: x["id"]) if x["scope"] == scope]


def common_fingerprint(lock):
    return sha(canonical({"schemaVersion": 1, "inputs": projection(lock["inputs"], "COMMON"),
                          "inheritedEnvironment": lock["binding"]["inheritedEnvironment"]}))


def arm_fingerprint(lock):
    return sha(canonical({"schemaVersion": 1, "inputs": projection(lock["inputs"], "ARM"),
                          "classpathInputIds": lock["binding"]["classpathInputIds"]}))


def error_record(error, object_id=None):
    return {"objectId": object_id or getattr(error, "object_id", "preparation"),
            "code": getattr(error, "code", "READ_ERROR"), "exceptionType": type(error).__name__,
            "message": str(error)[:1024]}


def bounded_errors(errors):
    if len(errors) <= 32:
        return errors
    return errors[:31] + [{"objectId": "preparation", "code": "LIMIT_EXCEEDED", "exceptionType": None,
                          "message": f"diagnostic error limit exceeded: omitted {len(errors)-31} error(s)"}]


def atomic_exclusive_json(path, value, limit=16*MIB):
    data = canonical(value) + b"\n"
    require(len(data) <= limit, "report exceeds bound", "LIMIT_EXCEEDED")
    with Path(path).open("xb") as target:
        target.write(data)


class Guard:
    def __init__(self, path, expected_sha, output, record=None):
        self.path, self.output = Path(path).absolute(), Path(output).resolve()
        self.record = record if record is not None else {"schemaVersion": 1, "contractId": None, "armId": None, "lockPath": str(self.path),
                       "expectedLockSha256": expected_sha, "actualLockSha256": None, "checkpoints": [], "passed": False}
        self.lock, self.cache, self.evidence_before = None, {}, {}
        require(digest(expected_sha), "invalid expected lock SHA")
        fact, data, _ = regular(self.path, MIB, keep=True)
        self.record["actualLockSha256"] = fact["sha256"]
        require(fact["sha256"] == expected_sha, "reviewed lock SHA mismatch", "LOCK_DIGEST_MISMATCH")
        lock = decode(data)
        self.validate(lock)
        self.lock = lock
        self.record.update(contractId=lock["contractId"], armId=lock["armId"])
        self.lock_fact = fact
        self.by_id = {x["id"]: x for x in lock["inputs"]}

    def validate(self, lock):
        closed(lock, ("schemaVersion", "contractId", "armId", "binding", "inputs", "workspace", "evidence"))
        require(type(lock["schemaVersion"]) is int and lock["schemaVersion"] == 1, "lock version")
        require(all(isinstance(lock[x], str) and lock[x] for x in ("contractId", "armId")), "lock identity")
        b = lock["binding"]
        closed(b, ("manifestInput", "promptInput", "fixtureInput", "oracleInput", "protocolInputs", "expectedComparisonInput",
                   "harness", "adapterArgv", "verificationArgv", "allowedEnvironmentNames", "inheritedEnvironment", "classpathInputIds"))
        closed(b["harness"], ("id", "revision", "variant"))
        require(all(isinstance(x, str) and x for x in b["harness"].values()), "harness identity")
        require(strings(b["adapterArgv"]) and isinstance(b["verificationArgv"], list) and b["verificationArgv"]
                and all(strings(x) for x in b["verificationArgv"]), "argv templates")
        require(strings(b["allowedEnvironmentNames"], False) and len(set(b["allowedEnvironmentNames"])) == len(b["allowedEnvironmentNames"]), "environment names")
        env = b["inheritedEnvironment"]
        closed(env, set(BASE_ENV) | set(b["allowedEnvironmentNames"]))
        require(all(v is None or isinstance(v, str) and len(v.encode("utf-8")) <= 8192 for v in env.values()), "environment values")
        require(isinstance(lock["inputs"], list) and 1 <= len(lock["inputs"]) <= 512, "input count")
        ids = set()
        for x in lock["inputs"]:
            require(type(x) is dict and x.get("kind") in ("FILE", "TREE"), "input kind")
            keys = ("id", "scope", "kind", "path", "sha256", "bytes", "maxBytes") if x["kind"] == "FILE" else (
                "id", "scope", "kind", "path", "treeSha256", "fileCount", "bytes", "maxFileBytes", "maxBytes", "maxFiles")
            closed(x, keys)
            require(isinstance(x["id"], str) and x["id"] and x["id"] not in ids and not x["id"].startswith("@"), "input id")
            ids.add(x["id"])
            require(x["scope"] in ("COMMON", "ARM") and isinstance(x["path"], str), "input scope/path")
            p = Path(x["path"])
            # Do not re-resolve a frozen path through a newly installed symlink.
            # Actual component types are checked by sources()/regular()/tree().
            require(p.is_absolute() and str(p) == x["path"] and p == Path(os.path.abspath(p)), "input path must be canonical absolute path")
            require(not p.is_relative_to(self.output) and p != self.path, "input overlaps output or lock")
            if x["kind"] == "TREE":
                require(not self.output.is_relative_to(p) and not self.path.is_relative_to(p), "input tree contains output or own lock")
            require(digest(expected(x)["sha256"]) and number(x["maxBytes"], 1, 256*MIB)
                    and number(x["bytes"], 0, x["maxBytes"]), "input digest/byte bounds")
            if x["kind"] == "TREE":
                require(number(x["maxFiles"], 1, 4096) and number(x["fileCount"], 1, x["maxFiles"])
                        and number(x["maxFileBytes"], 1, 16*MIB), "tree bounds")
        by_id = {x["id"]: x for x in lock["inputs"]}
        for name, kind in (("manifestInput", "FILE"), ("promptInput", "FILE"), ("fixtureInput", "TREE"), ("oracleInput", "FILE")):
            require(b[name] in ids and by_id[b[name]]["kind"] == kind, "missing binding " + name)
        require(by_id[b["manifestInput"]]["maxBytes"] <= MIB and by_id[b["promptInput"]]["maxBytes"] <= 262144
                and by_id[b["oracleInput"]]["maxBytes"] <= MIB, "bound manifest/prompt/oracle limits")
        fixture_spec = by_id[b["fixtureInput"]]
        require(fixture_spec["maxFiles"] <= 64 and fixture_spec["maxFileBytes"] <= MIB and fixture_spec["maxBytes"] <= 8*MIB, "bound fixture limits")
        for name in ("protocolInputs", "classpathInputIds"):
            require(strings(b[name]) and len(set(b[name])) == len(b[name]) and set(b[name]) <= ids, "binding ids")
        require(Path(by_id[b["oracleInput"]]["path"]).is_relative_to(Path(by_id[b["fixtureInput"]]["path"])), "oracle outside fixture")
        closed(lock["workspace"], ("fixtureInput", "allowedNewFiles"))
        require(lock["workspace"]["fixtureInput"] == b["fixtureInput"] and strings(lock["workspace"]["allowedNewFiles"]), "workspace binding")
        require(len(set(lock["workspace"]["allowedNewFiles"])) == len(lock["workspace"]["allowedNewFiles"]), "duplicate allowed file")
        for value in lock["workspace"]["allowedNewFiles"]:
            safe_relative(value)
        closed(lock["evidence"], ("files", "oracleOutput"))
        require(isinstance(lock["evidence"]["files"], list) and 1 <= len(lock["evidence"]["files"]) <= 5, "evidence list")
        evidence_ids, evidence_paths = set(), set()
        for x in [*lock["evidence"]["files"], lock["evidence"]["oracleOutput"]]:
            closed(x, ("id", "base", "relativePath", "maxBytes"))
            require(isinstance(x["id"], str) and x["id"] and x["id"] not in evidence_ids, "evidence id")
            evidence_ids.add(x["id"])
            require(x["base"] in ("WORKSPACE", "OUTPUT"), "evidence base")
            safe_relative(x["relativePath"])
            key = (x["base"], x["relativePath"])
            require(key not in evidence_paths and number(x["maxBytes"], 1, 4*MIB), "evidence bounds/path")
            evidence_paths.add(key)
        require(lock["evidence"]["oracleOutput"]["maxBytes"] <= MIB, "oracle result limit")
        c = b["expectedComparisonInput"]
        closed(c, ("schemaVersion", "corpusId", "taskId", "taskContractSha256", "fixtureTreeSha256", "promptSha256", "modelId", "providerFingerprint", "toolchainFingerprint", "seed", "budgets", "executionProfile", "networkPolicy", "host"))
        require(type(c["schemaVersion"]) is int and c["schemaVersion"] == 1 and type(c["seed"]) is int, "comparison version/seed type")
        require(all(isinstance(c[k], str) and c[k] for k in ("corpusId", "taskId", "modelId", "providerFingerprint", "executionProfile", "networkPolicy")), "comparison string fields")
        require(all(digest(c[k]) for k in ("taskContractSha256", "fixtureTreeSha256", "promptSha256", "toolchainFingerprint")), "comparison digest fields")
        closed(c["host"], ("system", "release", "machine", "python"))
        require(all(isinstance(x, str) and x for x in c["host"].values()), "comparison host fields")
        closed(c["budgets"], ("wallClockSeconds", "maxCapturedOutputBytes", "maxTrajectoryBytes"))
        require(number(c["budgets"]["wallClockSeconds"], 1, 86400) and number(c["budgets"]["maxCapturedOutputBytes"], 1024, 16*MIB)
                and number(c["budgets"]["maxTrajectoryBytes"], 1024, 4*MIB), "comparison budgets")
        require(c["toolchainFingerprint"] == common_fingerprint(lock), "COMMON fingerprint must bind leaf inputs")
        require(b["harness"]["revision"] == arm_fingerprint(lock), "arm revision must bind own leaf inputs")
        require(not self.path.is_relative_to(self.output), "lock inside output")

    def sources(self):
        observations, errors, budget = [], [], ReadBudget()
        specs = [{"id": "@lock", "kind": "FILE", "path": str(self.path), "maxBytes": MIB,
                  "sha256": self.lock_fact["sha256"], "bytes": self.lock_fact["bytes"]}, *self.lock["inputs"]]
        self.cache = {}
        for spec in specs:
            fact = None
            try:
                capture = spec["id"] in (self.lock["binding"]["manifestInput"], self.lock["binding"]["promptInput"], self.lock["binding"]["fixtureInput"])
                if spec["kind"] == "FILE":
                    fact, data, _ = regular(spec["path"], spec["maxBytes"], keep=capture, budget=budget)
                    if capture:
                        self.cache[spec["id"]] = data
                else:
                    require(budget.remaining() > 0 and budget.files < budget.max_files, "checkpoint total bound", "LIMIT_EXCEEDED")
                    snap = tree(spec["path"], max_files=min(spec["maxFiles"], budget.max_files-budget.files),
                                max_file_bytes=spec["maxFileBytes"], max_bytes=spec["maxBytes"], keep=capture, budget=budget)
                    fact = snap["fact"]
                    if capture:
                        self.cache[spec["id"]] = snap
                require(fact == expected(spec), "source digest/size/count mismatch", "DIGEST_MISMATCH")
                status = "PASS"
            except (OSError, GuardError, UnicodeError) as error:
                errors.append(error_record(error, spec["id"]))
                status = "FAIL"
            observations.append({"objectId": spec["id"], "mode": "COMPARE_LOCK", "expected": expected(spec), "actual": fact, "status": status})
        return observations, errors

    def evidence_path(self, spec):
        base = self.output / "workspace" if spec["base"] == "WORKSPACE" else self.output
        return base / spec["relativePath"]

    def checkpoint(self, stage):
        observations, errors = self.sources()
        fixture = self.by_id[self.lock["binding"]["fixtureInput"]]
        protected_fact = None
        self.workspace_snapshot = None
        try:
            full = tree(self.output / "workspace", max_files=128, max_file_bytes=2*MIB, max_bytes=16*MIB, keep=True)
            self.workspace_snapshot = full
            protected = tree(self.output / "workspace", max_files=128, max_file_bytes=MIB, max_bytes=8*MIB,
                             exclude=self.lock["workspace"]["allowedNewFiles"])
            protected_fact = protected["fact"]
            wanted = expected(fixture)
            require(protected["fact"] == wanted, "protected workspace changed", "DIGEST_MISMATCH")
            initial = self.initial
            added = set(full["files"]) - set(initial["files"])
            allowed = set(self.lock["workspace"]["allowedNewFiles"])
            require(added == (set() if stage == "PRE_ADAPTER" else allowed), "workspace file set differs", "DIGEST_MISMATCH")
            observations.append({"objectId": "@workspace", "mode": "COMPARE_LOCK", "expected": wanted,
                                 "actual": protected["fact"], "status": "PASS"})
        except (OSError, GuardError, UnicodeError) as error:
            errors.append(error_record(error, "@workspace"))
            observations.append({"objectId": "@workspace", "mode": "COMPARE_LOCK", "expected": expected(fixture), "actual": protected_fact, "status": "FAIL"})
        specs = [*self.lock["evidence"]["files"], self.lock["evidence"]["oracleOutput"],
                 {"id": "@result", "base": "OUTPUT", "relativePath": "result.json", "maxBytes": 16*MIB}]
        for spec in specs:
            object_id, path = "@evidence:" + spec["id"], self.evidence_path(spec)
            is_raw = spec in self.lock["evidence"]["files"]
            absence = stage == "PRE_ADAPTER" or spec["id"] == "@result" or (not is_raw and stage == "PRE_VERIFIER")
            mode = "ABSENT" if absence else "COMPARE_PRE_VERIFIER" if is_raw and stage == "POST_VERIFIER" else "CAPTURE"
            exp = self.evidence_before.get(spec["id"]) if mode == "COMPARE_PRE_VERIFIER" else None
            actual = None
            try:
                if absence:
                    require(not os.path.lexists(path), "reserved evidence output exists", "OUTPUT_COLLISION")
                else:
                    actual, data, _ = regular(path, spec["maxBytes"], keep=True)
                    if mode == "COMPARE_PRE_VERIFIER":
                        require(exp is not None and actual == exp, "evidence changed across verifier", "DIGEST_MISMATCH")
                    if stage == "PRE_VERIFIER" and is_raw:
                        self.evidence_before[spec["id"]] = actual
                        if spec["id"] == "trajectory":
                            self.trajectory_data = data
                status = "PASS"
            except (OSError, GuardError, UnicodeError) as error:
                errors.append(error_record(error, object_id))
                status = "FAIL"
            observations.append({"objectId": object_id, "mode": mode, "expected": exp, "actual": actual, "status": status})
        cp = {"stage": stage, "status": "FAIL" if errors else "PASS", "blockedBy": None,
              "observations": observations, "errors": bounded_errors(errors)}
        self.record["checkpoints"].append(cp)
        return cp["status"] == "PASS"

    def skip(self, stage, cause):
        self.record["checkpoints"].append({"stage": stage, "status": "SKIPPED", "blockedBy": cause, "observations": [], "errors": []})


def skipped(argv, cwd, reason):
    return {"argv": argv, "cwd": str(cwd), "exitCode": None, "timedOut": False, "startError": None,
            "durationMs": 0, "skipped": True, "skipReason": reason}


def dispatch_unknown(argv, cwd):
    return {"argv": argv, "cwd": str(cwd), "exitCode": None, "timedOut": None, "startError": None,
            "durationMs": None, "skipped": False, "dispatchAttempted": True, "completionState": "UNKNOWN"}


def process_ok(value):
    return (type(value) is dict and value.get("skipped", False) is False and value.get("startError") is None
            and type(value.get("exitCode")) is int and value["exitCode"] == 0 and value.get("timedOut") is False)


def guarded_success(record):
    if type(record) is not dict:
        return False
    cps = record.get("checkpoints", [])
    return (record.get("contractId") is not None and record.get("armId") is not None
            and type(cps) is list and all(type(x) is dict for x in cps)
            and [x.get("stage") for x in cps] == list(STAGES)
            and all(x.get("status") == "PASS" and x.get("blockedBy") is None and type(x.get("errors")) is list and x["errors"] == []
                    and type(x.get("observations")) is list and bool(x["observations"])
                    and all(type(o) is dict and o.get("status") == "PASS" for o in x["observations"]) for x in cps))


def line_changes(before, after, paths):
    added = deleted = omitted = 0
    for name in paths:
        a, b = before.get(name, b""), after.get(name, b"")
        if len(a)+len(b) > 4*MIB or b"\0" in a or b"\0" in b:
            omitted += 1
            continue
        matcher = difflib.SequenceMatcher(a=a.decode("utf-8", errors="replace").splitlines(),
                                         b=b.decode("utf-8", errors="replace").splitlines(), autojunk=False)
        for operation, a0, a1, b0, b1 in matcher.get_opcodes():
            if operation in ("delete", "replace"):
                deleted += a1-a0
            if operation in ("insert", "replace"):
                added += b1-b0
    return {"added": added, "deleted": deleted, "omittedFiles": omitted}


def run_guarded(args, bench):
    """Called only for paired explicit flags; all result skeletons remain in memory."""
    require(bool(args.input_guard_lock) and bool(args.expected_input_guard_sha256), "guard flags must be supplied together")
    output = Path(args.output).resolve()
    output.mkdir(parents=True, exist_ok=False)
    run_id, started_at, started = str(uuid.uuid4()), bench.utc_now(), time.monotonic()
    workspace, scratch = output / "workspace", output / "scratch"
    scratch.mkdir()
    guard = None
    record = {"schemaVersion": 1, "contractId": None, "armId": None, "lockPath": str(Path(args.input_guard_lock).absolute()),
              "expectedLockSha256": args.expected_input_guard_sha256, "actualLockSha256": None, "checkpoints": [], "passed": False}
    result = {"schemaVersion": 1, "generatedAt": bench.utc_now(), "runId": run_id,
              "comparisonInput": None, "comparisonFingerprint": None, "preparationFailed": True,
              "adapter": skipped([], workspace, "PRE_ADAPTER"), "verification": {"passed": False, "commands": []},
              "trajectory": {"valid": False, "reason": "not observed", "eventCount": 0},
              "metrics": bench.trajectory_metrics([]), "productCompleted": False, "verifiedTaskSuccess": False,
              "startedAt": started_at, "agentDurationMs": 0, "agentDurationSource": "not-executed",
              "change": {"initialTreeSha256": None, "finalTreeSha256": None, "initialBytes": None, "finalBytes": None,
                         "paths": [], "pathPolicy": {"passed": False, "missingRequired": [], "outsideAllowed": [], "forbidden": []},
                         "lineChanges": {"added": 0, "deleted": 0, "omittedFiles": 0}}}
    phase = "preparation"
    try:
        guard = Guard(args.input_guard_lock, args.expected_input_guard_sha256, output, record)
        record = guard.record
        lock, b = guard.lock, guard.lock["binding"]
        result["comparisonInput"] = b["expectedComparisonInput"]
        result["comparisonFingerprint"] = sha(canonical(b["expectedComparisonInput"]))
        result["harness"] = b["harness"]
        intended = b["expectedComparisonInput"]
        result["corpus"] = {"id": intended["corpusId"], "taskId": intended["taskId"], "purpose": None,
                            "taskType": None, "language": None, "buildSystem": None, "contamination": None}
        result["model"] = {"id": intended["modelId"], "providerFingerprint": intended["providerFingerprint"], "seed": intended["seed"]}
        result["execution"] = {"profile": intended["executionProfile"], "networkPolicy": intended["networkPolicy"],
                               "toolchainFingerprint": intended["toolchainFingerprint"], "allowedEnvironmentNames": b["allowedEnvironmentNames"], "host": intended["host"]}
        result["verification"]["commands"] = [skipped(argv, workspace, "PRE_ADAPTER") for argv in b["verificationArgv"]]
        preliminary, errors = guard.sources()
        if errors:
            record["checkpoints"].append({"stage": "PRE_ADAPTER", "status": "FAIL", "blockedBy": None, "observations": preliminary, "errors": bounded_errors(errors)})
            raise GuardError("DIGEST_MISMATCH", "source preparation failed: " + errors[0]["message"])
        manifest_path = Path(guard.by_id[b["manifestInput"]]["path"])
        require(Path(args.manifest).resolve() == manifest_path, "manifest argument mismatch", "ARGUMENT_MISMATCH")
        cached = {Path(guard.by_id[key]["path"]): value for key, value in guard.cache.items() if isinstance(value, bytes)}
        initial = guard.cache[b["fixtureInput"]]
        def cached_read(path):
            require(Path(path) in cached, "manifest loader requested an unbound file")
            return cached[Path(path)]
        def cached_tree(path):
            require(Path(path) == Path(guard.by_id[b["fixtureInput"]]["path"]), "manifest loader requested an unbound fixture")
            return initial["fact"]["sha256"], initial["files"], initial["fact"]["bytes"]
        manifest, root = bench.load_manifest(manifest_path, file_reader=cached_read, snapshot_reader=cached_tree)
        task = bench.find_task(manifest, args.task)
        require(set(task["verification"]["requiredChangedPaths"]) == set(lock["workspace"]["allowedNewFiles"])
                and set(task["verification"]["allowedChangedGlobs"]) == set(lock["workspace"]["allowedNewFiles"]), "guard workspace policy differs from manifest")
        fixture, prompt = root / task["repository"]["fixture"], root / task["promptFile"]
        require(fixture.resolve() == Path(guard.by_id[b["fixtureInput"]]["path"]) and prompt.resolve() == Path(guard.by_id[b["promptInput"]]["path"]), "task path binding")
        require(json.loads(args.adapter_argv) == b["adapterArgv"] and [x["argv"] for x in task["verification"]["commands"]] == b["verificationArgv"], "argv binding", "ARGUMENT_MISMATCH")
        require({"id": args.harness, "revision": args.harness_revision, "variant": args.variant} == b["harness"] and bench.experiment_from_args(args) is None, "harness binding", "ARGUMENT_MISMATCH")
        require(args.allow_env == b["allowedEnvironmentNames"] and {k: os.environ.get(k) for k in b["inheritedEnvironment"]} == b["inheritedEnvironment"], "environment binding", "ARGUMENT_MISMATCH")
        comparison = {"schemaVersion": 1, "corpusId": manifest["corpusId"], "taskId": task["id"], "taskContractSha256": sha(canonical(task)),
                      "fixtureTreeSha256": initial["fact"]["sha256"], "promptSha256": sha(cached_read(prompt)),
                      "modelId": args.model, "providerFingerprint": args.provider_fingerprint, "toolchainFingerprint": args.toolchain_fingerprint,
                      "seed": args.seed, "budgets": task["budgets"], "executionProfile": args.execution_profile, "networkPolicy": args.network_policy,
                      "host": {"system": platform.system(), "release": platform.release(), "machine": platform.machine(), "python": platform.python_version()}}
        require(comparison == b["expectedComparisonInput"], "comparison input binding", "ARGUMENT_MISMATCH")
        guard.initial = initial
        workspace.mkdir()
        for directory in initial["dirs"]:
            (workspace / directory).mkdir(parents=True, exist_ok=True)
        for relative, data in initial["contents"].items():
            target = workspace / relative
            target.parent.mkdir(parents=True, exist_ok=True)
            target.write_bytes(data)
        values = {"fixture": str(fixture), "workspace": str(workspace), "scratch": str(scratch), "prompt": str(prompt),
                  "trajectory": str(output / "trajectory.jsonl"), "output": str(output)}
        environment = bench.minimal_environment(output, args.allow_env)
        environment.update({"HARNESSBENCH_RUN_ID": run_id, "HARNESSBENCH_TASK_ID": task["id"], "HARNESSBENCH_WORKSPACE": str(workspace),
                            "HARNESSBENCH_PROMPT_FILE": str(prompt), "HARNESSBENCH_TRAJECTORY_FILE": values["trajectory"], "HARNESSBENCH_MODEL_ID": args.model,
                            "HARNESSBENCH_SEED": str(args.seed), "HARNESSBENCH_EXECUTION_PROFILE": args.execution_profile, "HARNESSBENCH_NETWORK_POLICY": args.network_policy,
                            "HARNESSBENCH_HARNESS_ID": args.harness, "HARNESSBENCH_HARNESS_REVISION": args.harness_revision, "HARNESSBENCH_VARIANT": args.variant})
        if any("{python}" in arg for argv in [b["adapterArgv"], *b["verificationArgv"]] for arg in argv):
            python = str(Path(sys.executable).resolve())
            require(any(x["kind"] == "FILE" and x["scope"] == "COMMON" and x["path"] == python
                        for x in guard.by_id.values()), "Python interpreter is not a locked common input", "ARGUMENT_MISMATCH")
        adapter_argv = bench.expand_argv(b["adapterArgv"], values)
        verifier_argv = [bench.expand_argv(x, values) for x in b["verificationArgv"]]
        result.update(corpus={"id": manifest["corpusId"], "purpose": manifest["purpose"], "taskId": task["id"], "taskType": task["taskType"],
                              "language": task["language"], "buildSystem": task["buildSystem"], "contamination": task["contamination"]},
                      model={"id": args.model, "providerFingerprint": args.provider_fingerprint, "seed": args.seed},
                      execution={"profile": args.execution_profile, "networkPolicy": args.network_policy, "toolchainFingerprint": args.toolchain_fingerprint,
                                 "allowedEnvironmentNames": sorted(args.allow_env), "host": comparison["host"]})
        result["adapter"] = skipped(adapter_argv, workspace, "PRE_ADAPTER")
        result["verification"]["commands"] = [skipped(x, workspace, "PRE_ADAPTER") for x in verifier_argv]
        if guard.checkpoint("PRE_ADAPTER"):
            result["preparationFailed"] = False
            phase = "adapter"
            result["adapter"] = dispatch_unknown(adapter_argv, workspace)
            result["agentDurationMs"], result["agentDurationSource"] = None, "unavailable"
            result["adapter"] = bench.run_process(adapter_argv, workspace, environment, task["budgets"]["wallClockSeconds"], task["budgets"]["maxCapturedOutputBytes"], output, "adapter")
            result["agentDurationMs"] = result["adapter"]["durationMs"]
            result["agentDurationSource"] = "adapter-process-fallback"
            phase = "PRE_VERIFIER"
            ready_to_verify = guard.checkpoint("PRE_VERIFIER")
            after = guard.workspace_snapshot
            if ready_to_verify:
                verification_env = {k: v for k, v in environment.items() if k not in args.allow_env}
                commands = result["verification"]["commands"]
                for i, command in enumerate(task["verification"]["commands"]):
                    cwd = workspace if "cwd" not in command else bench.resolve_inside(workspace, command["cwd"], "verification.cwd")
                    phase = f"verification-{i+1:02d}"
                    commands[i] = dispatch_unknown(verifier_argv[i], cwd)
                    commands[i] = bench.run_process(verifier_argv[i], cwd, verification_env, command["timeoutSeconds"], task["budgets"]["maxCapturedOutputBytes"], output, phase)
                phase = "POST_VERIFIER"
                guard.checkpoint("POST_VERIFIER")
            else:
                result["verification"]["commands"] = [skipped(x, workspace, "PRE_VERIFIER") for x in verifier_argv]
                guard.skip("POST_VERIFIER", "PRE_VERIFIER")
        else:
            after = guard.workspace_snapshot
            guard.skip("PRE_VERIFIER", "PRE_ADAPTER")
            guard.skip("POST_VERIFIER", "PRE_ADAPTER")
        if after is not None:
            paths = bench.changed_paths(initial["files"], after["files"])
            result["change"] = {"initialTreeSha256": initial["fact"]["sha256"], "finalTreeSha256": after["fact"]["sha256"],
                                "initialBytes": initial["fact"]["bytes"], "finalBytes": after["fact"]["bytes"], "paths": paths,
                                "pathPolicy": bench.evaluate_path_policy(paths, task["verification"]),
                                "lineChanges": line_changes(initial["contents"], after["contents"], paths)}
        events = []
        if hasattr(guard, "trajectory_data"):
            result["trajectory"], events = bench.validate_trajectory(output / "trajectory.jsonl", run_id, task["budgets"]["maxTrajectoryBytes"], data=guard.trajectory_data)
        result["metrics"] = bench.trajectory_metrics(events, trajectory_valid=result["trajectory"]["valid"])
        if not result["adapter"].get("skipped"):
            result["agentDurationMs"], result["agentDurationSource"] = bench.agent_duration(result["metrics"], result["adapter"]["durationMs"])
        commands = result["verification"]["commands"]
        result["verification"]["passed"] = bool(commands) and len(commands) == len(b["verificationArgv"]) and all(process_ok(x) for x in commands)
        result["productCompleted"] = bool(events and events[-1].get("type") == "run.completed")
        record["passed"] = guarded_success(record)
        result["verifiedTaskSuccess"] = bool(process_ok(result["adapter"]) and result["verification"]["passed"] and result["change"]["pathPolicy"]["passed"]
                                             and result["trajectory"]["valid"] and result["productCompleted"] and record["passed"])
    except (OSError, GuardError, bench.BenchError, ValueError, KeyError, TypeError) as error:
        failure = error_record(error)
        failure["objectId"] = phase
        result["preparationError" if phase == "preparation" else "executionError"] = failure
        for command in result["verification"]["commands"]:
            if command.get("skipped"):
                command["skipReason"] = phase
        present = {x["stage"] for x in record["checkpoints"]}
        blocked = next((x["stage"] for x in record["checkpoints"] if x["status"] == "FAIL"), None)
        for stage in STAGES:
            if stage not in present:
                record["checkpoints"].append({"stage": stage, "status": "FAIL" if blocked is None else "SKIPPED", "blockedBy": blocked,
                                              "observations": [], "errors": [failure] if blocked is None else []})
                blocked = blocked or stage
                present.add(stage)
        record["passed"] = False
    result["inputGuard"] = record
    result["durationMs"] = (time.monotonic()-started)*1000
    result["generatedAt"] = bench.utc_now()
    require(len(canonical(record)) <= MIB, "guard record exceeds bound", "LIMIT_EXCEEDED")
    atomic_exclusive_json(output / "result.json", result)
    print(json.dumps(result, ensure_ascii=False, indent=2))
    return 0 if result["verifiedTaskSuccess"] else 1
