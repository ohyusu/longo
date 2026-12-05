"""Bounded, read-only resource samples for an explicitly owned validation run.

The caller supplies its own output directory and currently owned child PIDs.
No environment, command line, file contents, or unrelated directory is inspected.
Samples explain observed changes, not which process caused shared disk/swap use.
"""
from __future__ import annotations

from datetime import datetime, timezone
from decimal import Decimal
import os
from pathlib import Path
import re
import shutil
import stat
import subprocess
import sys
import time

MAX_ENTRIES = 8192
MAX_PIDS = 64
DIRECTORY_SECONDS = 0.25
COMMAND_SECONDS = 0.5
MAX_COMMAND_BYTES = 32768
_ENV = {"PATH": "/usr/bin:/bin:/usr/sbin:/sbin", "LC_ALL": "C"}


def _unavailable(problem):
    # Exception messages may contain a path or child output; retain only its type.
    return {"status": "UNAVAILABLE", "errorType": type(problem).__name__}


def _command(argv):
    result = subprocess.run(argv, stdin=subprocess.DEVNULL, stdout=subprocess.PIPE,
                            stderr=subprocess.DEVNULL, env=_ENV, timeout=COMMAND_SECONDS)
    if len(result.stdout) > MAX_COMMAND_BYTES:
        raise ValueError("Resource sample output exceeded its bound")
    return result.returncode, result.stdout.decode("ascii", errors="strict")


def _directory(path):
    """Count metadata only; partial traversals must never look like exact totals."""
    started = time.monotonic()
    result = {"status": "PARTIAL", "complete": False, "entriesVisited": 0,
              "uniqueRegularFiles": 0, "logicalUniqueFileBytes": 0,
              "allocatedUniqueFileBytes": 0, "symlinksSkipped": 0,
              "accounting": "UNIQUE_REGULAR_FILE_INODES_WITHIN_THIS_DIRECTORY_ONLY"}
    try:
        root = path.lstat()
        if stat.S_ISLNK(root.st_mode):
            return {"status": "REJECTED_SYMLINK_ROOT", "complete": False}
        if not stat.S_ISDIR(root.st_mode):
            return {"status": "NOT_DIRECTORY", "complete": False}
        device = root.st_dev
        seen = set()
        skipped = False
        # Open children relative to the held directory descriptor. O_NOFOLLOW
        # prevents a concurrent replacement from redirecting traversal elsewhere.
        flags = os.O_RDONLY | os.O_DIRECTORY | os.O_NOFOLLOW
        descriptors = []
        def open_directory(name, **kwargs):
            descriptor = os.open(name, flags, **kwargs)
            try:
                return descriptor, os.fstat(descriptor)
            except BaseException:
                os.close(descriptor)
                raise

        def enter(descriptor):
            try:
                entries = os.scandir(descriptor)
            except BaseException:
                os.close(descriptor)
                raise
            descriptors.append((descriptor, entries))
        try:
            root_fd, opened = open_directory(path)
            if (opened.st_dev, opened.st_ino) != (root.st_dev, root.st_ino):
                os.close(root_fd)
                return {"status": "ROOT_CHANGED", "complete": False}
            enter(root_fd)
            while descriptors:
                if time.monotonic() - started >= DIRECTORY_SECONDS:
                    result["reason"] = "TIME_LIMIT"
                    return result
                directory_fd, entries = descriptors[-1]
                try:
                    entry = next(entries)
                except StopIteration:
                    entries.close()
                    os.close(directory_fd)
                    descriptors.pop()
                    continue
                if result["entriesVisited"] >= MAX_ENTRIES:
                    result["reason"] = "ENTRY_LIMIT"
                    return result
                result["entriesVisited"] += 1
                info = entry.stat(follow_symlinks=False)
                if stat.S_ISLNK(info.st_mode):
                    result["symlinksSkipped"] += 1
                    skipped = True
                    continue
                if info.st_dev != device:
                    skipped = True
                    continue
                if stat.S_ISDIR(info.st_mode):
                    if len(descriptors) >= 64:
                        result["reason"] = "DEPTH_LIMIT"
                        return result
                    child, opened_child = open_directory(entry.name, dir_fd=directory_fd)
                    # stat and open need not describe the same directory after a
                    # concurrent replacement; verify the opened device as well.
                    if opened_child.st_dev != device:
                        os.close(child)
                        skipped = True
                    else:
                        enter(child)
                elif stat.S_ISREG(info.st_mode):
                    inode = (info.st_dev, info.st_ino)
                    if inode not in seen:
                        seen.add(inode)
                        result["uniqueRegularFiles"] += 1
                        result["logicalUniqueFileBytes"] += info.st_size
                        result["allocatedUniqueFileBytes"] += info.st_blocks * 512
                else:
                    skipped = True
        finally:
            for descriptor, entries in reversed(descriptors):
                entries.close()
                os.close(descriptor)
        result.update(status="PARTIAL" if skipped else "OK", complete=not skipped)
        if skipped:
            result["reason"] = "NON_REGULAR_OR_CROSS_DEVICE_ENTRY"
        return result
    except FileNotFoundError:
        # If traversal already began, an entry vanished; the total is incomplete.
        if result["entriesVisited"]:
            result["reason"] = "ENTRY_DISAPPEARED"
            return result
        return {"status": "ABSENT", "complete": False}
    except OSError as problem:
        result.update(status="UNAVAILABLE", errorType=type(problem).__name__)
        return result


