# Longo App Server

English | [简体中文](README.zh.md)

Use `LongoAppServerMain` to connect a client to Longo through the App Protocol over standard input and output. The server manages one `CodeProductHost`. Clients send requests and receive responses and events; execution stays in the Java process.

From the repository root, use JDK 17+ and Node.js/npm (the script invokes pinned Bun 1.3.14 via npx). To test a Java server with the TypeScript client, run:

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

Stdout is reserved for App Protocol frames. Diagnostics belong on stderr. The App Server build generates the protocol fingerprint from compiled records during process-classes. Packaged startup reads the fingerprint from the defining JAR, not from an unrelated classpath resource; loose development classes derive it from the schema. Keep the server and generated client declarations from the same revision. See the [protocol contract](../../docs/reference/APP_SERVER_PROTOCOL.md). A
consumer should use `@ohyusu/longo-app-client` (or another framed client)
and treat the Java process as the sole execution authority.

## Request admission and shutdown

After initialization, the server handles ordinary requests separately from cancellations and answers to interactive requests. A slow ordinary request therefore does not consume a control slot or block the JSONL reader. Each connection allows up to 32 ordinary requests and 8 control requests, including queued calls, calls waiting for a completion stage, unfinished stages, and replies waiting to enter the output queue. If the limit is reached, the server rejects the request before calling the Host. The Writer enforces its own frame and byte limits after enqueueing.

Use distinct RPC ids for concurrently outstanding requests and correlate each response by its id; responses can complete out of order. Wait for the preceding command receipt before sending a command that depends on it. A later cancel or response can overtake an unfinished ordinary request. For original Session RPCs, receiving a reply and reusing its id causes a fresh authority check. The original CommandKey and exact intent retain the business operation's identity; a transport id does not replace them.

While an original RPC is awaiting Writer admission, an equivalent canonical retransmission shares its invocation and response; different content with that id is rejected. The temporary reservation is released atomically when the Writer accepts the frame, before output can become visible. It is an admission rule, not a durable business receipt or a cache of current Session authorization.

Finishing an operation does not wait for the client to read its output. The server hands the response to the bounded invocation lanes for publication. Initialization and shutdown still follow their protocol barriers and post-write actions. The Host, Session authority and original Run remain responsible for executing the operation, checking permissions, handling approvals and settling effects.

Input EOF gives already-admitted replies a bounded opportunity to drain. Transport close drops unclaimed requests and detaches private response stages. It does not interrupt an entered Host call or cancel an authority's original Future. A legacy task returning after shutdown is handed to the original Run context for detach/cancel and one-time resource closure, after the shutdown acknowledgement or transport termination permits that cleanup. An entered call can outlive transport close.

The separate allowance is not a hard latency guarantee. Shared authority/store locks, a synchronous call already occupying a lane, and a client that stops reading output can still delay progress. A cancel receipt describes the original authority's accepted action; it does not by itself prove that an external effect has physically stopped.
