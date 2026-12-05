#!/usr/bin/env python3
"""Capture Git-visible working-tree inputs for isolated local release checks."""
import argparse
import os
from pathlib import Path
import stat
import subprocess
import tarfile
import tempfile


def git(root, *args):
    return subprocess.check_output(['git', '-C', str(root), *args])


def present_paths(root):
    listed = set(git(root, 'ls-files', '--cached', '--others', '--exclude-standard', '-z').split(b'\0'))
    deleted = set(git(root, 'ls-files', '--deleted', '-z').split(b'\0'))
    return sorted(listed - deleted - {b''})


def identity(value):
    return (value.st_dev, value.st_ino, value.st_mode, value.st_size,
            value.st_mtime_ns, value.st_ctime_ns)


def capture(root, archive):
    root = root.resolve()
    archive = archive.parent.resolve() / archive.name
    if Path(os.fsdecode(git(root, 'rev-parse', '--show-toplevel')[:-1])).resolve() != root:
        raise ValueError('The source directory must be the Git working-tree root')
    if root == archive or root in archive.parents:
        raise ValueError('The source archive must be outside the working tree')
    paths = present_paths(root)
    observed = {}
    descriptor, temporary_name = tempfile.mkstemp(prefix='.' + archive.name + '.', dir=archive.parent)
    try:
        with os.fdopen(descriptor, 'wb') as output:
            with tarfile.open(fileobj=output, mode='w', format=tarfile.PAX_FORMAT) as bundle:
                for raw_path in paths:
                    name = os.fsdecode(raw_path)
                    source = root / name
                    before = source.lstat()
                    if stat.S_ISREG(before.st_mode):
                        source_descriptor = os.open(source, os.O_RDONLY | os.O_NOFOLLOW)
                        with os.fdopen(source_descriptor, 'rb') as data:
                            if identity(os.fstat(data.fileno())) != identity(before):
                                raise ValueError('Source changed before capture: ' + repr(name))
                            member = bundle.gettarinfo(fileobj=data, arcname=name)
                            bundle.addfile(member, data)
                    elif stat.S_ISLNK(before.st_mode):
                        member = bundle.gettarinfo(str(source), arcname=name)
                        if not member.issym():
                            raise ValueError('Source changed before capture: ' + repr(name))
                        bundle.addfile(member)
                    else:
                        raise ValueError('Unsupported source entry: ' + repr(name))
                    if identity(source.lstat()) != identity(before):
                        raise ValueError('Source changed during capture: ' + repr(name))
                    observed[name] = identity(before)
            if present_paths(root) != paths:
                raise ValueError('Git-visible source paths changed during capture')
            for name, expected in observed.items():
                if identity((root / name).lstat()) != expected:
                    raise ValueError('Source changed during capture: ' + repr(name))
        os.replace(temporary_name, archive)
    finally:
        if os.path.lexists(temporary_name):
            os.unlink(temporary_name)
    return len(paths)


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument('--repository', required=True, type=Path)
    parser.add_argument('--archive', required=True, type=Path)
    args = parser.parse_args()
    try:
        count = capture(args.repository, args.archive)
    except (OSError, ValueError, subprocess.CalledProcessError, tarfile.TarError) as error:
        parser.exit(1, 'Working-tree source capture failed: ' + str(error) + '\n')
    print('Working-tree source captured: files=' + str(count))


if __name__ == '__main__':
    main()
