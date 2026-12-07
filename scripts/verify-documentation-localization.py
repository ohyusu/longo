#!/usr/bin/env python3
"""Check the coverage and review identity of Longo's bilingual Markdown editions."""

from __future__ import annotations

import argparse
import hashlib
import importlib.util
import json
import re
import sys
from pathlib import Path

ROOT = Path(__file__).resolve().parent.parent
MANIFEST = Path("docs/localization.json")
HASH = re.compile(r"[0-9a-f]{64}")
FENCE = re.compile(r"^ {0,3}(\x60{3,}|~{3,})(.*)$")


def chinese_path(english: str) -> str:
    return english[:-3] + ".zh.md"


def english_path(path: str) -> str:
    return path[:-6] + ".md" if path.endswith(".zh.md") else path


def in_scope(path: str) -> bool:
    parts = Path(path).parts
    return (
        path.endswith(".md")
        and not parts[0].startswith(".")
        and not path.startswith(("packaging/licenses/", "evals/code/corpus/", "testing/fixtures/"))
        and "node-licenses" not in parts
        and "/src/test/fixtures/" not in path
        and not path.endswith("/SKILL.md")
    )


def inventory(root: Path) -> set[str]:
    spec = importlib.util.spec_from_file_location(
        "documentation", Path(__file__).with_name("verify-documentation.py")
    )
    if spec is None or spec.loader is None:
        raise ValueError("cannot load the maintained Markdown inventory")
    documentation = importlib.util.module_from_spec(spec)
    spec.loader.exec_module(documentation)
    documentation.ROOT = root
    return {
        path.relative_to(root).as_posix()
        for path in documentation.maintained_markdown()
        if in_scope(path.relative_to(root).as_posix())
    }


def digest(text: str) -> str:
    # Normalize line endings through read_text; checkout CRLF does not imply a content change.
    return hashlib.sha256(text.encode("utf-8")).hexdigest()


def switch_lines(english: str) -> tuple[str, str]:
    return (
        f"English | [简体中文]({Path(chinese_path(english)).name})",
        f"[English]({Path(english).name}) | 简体中文",
    )


def has_switch(text: str, expected: str) -> bool:
    lines = text.splitlines()
    return len(lines) >= 3 and lines[0].startswith("# ") and lines[1] == "" and lines[2] == expected


def fenced_examples(text: str) -> list[tuple[str, tuple[str, ...]]]:
    blocks = []
    marker = None
    body: list[str] = []
    info = ""
    for line in text.splitlines():
        match = FENCE.fullmatch(line)
        if marker is None:
            if match:
                marker = match[1]
                info = match[2].strip()
                body = []
        elif match and match[1][0] == marker[0] and len(match[1]) >= len(marker) and not match[2].strip():
            blocks.append((info, tuple(body)))
            marker = None
        else:
            body.append(line)
    if marker is not None:
        raise ValueError("unclosed fenced code block")
    return blocks


def pair_contents(root: Path, english: str) -> tuple[dict[str, str], list[str]]:
    chinese = chinese_path(english)
    failures = []
    en = (root / english).read_text(encoding="utf-8")
    zh = (root / chinese).read_text(encoding="utf-8")
    en_switch, zh_switch = switch_lines(english)
    if not has_switch(en, en_switch):
        failures.append(f"{english}: missing or incorrect language switch")
    if not has_switch(zh, zh_switch):
        failures.append(f"{chinese}: missing or incorrect language switch")
    if en.splitlines()[3:] == zh.splitlines()[3:]:
        failures.append(f"{english}: editions have identical bodies")
    try:
        if fenced_examples(en) != fenced_examples(zh):
            failures.append(f"{english}: fenced examples differ between editions")
    except ValueError as error:
        failures.append(f"{english}: {error}")
    return {"en": digest(en), "zh": digest(zh)}, failures


