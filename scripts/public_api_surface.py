#!/usr/bin/env python3
"""Render and verify the reviewed public surface from JDK 17 javap output.

The existing ledger keeps its prefix rules. Explicit type exceptions and
internal type families/members are exact, reviewed declarations, never inferred
from an annotation or from the presence of an internal reference.
"""
import argparse
from dataclasses import dataclass
from pathlib import Path
import re
import sys


HEADER = (
    "# Longo reviewed public Java surface\n"
    "# format: javap-public-v1; bytecode-target: 17\n"
    "# Generate intentionally: JAVA_HOME=<jdk17> sh scripts/verify-public-api.sh --update\n"
)
TYPE_NAME = re.compile(r"[A-Za-z_$][\w$]*(?:\.[A-Za-z_$][\w$]*)+")
JAVA_REFERENCE = re.compile(r"(?<![\w.$])(?:[A-Za-z_$][\w$]*\.)+[A-Za-z_$][\w$]*(?![\w.$])")
QUOTED_VALUE = re.compile(r'"(?:\\.|[^"\\])*"|\'(?:\\.|[^\'\\])*\'')
METADATA = ("  Last modified ", "  SHA-256 checksum ", "  Compiled from ")


class BoundaryError(ValueError):
    pass


@dataclass
class Policy:
    prefixes: tuple
    supported: set
    internal: set
    members: set

    def unsupported(self, name, metadata):
        if name in self.supported:
            return False
        if any(name.startswith(prefix) for prefix in self.prefixes):
            return True
        seen = set()
        while name is not None:
            if name in self.internal:
                return True
            if name in seen:
                raise BoundaryError("Cyclic enclosing-class metadata: " + name)
            seen.add(name)
            info = metadata.get(name)
            if info is None:
                # An unresolved reference cannot prove it is outside an internal
                # family. Known top-level dollar names use their real metadata.
                return any(name.startswith(family + "$") for family in self.internal)
            name = info["outer"]
        return False


@dataclass
class Type:
    name: str
    lines: list
    checksum: str

    @property
    def public(self):
        return any(line.startswith("public ") for line in self.lines)


def read_policy(path):
    prefixes, supported, internal, members = [], set(), set(), set()
    seen = set()
    for number, raw in enumerate(path.read_text(encoding="utf-8").splitlines(), 1):
        line = raw.strip()
        if not line or line.startswith("#"):
            continue
        if line in seen:
            raise BoundaryError("Duplicate API boundary rule at line " + str(number))
        seen.add(line)
        if "|" not in line:
            if not TYPE_NAME.fullmatch(line.rstrip(".")):
                raise BoundaryError("Invalid unsupported prefix at line " + str(number))
            prefixes.append(line)
            continue
        parts = line.split("|", 2)
        if parts[0] in ("type", "internal") and len(parts) == 2:
            if not TYPE_NAME.fullmatch(parts[1]):
                raise BoundaryError("Invalid exact type at line " + str(number))
            (supported if parts[0] == "type" else internal).add(parts[1])
        elif parts[0] == "member" and len(parts) == 3:
            if (not TYPE_NAME.fullmatch(parts[1])
                    or not parts[2].startswith("public ")
                    or not parts[2].endswith(";")):
                raise BoundaryError("Invalid exact member at line " + str(number))
            members.add((parts[1], parts[2]))
        else:
            raise BoundaryError("Unknown API boundary rule at line " + str(number))
    if supported & internal:
        raise BoundaryError("A type cannot be both supported and internal")
    if not prefixes:
        raise BoundaryError("Unsupported prefix ledger is empty")
    return Policy(tuple(prefixes), supported, internal, members)


def classfile_name(line):
    classfile = line.rstrip("\r\n")
    if "!/" not in classfile or not classfile.endswith(".class"):
        raise BoundaryError("Unrecognized JAR classfile boundary: " + classfile)
    name = classfile.rsplit("!/", 1)[1][:-6].replace("/", ".")
    if not TYPE_NAME.fullmatch(name):
        raise BoundaryError("Invalid classfile name: " + name)
    return name


