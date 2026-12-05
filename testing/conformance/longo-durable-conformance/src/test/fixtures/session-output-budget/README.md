# Retained Session output-budget probe

This entry compiles the current Product Host production sources and the probe,
using fresh internal class directories and the exact external dependencies from a
Host Maven test report. It never substitutes cached CF/Longo JARs for those classes.
Both internal classes and external JARs are copied into an owned temporary target
directory and hashed before and after. Compilation and execution have hard deadlines.

Run after a current Host reactor build and owner test run:

```sh
python3 testing/conformance/longo-durable-conformance/src/test/fixtures/session-output-budget/run-probe.py \
  --cfa-build-root /absolute/path/to/current/cfa-source \
  --cf-build-root /absolute/path/to/current/cf-source \
  --java-home /absolute/path/to/jdk
```

Use `--host-source-root` to compile an explicit frozen Longo source snapshot instead
of the working checkout. Use `--javac-home` when compilation and execution JDKs differ.
The script prints its owned output directory; `summary.json`, `input-manifest.jsonl`
and `cases/result.json` contain exact inputs, commands, failures and observations.

The six cases cover two process-reconfiguration directions, two stable-mode positives,
different modes at the same numeric ceiling, and an explicit 64-token request override.
The fixture reopens the real catalog, applies the actual Host configuration, checks
the Factory-created adapter's serialized body, and requires equality with the real
adapter's request to its own numeric-loopback peer. Every request uses a synthetic key.
There is no paid-provider network call, live Product Host, PG, or full title-generation
service in this scope. Fork/resource-catalog mode preservation and strict malformed
metadata rejection are covered by the corresponding Product Host Maven owner tests.