def load_manifest(root: Path) -> dict:
    data = json.loads((root / MANIFEST).read_text(encoding="utf-8"))
    if not isinstance(data, dict) or set(data) != {"schema", "pairs", "legacy"} or data["schema"] != 1:
        raise ValueError("invalid localization manifest schema")
    if not isinstance(data["pairs"], dict) or not isinstance(data["legacy"], dict):
        raise ValueError("pairs and legacy must be objects")
    for english, hashes in data["pairs"].items():
        if (not in_scope(english) or english.endswith(".zh.md") or not isinstance(hashes, dict)
                or set(hashes) != {"en", "zh"} or any(not isinstance(h, str) or not HASH.fullmatch(h)
                                                     for h in hashes.values())):
            raise ValueError(f"invalid pair entry: {english}")
    for path, language in data["legacy"].items():
        if not in_scope(path) or language not in {"en", "zh"} or (path.endswith(".zh.md") and language != "zh"):
            raise ValueError(f"invalid legacy entry: {path}")
    return data


def write_manifest(root: Path, data: dict) -> None:
    (root / MANIFEST).write_text(
        json.dumps(data, ensure_ascii=False, indent=2, sort_keys=True) + "\n", encoding="utf-8"
    )


def verify(root: Path, data: dict, require_complete: bool = False) -> list[str]:
    present = inventory(root)
    expected = set(data["legacy"])
    failures = []
    for english, recorded in sorted(data["pairs"].items()):
        paths = {english, chinese_path(english)}
        if paths & expected:
            failures.append(f"{english}: pair overlaps legacy inventory")
        expected.update(paths)
        if not paths <= present:
            continue
        current, errors = pair_contents(root, english)
        failures.extend(errors)
        if current != recorded:
            changed = ", ".join(lang for lang in ("en", "zh") if current[lang] != recorded[lang])
            failures.append(f"{english}: unreviewed content change ({changed}); review both editions, then --record {english}")
    for path in sorted(expected - present):
        failures.append(f"{path}: registered document is missing")
    for path in sorted(present - expected):
        failures.append(f"{path}: unregistered document; add both editions and record the pair")
    for path in sorted(data["legacy"]):
        counterpart = english_path(path) if path.endswith(".zh.md") else chinese_path(path)
        if counterpart in present:
            failures.append(f"{path}: both editions exist; record the pair and remove legacy status")
    if require_complete and data["legacy"]:
        failures.append(f"{len(data['legacy'])} legacy single-language documents remain")
    return failures


def record(root: Path, data: dict, english: str) -> None:
    if not english.endswith(".md") or english.endswith(".zh.md") or not in_scope(english):
        raise ValueError("--record expects the repository-relative English .md path")
    paths = {english, chinese_path(english)}
    if not paths <= inventory(root):
        raise ValueError(f"both editions must exist: {english}, {chinese_path(english)}")
    current, failures = pair_contents(root, english)
    if failures:
        raise ValueError("\n".join(failures))
    data["pairs"][english] = current
    for path in paths:
        data["legacy"].pop(path, None)
    write_manifest(root, data)


def main() -> int:
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--report", action="store_true", help="list remaining legacy pages")
    parser.add_argument("--require-complete", action="store_true", help="reject all single-language pages")
    parser.add_argument("--record", metavar="ENGLISH_PATH", help="acknowledge one reviewed pair")
    args = parser.parse_args()
    try:
        data = load_manifest(ROOT)
        if args.record:
            record(ROOT, data, args.record)
        failures = verify(ROOT, data, args.require_complete)
    except (OSError, ValueError) as error:
        print(f"Documentation localization verification failed: {error}", file=sys.stderr)
        return 1
    pairs, legacy = len(data["pairs"]), len(data["legacy"])
    print(f"Documentation localization: {pairs}/{pairs + legacy} paired pages; {legacy} legacy single-language pages.")
    if args.report:
        for path, language in sorted(data["legacy"].items()):
            print(f"  {language:2} {path}")
    if failures:
        for failure in failures:
            print(f"- {failure}", file=sys.stderr)
        return 1
    print("Documentation localization verification passed.")
    return 0


if __name__ == "__main__":
    raise SystemExit(main())
