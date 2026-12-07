#!/usr/bin/env python3
"""Reject private/build inputs and narrowly defined sensitive source content."""
from __future__ import annotations

import argparse
from fnmatch import fnmatchcase
import json
import os
from pathlib import Path
import re
import subprocess


GENERATED_DIRECTORIES = {
    '__pycache__', '__MACOSX', 'node_modules', 'target', 'dist',
    'storybook-static', 'test-results', 'playwright-report', 'blob-report',
}
PUBLIC_HIDDEN_DIRECTORIES = {'.github', '.mvn', '.storybook'}
PRIVATE_PREFIXES = (
    'out/', 'logs/', 'docs/greenfield/', 'docs/research/',
    'testing/review-probes/', 'testing/bakeoff/', 'evals/code/evidence/',
    'evals/code/adapters/order-session/', 'evals/code/corpus/order-session-v1/',
    'product/clients/desktop/packaging/staging/',
)
PRIVATE_FILE_PATTERNS = (
    'evals/code/native_*_pair.py',
    'evals/code/*_upstream_*.py',
    'scripts/*-research.sh',
    'docs/*_MIGRATION_IMPLEMENTATION.md',
)
# Architecture decision records are private release inputs, regardless of module or locale.
ADR_DIRECTORIES = {'adr', 'adrs', 'architecture-decision-records', 'architecture_decision_records'}
ADR_DOCUMENT = re.compile(
    r'^(?:adrs?|architecture[-_]decision[-_]records?)(?:[._-].*)?\.(?:md|mdx|rst|txt|adoc)$', re.I
)
# Dated internal reviews can appear under any documentation version or module.
DATED_INTERNAL_NOTE = re.compile(r'(?:^|_)(?:REVIEW|EVOLUTION)_\d{4}_\d{2}_\d{2}(?:\.zh)?\.md$', re.I)
EXAMPLE_ENVIRONMENT_FILES = {'.env.example', '.env.sample', '.env.template'}
# Published documentation must use relative paths, $HOME or explicit placeholders.
# This narrow check is not a general secret scanner; synthetic code/test fixtures
# intentionally retain exact paths to exercise path identity and redaction.
LOCAL_CHECKOUT_PATH = (
    r'(/Users/[A-Za-z0-9._-]+/(pro|open|work|projects|workspace)/'
    r'|/home/[A-Za-z0-9._-]+/(pro|open|work|projects|workspace)/)'
)
PUBLIC_DOCUMENT_GLOBS = ('*.md', '*.mdx', '*.rst', '*.html')
CORPUS_JSON_GLOBS = (':(glob)evals/**/corpus/**/*.json', ':(glob)evals/**/corpus/**/*.jsonl')
LOCAL_CORPUS_PATH = r'"(/tmp/|/private/(tmp/|var/folders/)|/var/folders/|/Users/[^/]+/|/home/[^/]+/)'
# High-confidence credential shapes only. Inspect text, not binary payloads.
# This is deliberately not a comprehensive secret detector.
CREDENTIAL_MARKER = (
    r'-----BEGIN (RSA |EC |DSA |OPENSSH |ENCRYPTED )?PRIVATE KEY-----'
    r'|(^|[^A-Za-z0-9_])gh[pousr]_[A-Za-z0-9]{36,255}([^A-Za-z0-9_]|$)'
    r'|(^|[^A-Za-z0-9_])github_pat_[A-Za-z0-9_]{60,255}([^A-Za-z0-9_]|$)'
    r'|(^|[^A-Za-z0-9_-])sk-(proj-|ant-api03-)[A-Za-z0-9_-]{45,}([^A-Za-z0-9_-]|$)'
    r'|(^|[^A-Za-z0-9])(AKIA|ASIA)[A-Z0-9]{16}([^A-Za-z0-9]|$)'
)
CONTENT_RULES = (
    (LOCAL_CHECKOUT_PATH, PUBLIC_DOCUMENT_GLOBS, 'absolute local checkout path in documentation'),
    (LOCAL_CORPUS_PATH, CORPUS_JSON_GLOBS, 'machine-local path in evaluation corpus'),
    (CREDENTIAL_MARKER, (), 'potential credential in text source'),
)