def read_types(path):
    types, name, lines, checksum = [], None, [], ""
    for line in path.read_text(encoding="utf-8").splitlines(keepends=True):
        if line.startswith("Classfile "):
            if name is not None:
                types.append(Type(name, lines, checksum))
            name, lines, checksum = classfile_name(line), [], ""
        elif name is None:
            if line.strip():
                raise BoundaryError("javap output precedes its classfile boundary")
        elif line.startswith("  SHA-256 checksum "):
            checksum = line.split()[-1]
        elif not line.startswith(METADATA):
            lines.append(line)
    if name is not None:
        types.append(Type(name, lines, checksum))
    if not types:
        raise BoundaryError("javap output contains no classfile boundaries: " + str(path))
    if len({item.name for item in types}) != len(types):
        raise BoundaryError("Duplicate classfile in javap output: " + str(path))
    return types


def read_metadata(path):
    """Read only class attributes from pinned JDK 17 verbose output.

    JVMS 17 sections 4.7.6 and 4.7.7 define real enclosing membership. A
    dollar sign alone is legal in a top-level name and proves no nesting.
    Constant-pool strings and method comments cannot start an attribute block.
    """
    metadata, name, in_inner = {}, None, False
    inner_entry = re.compile(r"^\s+(.+?)\s+// (?:[^\s=]+=)?class (\S+)(?: of class (\S+))?\s*$")
    with path.open(encoding="utf-8") as stream:
        for line in stream:
            if line.startswith("Classfile "):
                name, in_inner = classfile_name(line), False
                if name in metadata:
                    raise BoundaryError("Duplicate metadata class: " + name)
                metadata[name] = {"outer": None, "inner_public": True, "local": False,
                                  "self_entry": False, "checksum": ""}
                continue
            if name is None:
                if line.strip():
                    raise BoundaryError("Metadata precedes its classfile boundary")
                continue
            info = metadata[name]
            if line.startswith("  SHA-256 checksum "):
                info["checksum"] = line.split()[-1]
            if line.startswith("EnclosingMethod:"):
                info["local"] = True
            if line.rstrip("\r\n") == "InnerClasses:":
                in_inner = True
                continue
            if in_inner and line.strip():
                if not line.startswith(" "):
                    in_inner = False
                    continue
                match = inner_entry.fullmatch(line.rstrip("\r\n"))
                if not match:
                    raise BoundaryError("Unrecognized InnerClasses entry for " + name)
                flags, inner, outer = match.groups()
                if inner.replace("/", ".") == name:
                    if info["self_entry"]:
                        raise BoundaryError("Duplicate InnerClasses self entry for " + name)
                    info["self_entry"] = True
                    info["inner_public"] = "public" in flags.split()
                    info["outer"] = outer.replace("/", ".") if outer else None
    return metadata


def accessible(name, public, metadata):
    seen = set()
    while name is not None:
        if name in seen:
            raise BoundaryError("Cyclic enclosing-class metadata: " + name)
        seen.add(name)
        if name not in metadata:
            raise BoundaryError("Missing enclosing-class metadata: " + name)
        info = metadata[name]
        if name not in public or info["local"] or not info["inner_public"]:
            return False
        name = info["outer"]
    return True


def filter_members(item, policy, matched):
    result, index = [], 0
    while index < len(item.lines):
        line = item.lines[index]
        if not line.startswith("  public "):
            result.append(line)
            index += 1
            continue
        end = index + 1
        while end < len(item.lines):
            if item.lines[end].startswith(("  public ", "}")):
                break
            end += 1
        key = (item.name, line.strip())
        if key in policy.members:
            if key in matched:
                raise BoundaryError("Exact member matched more than once: " + repr(key))
            matched.add(key)
        else:
            result.extend(item.lines[index:end])
        index = end
    return result


