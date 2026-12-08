#!/usr/bin/env python3
"""Verify maintained documentation against the current repository."""

from __future__ import annotations

import os
import re
import subprocess
import sys
from pathlib import Path
from urllib.parse import unquote


ROOT = Path(__file__).resolve().parent.parent
LINK = re.compile(r"\[[^\]]*\]\(([^)]+)\)")
REPOSITORY_BLOB = "https://github.com/ohyusu/longo/blob/main/"
# These README pairs also ship at the root of standalone distributions.
PACKAGED_README_DIRS = {
    "examples/local-session-standalone", "examples/longo-example-managed",
    "packaging/managed", "product/clients/typescript",
}
LINE_SUFFIX = re.compile(r"^(.*):(-?\d+)(?:-(-?\d+))?$")
LINE_FRAGMENT = re.compile(r"^L(-?\d+)(?:-L?(-?\d+))?$")
RETIRED_TERMS = {
    re.compile(r"\bCodeTaskFactory\b"): "CodeProductHost",
}
# Local research and review output is never a maintained release document.
LOCAL_ARCHIVES = ("docs/research", "docs/greenfield", "testing/review-probes", "logs", "out")


def local_archive(relative: Path) -> bool:
    return any(relative == Path(name) or Path(name) in relative.parents for name in LOCAL_ARCHIVES)


def maintained_markdown() -> list[Path]:
    if (ROOT / ".git").exists():
        result = subprocess.run(
            ["git", "ls-files", "-z", "--cached", "--others", "--exclude-standard", "--", "*.md"],
            cwd=ROOT, check=True, stdout=subprocess.PIPE,
        )
        files = (ROOT / name for name in result.stdout.decode("utf-8").split("\0") if name)
        return sorted({path for path in files if path.is_file() and not path.is_symlink()
                       and not local_archive(path.relative_to(ROOT))})

    # Extracted source archives are checked directly, without requiring a Git index.
    files = []
    generated = {"target", "node_modules", "dist", "__pycache__", "test-results", "playwright-report"}
    for directory, subdirs, names in os.walk(ROOT):
        base = Path(directory)
        subdirs[:] = [name for name in subdirs if name not in generated
                      and (not name.startswith(".") or name in {".github", ".mvn", ".storybook"})
                      and not local_archive((base / name).relative_to(ROOT))]
        files.extend(base / name for name in names if name.endswith(".md")
                     and not (base / name).is_symlink())
    return sorted(set(files))


def link_target(raw: str) -> tuple[str, tuple[int, int] | None]:
    path_text, _, fragment = raw.partition("#")
    path_text = unquote(path_text).strip("<>")
    suffix = LINE_SUFFIX.fullmatch(path_text)
    position = LINE_FRAGMENT.fullmatch(fragment)
    if suffix is not None:
        if fragment:
            raise ValueError("source position must use either :line or #Lline")
        path_text = suffix.group(1)
        first, last = int(suffix.group(2)), int(suffix.group(3) or suffix.group(2))
    elif position is not None:
        first, last = int(position.group(1)), int(position.group(2) or position.group(1))
    else:
        return path_text, None
    if first < 1 or last < first:
        raise ValueError("source line range must be positive and ordered")
    return path_text, (first, last)


def local_link_failures() -> list[str]:
    failures: list[str] = []
    for source in maintained_markdown():
        text = source.read_text(encoding="utf-8")
        packaged = (source.name in {"README.md", "README.zh.md"}
                    and source.parent.relative_to(ROOT).as_posix() in PACKAGED_README_DIRS)
        for match in LINK.finditer(text):
            raw_target = match.group(1).strip()
            hosted = packaged and raw_target.startswith(REPOSITORY_BLOB)
            if not hosted and raw_target.startswith(("https://", "http://", "mailto:")):
                continue
            line = text.count("\n", 0, match.start()) + 1
            prefix = f"{source.relative_to(ROOT)}:{line}"
            try:
                target_text, position = link_target(raw_target.removeprefix(REPOSITORY_BLOB) if hosted else raw_target)
                if not target_text and position is None:
                    continue
                if Path(target_text).is_absolute():
                    raise ValueError("local link must be repository-relative")
                base = ROOT if hosted else source.parent
                target = (base / target_text).resolve() if target_text else source.resolve()
                if packaged and not hosted and not target.is_relative_to(source.parent):
                    raise ValueError("relative link leaves the standalone package")
                if not target.is_relative_to(ROOT.resolve()):
                    raise ValueError("local link escapes the repository")
                if local_archive(target.relative_to(ROOT.resolve())):
                    raise ValueError("release documentation must not depend on local research or review material")
                if not target.exists():
                    failures.append(f"{prefix}: missing local link {raw_target}")
                    continue
                if position is not None:
                    if not target.is_file():
                        raise ValueError("source line reference does not identify a file")
                    count = len(target.read_text(encoding="utf-8").splitlines())
                    if position[1] > count:
                        raise ValueError(f"source line range exceeds {count} lines")
            except (OSError, ValueError) as error:
                failures.append(f"{prefix}: invalid local link {raw_target}: {error}")
    return failures


def terminology_failures() -> list[str]:
    failures: list[str] = []
    for source in maintained_markdown():
        text = source.read_text(encoding="utf-8")
        for pattern, replacement in RETIRED_TERMS.items():
            for match in pattern.finditer(text):
                line = text.count("\n", 0, match.start()) + 1
                failures.append(
                    f"{source.relative_to(ROOT)}:{line}: retired term "
                    f"{match.group(0)!r}; use {replacement}"
                )
    return failures


def main() -> int:
    failures = local_link_failures() + terminology_failures()
    if failures:
        print("Documentation verification failed:", file=sys.stderr)
        for failure in failures:
            print(f"- {failure}", file=sys.stderr)
        return 1
    print("Documentation verification passed: current links, source positions and terminology.")
    return 0


if __name__ == "__main__":
    raise SystemExit(main())