def path_violation(name):
    if (not name or name.startswith('/') or '\\' in name
            or any(ord(c) < 32 or ord(c) == 127 for c in name)):
        return 'unsafe source path'
    parts = name.split('/')
    if any(part in ('', '.', '..') for part in parts):
        return 'unsafe source path component'
    if any(part.startswith('.') and part not in PUBLIC_HIDDEN_DIRECTORIES for part in parts[:-1]):
        return 'local configuration directory'
    if any(part in GENERATED_DIRECTORIES or part.startswith('test-results-') for part in parts):
        return 'generated or local state directory'
    if any(part.casefold() in ADR_DIRECTORIES for part in parts[:-1]) or ADR_DOCUMENT.fullmatch(parts[-1]):
        return 'private architecture decision record'
    if (name.startswith(PRIVATE_PREFIXES) or any(fnmatchcase(name, pattern) for pattern in PRIVATE_FILE_PATTERNS)
            or DATED_INTERNAL_NOTE.search(parts[-1])):
        return 'private review or historical run evidence'
    if name.startswith('product/clients/desktop/release/') or name.startswith('product/clients/desktop/release-'):
        return 'generated desktop release output'
    filename = parts[-1]
    if (filename.startswith('._') or filename == '.DS_Store'
            or filename.endswith(('.pyc', '.pyo', '.pyd'))):
        return 'generated filesystem or Python metadata'
    if ((filename == '.env' or filename.startswith('.env.'))
            and filename not in EXAMPLE_ENVIRONMENT_FILES):
        return 'local environment configuration'
    if (filename in {'.npmrc', '.pypirc', 'settings-security.xml', 'id_rsa', 'id_ed25519'}
            or filename.endswith(('.key', '.p12', '.pfx', '.jks', '.keystore'))
            or name.startswith(('.aws/', '.ssh/', '.gnupg/'))
            or name in {'.m2/settings.xml', '.mvn/settings.xml'}):
        return 'local credential or signing material'
    return None


def repository(root):
    root = root.resolve(strict=True)
    environment = {k: v for k, v in os.environ.items() if not k.startswith('GIT_')}
    environment.update(GIT_CONFIG_NOSYSTEM='1', GIT_CONFIG_SYSTEM=os.devnull,
                       GIT_CONFIG_GLOBAL=os.devnull, GIT_OPTIONAL_LOCKS='0',
                       GIT_NO_REPLACE_OBJECTS='1')
    command = ['git', '-C', str(root), '-c', 'core.fsmonitor=false',
               '-c', 'core.hooksPath=' + os.devnull]
    def git(*args):
        return subprocess.check_output([*command, *args], env=environment)
    if Path(git('rev-parse', '--show-toplevel').decode().strip()).resolve() != root:
        raise ValueError('source must be the Git worktree root')
    return root, command, environment, git


def nul_paths(data):
    if not data:
        return []
    if not data.endswith(b'\0'):
        raise RuntimeError('incomplete Git path inventory')
    return data[:-1].decode('utf-8', 'strict').split('\0')


def content_matches(command, environment, pattern, globs, *, working_tree=False, tree=None):
    # Never return the matched content; the output is a NUL-delimited path inventory.
    args = [*command, 'grep']
    if tree is None:
        args.append('--untracked' if working_tree else '--cached')
    args.extend(['-I', '-l', '-z', '-E', '-e', pattern])
    if tree is not None:
        args.append(tree)
    grep = subprocess.run([*args, '--', *globs],
                          env=environment, capture_output=True)
    if grep.returncode not in (0, 1):
        raise RuntimeError('public source content inspection failed')
    return set(nul_paths(grep.stdout))


