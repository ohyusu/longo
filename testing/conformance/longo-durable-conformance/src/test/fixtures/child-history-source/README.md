# Child history source provenance fixture

This standalone JAR consumer verifies an accepted child TOOL message that has no
allowed successor Step selection. It uses the real PostgreSQL stores, Session
authority, child controller, durable worker and application publication path.
The model responses are deterministic in-process fixtures; no external provider
or production service is involved.

## State sequence

1. The parent submits a real child, enters the real collect Wait, and receives the
   child's terminal delivery. A narrow DataSource proxy pauses the first
   `materialize:result` lookup before source/Session locks are acquired.
2. The probe verifies the exact child TOOL message in the committed input and the
   consumed native collect-accept occurrence. The original work has no adoption.
3. Public history rejects this still-active, incomplete publication. The probe
   accepts that guard, issues the ordinary public Cancel request with body `{}`,
   releases the read barrier, and waits for native cancellation and real Session
   settlement. It never edits authority rows to manufacture a reusable prefix.
4. The complete settled history must retain the original child message. The
   already-terminal child has cancellation evidence, while adoption, settlement
   and closure remain absent. A rejected materialization receipt is permitted;
   its ResultProof must have `allowed=false`.
5. While the child source is readable, Prefix Fork succeeds. A new Run in that
   Fork receives the exact inherited message and publishes its answer. Reuse must
   leave the original foreign work's adoption absent.
6. Only the fixture child target's READ permission is then withdrawn. The child
   READ control must fail, while parent READ and its general disclosure grant
   remain valid. A new Prefix Fork must fail through the child target check.

Cancellation must settle before step 6: the child cancellation recovery itself
requires the target's current READ and CANCEL_TURN permission.

## Running

First build the current CF and Longo dependency closure, using one isolated Maven
repository for the chosen source generation:

```text
# CF repository
./mvnw -pl :compileflow-bom,:compileflow-tbbpm,:compileflow-bpmn,:compileflow-durable-runtime,:compileflow-durable-postgresql -am install -DskipTests

# Longo repository
./mvnw -Pcompileflow-durable,compileflow-durable-conformance -pl :longo-bom,:longo-durable-conformance -am install -DskipTests
```

Compile the two fixture Java sources into a dedicated JAR with JDK 21 or later,
`javac --release 21 -proc:none`, an empty sourcepath, and a classpath containing
only the chosen built runtime JARs. Put that fixture JAR first in the runtime
classpath. Do not mix previous CF/Longo JARs or production `target/classes` with
the source generation under test.

The fixture requires an explicit isolated loopback database through
`LONGO_DURABLE_TEST_URL=jdbc:postgresql://127.0.0.1:<port>/<database>`.
Optional user/password variables are `LONGO_DURABLE_TEST_USER` and
`LONGO_DURABLE_TEST_PASSWORD`. Use a separate empty database per invocation.

```text
java -Xmx768m -cp <fixture-jar>:<runtime-jars> io.github.ohyusu.longo.durable.postgres.ChildHistorySourceProbe INTERPRETED require-denial
java -Xmx768m -cp <fixture-jar>:<runtime-jars> io.github.ohyusu.longo.durable.postgres.ChildHistorySourceProbe COMPILED require-denial
```

The second argument `observe` records the original baseline behavior without
requiring the final rejection. A baseline observation is not a passing fix.
Each successful invocation prints one structured `OBSERVATION`; inspect the
source-specific denial reason and counters, not only its exit code.

## Verified scope

The implementation follow-up ran the same final fixture against the frozen old
runtime in INTERPRETED mode and the newly built runtime in both modes. The old
runtime allowed Fork after the child READ control had failed. Both new runtime
modes preserved the positive Fork/reuse path and rejected the later Fork with
UNAUTHORIZED, with an actual child target denial recorded.

This is one controlled local PostgreSQL scenario with two execution modes, not
an arbitrary-interleaving, cross-host partition, remote side-effect or full
conformance-suite result. Source and runtime JAR hashes, commands, logs and exact
observations are retained in the implementation evidence bundle.
