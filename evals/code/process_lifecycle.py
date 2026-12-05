"""Own the lifetime of a local evaluation process group and its output readers.

This is a lifecycle barrier for cooperating POSIX subprocesses, not a sandbox.
An adapter must keep its children in the process group created by its runner.
"""

from __future__ import annotations

import hashlib
import json
from pathlib import Path
import os
import signal
import subprocess
import threading
import time


class ProcessLifecycleError(RuntimeError):
    pass


def source_revision(owner: Path) -> str:
    """Bind an evaluation owner's source together with this lifecycle implementation."""
    files = (owner.resolve(), Path(__file__).resolve())
    sources = {
        path.name: hashlib.sha256(path.read_bytes()).hexdigest()
        for path in files
    }
    encoded = json.dumps(
        {"scheme": "eval-owner-and-process-lifecycle-v1", "sources": sources},
        sort_keys=True, separators=(",", ":"),
    ).encode("utf-8")
    return hashlib.sha256(encoded).hexdigest()


def require_process_groups() -> None:
    if os.name != "posix":
        raise ProcessLifecycleError(
            "evaluation requires POSIX process-group ownership before dispatch"
        )


def _group_exists(process: subprocess.Popen[bytes]) -> bool:
    try:
        os.killpg(process.pid, 0)
        return True
    except ProcessLookupError:
        return False
    except PermissionError:
        # A dying group can transiently reject signal 0 on macOS. Permission
        # denial never proves absence; keep waiting for an actual ESRCH.
        return True


def _wait_for_empty_group(process: subprocess.Popen[bytes], seconds: float) -> bool:
    deadline = time.monotonic() + seconds
    while True:
        process.poll()
        if not _group_exists(process):
            return True
        if time.monotonic() >= deadline:
            return False
        time.sleep(0.01)


def stop_process_group(process: subprocess.Popen[bytes]) -> None:
    """Stop the owned group even when its original leader has already exited."""
    require_process_groups()
    try:
        os.killpg(process.pid, signal.SIGTERM)
    except ProcessLookupError:
        process.poll()
        return
    except PermissionError:
        pass  # Only a later absence observation can confirm termination.
    if _wait_for_empty_group(process, 2):
        return
    try:
        os.killpg(process.pid, signal.SIGKILL)
    except (ProcessLookupError, PermissionError):
        pass
    if not _wait_for_empty_group(process, 2):
        raise ProcessLifecycleError("evaluation process-group termination is unconfirmed")


def start_process_readers(
    process: subprocess.Popen[bytes],
    readers: tuple[threading.Thread, threading.Thread],
) -> None:
    """Transfer the two output pipes only after their readers start successfully."""
    try:
        for reader in readers:
            reader.start()
    except BaseException as failure:
        started = tuple(reader for reader in readers if reader.ident is not None)
        cleanup_failure: BaseException | None = None
        try:
            await_process_completion(process, started, 0)
        except BaseException as error:
            cleanup_failure = error
        for reader, stream in zip(readers, (process.stdout, process.stderr)):
            if reader not in started and stream is not None:
                try:
                    stream.close()
                except BaseException as error:
                    if cleanup_failure is None:
                        cleanup_failure = error
        if cleanup_failure is not None and cleanup_failure is not failure:
            raise failure from cleanup_failure
        raise


def await_process_completion(
    process: subprocess.Popen[bytes],
    readers: tuple[threading.Thread, ...],
    timeout_seconds: int,
) -> tuple[int, bool]:
    """Return only after the leader, its group and all output readers have stopped."""
    timed_out = False
    lingering_group = False
    try:
        try:
            process.wait(timeout=timeout_seconds)
        except subprocess.TimeoutExpired:
            timed_out = True
    finally:
        # Waiting for the leader does not settle its children. This also runs on
        # caller interruption, before any workspace or captured evidence is read.
        try:
            lingering_group = not _wait_for_empty_group(process, 0.1)
            if lingering_group:
                stop_process_group(process)
        finally:
            deadline = time.monotonic() + 5
            for reader in readers:
                reader.join(timeout=max(0, deadline - time.monotonic()))
            if any(reader.is_alive() for reader in readers):
                raise ProcessLifecycleError("evaluation output capture is still running")
    if lingering_group and not timed_out:
        raise ProcessLifecycleError("evaluation process group outlived its completed leader")
    if process.returncode is None:
        raise ProcessLifecycleError("evaluation process exit is unconfirmed")
    return process.returncode, timed_out
