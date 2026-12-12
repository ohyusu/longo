# Managed business writes: campaign publication

English | [简体中文](MANAGED.zh.md)

This application demonstrates conditional campaign publication in PostgreSQL through the same public application interface, Release, Managed Session HTTP API, approval and Operations recovery entry points used by the installed product. It recovers an already executed operation using its original receipt, rather than publishing again.

This same-version verification consumer uses internal material codecs for qualification and evidence checks. They are not part of the supported application author contract.

The qualification and access policy supplied by this example are **controlled integration fixtures**. The local qualification reader explicitly uses `INTEGRATION_TEST`; its `ACTIVE` record has scope `INTEGRATION_TEST_ONLY` and authorizes only the recorded fixture runtime and deployment. It does not change the installed distribution's `NOT_GRANTED` status, establish enterprise SSO, grant a production runtime qualification, or qualify arbitrary Java writes.

## Application contract

[ManagedCampaignFactory.java](src/main/java/example/campaign/ManagedCampaignFactory.java) is an ordinary `ManagedApplicationFactory` implementation. One description declares a SQL READ and a business WRITE, and one instance supplies their original callbacks. `ManagedApplications.prepare/open/load` retain and reopen the exact definition and artifact closure. `ManagedApplications.businessAssembly` uses the existing `RegisteredManagedExecutionHost`; `businessProofs` mounts the original receipt query in the existing Operations gate.

The adapter supplies these separate responsibilities:

| Responsibility | Required input and behavior |
| --- | --- |
| `identify` | Pure original final `ToolCall` and accepted submit facts; fixed business scope, resource key, request key, and digest of the exact raw input. It is called during preparation, never to reconstruct a historical operation. |
| `permitsDispatch` | Current permission for the original initiator, actual approving actor, service executor, and exact original target. |
| `execute` | The verified original preparation, approval, and native dispatch context. Recheck permission at the actual mutation boundary and return a typed permanent `BusinessReceipt` through `BusinessProof`. |
| `permitsReceipt / queryReceipt` | Current permission to inspect that original permanent receipt, independent of permission to issue a new WRITE. No execute, new key, or latest-version substitution. |
| `viewRef / permitsDisclosure` | Current permission for the actual viewer to see the original target, business key, input, and result. A cached material reference is not a disclosure grant. |

The first-party binding attaches once to the original Managed runtime. Adapter and authorization callbacks cannot be replaced by a subsequent factory instance for an already published Release.

The public approval view preserves the exact business key and final input string. JSON formatting, key order, whitespace, and Unicode remain part of the approved intent. The private prepared-operation digest and public view digest have separate meanings; approval submits the original private `preparedCallRef`.

## Target transaction and result meaning

[CampaignTarget.java](src/main/java/example/campaign/CampaignTarget.java) uses `PostgresBusinessReceipts.executeReceipt`. Within the one borrowed JDBC transaction it locks the fixed original resource, checks the conditional revision/state/digest, writes the publication, and stores the final original structured Tool result together with independent target knowledge.

| Target receipt | Tool result | Business effect |
| --- | --- | --- |
| `PUBLISHED / CONDITIONAL_PUBLISH` | `SUCCEEDED` with the original structured result | `APPLIED` |
| `REJECTED / STALE_REVISION`, digest conflict, or controlled permission revocation at the mutation boundary | `SUCCEEDED` because the permanent business decision was obtained | `NOT_APPLIED` |
| Target outcome cannot be verified | No fabricated permanent receipt | `UNKNOWN`; query the original operation |
| An adapter returns a result without the required typed receipt | Managed completion is refused | No retry grant; original receipt recovery remains available |

Tool execution outcome, runtime result admission, and target effect knowledge are independent. A target's business rejection is not runtime `ResultAdmission.REJECTED`. A successful Tool handler alone cannot prove a business effect. The public `TARGET_RECEIPT` evidence must reference the exact retained receipt and join the original operation, original target, and original Tool result.

The target transaction provides the guarantee in this example. A remote HTTP service or another database needs its own original-operation receipt contract; implementing this interface does not make distributed writes atomic.

## Verification driver

[verify-managed.py](verify-managed.py) freezes every consumer Java source and resource, compiles an independent JAR against one installed package's ordered `classpath.list`, and executes every CLI phase in a fresh JVM. It records the complete source-file set and runtime hashes, the exact Java tool paths and versions, commands, process IDs, logs, and phase results. The copied sources are checked before compilation; final drift checks include added or removed source files, resources, and the independent consumer JAR as well as the installed dependencies. It never overlays repository `target/classes` or old test classes.

Use a JDK 17 compiler with `--compiler-home` and a JDK 21 or newer runtime with `--java-home`.

The fixture requires a JSON assignment file supplied by the owner of the already running PostgreSQL fixture:

```json
{
  "schema": "example.managed-campaign-databases/1",
  "cases": {
    "exact": {
      "url": "jdbc:postgresql://127.0.0.1:5432/longo_campaign_exact",
      "user": "campaign_fixture"
    }
  }
}
```

Assign a separate, empty database to each case. Use the `campaign_fixture` role on `127.0.0.1`, an explicit port, and database names beginning with `longo_campaign_`. Set `CAMPAIGN_TEST_DB_PASSWORD` in the environment if the server requires a password. The driver uses these existing databases and never drops them. Keep the same encryption key and artifacts for all phases of a case.

From the Longo source root, set these paths and choose a new output directory under `target`:

```bash
python3 examples/campaign-publish-consumer/verify-managed.py \
  --package "$MANAGED_PACKAGE" \
  --compiler-home "$JDK17_HOME" --java-home "$JAVA_HOME" \
  --output "$PWD/target/campaign-verification" \
  --case exact --database-map "$DATABASE_MAP"
```