def references(line):
    if line.lstrip().startswith("descriptor:"):
        return [name.replace("/", ".") for name in re.findall(r"L([^;]+);", line)]
    return JAVA_REFERENCE.findall(QUOTED_VALUE.sub("", line))


def render_surface(manifest, policy):
    modules, metadata, public, module_names = [], {}, set(), set()
    for row in manifest.read_text(encoding="utf-8").splitlines():
        if not row:
            continue
        parts = row.split("|")
        if len(parts) != 4 or not parts[0] or not parts[1]:
            raise BoundaryError("Invalid javap module manifest row")
        module, module_name, signature_path, metadata_path = parts
        if module in module_names:
            raise BoundaryError("Duplicate javap module: " + module)
        module_names.add(module)
        types = read_types(Path(signature_path))
        details = read_metadata(Path(metadata_path))
        if {item.name for item in types} != set(details):
            raise BoundaryError("Signature/metadata class sets differ for " + module)
        for item in types:
            if item.name in metadata:
                raise BoundaryError("Duplicate type across release modules: " + item.name)
            if (not re.fullmatch(r"[0-9a-f]{64}", item.checksum)
                    or details[item.name]["checksum"] != item.checksum):
                raise BoundaryError("Signature/metadata class bytes differ for " + item.name)
        metadata.update(details)
        public.update(item.name for item in types if item.public)
        modules.append((module, module_name, types))

    output = [HEADER]
    supported_hits, internal_hits, member_hits = set(), set(), set()
    leaks, total_types = [], 0
    for module, module_name, types in modules:
        output.append("\nmodule " + module + " " + module_name + "\n")
        for item in types:
            if not accessible(item.name, public, metadata):
                continue
            if item.name in policy.internal:
                internal_hits.add(item.name)
            if item.name in policy.supported:
                if not any(item.name.startswith(prefix) for prefix in policy.prefixes):
                    raise BoundaryError("Supported exception no longer needs a prefix override: " + item.name)
                supported_hits.add(item.name)
            if policy.unsupported(item.name, metadata):
                continue
            lines = filter_members(item, policy, member_hits)
            output.extend(("\ntype " + item.name + "\n", "".join(lines)))
            total_types += 1
            for line in lines:
                for name in references(line):
                    if policy.unsupported(name, metadata):
                        leaks.append((item.name, name, line.strip()))
    if not modules or not total_types:
        raise BoundaryError("Public API verification found no modules or accessible public types")
    return "".join(output), (supported_hits, internal_hits, member_hits), leaks, total_types


def verify_rules(policy, hits, leaks):
    labels = ("supported type", "internal type family", "internal member")
    for label, rules, matched in zip(labels, (policy.supported, policy.internal, policy.members), hits):
        stale = rules - matched
        if stale:
            raise BoundaryError("Stale exact " + label + " rule(s): "
                                + "; ".join(str(rule) for rule in sorted(stale)))
    if leaks:
        unique = list(dict.fromkeys(leaks))
        details = "\n".join(owner + " -> " + name + ": " + declaration
                            for owner, name, declaration in unique[:20])
        raise BoundaryError("Public API leaks an explicitly unsupported collaboration type:\n" + details)


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--policy", required=True, type=Path)
    parser.add_argument("--manifest", required=True, type=Path)
    parser.add_argument("--output", required=True, type=Path)
    args = parser.parse_args()
    try:
        policy = read_policy(args.policy)
        surface, hits, leaks, count = render_surface(args.manifest, policy)
        verify_rules(policy, hits, leaks)
        args.output.write_text(surface, encoding="utf-8")
    except (BoundaryError, OSError, UnicodeError) as failure:
        print("Public API boundary error: " + str(failure), file=sys.stderr)
        return 1
    print(count)
    return 0


if __name__ == "__main__":
    sys.exit(main())
