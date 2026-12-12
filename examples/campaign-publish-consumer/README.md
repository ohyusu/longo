# Embedded campaign publication example

English | [简体中文](README.zh.md)

For READ, approval, business WRITE and typed permanent receipts through the Managed application interface, see [Managed campaign publication](MANAGED.md). This guide describes the separate embedded `CampaignConsumer` entry point.

This standalone application consumes the documented low-level Durable APIs. It publishes one exact campaign draft using a conditional version and a permanent business receipt. Its package is `example.campaign`; its Maven POM has no repository parent and is not a reactor module.

The `CampaignConsumer` entry point's supported scope is **embedded Durable / PREVIEW, `DurableAgentPublication.NONE`**. The controlled model produces one fixed Tool call. The example exercises actual PostgreSQL transactions, native approval Waits and fresh JVM recovery. It makes no provider request and does not establish model quality, a Managed route, production qualification or a full FINAL profile.

## Business contract

A trusted application supplies the scope, campaign resource and business request key. The model supplies only the final `campaignId`, `expectedRevision` and `contentDigest` Tool input. The business key is independent of Run, Turn, Effect and attempt identities.

`CampaignTarget` uses the JDBC connection borrowed from `PostgresBusinessReceipts.execute`. On that one transaction it locks the original draft, checks its revision/state/digest, conditionally changes `DRAFT(r)` to `PUBLISHED(r + 1)`, inserts one publication and retains the original result receipt. It does not commit, roll back, close that borrowed connection or call a remote service inside the mutation callback.

The schema permits one publication per scope/campaign, and one publication per scope/business key. This example implements a single publication, not a complete edit-and-republish workflow.

| Observation | Required behavior |
| --- | --- |
| Same trusted business key and exact Tool intent in another Run | Return the retained original result; keep the original publication, digest and revision |
| Same key with different exact intent | Reject the conflict; preserve the original target and canonical receipt |
| New key with a stale expected revision | Return an explicit business rejection; create no publication |
| Business commit succeeds but its JDBC acknowledgement is lost | Preserve uncertainty in the original Effect; verify the original receipt before confirming that same Effect |
| Original Run is cancelled before a late fact is supplied | Keep the original cancellation and terminal time; settle the original fact without a second publication or subsequent model call |
| Original material is unreadable through the application evidence port | Reject recovery without inventing a replacement invocation; restore access to the unchanged original bytes before retrying the original confirmation |
| Original approval expires | Reject the late approval and keep the business target unchanged |

Business intent uses the existing exact, length-framed identity. JSON property order and other raw input byte changes can conflict even if an application considers two JSON documents equivalent. Preserve the original input string. Any normalization policy belongs before admission and must remain fixed.

## Prerequisites

- JDK 17 and Maven. The separate Managed example requires a JDK 21+ runtime.
- The Longo Durable and CompileFlow artifacts declared in the example POM, available in the Maven repository used for the build. Follow the [paired dependency build guide](../../integrations/compileflow/README.md).
- A dedicated, empty PostgreSQL database owned by this test/application run. `init` installs the existing CF, Longo evidence and business receipt migrations, then creates this example's two business tables and one draft. Do not run `init` against a shared application database.
- A local file containing exactly 32 random bytes for the native Inbox AES key. Keep the original key and the original consumer JAR for every phase of a Run.

Run the following build and application commands from this example directory. Set `JAVA_HOME` to the actual JDK directory and prepend its `bin` directory to `PATH`. Set `CAMPAIGN_M2` to the prepared Maven repository. This POM requires neither a repository `.mvn` configuration nor a `-Dcompileflow.version` override.

Build the executable application JAR and a runtime dependency classpath:

```bash
mvn -Dmaven.repo.local="$CAMPAIGN_M2" -DskipTests package
mvn -Dmaven.repo.local="$CAMPAIGN_M2" dependency:build-classpath \
  -DincludeScope=runtime -Dmdep.outputFile=target/runtime-classpath.txt
```

Use offline Maven mode only when that repository already contains the required dependencies and plugins. A compile/package step with tests skipped is not the acceptance result.

The Main deliberately requires its packaged JAR as the code source. Do not replace it with repository `target/classes`, a conformance fixture or an unrelated installation. Its JAR SHA and the public deployment binding identity are distinct identities and must both remain bound to their original meanings.

## Explicit configuration

The Main reads only these database environment variables; credentials are not stored in the case or phase result:

| Variable | Meaning |
| --- | --- |
| `CAMPAIGN_TEST_DB_URL` | JDBC URL for the owned database |
| `CAMPAIGN_TEST_DB_USER` | Database user |
| `CAMPAIGN_TEST_DB_PASSWORD` | Nonempty configured database password |

