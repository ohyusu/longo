# Managed Summary Host and controlled peer

English | [简体中文](README.zh.md)

The factory publishes an immutable managed-model declaration with `ManagedApplications.prepareSummary`. On opening, the exact final executor/model/reader/store binding is retained. The registered Host uses the original strict PostgreSQL model store and `SummarySettings`; no detached accounting reader or extra workflow is created.

`ManagedSummaryHost` provides `install CONFIG`, `prepare CONFIG`, and `serve CONFIG`. The runner provisions its own peer and Host processes, while the caller supplies an explicitly dedicated PostgreSQL database. Create a loopback database named `longo_summary_<run>` and connect as its identically named owner. The read-only observer uses `psql` from `PATH`. It never starts/stops PostgreSQL or changes database credentials.

Use JDK 21+, Maven and Python 3.9+. From the Longo repository root, [build the paired CompileFlow dependencies](../../../integrations/compileflow/README.md), keep the same Maven repository selected, and install the matching artifacts with `./mvnw -B -ntp -Pcompileflow-durable -pl :longo-bom,:longo-client,:longo-service -am install`. Then [build both standalone applications](../README.md). For each classpath file, place the absolute application JAR path first, followed by the resolved dependency JAR paths from that application's `dependencies.txt`, on one line separated by the platform classpath separator. Do not include class directories, wildcards or test artifacts. Run the driver below from this Host directory.

The runner configuration uses schema `example.summary-independent-run/1` and contains the fields `schema`, `java`, `hostClasspathFile`, `clientClasspathFile`, `jdbcUrl`, `jdbcUser`, and `jdbcPasswordFile`. Runtime paths must be absolute. The profile template is an explicit development declaration; it is not production qualification.

```sh
python3 tools/run_summary.py CONFIG NEW_EVIDENCE_DIRECTORY
```

The exact schema and scope are declared by the script. A consumer may report this execution as passed only when the runner exits with code `0`, `result.json` in the same new evidence directory parses with `passed` exactly `true`, and `execution-report.xml` parses with one complete trajectory testcase, zero failures/errors and no skipped case. A missing or unreadable artifact, or any failed condition, means the execution has not passed. Neither a result flag, JUnit report nor console message is sufficient alone. Report-write failure fails the execution; the two files are not published as an atomic transaction.

Bounded cleanup under repeated interruption covers the registered long-lived direct children `peer`, `host` and `host-restart`. Each child shares its original 30-second graceful-stop deadline and the following 10-second force/reap deadline; interruption does not renew either deadline. Synchronous install/prepare/exercise/verify commands remain owned by `subprocess.run`. These cleanup records do not establish that every JVM or unknown descendant was reaped.

The runner preserves the initial failure in `result.json` when writing remains possible. Original request/response bytes, receipt observations, JAR identities, and both Host process shutdown records remain available. Never re-use failed run identities to manufacture success or extend their original deadlines.
