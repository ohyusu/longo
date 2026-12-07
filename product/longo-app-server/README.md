# Longo App Server

English | [简体中文](README.zh.md)

`LongoAppServerMain` is the public stdio entry point for an external App Protocol consumer. It owns the App Server lifecycle and the single `CodeProductHost`; a client only reads/writes protocol frames and never starts a second runtime.

The smallest real Java/TypeScript consumer check is:

```sh
sh scripts/verify-app-protocol-cross-language.sh
```

That command installs the current reactor artifact, resolves the test runtime
classpath, starts
`io.github.ohyusu.longo.appserver.LongoAppServerMain` in a
direct Java child process, and drives it with the independent TypeScript client at
`product/clients/typescript/test/cross-language.test.ts`. The test verifies
initialization, one real run, terminal output, usage semantics, and orderly
shutdown across the process boundary.

Set `MAVEN_REPO_LOCAL` to use an isolated Maven repository for both build and
classpath resolution. The Java child uses `JAVA_EXECUTABLE`, then
`JAVA_HOME/bin/java`, then `java` from `PATH`. Running the enabled TypeScript
test directly requires `LONGO_APP_SERVER_CLASSPATH`; there is no
Maven process fallback. The deterministic test host verifies this protocol
seam only, not Managed Coding or production qualification.
Additional arguments are passed to Bun, for example
`--reporter=junit --reporter-outfile=/absolute/path/junit.xml`.

For a direct development launch, the entry point accepts no positional
arguments. The deterministic test host also requires a workspace directory.
Build the module and resolve its test dependency closure first:

```sh
workspace=$(mktemp -d)
./mvnw -q -pl :longo-app-server -am \
  -DskipTests -Dspotless.check.skip=true install
cp_file=$(mktemp)
./mvnw -q -pl :longo-app-server \
  -DincludeScope=test -Dmdep.outputFile="$cp_file" \
  org.apache.maven.plugins:maven-dependency-plugin:3.8.1:build-classpath
classpath="$PWD/product/longo-app-server/target/test-classes:$PWD/product/longo-app-server/target/classes:$(cat "$cp_file")"
java -cp "$classpath" \
  -Dlongo.runtime.version=development \
  -Dlongo.golden.workspace="$workspace" \
  io.github.ohyusu.longo.appserver.LongoAppServerMain
```

Stdout is reserved for App Protocol frames. Diagnostics belong on stderr. A
consumer should use `@ohyusu/longo-app-client` (or another framed client)
and treat the Java process as the sole execution authority.

## Request admission and shutdown

After initialization, ordinary Host requests use a bounded invocation lane. Cancellation and interaction responses have a separate lane, so a slow read does not hold the JSONL reader or consume the control allowance. The current per-connection bounds are 32 ordinary requests and 8 controls. Queued calls, synchronous calls obtaining a stage, unfinished stages, and responses awaiting Writer admission count toward those bounds. Capacity rejection occurs before a new authority call. Once a response is enqueued, the existing Writer owns its frame and byte bounds.

Use distinct RPC ids for concurrently outstanding requests and correlate each response by its id; responses can complete out of order. Wait for the preceding command receipt before sending a command that depends on it. A later cancel or response can overtake an unfinished ordinary request. For original Session RPCs, receiving a reply and reusing its id causes a fresh authority check. The original CommandKey and exact intent retain the business operation's identity; a transport id does not replace them.

While an original RPC is awaiting Writer admission, an equivalent canonical retransmission shares its invocation and response; different content with that id is rejected. The temporary reservation is released atomically when the Writer accepts the frame, before output can become visible. It is an admission rule, not a durable business receipt or a cache of current Session authorization.

Authority completion does not wait on output backpressure: publishing is handed to the same bounded invocation lanes. Initialization and shutdown keep their original protocol barriers and post-write actions. This is transport scheduling; the Host, Session authority, and original Run remain responsible for execution, authorization, approvals, and effect settlement.

Input EOF gives already-admitted replies a bounded opportunity to drain. Transport close drops unclaimed requests and detaches private response stages. It does not interrupt an entered Host call or cancel an authority's original Future. A legacy task returning after shutdown is handed to the original Run context for detach/cancel and one-time resource closure, after the shutdown acknowledgement or transport termination permits that cleanup. An entered call can outlive transport close.

The separate allowance is not a hard latency guarantee. Shared authority/store locks, a synchronous call already occupying a lane, and a client that stops reading output can still delay progress. A cancel receipt describes the original authority's accepted action; it does not by itself prove that an external effect has physically stopped.