A case file supplies the following fields:

| Field | Meaning |
| --- | --- |
| `scope` | Trusted owned namespace matching `campaign_[a-z0-9_]+` |
| `campaignId` | Trusted campaign resource |
| `businessKey` | Original application publication request key |
| `input` | Exact JSON string with `campaignId`, `expectedRevision` and `contentDigest` |
| `mode` | `INTERPRETED` or `COMPILED` |
| `initialRevision` | Positive version used to seed the draft |
| `content` | Original content whose UTF-8 SHA-256 must match the admitted digest |
| `inboxKeyFile` | Path to the owned, retained 32-byte Inbox key |
| `manualRecovery` | `true` for the explicit manual recovery/fault scenarios; otherwise permanent-receipt recovery |
| `approvalSeconds` | Lifetime of the original approval |

The cross-Run replay scenario also uses `existingPublication` and `priorStateFile` to observe a pre-existing publication and compare the original receipt. These do not turn a Run ID into a business idempotency key.

Generate a fresh local example, after setting `CAMPAIGN_CASE_DIR` to the intended absolute case directory:

```python
import hashlib
import json
import os
import uuid
from pathlib import Path

case_dir = Path(os.environ["CAMPAIGN_CASE_DIR"]).resolve()
case_dir.mkdir(parents=True, exist_ok=True)
key_file = case_dir / "inbox.key"
descriptor = os.open(key_file, os.O_WRONLY | os.O_CREAT | os.O_EXCL, 0o600)
with os.fdopen(descriptor, "wb") as stream:
    stream.write(os.urandom(32))

content = "Reviewed campaign launch content"
campaign_id = "campaign-launch"
operation_input = {
    "campaignId": campaign_id,
    "expectedRevision": 1,
    "contentDigest": hashlib.sha256(content.encode("utf-8")).hexdigest(),
}
configuration = {
    "scope": "campaign_" + uuid.uuid4().hex,
    "campaignId": campaign_id,
    "businessKey": "publication-" + uuid.uuid4().hex,
    "input": json.dumps(operation_input, separators=(",", ":"), ensure_ascii=False),
    "mode": "INTERPRETED",
    "initialRevision": 1,
    "content": content,
    "inboxKeyFile": str(key_file),
    "manualRecovery": False,
    "approvalSeconds": 120,
}
with (case_dir / "case.json").open("x", encoding="utf-8") as stream:
    json.dump(configuration, stream, ensure_ascii=False, indent=2)
    stream.write("\n")
```

Preserve the case, state, Inbox key and packaged consumer for an admitted Run. The consumer records the original semantic configuration digest and exact deployment binding, and checks them again before a later phase. Current permission to make a new WRITE is checked separately; it is not restored from an old approval. A changed business key or deployment is a new intent; it must not reuse an old approval. Use a new state file for another Run. The state file is an application fixture record; the original PostgreSQL Run/Effect/Wait and business receipt remain the respective authorities.

## Run the Main

The executable interface is:

```text
java -cp <consumer.jar:runtime-classpath> example.campaign.CampaignConsumer \
  <phase> <case.json> <state.json> <phase-result.json>
```

For example, construct the classpath on a Unix-like host:

```bash
CAMPAIGN_CP="target/campaign-publish-consumer-1.0.0.jar:$(cat target/runtime-classpath.txt)"
```

A normal run uses separate JVM invocations in this order:

```bash
java -cp "$CAMPAIGN_CP" example.campaign.CampaignConsumer init \
  "$CAMPAIGN_CASE_DIR/case.json" "$CAMPAIGN_CASE_DIR/state.json" "$CAMPAIGN_CASE_DIR/init.json"
java -cp "$CAMPAIGN_CP" example.campaign.CampaignConsumer prepare \
  "$CAMPAIGN_CASE_DIR/case.json" "$CAMPAIGN_CASE_DIR/state.json" "$CAMPAIGN_CASE_DIR/prepare.json"
java -cp "$CAMPAIGN_CP" example.campaign.CampaignConsumer approve \
  "$CAMPAIGN_CASE_DIR/case.json" "$CAMPAIGN_CASE_DIR/state.json" "$CAMPAIGN_CASE_DIR/approve.json"
```

`prepare` starts one controlled model call and leaves the real native approval pending. `approve` reopens the original approval and completes its original event. The CLI represents a trusted local test actor; it is not a network authentication service or a human approval UI. A host exposing the APIs must authenticate the actor and authorize the original Run and business resource before invoking them.

Each phase needs a distinct result path. Keep process logs for failures, including validation failures that occur before a phase result can be written. Do not blindly repeat a WRITE after an ambiguous outcome.