def inspect(root, working_tree=False):
    root, command, environment, git = repository(root)
    args = ['ls-files', '-z', '--cached']
    if working_tree:
        args.extend(['--others', '--exclude-standard'])
    paths = sorted(set(nul_paths(git(*args))))
    if working_tree:
        paths = [name for name in paths if os.path.lexists(root / name)]
    violations = [{'path': name, 'reason': reason} for name in paths
                  if (reason := path_violation(name)) is not None]
    # Read staged blob contents in index mode, not their mutable working-tree copies.
    # Git returns only filenames, never the matched credential or personal path.
    for pattern, globs, reason in CONTENT_RULES:
        matched = content_matches(command, environment, pattern, globs,
                                  working_tree=working_tree)
        if not matched.issubset(paths):
            raise RuntimeError('public source content scope changed during inspection')
        violations.extend({'path': name, 'reason': reason} for name in sorted(matched))
    return {'status': 'FAIL' if violations else 'PASS',
            'scope': 'prospective-working-tree' if working_tree else 'tracked-index',
            'files': len(paths), 'violations': violations}


def inspect_history(root, commit):
    root, command, environment, git = repository(root)
    if not re.fullmatch(r'(?:[0-9a-f]{40}|[0-9a-f]{64})', commit):
        raise ValueError('history inspection requires an exact full commit ID')
    if git('rev-parse', '--is-shallow-repository').strip() != b'false':
        raise ValueError('history inspection requires a complete, non-shallow repository')
    if git('rev-parse', '--verify', commit + '^{commit}').decode().strip() != commit:
        raise ValueError('history inspection requires an exact commit, not a tag object')

    # Inspect every distinct reachable tree, not only the diff or the tip. A
    # deleted document remains public if any ancestor still contains it.
    commits = git('rev-list', '--format=%T', '--no-commit-header', commit).decode().splitlines()
    if not commits or any(not re.fullmatch(r'[0-9a-f]{40}|[0-9a-f]{64}', tree) for tree in commits):
        raise RuntimeError('incomplete reachable tree inventory')
    trees = list(dict.fromkeys(commits))
    violations = []
    inspected_paths = 0
    for tree in trees:
        paths = set(nul_paths(git('ls-tree', '-r', '-z', '--name-only', tree)))
        inspected_paths += len(paths)
        violations.extend({'tree': tree, 'path': name, 'reason': reason}
                          for name in sorted(paths) if (reason := path_violation(name)) is not None)
        # For a tree-object search, Git prefixes every path with that exact tree ID.
        prefix = tree + ':'
        for pattern, globs, reason in CONTENT_RULES:
            matched = content_matches(command, environment, pattern, globs, tree=tree)
            if any(not name.startswith(prefix) or name[len(prefix):] not in paths for name in matched):
                raise RuntimeError('history source content scope mismatch')
            violations.extend({'tree': tree, 'path': name[len(prefix):], 'reason': reason}
                              for name in sorted(matched))
    return {'status': 'FAIL' if violations else 'PASS', 'scope': 'reachable-history',
            'commit': commit, 'commits': len(commits), 'trees': len(trees),
            'treePaths': inspected_paths, 'violations': violations}


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument('--root', type=Path, required=True)
    scope = parser.add_mutually_exclusive_group()
    scope.add_argument('--working-tree', action='store_true',
                       help='Inspect existing tracked and unignored new files; not release qualification.')
    scope.add_argument('--history', metavar='COMMIT',
                       help='Inspect every distinct tree reachable from one exact full commit ID.')
    args = parser.parse_args()
    result = (inspect_history(args.root, args.history) if args.history is not None
              else inspect(args.root, args.working_tree))
    print(json.dumps(result, ensure_ascii=True, indent=2))
    raise SystemExit(0 if result['status'] == 'PASS' else 1)


if __name__ == '__main__':
    main()
