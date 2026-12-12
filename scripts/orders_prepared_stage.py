"""Strict continuation of an external Orders fixture which never entered service.

This is a test runner's preparation checkpoint, not a business recovery authority.
Current SQL, role preflight and qualification are verified again before service starts.
"""
from pathlib import Path
from urllib.parse import urlparse
import hashlib
import json
import os
import re


def require(value, code):
    if not value:
        raise RuntimeError(code)


def file_hash(path):
    require(path.is_file() and not any(parent.is_symlink() for parent in [path, *path.parents]),
            "REGULAR_STAGE_FILE_REQUIRED")
    before = path.stat()
    with path.open("rb") as stream:
        result = hashlib.file_digest(stream, "sha256").hexdigest()
    after = path.stat()
    require((before.st_dev, before.st_ino, before.st_size, before.st_mtime_ns)
            == (after.st_dev, after.st_ino, after.st_size, after.st_mtime_ns), "PREPARED_FILE_CHANGED")
    return result


def read(path):
    file_hash(path)
    return json.loads(path.read_bytes())


def exact_tree(root, recorded):
    require(root.is_dir() and not root.is_symlink(), "REGULAR_STAGE_DIRECTORY_REQUIRED")
    files = {}
    for path in sorted(root.rglob("*")):
        require(not path.is_symlink(), "STAGE_SYMLINK_FORBIDDEN")
        if path.is_file():
            files[str(path.relative_to(root))] = file_hash(path)
    require(files == recorded, "PREPARED_CLOSURE_CHANGED")
    return files


STAGE_SOURCES = ("scripts/verify_managed_package.py", "scripts/verify_managed_orders_package.py",
                 "scripts/fixtures/OrdersPackageFixture.java")


def save_stage_sources(output, repo):
    """Persist the initial consumer's exact source files before preparing the external target."""
    root = output / "input"
    root.mkdir()
    original = {}
    for name in STAGE_SOURCES:
        source = repo / name
        original[name] = file_hash(source)
        target = root / name
        target.parent.mkdir(parents=True, exist_ok=True)
        with target.open("xb") as stream:
            stream.write(source.read_bytes())
        require(file_hash(target) == original[name] == file_hash(source), "ORIGINAL_RUN_SOURCE_CHANGED")
    with (root / "source-files.json").open("x", encoding="utf-8") as stream:
        json.dump(original, stream, sort_keys=True)


