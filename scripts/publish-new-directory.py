#!/usr/bin/env python3
"""Publish one directory without replacement on Linux, macOS, or Windows.

The source and destination must be on the same mounted filesystem. Unsupported
atomic rename operations fail closed; there is no copying or replacing fallback.
"""
import argparse
import ctypes
import errno
import os
from pathlib import Path
import sys


def publish(source, destination):
    if source.is_symlink() or not source.is_dir():
        raise ValueError("Publication source must be a real directory")
    if sys.platform == "win32":
        # Windows os.rename rejects an existing destination, including an empty directory.
        os.rename(source, destination)
        return
    library = ctypes.CDLL(None, use_errno=True)
    source_bytes, destination_bytes = os.fsencode(source), os.fsencode(destination)
    try:
        if sys.platform == "darwin":
            rename = library.renamex_np
            rename.argtypes = [ctypes.c_char_p, ctypes.c_char_p, ctypes.c_uint]
            arguments = (source_bytes, destination_bytes, 4)  # RENAME_EXCL
        elif sys.platform == "linux":
            rename = library.renameat2
            rename.argtypes = [ctypes.c_int, ctypes.c_char_p, ctypes.c_int,
                               ctypes.c_char_p, ctypes.c_uint]
            arguments = (-100, source_bytes, -100, destination_bytes, 1)  # AT_FDCWD, RENAME_NOREPLACE
        else:
            raise OSError(errno.ENOTSUP, "Atomic new-directory publication is unavailable")
    except AttributeError as error:
        raise OSError(errno.ENOTSUP, "Atomic new-directory publication is unavailable") from error
    rename.restype = ctypes.c_int
    if rename(*arguments) != 0:
        error = ctypes.get_errno()
        raise OSError(error, os.strerror(error), str(destination))


def main(argv=None):
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("source", type=Path)
    parser.add_argument("destination", type=Path)
    args = parser.parse_args(argv)
    try:
        publish(args.source, args.destination)
    except (OSError, ValueError) as error:
        print("Directory publication failed: " + str(error), file=sys.stderr)
        return 2
    return 0


if __name__ == "__main__":
    raise SystemExit(main())
