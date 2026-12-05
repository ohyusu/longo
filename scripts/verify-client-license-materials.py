#!/usr/bin/env python3
"""Check retained license material bytes before client archive publication."""
import argparse
import hashlib
import json
from pathlib import Path, PurePosixPath
import re
import stat
import sys

ROOT = Path(__file__).resolve().parent.parent


def material(root, name):
    if (not isinstance(name, str) or not name or "\\" in name
            or re.search(r"[\x00-\x1f\x7f]", name)
            or any(part in ("", ".", "..") for part in name.split("/"))
            or PurePosixPath(name).is_absolute()):
        raise ValueError("Unsafe licensing material path")
    selected = root / name
    current = selected
    while current != root:
        if current.is_symlink():
            raise ValueError("Licensing materials must not use symbolic links: " + name)
        current = current.parent
    if not stat.S_ISREG(selected.stat().st_mode):
        raise ValueError("Licensing material is not a regular file: " + name)
    data = selected.read_bytes()
    if not data:
        raise ValueError("Empty licensing material: " + name)
    return data


def checked_tree(root, expected):
    actual = set()
    if root.is_symlink() or not root.is_dir():
        raise ValueError("Licensing material root must be a real directory")
    for path in root.rglob("*"):
        if path.is_symlink():
            raise ValueError("Licensing material tree contains a symbolic link")
        if path.is_file():
            actual.add(path.relative_to(root).as_posix())
    if actual != expected:
        raise ValueError("Licensing material tree differs from its inventory")


BUN_SOURCE_ROOT = "packaging/licenses/bun-1.3.14"


def verify_bun_source(root):
    """Verify every retained source material against the versioned manifest."""
    directory = root / BUN_SOURCE_ROOT
    manifest = json.loads(material(root, BUN_SOURCE_ROOT + "/sources.json"))
    files = manifest.get("files")
    components = manifest.get("nativeComponents")
    runtime = manifest.get("runtime", {})
    if (manifest.get("schema") != "longo.bun-runtime-notices/1"
            or runtime.get("version") != "1.3.14"
            or not re.fullmatch(r"[0-9a-f]{40}", runtime.get("revision", ""))
            or not isinstance(files, list) or not files
            or not isinstance(components, list) or not components):
        raise ValueError("Incomplete pinned Bun source licensing inventory")
    expected = {"sources.json"}
    names = set()
    component_materials = {}
    for entry in files:
        path = entry["path"]
        name = entry["name"]
        if (not isinstance(path, str) or not path.startswith("packaging/licenses/")
                or not isinstance(name, str)
                or not re.fullmatch(r"[a-zA-Z0-9][a-zA-Z0-9._/+-]*", name)
                or any(part in ("", ".", "..") for part in name.split("/"))
                or name in names or name == "sources.json"
                or not entry.get("origin")
                or not isinstance(entry.get("source"), str)
                or not entry["source"].startswith("https://")):
            raise ValueError("Invalid Bun source licensing entry")
        names.add(name)
        data = material(root, path)
        if hashlib.sha256(data).hexdigest() != entry.get("sha256"):
            raise ValueError("Pinned Bun source licensing bytes differ: " + name)
        relative = Path(path)
        if relative.is_relative_to(BUN_SOURCE_ROOT):
            expected.add(relative.relative_to(BUN_SOURCE_ROOT).as_posix())
        if "component" in entry:
            component_materials.setdefault(entry["component"], set()).add(name)
    ids = set()
    for component in components:
        identity = component["id"]
        materials = component["materials"]
        if (not isinstance(identity, str) or not identity or identity in ids
                or not re.fullmatch(r"[0-9a-f]{40}", component.get("sourceRevision", ""))
                or not isinstance(materials, list) or not materials
                or len(materials) != len(set(materials))
                or set(materials) != component_materials.get(identity, set())):
            raise ValueError("Bun native component licensing inventory differs: " + str(identity))
        ids.add(identity)
    if set(component_materials) != ids:
        raise ValueError("Bun source licensing material has undeclared component")
    checked_tree(directory, expected)
    return manifest


def verify(bundle, with_bun):
    for name in ("LICENSE", "NOTICE"):
        if material(bundle, name) != (ROOT / name).read_bytes():
            raise ValueError("Project legal material differs: " + name)
    directory = bundle / "node-licenses"
    inventory = json.loads(material(directory, "inventory.json"))
    material(directory, "NOTICE.txt")
    components = inventory.get("components")
    if inventory.get("schema") != "longo.node-license-notices/1" or not isinstance(components, list) or not components:
        raise ValueError("Missing production dependency licensing inventory")
    expected = {"inventory.json", "NOTICE.txt"}
    for component in components:
        files = component.get("files")
        if not component.get("name") or not component.get("version") or not isinstance(files, list) or not files:
            raise ValueError("Dependency is missing retained licensing materials")
        for entry in files:
            name = entry.get("path")
            if not isinstance(name, str) or not name.startswith("licenses/") or name in expected:
                raise ValueError("Invalid or duplicate dependency licensing path")
            data = material(directory, name)
            if not entry.get("origin") or not entry.get("source") or hashlib.sha256(data).hexdigest() != entry.get("sha256"):
                raise ValueError("Dependency licensing bytes or provenance differ: " + name)
            expected.add(name)
    checked_tree(directory, expected)
    if with_bun:
        directory = bundle / "bun-runtime-licenses"
        pinned = (ROOT / "packaging/licenses/bun-1.3.14/sources.json").read_bytes()
        if material(directory, "sources.json") != pinned:
            raise ValueError("Bun runtime source identity differs from pinned materials")
        manifest = json.loads(pinned)
        expected = {"sources.json"}
        for entry in manifest["files"]:
            data = material(directory, entry["name"])
            if hashlib.sha256(data).hexdigest() != entry["sha256"]:
                raise ValueError("Bun runtime licensing bytes differ: " + entry["name"])
            expected.add(entry["name"])
        checked_tree(directory, expected)


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("directory", type=Path)
    mode = parser.add_mutually_exclusive_group()
    mode.add_argument("--bun-runtime", action="store_true")
    mode.add_argument("--source-tree", action="store_true",
                      help="Validate pinned Bun materials in a source tree, without building clients.")
    args = parser.parse_args()
    try:
        if args.source_tree:
            verify_bun_source(args.directory.resolve())
        else:
            verify(args.directory.resolve(), args.bun_runtime)
    except (OSError, ValueError, TypeError, KeyError) as error:
        print("Client licensing materials rejected: " + str(error), file=sys.stderr)
        return 1
    print("Client licensing material inventories and retained bytes verified.")
    return 0


if __name__ == "__main__":
    sys.exit(main())
