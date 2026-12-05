#!/usr/bin/env python3
"""Prepare or run the existing Managed Workspace integration consumer.

This script does not build artifacts, migrate databases or grant production
qualification. Every operation requires an explicit scope in its own arguments.
"""
from pathlib import Path
import argparse
import importlib.util
import sys


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("command", choices=("prepare", "run"))
    # The source adapters retain their own detailed CLI and help text.
    args = parser.parse_args(sys.argv[1:2])
    remaining = sys.argv[2:]
    source = Path(__file__).resolve().parent / "managed-workspace-consumer-src" / (args.command + ".py")
    spec = importlib.util.spec_from_file_location("managed_workspace_" + args.command, source)
    module = importlib.util.module_from_spec(spec)
    spec.loader.exec_module(module)
    module.main(remaining)


if __name__ == "__main__":
    main()