def load_prepared_stage(prior, runtime, environment):
    prior = prior.absolute()
    require(not any(parent.is_symlink() for parent in [prior, *prior.parents]), "STAGE_SYMLINK_FORBIDDEN")
    require(prior.is_dir() and not prior.is_symlink(), "PREPARED_RUN_REQUIRED")
    result = read(prior / "result.json")
    require(result.get("passed") is False and result.get("cleanupConfirmed") is True
            and result.get("runtimeAndReleaseUnchanged") is True
            and result.get("secretLeakInEvidence") is False
            and result.get("qualification") == "INTEGRATION_TEST_ONLY"
            and result.get("productionQualification") == "NOT_GRANTED", "UNFINISHED_PREPARATION_REQUIRED")
    provider = read(prior / "evidence/provider-oracle.json")
    require(provider == {"requests": [], "errors": []}, "PREVIOUS_PROVIDER_DISPATCH_FORBIDDEN")
    forbidden = ["create-accepted.json", "submit-accepted.json", "waiting-turn.json", "lost-respond-accepted.json"]
    require(not any((prior / "evidence" / x).exists() for x in forbidden)
            and not list((prior / "evidence").glob("service-*.log")), "PREVIOUS_SERVICE_START_FORBIDDEN")
    original = read(prior / "input/source-files.json")
    require(set(original) == set(STAGE_SOURCES), "ORIGINAL_RUN_SOURCES_REQUIRED")
    for name, expected in original.items():
        require(file_hash(prior / "input" / name) == expected, "ORIGINAL_RUN_SOURCE_CHANGED")
    runtime_files = read(prior / "evidence/runtime-files.json")
    require(runtime_files == read(runtime / "package.sha256.json")
            and file_hash(runtime / "package.sha256.json") == result["runtimeManifestSha256"],
            "ORIGINAL_RUNTIME_REQUIRED")
    for name, expected in runtime_files.items():
        require(not Path(name).is_absolute() and ".." not in Path(name).parts
                and file_hash(runtime / name) == expected, "ORIGINAL_RUNTIME_CHANGED")
    work = prior / "consumer"
    bundle, state = work / "release", work / "state"
    recorded = read(prior / "evidence/release-files.json")
    exact_tree(bundle, recorded)
    require(all(name == "release.json" or (re.fullmatch(r"content/[0-9a-f]{64}", name)
                and name[8:] == value) for name, value in recorded.items()), "EXACT_PREPARED_CONTENT_REQUIRED")
    release = "sha256:" + recorded["release.json"]
    manifest = read(bundle / "release.json")
    spec = read(work / "orders-spec.json")
    require(spec["source"] == {"authorityId": "orders-package-source", "tenantId": "orders-package-tenant", "applicationId": "orders-app"}
            and spec["target"] == {"authorityId": "orders-package-target", "tenantId": "orders-package-tenant", "applicationId": "orders-app"}
            and spec["accountId"] == "orders-account" and spec["operationNamespace"] == "refund",
            "ORIGINAL_ORDERS_SCOPE_REQUIRED")
    declaration = manifest["definition"]["content"]
    require(file_hash(work / "orders-spec.json") == declaration["digest"][7:]
            and (work / "orders-spec.json").read_bytes() == (bundle / "content" / declaration["digest"][7:]).read_bytes(),
            "ORIGINAL_RELEASE_SPEC_CHANGED")
    endpoint = urlparse(spec["model"]["endpointUri"])
    require(endpoint.scheme == "http" and endpoint.hostname == "127.0.0.1" and endpoint.port
            and endpoint.path == "/v1" and not endpoint.query and not endpoint.fragment and not endpoint.username,
            "ORIGINAL_LOOPBACK_PROVIDER_REQUIRED")
    config = read(work / "serve.json")
    install = read(work / "install.json")
    qualification = read(work / "fixture-result.json")
    require(config["application"] == "orders" and config["mode"] == "PREVIEW"
            and config["executionScope"] == "orders-package-execution"
            and config["scope"] == spec["source"] and config["defaultReleaseRef"] == release
            and config["releases"][0]["bundle"] == str(bundle)
            and len(config["releases"]) == 1 and qualification["releaseRef"] == release
            and qualification["scope"] == "INTEGRATION_TEST_ONLY"
            and qualification["refundRequestId"] == "orders-original-request", "ORIGINAL_ORDERS_SCOPE_REQUIRED")
    comparisons = {
        "LONGO_PACKAGE_TEST_URL": config["source"]["url"],
        "LONGO_PACKAGE_TEST_USER": config["source"]["user"],
        "LONGO_PACKAGE_TARGET_TEST_URL": config["orders"]["target"]["url"],
        "LONGO_PACKAGE_TARGET_USER": config["orders"]["target"]["user"],
        "LONGO_PACKAGE_OWNER_ROLE": config["orders"]["targetDeployment"]["roles"]["owner"],
        "LONGO_PACKAGE_WORKLOAD_USER": config["orders"]["targetDeployment"]["roles"]["workload"],
        "LONGO_PACKAGE_ADMIN_USER": install["targetAdmin"]["user"]}
    require(all(environment.get(k) == v for k, v in comparisons.items()), "ORIGINAL_DATABASE_BINDING_REQUIRED")
    require(config["source"] == install["source"]
            and config["orders"]["targetDeployment"] == install["targetDeployment"]
            and config["orders"]["target"]["url"] == install["targetAdmin"]["url"], "ORIGINAL_INSTALL_BINDING_CHANGED")
    registry = Path(qualification["registry"])
    require(registry == state / "qualification-registry.json"
            and config["orders"]["qualificationRegistry"] == str(registry)
            and config["releases"][0]["compatibilityRef"] == qualification["compatibilityRef"],
            "ORIGINAL_QUALIFICATION_BINDING_REQUIRED")
    current = read(registry)
    require(current.get("schema") == "cfa.runtime-qualification-registry/1"
            and int(current["revision"]) >= 1, "CURRENT_QUALIFICATION_REQUIRED")
    matches = [x for x in current["records"] if x.get("compatibilityRef") == qualification["compatibilityRef"]]
    require(matches == [{"compatibilityRef": qualification["compatibilityRef"], "scope": "INTEGRATION_TEST_ONLY", "status": "ACTIVE"}],
            "CURRENT_TEST_QUALIFICATION_REQUIRED")
    content = state / "content"
    retained = {}
    for file in content.iterdir():
        require(re.fullmatch(r"[0-9a-f]{64}", file.name) is not None
                and file_hash(file) == file.name, "ORIGINAL_RETAINED_CONTENT_CHANGED")
        retained[file.name] = file.stat().st_size
    compatibility = read(content / qualification["compatibilityRef"][7:])
    require(compatibility["releaseRef"] == release
            and compatibility["runtimeDescriptorRef"] == qualification["runtimeDescriptorRef"], "ORIGINAL_QUALIFICATION_SCOPE_CHANGED")
    descriptor = read(content / qualification["runtimeDescriptorRef"][7:])
    require(descriptor["distributionDigest"] == qualification["runtimeDistributionRef"]
            and retained[qualification["runtimeDistributionRef"][7:]] == int(qualification["runtimeDistributionBytes"]),
            "ORIGINAL_RUNTIME_DESCRIPTOR_CHANGED")
    return {"prior": prior, "bundle": bundle, "state": state, "spec": spec, "config": config,
            "qualification": qualification, "release": release, "bundleHashes": recorded,
            "retained": retained, "providerPort": endpoint.port, "originalSources": original,
            "originalRuntime": result["runtimeManifestSha256"], "registry": registry}