def _processes(pids):
    values = tuple(pids)
    if len(values) > MAX_PIDS or any(type(pid) is not int or pid <= 0 for pid in values):
        return {"status": "INVALID_PID_SET"}
    requested = sorted(set(values))
    if not requested:
        return {"status": "NO_OWNED_PROCESSES", "requestedPids": []}
    try:
        code, text = _command(["/bin/ps", "-p", ",".join(map(str, requested)), "-o", "pid=,ppid=,rss="])
        entries = []
        for line in text.splitlines():
            fields = line.split()
            if len(fields) != 3 or not all(re.fullmatch(r"[0-9]+", value) for value in fields):
                raise ValueError("Invalid resource process row")
            pid, parent, rss = map(int, fields)
            if pid not in requested or any(entry["pid"] == pid for entry in entries):
                raise ValueError("Unexpected resource process identity")
            entries.append({"pid": pid, "parentPid": parent, "rssBytes": rss * 1024})
        if code not in (0, 1) or code == 1 and entries:
            return {"status": "UNAVAILABLE", "requestedPids": requested, "exitCode": code}
        missing = sorted(set(requested) - {entry["pid"] for entry in entries})
        return {"status": "PARTIAL" if missing else "OK", "requestedPids": requested,
                "entries": entries, "missingPids": missing,
                "identityBoundary": "CALLER_SUPPLIED_CURRENT_CHILD_PIDS; SAMPLE_IS_NOT_PROCESS_OWNERSHIP_PROOF"}
    except (OSError, ValueError, subprocess.SubprocessError) as problem:
        return {**_unavailable(problem), "requestedPids": requested}


def _swap():
    if sys.platform != "darwin":
        return {"status": "UNSUPPORTED", "platform": sys.platform}
    try:
        code, text = _command(["/usr/sbin/sysctl", "-n", "vm.swapusage"])
        match = re.fullmatch(r"\s*total = ([0-9]+(?:\.[0-9]+)?)M\s+used = ([0-9]+(?:\.[0-9]+)?)M"
                             r"\s+free = ([0-9]+(?:\.[0-9]+)?)M(?:\s+\(encrypted\))?\s*", text)
        if code or match is None:
            return {"status": "UNAVAILABLE", "exitCode": code}
        total, used, free = (int(Decimal(value) * 1024 * 1024) for value in match.groups())
        return {"status": "OK", "totalBytes": total, "usedBytes": used, "freeBytes": free,
                "scope": "SYSTEM_WIDE; NOT_OWNED_PROCESS_ATTRIBUTION"}
    except (OSError, ValueError, subprocess.SubprocessError) as problem:
        return _unavailable(problem)


def sample(consumer_directory, owned_pids, phase):
    """Return one finite sample. Sampling failures do not replace workload failures."""
    if not re.fullmatch(r"[a-z][a-z0-9-]{0,47}", phase):
        raise ValueError("Invalid resource sample phase")
    started = time.monotonic()
    path = Path(consumer_directory)
    result = {"schema": "cfa.validation-resources/1", "phase": phase,
              "startedAt": datetime.now(timezone.utc).isoformat(),
              "attribution": "OBSERVATIONS_ONLY; SHARED_SWAP_AND_HARDLINKS_PREVENT_EXCLUSIVE_ATTRIBUTION"}
    # The caller creates output on this parent filesystem. A before sample may
    # precede output creation; never follow an output symlink for disk metrics.
    try:
        disk = shutil.disk_usage(path.parent)
        result["disk"] = {"status": "OK", "totalBytes": disk.total, "freeBytes": disk.free}
    except OSError as problem:
        result["disk"] = _unavailable(problem)
    result["consumerDirectory"] = _directory(path)
    result["processes"] = _processes(owned_pids)
    result["systemSwap"] = _swap()
    result["elapsedMillis"] = round((time.monotonic() - started) * 1000, 3)
    result["finishedAt"] = datetime.now(timezone.utc).isoformat()
    return result
