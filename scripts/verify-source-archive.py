#!/usr/bin/env python3
"""Verify a source tar.gz against every blob of a fixed local Git commit before extraction."""
from __future__ import annotations

import argparse
import gzip
import hashlib
import json
import os
from pathlib import Path
import re
import stat
import subprocess
import sys
import tarfile
import tempfile

from release_source_policy import path_violation


class ArchiveError(RuntimeError):
    pass


def require(condition, message):
    if not condition:
        raise ArchiveError(message)


def git_environment():
    # Isolate Git from inherited repository and configuration overrides.
    environment = {key: value for key, value in os.environ.items() if not key.startswith('GIT_')}
    environment.update(GIT_CONFIG_NOSYSTEM='1', GIT_CONFIG_SYSTEM=os.devnull,
                       GIT_CONFIG_GLOBAL=os.devnull, GIT_ATTR_NOSYSTEM='1',
                       GIT_OPTIONAL_LOCKS='0', GIT_NO_REPLACE_OBJECTS='1')
    return environment


GIT_OPTIONS = ['-c', 'core.attributesFile=' + os.devnull, '-c', 'core.hooksPath=' + os.devnull,
               '-c', 'core.fsmonitor=false', '-c', 'core.autocrlf=false', '-c', 'core.filemode=true',
               '-c', 'init.templateDir=', '-c', 'tar.umask=0022']


def git(repository, *arguments):
    process = subprocess.run(['git', *GIT_OPTIONS, '-C', str(repository), *arguments],
                             env=git_environment(), stdout=subprocess.PIPE, stderr=subprocess.PIPE)
    require(process.returncode == 0, f'git {arguments[0]} failed (exit {process.returncode}): '
            + process.stderr.decode('utf-8', 'replace')[:4096])
    return process.stdout


def safe_path(value):
    require(isinstance(value, str) and value and not value.startswith('/') and '\\' not in value
            and all(ord(character) >= 32 and ord(character) != 127 for character in value),
            'unsafe source/archive path: ' + repr(value))
    parts = value.split('/')
    require(all(part not in ('', '.', '..', '.git') for part in parts), 'unsafe path component: ' + repr(value))
    # Names are kept exact; neither normalization nor shell word splitting is used.
    value.encode('utf-8', 'strict')
    return parts


def fixed_repository(repository, commit, tree):
    require(re.fullmatch(r'(?:[0-9a-f]{40}|[0-9a-f]{64})', commit) is not None, 'commit must be a full object ID')
    require(re.fullmatch(r'(?:[0-9a-f]{40}|[0-9a-f]{64})', tree) is not None, 'tree must be a full object ID')
    require(Path(git(repository, 'rev-parse', '--show-toplevel').decode().strip()).resolve() == repository,
            'repository must be its worktree root')
    require(git(repository, 'rev-parse', '--verify', 'HEAD^{commit}').decode().strip() == commit,
            'HEAD differs from the fixed commit')
    require(git(repository, 'rev-parse', '--verify', commit + '^{tree}').decode().strip() == tree,
            'commit tree differs from the fixed tree')
    require(git(repository, 'status', '--porcelain=v1', '-z', '--untracked-files=all') == b'',
            'source worktree/index is not clean')


def tree_inventory(repository, tree):
    rows = git(repository, 'ls-tree', '-r', '-l', '-z', '--full-tree', tree)
    require(rows.endswith(b'\0'), 'empty or incomplete Git tree inventory')
    files, directories = {}, set()
    for raw in rows[:-1].split(b'\0'):
        header, raw_path = raw.split(b'\t', 1)
        mode, kind, oid, size = header.split()
        require(mode in (b'100644', b'100755') and kind == b'blob', 'Git tree contains a link or non-regular blob')
        name = raw_path.decode('utf-8', 'strict')
        parts = safe_path(name)
        violation = path_violation(name)
        require(violation is None, "forbidden release source path: " + name + ": " + str(violation))
        require(name not in files, 'duplicate Git tree path: ' + name)
        files[name] = {'mode': int(mode[-3:], 8), 'oid': oid.decode('ascii'), 'size': int(size)}
        directories.update('/'.join(parts[:index]) for index in range(1, len(parts)))
    require(not set(files).intersection(directories), 'Git tree file/directory conflict')
    return files, directories


