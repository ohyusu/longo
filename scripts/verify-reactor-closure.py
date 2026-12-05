#!/usr/bin/env python3
"""Reject an assembly that would resolve a current Longo module from an old local JAR."""

import argparse
from pathlib import Path
import sys
from xml.etree import ElementTree as E

NS = {"m": "http://maven.apache.org/POM/4.0.0"}
ASSEMBLIES = {"compileflow-durable", "managed-product"}


def selected_modules(project, profiles):
    modules = [item.text.strip() for item in project.findall("m:modules/m:module", NS)]
    for profile in project.findall("m:profiles/m:profile", NS):
        if profile.findtext("m:id", namespaces=NS) in profiles:
            modules.extend(item.text.strip() for item in profile.findall("m:modules/m:module", NS))
    return modules


def contexts(project, profiles):
    yield project
    for profile in project.findall("m:profiles/m:profile", NS):
        if profile.findtext("m:id", namespaces=NS) in profiles:
            yield profile


def verify(root: Path, profiles: set[str]) -> list[str]:
    errors = []
    if len(profiles & ASSEMBLIES) > 1:
        return ["Choose one assembly: compileflow-durable (Service) or managed-product (Product), not both"]
    project = E.parse(root / "pom.xml").getroot()
    owner = project.findtext("m:groupId", namespaces=NS)
    version = project.findtext("m:version", namespaces=NS)
    parent_artifact = project.findtext("m:artifactId", namespaces=NS)
    if owner != "io.github.ohyusu.longo" or not version or "$" in version:
        return ["The root must declare the current Longo group and release version"]
    all_profiles = {p.findtext("m:id", namespaces=NS) for p in project.findall("m:profiles/m:profile", NS)}
    inventory = {}
    for module in sorted(set(selected_modules(project, all_profiles))):
        pom = E.parse(root / module / "pom.xml").getroot()
        artifact = pom.findtext("m:artifactId", namespaces=NS)
        if not artifact or artifact in inventory:
            return ["Duplicate or missing reactor artifact identity: " + module]
        parent = pom.find("m:parent", NS)
        inherited_group = parent.findtext("m:groupId", namespaces=NS) if parent is not None else None
        inherited_version = parent.findtext("m:version", namespaces=NS) if parent is not None else None
        if (pom.findtext("m:groupId", inherited_group, NS) != owner
                or pom.findtext("m:version", inherited_version, NS) != version):
            errors.append(f"{module} must declare the current reactor group and version {version}")
        if parent is None:
            if artifact != "longo-bom":
                errors.append(f"{module} must inherit the current reactor parent {parent_artifact}:{version}")
        else:
            if (inherited_group != owner
                    or parent.findtext("m:artifactId", namespaces=NS) != parent_artifact
                    or inherited_version != version):
                errors.append(f"{module} must inherit the current reactor parent {parent_artifact}:{version}")
            relative_path = parent.find("m:relativePath", NS)
            # An omitted relativePath is Maven's ../pom.xml default; an
            # explicitly empty element disables local parent resolution.
            relative = "../pom.xml" if relative_path is None else (relative_path.text or "").strip()
            if (not relative or (root / module / relative).resolve() != (root / "pom.xml").resolve()):
                errors.append(f"{module} must resolve its parent to the current reactor root POM")
        inventory[artifact] = (module, pom)
    modules = selected_modules(project, profiles)
    if len(modules) != len(set(modules)):
        errors.append("Selected profiles declare duplicate reactor modules")
    selected = {artifact for artifact, (module, _) in inventory.items() if module in modules}
    declared_profiles = all_profiles | {
        profile.findtext("m:id", namespaces=NS)
        for artifact in selected
        for profile in inventory[artifact][1].findall("m:profiles/m:profile", NS)
    }
    unknown_profiles = profiles - declared_profiles
    if unknown_profiles:
        return ["Unknown reactor profiles: " + ", ".join(sorted(unknown_profiles))]

    def is_owned(dependency):
        return dependency.findtext("m:groupId", namespaces=NS) in (
            owner, "${project.groupId}", "${pom.groupId}")

    def dependency_key(dependency):
        return (dependency.findtext("m:artifactId", namespaces=NS),
                dependency.findtext("m:type", "jar", NS),
                dependency.findtext("m:classifier", "", NS))

    def current_version(value):
        return value in (version, "${project.version}", "${pom.version}")

    def management(pom, label, inherited=None):
        result = dict(inherited or {})
        for context in contexts(pom, profiles):
            for dependency in context.findall("m:dependencyManagement/m:dependencies/m:dependency", NS):
                if not is_owned(dependency):
                    continue
                key = dependency_key(dependency)
                if key[0] not in inventory:
                    errors.append(f"{label} manages unknown Longo artifact {key[0]}")
                    continue
                value = dependency.findtext("m:version", namespaces=NS)
                if not current_version(value):
                    errors.append(f"{label} manages {key[0]} with a non-current version: {value!r}")
                result[key] = value
        return result

    root_management = management(project, "pom.xml")

    def verify_dependencies(pom, label, managed):
        for context in contexts(pom, profiles):
            for dependency in context.findall("m:dependencies/m:dependency", NS):
                if not is_owned(dependency):
                    continue
                key = dependency_key(dependency)
                target = key[0]
                if target not in inventory:
                    errors.append(f"{label} depends on unknown Longo artifact {target}")
                    continue
                if target not in selected:
                    errors.append(f"{label} requires current reactor module {target}; select its assembly profile")
                explicit = dependency.findtext("m:version", namespaces=NS)
                value = explicit if explicit is not None else managed.get(key)
                if value is None:
                    errors.append(f"{label} is missing a managed version for {target}")
                elif not current_version(value):
                    errors.append(f"{label} depends on {target} with a non-current version: {value!r}")

    verify_dependencies(project, "pom.xml", root_management)
    for artifact in sorted(selected):
        module, pom = inventory[artifact]
        inherited = root_management if pom.find("m:parent", NS) is not None else {}
        verify_dependencies(pom, module, management(pom, module, inherited))
    return errors


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--root", type=Path, default=Path(__file__).resolve().parents[1])
    parser.add_argument("--profiles", default="")
    args = parser.parse_args()
    profiles = set(filter(None, args.profiles.split(",")))
    errors = verify(args.root, profiles)
    if errors:
        print("Reactor closure verification failed:", file=sys.stderr)
        for error in errors:
            print(f"- {error}", file=sys.stderr)
        return 1
    print("Reactor closure verified: " + (",".join(sorted(profiles)) or "default SDK"))
    return 0


if __name__ == "__main__":
    raise SystemExit(main())