def require_unstarted_facts(source, target, spec):
    require(set(source) == {"sessions", "commands", "turns", "admissions", "interactions", "nativeReceipts", "nativeRuns", "nativeOutbox", "content", "domains"}
            and all(type(x) is int and x == 0 for x in source.values()),
            "PREVIOUS_SOURCE_EXECUTION_FORBIDDEN")
    domain = spec["target"]
    expected_order = {"authorityId": domain["authorityId"], "tenantId": domain["tenantId"],
                      "applicationId": domain["applicationId"], "accountId": spec["accountId"],
                      "orderId": "original-order", "currency": "CNY", "balance": 500, "version": 7}
    expected_request = {k: v for k, v in expected_order.items() if k not in {"balance", "version"}}
    expected_request.update(namespace=spec["operationNamespace"], requestId="orders-original-request",
                            issuer="orders-package-auth", subject="applicant", kind="HUMAN", amountMinor=100,
                            expectedOrderVersion=7)
    require(target["orders"] == [expected_order] and target["requests"] == [expected_request]
            and target["refunds"] == target["receipts"] == target["approvals"] == 0,
            "ORIGINAL_UNDISPATCHED_TARGET_REQUIRED")
    guards = target["guards"]
    require(len(guards) == 1 and all(guards[0][k] == v for k, v in domain.items())
            and type(guards[0]["revision"]) is int and guards[0]["revision"] >= 0, "ORIGINAL_TARGET_GUARD_REQUIRED")
    for subject, kind, action, amount in [("executor", "SERVICE", "REFUND_DISCLOSE", None),
            ("executor", "SERVICE", "TARGET_EXECUTE", None), ("executor", "SERVICE", "TARGET_RECONCILE", None),
            ("executor", "SERVICE", "TARGET_REGISTER_APPROVAL", None), ("applicant", "HUMAN", "REFUND_REQUEST", 100),
            ("applicant", "HUMAN", "REFUND_DISCLOSE", None), ("approver", "HUMAN", "REFUND_APPROVE", 100)]:
        allowed = [g for g in target["grants"] if all(g[k] == v for k, v in domain.items())
                   and g["issuer"] == "orders-package-auth" and g["subject"] == subject and g["kind"] == kind
                   and g["action"] == action and g["accountId"] == spec["accountId"] and g["currency"] == "CNY"
                   and g["enabled"] is True and (amount is None or (g["amountLimit"] is not None and g["amountLimit"] >= amount))]
        require(len(allowed) == 1, "CURRENT_TARGET_PERMISSION_REQUIRED")


def borrow_prepared_content(stage, new_state):
    new_state.mkdir()
    content = new_state / "content"; content.mkdir()
    (new_state / "pins").mkdir()
    links = []
    for name, size in stage["retained"].items():
        source, destination = stage["state"] / "content" / name, content / name
        require(source.stat().st_dev == content.stat().st_dev and file_hash(source) == name
                and source.stat().st_size == size, "RETAINED_INPUT_CHANGED")
        os.link(source, destination, follow_symlinks=False)
        require(file_hash(destination) == name, "RETAINED_LINK_CHANGED")
        links.append({"path": str(destination), "original": str(source), "sha256": name, "bytes": size,
                      "device": source.stat().st_dev, "inode": source.stat().st_ino})
    return links