class Blobs:
    def __init__(self, repository):
        self.stderr = tempfile.TemporaryFile()
        self.process = subprocess.Popen(['git', *GIT_OPTIONS, '-C', str(repository), 'cat-file', '--batch'],
                                        env=git_environment(), stdin=subprocess.PIPE,
                                        stdout=subprocess.PIPE, stderr=self.stderr)

    def compare(self, expected, actual, name):
        process = self.process
        process.stdin.write(expected['oid'].encode('ascii') + b'\n')
        process.stdin.flush()
        header = process.stdout.readline(256).split()
        require(header == [expected['oid'].encode('ascii'), b'blob', str(expected['size']).encode('ascii')],
                'git cat-file incomplete/wrong blob response: ' + name)
        remaining = expected['size']
        while remaining:
            count = min(1024 * 1024, remaining)
            wanted = process.stdout.read(count)
            observed = actual.read(count)
            require(len(wanted) == count and len(observed) == count, 'incomplete blob/archive bytes: ' + name)
            require(wanted == observed, 'archive blob bytes differ: ' + name)
            remaining -= count
        require(process.stdout.read(1) == b'\n' and actual.read(1) == b'', 'blob/archive length mismatch: ' + name)

    def close(self, complete):
        process = self.process
        if not complete:
            process.kill()
        process.stdin.close()
        process.stdout.close()
        status = process.wait()
        self.stderr.seek(0)
        detail = self.stderr.read(4096).decode('utf-8', 'replace')
        self.stderr.close()
        if complete:
            require(status == 0, f'git cat-file failed (exit {status}): {detail}')


def archive_identity(observed):
    return (stat.S_IFMT(observed.st_mode), observed.st_dev, observed.st_ino, observed.st_size,
            observed.st_mtime_ns, observed.st_ctime_ns)


def verify_snapshot(repository, commit, files, directories, snapshot, prefix, limit):
    all_directories = {prefix, *(prefix + '/' + name for name in directories)}
    seen_files, seen_paths = set(), set()
    with tempfile.TemporaryFile() as raw:
        with gzip.GzipFile(fileobj=snapshot, mode='rb') as compressed:
            total = 0
            while True:
                chunk = compressed.read(min(1024 * 1024, limit - total + 1))
                if not chunk:
                    break
                total += len(chunk)
                require(total <= limit, 'decompressed archive exceeds tree-derived size bound')
                raw.write(chunk)
        require(total % 512 == 0, 'tar length is not block aligned')
        raw.seek(0)
        blobs = Blobs(repository)
        complete = False
        try:
            with tarfile.open(fileobj=raw, mode='r:', encoding='utf-8', errors='strict') as tar:
                for member in tar:
                    name = member.name
                    # tarfile removes one trailing slash from directory names, but not unsafe components.
                    safe_path(name)
                    require(name not in seen_paths, 'duplicate archive entry: ' + name)
                    seen_paths.add(name)
                    require(set(member.pax_headers) <= {'path', 'comment'}, 'unsupported archive PAX metadata: ' + name)
                    if 'comment' in member.pax_headers:
                        require(member.pax_headers['comment'] == commit, 'archive commit comment mismatch')
                    require(member.sparse is None and not member.linkname, 'archive sparse/link entry: ' + name)
                    if member.isdir():
                        require(name in all_directories and member.mode == 0o755 and member.size == 0,
                                'unexpected directory or directory mode: ' + name)
                        continue
                    require(member.type in (tarfile.REGTYPE, tarfile.AREGTYPE), 'archive entry is not a regular file: ' + name)
                    require(name.startswith(prefix + '/'), 'archive entry is outside expected root: ' + name)
                    relative = name[len(prefix) + 1:]
                    require(relative in files, 'extra archive file: ' + relative)
                    expected = files[relative]
                    require(member.mode == expected['mode'] and member.size == expected['size'],
                            'archive mode/size differs from Git: ' + relative)
                    with tar.extractfile(member) as content:
                        blobs.compare(expected, content, relative)
                    seen_files.add(relative)
                tail_offset = tar.offset
            require(seen_files == set(files), 'archive is missing Git files: ' + ', '.join(sorted(set(files) - seen_files)[:10]))
            raw.seek(tail_offset)
            tail_bytes = 0
            while True:
                chunk = raw.read(1024 * 1024)
                if not chunk:
                    break
                tail_bytes += len(chunk)
                require(not any(chunk), 'archive contains nonzero data after end marker')
            require(tail_bytes >= 1024, 'archive lacks complete tar end markers')
            complete = True
        finally:
            blobs.close(complete)