Repeat `--case` to select individual cases. With `--compile-only`, the driver builds the consumer JAR without a database assignment. An optional `--retained-root` shares immutable JDK and artifact bytes across cases.

The single assignment above exercises only the normal `exact` path. To run all cases, remove `--case exact` and supply nine distinct database assignments under `cases` for `exact`, `lost_ack`, `cancelled`, `revoke_target`, `revoke_dispatch`, `stale_revision`, `digest_conflict`, `untyped`, `tampered_original`.

## Owned empty PostgreSQL cluster

[verify-owned-managed.py](verify-owned-managed.py) provides an alternative when no pre-existing fixture is assigned. It accepts explicit Java, PostgreSQL and packaged runtime paths, creates a new local cluster with generated fixture credentials, and stops only that cluster after success or failure. The evidence directory must not already exist. Each case has an independent database; every phase is a fresh JVM.

```bash
python3 examples/campaign-publish-consumer/verify-owned-managed.py \
  --java "$JAVA_HOME/bin/java" \
  --pg-bin "$PG_BIN" \
  --consumer-jar "$CONSUMER_JAR" \
  --runtime-classpath-file "$RUNTIME_CLASSPATH_FILE" \
  --evidence-dir "$EVIDENCE_DIR"
```

The classpath file contains explicit JAR paths separated by the platform path separator. The driver records every JAR SHA before execution and checks for drift after execution; it does not resolve snapshot dependencies or accept class directories.

The owned driver groups the checks into fifteen cases and 68 phases. It covers normal publication; stale revision and content-digest rejection; lost acknowledgement, recovery and replay for both applied and rejected decisions; cancellation followed by an original applied or rejected receipt; permission withdrawal before dispatch or at the mutation boundary; missing typed proof; and receipt permission withdrawal during query. `--cases` selects a bounded subset. A subset or failed candidate is not a complete matrix pass.

Each successful phase must also pass independent committed SQL assertions for the exact draft, version, content, publication identity and original business key. After the target has executed, the verifier compares all eight structured receipt fields with expectations derived from the fixed case and committed publication, and requires the original typed receipt. A permanent business rejection retains a successful Tool result and `NOT_APPLIED` target knowledge. Before receipt reconciliation, the public Effect remains `UNKNOWN`; cancellation keeps its original Session termination even when the late receipt establishes `NOT_APPLIED`.

The phase report separates `expectedTargetKnowledge`, which is the independent target oracle's expectation, from the public Effect observation. `receiptSemanticFieldsVerified` is true only in phases where the target has executed; initialization, pending approval, and refusal before dispatch require no target receipt.

## Scenario assertions

The installed-package driver defines nine isolated cases:

1. Exact READ → public business approval → WRITE → retained original receipt, including spaces in the business key and Unicode content.
2. Target commit followed by a lost JDBC acknowledgement; a new JVM observes uncertainty; receipt permission revoked during query prevents confirmation; an untyped manual proof is refused; typed original query then settles the original Effect.
3. Cancellation after target commit; the original control becomes `APPLIED`, and the original bounded native stop seals future execution. The Session Turn becomes `CANCELLED` while the original business Effect remains `UNKNOWN` and queryable. Receipt recovery improves only that original effect knowledge; it preserves the already selected Session termination, its timestamp, optional code and causal command, together with the original cancellation admission, acknowledgement and native completion time.
4. Permission withdrawn after dispatch admission but before mutation; the target commits an explicit `NOT_APPLIED` rejection without a business mutation.
5. Permission withdrawn before dispatch; the terminal permission failure selects `FAILED`, with no final model invocation, zero target executor entries, and no manufactured target receipt.
6. Stale conditional revision; a business rejection remains distinct from a successfully obtained Tool result.
7. Content digest conflict; no publication, with the exact original rejection receipt.
8. Target commit followed by an adapter omitting the typed receipt; automatic and manual completion reject that untyped proof, and recovery queries the original typed target receipt.
9. Changed final argument bytes, resource target, or business key cannot replace the original published definition or reuse its approval.

Recovery assertions include zero new target dispatch, the original receipt key/digest, an unchanged original submit receipt, original native approval/adoption references, and replay of the same recovery command after the Effect has left ActiveWork. A further fresh JVM repeats the settled recovery without another model proposal or target WRITE.

Execution closure and target effect knowledge are separate facts. A terminal native `BOUNDED_DRAIN` seal may retain original `UNKNOWN` occurrences for later receipt queries and operator review; this retained work is not permission to dispatch again. The Session checks the exact native seal and rejects runnable work, waits or timers. It preserves the real unresolved counts and original seal identities. Other stop policies still require their original closure conditions. A `CANCELLED` Turn does not prove `NOT_APPLIED`, physically undo an in-flight external request, or remove its receipt obligations. This example checks cancellation provenance through the original control receipt, acknowledgement, first-cancellation command and native Run, and compares the complete selected public termination across fresh JVMs and late receipt adoption. It does not infer a nonempty public cancellation code or causal-command field.

Terminal observation reuses the public `SessionReads` helper under one cumulative budget. The consumer refreshes only an explicit `VIEW_CHANGED / OBSERVE` read conflict, which can occur when the controlled permission revision changes during a read. It does not retry commands or suppress authorization, integrity or other read failures.

Every actual `Interaction.material` read writes the Java public writer's exact bytes to `*.public-view.json`. The sibling `*.prepared-view-request.json` comes independently from the original Interaction and contains its scope, Session, Turn, interaction ID, revision, private preparation reference, and public view reference. The SDK verifier consumes these two files directly; it does not derive its expected identity from the view being tested.

Read `result.json` and the per-phase reports for the outcome of the selected cases.
