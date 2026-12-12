# Managed Service external consumer acceptance

English | [简体中文](MANAGED_SERVICE.zh.md)

Managed READ acceptance uses a thin Java Client and HTTP to call an independent service JVM with two dedicated PostgreSQL databases and existing CF Durable workers. A direct control-recovery test uses a third dedicated database and the actual PostgreSQL authority through recoverOnce; observation tests use a fourth database. Deterministic test model controls invocation and fault windows precisely. Tools actually read SQL order data; independent SQL oracle checks invocation counts and business tables.

## Run

Requires Java 21 or 25, PostgreSQL 17 and local CF `2.0.0-SNAPSHOT` artifacts paired with this repository. First install the actual paired CF source artifacts as described in the [paired dependency guide](../../../integrations/compileflow/README.md), and keep using that Maven repository. The databases below must be newly created dedicated test databases. Fixtures create migration tables, business tables and execution facts; do not use business databases.

```sh
export JAVA_HOME=/path/to/jdk-25
export PATH="$JAVA_HOME/bin:$PATH"
export LONGO_MANAGED_TEST_URL_A=jdbc:postgresql://127.0.0.1:5432/cfa_managed_test_a
export LONGO_MANAGED_TEST_URL_B=jdbc:postgresql://127.0.0.1:5432/cfa_managed_test_b
export LONGO_MANAGED_CONTROL_TEST_URL=jdbc:postgresql://127.0.0.1:5432/cfa_managed_control_test
export LONGO_MANAGED_OBSERVATION_TEST_URL=jdbc:postgresql://127.0.0.1:5432/cfa_managed_observation_test
export LONGO_PROTOCOL_TEST_USER=postgres
# Set LONGO_PROTOCOL_TEST_PASSWORD for the local test database.
export LONGO_MANAGED_TEST_EVIDENCE=/absolute/path/to/test-evidence
./mvnw -Pcompileflow-durable,compileflow-durable-conformance \
  -pl :longo-durable-conformance -am \
  -Dtest=ManagedV1ConsumerConformanceTest,ManagedControlRecoveryConformanceTest,ManagedObservationConformanceTest \
  -Dsurefire.failIfNoSpecifiedTests=false test
```

A, B, CONTROL and OBSERVATION must be four distinct dedicated databases. Without A URL, 8 consumer cases skip; without CONTROL URL, 1 control-recovery case skips; without OBSERVATION URL, 7 observation cases skip. Skipping is not passing. If A is set but B is absent, consumer cases fail. Use a new dedicated test database whenever publication classpath changes: the database retains identities of original execution domain, publication and qualification declaration. Do not delete guards or relabel old materials to bypass validation. SIGKILL/new JVM recovery within one test uses the same database, publication and stable principal.

## Scenarios and evidence boundaries

| Case | Actual verification |
|---|---|
| Typed standalone client | Consumer compiles independently with `--release 21`; compile classpath only API/Protocol/Client, runtime adds only jackson-core declared by Protocol. Original submission continues after closing borrowed handle. After SIGKILL/new service JVM, recover original create/submit receipt and complete two SQL reads. Strict output/materials, fixed pages, nonempty events, actual READ/APPLIED, public effect-evidence, and typed errors for PARTIAL Effects and missing Interaction are consumed through public API |
| Formal Main | Real child JVM loads trusted bootstrap through ManagedServiceMain, serves HTTP create/submit/SQL result, and cleans host resources exactly once on orderly close |
| Two-turn read-only tool | HTTP create/submit, committed second-turn history, 4 model and 2 SQL tool calls, public content digest/length/actual value, unchanged business table |
| Same-key concurrency | 8 client requests receive same original receipt; changed intent rejected; execute once only |
| Lost response and forced kill | Proxy receives actual 202 and drops downstream response; kill service JVM; new JVM retrieves same receipt and completes one execution |
| Two isolated domains and fixed observation | Cross-domain Turn/command/material/cursor denied; original commands/turns/interactions snapshot pages byte-stable after later submit; original tail returns nonempty actual events for new commands and Turn; tampered cursor rejected; new credentials preserve original owner, old credentials cannot read |
| Cancellation and admission boundary | After first Turn actually BOUND, obtain CONTROL_AUTHORITY_ACK; SQL proves original Run, delivery_seq ≥ 1 and CANCEL_CALL_ACK. Later Turn remains QUEUED behind same Session gate and is SESSION_ATOMIC cancelled. Actual worker in new JVM with same DB advances final CANCELLED, original receipt preserved and zero model/tool calls. Expired deadline and excess canonical byte limit consume no admission slot |
| Missing historical deployment | Original create receipt still returned after restart; new key explicitly reports unavailable materials before admission, database admission count unchanged |

`ManagedControlRecoveryConformanceTest` additionally tests one actual PG recovery-port case. Three stable principals' control commands exceed single-batch limit 2; current permission revocation leaves first two PENDING without starving later command. After restoring permission, original commands obtain ACK on original Runs, original receipt bytes unchanged, 3 total Runs and zero model/tool calls. This test directly calls existing recoverOnce without HTTP, and proves neither independent process restart nor final Run state; corresponding cases above verify those boundaries separately.

## Approved writes, recovery and publication management

Managed conformance uses independent database, controlled model and real service/worker. Run the test orchestrator from Longo repository root:

Follow the [paired dependency guide](../../../integrations/compileflow/README.md) first and keep the same shell. The orchestrator clears `MAVEN_ARGS`, so pass its repository explicitly.

```sh
python3 scripts/verify_managed_v2.py \
  --local-repository "$pair_dir/repository" \
  --java-home "$JAVA_HOME" \
  --postgres-bin /path/to/postgresql/bin \
  --with-v1 \
  --evidence /absolute/new/directory/outside-checkout
```

Orchestrator creates and closes its own PostgreSQL process and outputs evidence for each run. Use --test and --expected-tests to select individual tests; exact selection follows script arguments and JUnit reports. Do not reuse same-named database across candidate artifacts.

| Test class | Verification responsibility |
|---|---|
| ManagedV2ConsumerConformanceTest | Exact approval, business key, lost ACK, approval/rejection, permission revocation, deadline and Effect disclosure |
| ManagedV2CrashRecoveryConformanceTest | Independent process forced kill and original identity recovery |
| RegisteredManagedHostConformanceTest | Trusted Host, pinned publication and target permission boundary |
| ManagedV3ReleaseConformanceTest | Original Release routing and uncertain outcomes |
| ManagedV3AdmissionConformanceTest | Online Release admission policy |
| ManagedMainManagementConformanceTest | Formal Main management entry points |
| ManagedReleaseDependenciesConformanceTest | Exact Release dependency lookup and handoff |

Test-class environment variables and condition annotations define actual database and scenario scope. Missing-variable skips are not passes. Do not extrapolate a single test result to other fault windows, JDKs, production roles or full Profile qualification.

## Security and result judgment

Controlled models prove protocol and mechanism, not actual model quality. Business execution evidence is based on independent SQL facts, original command receipt and original Run/Effect association. Dispatched but unconfirmed writes remain UNKNOWN. Reading original evidence must not add business execution. Candidate qualification binds actual artifacts, database, dependencies and current execution report.