def verify_archive(repository, commit, tree, archive, prefix):
    require(repository.is_absolute() and archive.is_absolute(), 'repository and archive must be absolute paths')
    repository = repository.resolve()
    require(len(safe_path(prefix)) == 1, 'archive prefix must be a single safe root')
    fixed_repository(repository, commit, tree)
    files, directories = tree_inventory(repository, tree)
    # Bound the compressed snapshot and decompression by this exact Git tree.
    limit = sum((row['size'] + 511) // 512 * 512 for row in files.values())
    limit += (len(files) + len(directories) + 1) * (512 + 4096) + 10240
    compressed_limit = limit + limit // 1000 + 1024 * 1024
    flags = os.O_RDONLY | getattr(os, 'O_NOFOLLOW', 0) | getattr(os, 'O_NONBLOCK', 0)
    with os.fdopen(os.open(archive, flags), 'rb', buffering=0) as stream, tempfile.TemporaryFile() as snapshot:
        initial = os.fstat(stream.fileno())
        require(stat.S_ISREG(initial.st_mode), 'archive must be a regular file, not a link')
        identity = archive_identity(initial)
        require(archive_identity(archive.lstat()) == identity, 'archive pathname/FD identity differs at open')
        require(initial.st_size <= compressed_limit, 'compressed archive exceeds tree-derived size bound')
        digest, copied = hashlib.sha256(), 0
        while True:
            chunk = stream.read(min(1024 * 1024, initial.st_size - copied + 1))
            if not chunk:
                break
            copied += len(chunk)
            require(copied <= initial.st_size, 'archive grew while capturing verified bytes')
            digest.update(chunk)
            snapshot.write(chunk)
        require(copied == initial.st_size, 'archive length changed while capturing verified bytes')
        snapshot.seek(0)
        verify_snapshot(repository, commit, files, directories, snapshot, prefix, limit)
        fixed_repository(repository, commit, tree)
        # This is after every Git subprocess; never reopen a new pathname for the PASS digest.
        final_fd, final_path = os.fstat(stream.fileno()), archive.lstat()
        require(archive_identity(final_fd) == identity and archive_identity(final_path) == identity,
                'archive changed while validating (FD/path identity)')
        return {'status': 'PASS', 'commit': commit, 'tree': tree, 'prefix': prefix,
                'files': len(files), 'blobBytes': sum(row['size'] for row in files.values()),
                'archiveBytes': copied, 'archiveSha256': digest.hexdigest()}


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument('--repository', type=Path, required=True)
    parser.add_argument('--commit', required=True)
    parser.add_argument('--tree', required=True)
    parser.add_argument('--archive', type=Path, required=True)
    parser.add_argument('--prefix', required=True)
    args = parser.parse_args()
    try:
        result = verify_archive(args.repository, args.commit, args.tree, args.archive, args.prefix)
    except (ArchiveError, OSError, ValueError, UnicodeError, tarfile.TarError, EOFError) as error:
        result = {'status': 'FAIL', 'errorType': type(error).__name__, 'error': str(error)}
        print(json.dumps(result, ensure_ascii=True))
        print('Source archive verification failed: ' + str(error), file=sys.stderr)
        return 1
    print(json.dumps(result, ensure_ascii=True))
    return 0


if __name__ == '__main__':
    raise SystemExit(main())