## Recovery and fault scenarios

Use a fresh owned case/database for a separate fault scenario. Set `manualRecovery` before `prepare`; do not switch the admitted contract in the middle of a Run.

For the commit acknowledgement scenario, use:

```text
init → prepare → approve-loss → inspect-unknown → recover
```

Every arrow is a completed process boundary. `approve-loss` performs the actual target commit and then injects JDBC SQLState `08006`. It is an acknowledgement-loss fixture, not a SIGKILL experiment. The first process must exit with the original Effect still requiring review. The new process checks that condition before reading the original invocation and original business proof and confirming the original Effect revision.

Recovery has no new target WRITE permission and no model permission. `CampaignOperations` mounts the public `DurableOperationsHttpHandler` over the original Host and business receipt query; the gate uses `host.recovery()` and the original CF operator protocol, with no second scheduler or receipt authority. Its loopback tokens, mutable proof modes and owned response-loss controls are explicit verification fixtures, not enterprise SSO. See the [operations integration guide](../../docs/reference/DURABLE_OPERATIONS.md) for the formal mounting and authorization contract.

The recovery phase verifies independent inspection/result permissions, current identity rotation and revocation, exact original binding, unknown/conflicting proof, strict closed request bodies and same-origin enforcement. It drops the actual HTTP response after original result submission, then retries the exact original command after the Effect has disappeared from ActiveWork. The retry must not enter the target executor. For a known business rejection, Tool success must retain the rejected business receipt and create no publication.

Additional phases support the bounded regression matrix:

| Phases | Purpose |
| --- | --- |
| `cancel → recover-cancel → inspect-cancelled` | Observe the original cancellation, supply the late original business fact, then inspect the retained terminal state from another fresh JVM |
| `material-cut → material-missing → material-restore → recover` | Make the original exact digest unreadable through the application evidence port, observe fail-closed recovery, restore access to unchanged original bytes and confirm the original identity |
| `expire` | Wait for the original native approval deadline and verify rejection |

The material phases make only the original digest unreadable through `DurableEvidenceStore.get`. The verifier compares the original PostgreSQL bytes and references before the fault and after access is restored.

For a cancelled Run, public observations cover the retained cancellation/terminal time, original Effect settlement, no subsequent calls and one business publication. Auxiliary `tool:result` SQL counts do not prove the complete Managed Session transcript or global atomicity between source selection and cancellation.

## Acceptance evidence

### Execute the JUnit tests against the packaged application

The evidence filesystem must support POSIX file permissions for the key file and have at least 12 GiB free before each case and each phase process. A failed space check stops the test before that stage runs.

Set `CAMPAIGN_TEST_DB_URL` to the plain JDBC URL of the admin database in a dedicated PostgreSQL cluster. The test user must be able to create databases. Each scenario creates a fresh UUID-named database, exports its SQL observations and drops that database.

After the package and runtime-classpath steps above, set `CAMPAIGN_EVIDENCE_DIR` to a new absolute directory outside the source tree and `CAMPAIGN_PG_BIN` to the PostgreSQL binary directory. Then run:

```bash
CAMPAIGN_PROJECT_DIR="$(pwd)"
mvn -Dmaven.repo.local="$CAMPAIGN_M2" \
  -Dcampaign.java="$JAVA_HOME/bin/java" \
  -Dcampaign.runtimeJar="$CAMPAIGN_PROJECT_DIR/target/campaign-publish-consumer-1.0.0.jar" \
  -Dcampaign.runtimeClasspathFile="$CAMPAIGN_PROJECT_DIR/target/runtime-classpath.txt" \
  -Dcampaign.evidenceRoot="$CAMPAIGN_EVIDENCE_DIR" \
  -Dcampaign.oracleSql="$CAMPAIGN_PROJECT_DIR/oracle.sql" \
  -Dcampaign.psql="$CAMPAIGN_PG_BIN/psql" \
  -Dcampaign.pgDump="$CAMPAIGN_PG_BIN/pg_dump" \
  surefire:test
```

The first package step compiles the test carrier while skipping its execution; the second command executes the already compiled carrier against the packaged application JAR. Original Surefire XML is written under `target/surefire-reports`. Child process logs, exact phase results and SQL observations are retained under the evidence directory. Keep private Inbox keys, credentials and raw database exports out of public evidence bundles.

The nine database scenarios (including content changed without updating the approved digest or revision) run in both INTERPRETED and COMPILED mode. Separate tests cover process cleanup and the SQL environment.

The independent oracle compares the actual draft content/digest/revision/state, publication ID/key/count and the retained receipt fields and bytes. In-memory callback and insertion counters are diagnostic observations taken before commit; they cannot replace the SQL oracle.
