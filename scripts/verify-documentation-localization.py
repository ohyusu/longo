#!/usr/bin/env python3
"""Check the coverage and review identity of Longo's bilingual Markdown editions."""

from __future__ import annotations

import argparse
import hashlib
import importlib.util
import json
import re
import sys
import unicodedata
from pathlib import Path
from urllib.parse import unquote, urlsplit

ROOT = Path(__file__).resolve().parent.parent
MANIFEST = Path("docs/localization.json")
HASH = re.compile(r"[0-9a-f]{64}")
FENCE = re.compile(r"^ {0,3}(\x60{3,}|~{3,})(.*)$")


HEADING = re.compile(r"^ {0,3}(#{1,6})[ \t]+(.+?)\s*#*\s*$")
LINK = re.compile(r"\[[^\]\n]*\]\(([^)\s]+)\)")
INLINE_CODE = re.compile(r"(?<!\x60)(\x60+)(?!\x60).*?(?<!\x60)\1(?!\x60)")
SOURCE_LINE = re.compile(r"L[0-9]+(?:-L?[0-9]+)?")
REPOSITORY_BLOB_PATH = "/ohyusu/longo/blob/main/"


def prose_lines(text: str):
    """Yield numbered lines outside fenced examples."""
    marker = None
    for number, line in enumerate(text.splitlines(), 1):
        match = FENCE.fullmatch(line)
        if marker is not None:
            if (match and match[1][0] == marker[0] and len(match[1]) >= len(marker)
                    and not match[2].strip()):
                marker = None
        elif match:
            marker = match[1]
        else:
            yield number, line


def section_levels(text: str) -> list[int]:
    return [len(match[1]) for _, line in prose_lines(text)
            if (match := HEADING.fullmatch(line))]


def heading_anchors(text: str) -> set[str]:
    """Resolve the GitHub-style ATX headings used by the maintained pages."""
    used: set[str] = set()
    for _, line in prose_lines(text):
        match = HEADING.fullmatch(line)
        if not match:
            continue
        title = re.sub(r"\[([^\]]+)\]\([^)]*\)", r"\1", match[2]).lower()
        title = re.sub(r"<[^>]+>", "", title)
        base = "".join("-" if c.isspace() else c for c in title
                       if c.isspace() or c in "-_" or unicodedata.category(c)[0] in "LMN")
        anchor, suffix = base, 0
        while anchor in used:
            suffix += 1
            anchor = f"{base}-{suffix}"
        used.add(anchor)
    return used


def navigation_failures(root: Path, documents: dict[str, str]) -> list[str]:
    """Check links between paired documents and checkout-local navigation."""
    failures = []
    root = root.resolve()
    anchors = {path: heading_anchors(text) for path, text in documents.items()}
    links = {path: set() for path in documents}
    for path, text in sorted(documents.items()):
        for number, line in prose_lines(text):
            # pair_contents independently validates the reciprocal language link.
            if number == 3:
                continue
            code_spans = [match.span() for match in INLINE_CODE.finditer(line)]
            for match in LINK.finditer(line):
                if any(start <= match.start() < end for start, end in code_spans):
                    continue
                raw = match[1].strip("<>")
                try:
                    url = urlsplit(raw)
                except ValueError:
                    # General link validation owns malformed non-document targets.
                    continue
                hosted = (url.scheme == "https" and url.netloc == "github.com"
                          and url.path.startswith(REPOSITORY_BLOB_PATH))
                if hosted:
                    target = root / unquote(url.path.removeprefix(REPOSITORY_BLOB_PATH))
                elif url.scheme or url.netloc or url.path.startswith("/"):
                    continue
                else:
                    target = (root / path).parent / unquote(url.path) if url.path else root / path
                target = target.resolve()
                if not target.is_relative_to(root):
                    continue
                relative = target.relative_to(root).as_posix()
                if target.is_dir():
                    relative = relative.rstrip("/") + "/README.md"
                if relative not in documents:
                    continue
                prefix = f"{path}:{number}"
                if path.endswith(".zh.md") != relative.endswith(".zh.md"):
                    failures.append(f"{prefix}: cross-language document link {raw}")
                    continue
                fragment = unquote(url.fragment)
                if fragment and not SOURCE_LINE.fullmatch(fragment) and fragment not in anchors[relative]:
                    failures.append(f"{prefix}: missing document heading {raw}")
                    continue
                # A hosted main link may leave the current source release.
                # Keep checkout-local reachability independent of those links.
                if not hosted:
                    links[path].add(relative)

    # Language switches and code samples cannot make a page discoverable in
    # its own language. Every maintained page needs a reader-facing path.
    for home in ("README.md", "README.zh.md"):
        if home not in documents:
            continue
        seen = {home}
        pending = [home]
        while pending:
            for target in links[pending.pop()] - seen:
                seen.add(target)
                pending.append(target)
        for path in sorted(documents.keys() - seen):
            if path.endswith(".zh.md") == home.endswith(".zh.md"):
                failures.append(f"{path}: no navigation path from {home}")
    return failures


def chinese_path(english: str) -> str:
    return english[:-3] + ".zh.md"


def english_path(path: str) -> str:
    return path[:-6] + ".md" if path.endswith(".zh.md") else path


def in_scope(path: str) -> bool:
    if not isinstance(path, str) or "\\" in path:
        return False
    parts = path.split("/")
    if any(part in {"", ".", ".."} for part in parts):
        return False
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
    if section_levels(en) != section_levels(zh):
        failures.append(f"{english}: section structure differs between editions")
    try:
        if fenced_examples(en) != fenced_examples(zh):
            failures.append(f"{english}: fenced examples differ between editions")
    except ValueError as error:
        failures.append(f"{english}: {error}")
    return {"en": digest(en), "zh": digest(zh)}, failures


def unique_object(entries):
    result = {}
    for key, value in entries:
        if key in result:
            raise ValueError(f"duplicate localization manifest key: {key}")
        result[key] = value
    return result


def load_manifest(root: Path) -> dict:
    data = json.loads((root / MANIFEST).read_text(encoding="utf-8"), object_pairs_hook=unique_object)
    if (not isinstance(data, dict) or set(data) != {"schema", "pairs", "legacy"}
            or type(data["schema"]) is not int or data["schema"] != 1):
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


def verify(root: Path, data: dict, require_complete: bool = True) -> list[str]:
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
    complete = {path: (root / path).read_text(encoding="utf-8")
                for en in data["pairs"] for path in (en, chinese_path(en)) if path in present}
    failures.extend(navigation_failures(root, complete))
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
    parser.add_argument("--require-complete", action="store_true", default=True,
                        help="require full coverage (also the default)")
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
