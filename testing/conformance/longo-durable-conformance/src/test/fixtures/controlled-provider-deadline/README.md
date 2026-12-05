# Controlled provider deadline and resource ownership probe

This executable fixture compiles the **current** four controlled example model implementations and calls their actual `generate` / `close` entry points. It uses owned raw loopback HTTP peers and temporary evidence directories. It does not launch CF, PostgreSQL, the managed worker, or an external model provider.

The 35 scenarios per JDK are:

- Eight cases for each of child, context, memory and summary: a normal complete response; exactly 65,536 response bytes; overflow at byte 65,537 while the peer holds the remaining body; a response-header deadline; a body deadline; cooperative cancellation while the peer holds an incomplete body; cancellation of the returned future; and model close while receiving an incomplete body.
- Three child-model completion-order cases: deadline, token cancellation and future cancellation with an external completion callback deliberately held on a bounded latch. The peer must observe the connection close **before** the callback is released and before the probe waits on the model future. Waiting on that future first can help run its remaining completion actions and conceal an incorrect cleanup-after-publication implementation.

The body-stall oracle is independent of the adapter future: the raw peer observes EOF/reset from the client before test cleanup. The probe never counts a forced test cleanup as successful adapter cleanup. Normal successful response cases do not assert a client disconnect; their disconnect field is explicitly `null`. Deadline, cooperative cancellation, caller cancellation, close and overflow assert their distinct original causes. A single peer sees one actual model request per case.

## Run

Build matching CF and Longo sources first. Provide stable compiled class directories for the current API, Protocol, Core, Harness and Durable modules. The script copies those inputs into its own output directory and records hashes; it does not run Maven or read any provider credentials. CF/Longo JARs are rejected in the external classpath to avoid validating new example source against an untracked old internal artifact.

The external classpath file is one platform-separated line containing the current Jackson 3 core/databind and Jackson annotations JARs. For example, create it from the exact external dependencies of the current reactor, then run:

```sh
python3 testing/conformance/longo-durable-conformance/src/test/fixtures/controlled-provider-deadline/run-probe.py \
  --cfa-build-root /absolute/path/to/current/cfa-build \
  --cf-api-classes /absolute/path/to/current/cf-build/compileflow-durable/compileflow-durable-api/target/classes \
  --external-classpath-file /absolute/path/to/external-classpath.txt \
  --javac-home /absolute/path/to/jdk25 \
  --java-home /absolute/path/to/jdk17 \
  --java-home /absolute/path/to/jdk25
```

Each JVM has a 10-second outer deadline. The entire run is bounded by 120 seconds per requested JDK, in addition to a 30-second compile bound. Only the subprocess or process group created for that case is terminated on timeout. The Java peer and explicit cancellation/close helper threads are also bounded and cleaned up by the fixture. No global process-name killing is used.

The script prints its new `target/controlled-provider-probe-*` directory. It retains `summary.json`, every case's result, exact compile/runtime arguments, source hashes and `input-manifest.jsonl`. Success requires all 35 cases for every supplied JDK, unchanged input bytes, and zero failed/expired subprocesses. Report JDK 17 and JDK 25 separately; they are two executions of the same scenario set, not 70 distinct semantic cases.

## Scope

These are controlled example adapters, whose peer, endpoint and response formats are deliberately fixed. The tests prove their own receive/cancellation/close boundaries and the 64 KiB cap. They do not prove CF checkpoint adoption, PostgreSQL settlement, general network-provider quality, or containment of arbitrary external code. No historical copy of a production implementation is kept in this fixture.
