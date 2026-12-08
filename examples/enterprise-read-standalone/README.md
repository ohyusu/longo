# Enterprise identity and bounded online READ

English | [简体中文](README.zh.md)

This independent Maven application shows how to connect enterprise authentication, business-resource authorization and an HTTP reader to a Managed Agent. It uses the public Managed application factory, Session service and CompileFlow execution, without inheriting the repository POM. The deterministic model and configurable identity service are test fixtures, not production qualification.

The application entry points below are distinct from the same-version verification code that builds qualification materials and writes evidence through internal codecs. Those internal types are not supported application APIs.

## Production integration

`ReviewedEnterpriseReadHost.launch(...)` is a compiled composition example. It accepts an original prepared application, the enterprise's actual factory and credential resolver, its current access adapter, its owned PostgreSQL source and material protection, an original effective profile, an actually measured runtime, and the existing `RuntimeQualificationReader` with exact compatibility/deployment evidence references. It delegates to `RegisteredManagedExecutionHost.createReviewedWithOnlineReads`; that path still requires the original reviewed Skill closure, the current ACTIVE qualification, matching measured runtime and ordered artifacts, and approved clean/stopped-cutover evidence. It creates no qualification record or approval.

The same `ManagedApplications.onlineAccess(...)` object is installed in both the runtime and `SessionContractSettings.effectDisclosure`. Do not install an unrelated permissive disclosure policy. The returned launch can be passed to the existing `ManagedServiceMain.run`, which stops HTTP borrowers and workers before closing application resources. The source `DataSource` passed to this example is borrowed and remains owned by the enterprise. Closing a service stops its local borrowers; it does not require every persistent business operation to reach a terminal outcome.

For application inspection and controlled verification, `ManagedApplications.launch(factory, config, access)` supplies the simpler PREVIEW host. Its output explicitly reports `production qualification NOT_EVALUATED`. Running this fixture successfully does not change that status.

### Identity and current authority

Implement `ManagedApplicationAccess` using the enterprise's existing authentication and policy services:

* `authenticate(token)` returns a verified current `SessionPrincipal` for an HTTP request. A request body's actor, tenant, model arguments and metadata do not establish this identity.
* `currentOwner(actor, ownerBindingRef)` returns the current permissions for the exact original stable owner. Token rotation keeps issuer, subject, kind and owner binding stable. Revoked or unavailable authority returns no permission. These callbacks can run at an original source transaction boundary, so they must be bounded local/nonblocking policy reads; asynchronous policy distribution and freshness guarantees belong to the enterprise's authority.
* `permitsRead(owner, target)` checks the complete current business resource. Its default denies. `authenticateManagement` is separate and defaults to no management identity. Child-owner resolution is explicit and defaults to absent.

An injected access adapter requires host configuration to omit `auth`. A static token map cannot silently shadow it. Longo adds no grant cache or token-to-owner derivation. Callback invocation is fresh at each relevant decision; the enterprise authority owns the meaning and freshness of its returned decision.

### Exact resource and reader contract

Declare an online `Resource` with an explicit `OnlineResource`: business kind, target authority, account, namespace, resource identity and logical credential. Host-bound tenant/application complete the target. These fields are part of the original published contract. `kind` describes the business resource and does not authorize it.

`Instance` supplies `OnlineReader` callbacks keyed by the exact published READ tool names. The runtime provides `OnlineReadRequest` from the original authenticated Session/Run/Turn and original registration. The direct tool handler created by `onlineTool(...)` refuses calls that lack that source. A callback must use the bound resource and trusted actor; an argument named `resourceId` cannot select a different target. This fixture rejects extra actor/resource arguments at the frozen tool schema before HTTP dispatch.

The first contract uses a finite set of explicit resource scopes. The application requires current access to all online resources it declares before a new external invocation and at result adoption. It does not represent arbitrary row-level authorization. The business API still enforces the supplied actor's current row visibility inside the declared bounded resource. An unlimited global target must not be described as a per-row grant.

`EnterpriseReadFactory` shows a real Java `HttpClient` callback with a fixed URI, no redirects, an absolute runtime deadline, a streaming receive-byte limit, current credential resolution per dispatch, and actor headers created from the trusted request. `BusinessReportApi` independently validates those credentials, domain and actor. The supplied loopback endpoint and controlled model are intentionally fixture-specific; an enterprise supplies its own installed factory/API and credentials.

The callback bounds completion of the original HTTP future, including the entire body, by the earlier of the runtime deadline and its declared 20-second window. `HttpRequest.timeout` alone can stop covering an exchange after response headers arrive. Credential resolution consumes the same original budget, and cancellation or expiry is checked again before dispatch. A timeout or interruption after dispatch cancels that same future and returns `UNKNOWN` with `STOP`; it makes no replacement HTTP call. An already completed response remains an observation for the current-authority adoption check. Cancelling a local HTTP exchange does not establish what the business server completed.

### Original version, observation and adoption

The prepared release retains the original definition, complete factory implementation artifact, ordered JAR closure, tool declarations, resource and credential contracts. Opening recreates and compares that exact publication before live handles are admitted. Reader dispatch selects by the original release reference and exact durable tool binding. There is no lookup of the latest factory, resource or same-named reader. A reader can observe changing business data and resolve rotating credentials; its selector, target and code contract remain the published originals.

Current resource authority is checked at three different boundaries:

1. Before a new model/tool external invocation, including the exact tool dispatch.
2. When the observed result is selected for a successor step. This uses the existing Step-source adoption proof and original `cfa_durable_receipt` selection transaction, including composition with reviewed execution eligibility.
3. When historical payloads or dependent output pages are disclosed. Retained references and cached page tokens grant no continuing access.

Do not discard a real business response just because authority was withdrawn while it was in flight. CF retains the original observation; Longo's original selection records a STOP and prevents the response from reaching another model call. Restoring permission later does not rewrite that original selected result. Revocation also does not rewrite command receipts or erase external facts.

## Controlled verification

Use Java 21 or newer for the complete Managed platform and this HTTP client owner. First [build the paired CompileFlow dependencies](../../integrations/compileflow/README.md), then install the matching Longo artifacts through the verified build before compiling this independent application. Run from the Longo checkout root, using the same Maven repository as the paired build:

```bash
mvn -f examples/enterprise-read-standalone/pom.xml package dependency:copy-dependencies -DincludeScope=runtime
```

Run from an explicit, fixed, ordered JAR classpath containing this consumer and its runtime dependencies. Do not use classes directories or change the JAR set between prepare and launch: the publication captures those exact artifacts.

`EnterpriseReadHttpVerification` exercises the public reader callback against its owned loopback API without a database. It checks a complete response, a body stalled after headers and its first byte, interruption with the interrupt flag preserved, the receive-byte bound, and cancellation/expiry before dispatch. The stalled cases keep the server body blocked while closing the client owner, so a caller timeout that leaves the HTTP exchange running fails verification. Every dispatched case requires exactly one business HTTP call. The command below applies an outer process deadline. Retain its JSON output, and then run the separate durable integration verification.

For the packaged platform, build the classpath directly from its retained `classpath.list`. This example uses a dedicated loopback fixture database that you have already created:

```bash
(
set -e
export LONGO_MANAGED_PACKAGE=/absolute/path/to/managed-enterprise
export LONGO_CONSUMER_JAR="$PWD/examples/enterprise-read-standalone/target/enterprise-read-consumer-1.0.0.jar"
LONGO_READ_CLASSPATH="$(python3 - <<'PY'
import os
from pathlib import Path
package = Path(os.environ["LONGO_MANAGED_PACKAGE"]).resolve()
consumer = Path(os.environ["LONGO_CONSUMER_JAR"]).resolve()
jars = [consumer] + [
    package / line.strip()
    for line in (package / "classpath.list").read_text().splitlines()
    if line.strip()
]
if any(not jar.is_file() or jar.suffix != ".jar" for jar in jars):
    raise SystemExit("An original classpath artifact is missing")
if any(os.pathsep in str(jar) for jar in jars):
    raise SystemExit("A JAR path cannot be represented literally in the native classpath")
print(os.pathsep.join(str(jar) for jar in jars))
PY
)"
export LONGO_READ_CLASSPATH
python3 - <<'PY'
import os, subprocess
subprocess.run(["java", "-cp", os.environ["LONGO_READ_CLASSPATH"],
                "example.enterprise.EnterpriseReadHttpVerification"], check=True, timeout=20)
PY
: "${LONGO_READ_FIXTURE_PASSWORD:?set the password for the dedicated database owner}"
export LONGO_READ_FIXTURE_PASSWORD
java -cp "$LONGO_READ_CLASSPATH" example.enterprise.EnterpriseReadVerification \
  "$PWD/target/enterprise-read-verification-new" \
  jdbc:postgresql://127.0.0.1:5432/longo_read_example \
  longo_read_example LONGO_READ_FIXTURE_PASSWORD
java -cp "$LONGO_READ_CLASSPATH" example.enterprise.OriginalReadReleaseCheck \
  accept "$PWD/target/enterprise-read-verification-new/bundle"
)
```

Use a new output directory for each run. Keep the consumer JAR, all platform JARs, their order, and the resulting original bundle unchanged for any later read or recovery of that release. A new implementation produces a new publication. The controlled fixture uses three accepted HTTP reads. The late read must have public lifecycle `FAILED`, original Run emission code `read.resource-forbidden`, its own original `tool` receipt and distinct `tool:result` selection, and no second model call. The emission check verifies the original digest and Run, then decodes the existing `DurableStore.Envelope`; the public lifecycle termination and the original business outcome remain separate views.

`EnterpriseReadVerification` takes four arguments:

```text
new-output-directory
jdbc:postgresql://127.0.0.1:<port>/longo_read_<run>
longo_read_<run>
FIXTURE_PASSWORD_ENVIRONMENT_NAME
```

The database must already exist, be dedicated to this controlled test, and be owned by the test operator. This entry point explicitly installs the original migrations, prepares its release, launches through `ManagedAgentService.assemble`, exercises the public HTTP client, then stops its local owners. It neither creates a database nor stops PostgreSQL. Keep its JSON result and exact artifact/source fingerprints with the test run.

The consumer checks a real HTTP report read and public material, wrong-owner denial, bearer rotation with the identical original receipt, historical material and cached-page denial after resource revocation, rotating business credentials, model actor/resource forgery, refusal before a new external dispatch, and an in-flight response retained under the original receipt with a distinct STOP selection and no successor model call. Read-only SQL checks inspect the original Run and receipt identities; SQL does not authorize or fabricate a result.

`OriginalReadReleaseCheck accept <bundle>` validates that the original JAR closure can still load without live handles. Running `OriginalReadReleaseCheck reject <bundle>` with a deliberately changed copy of the consumer JAR verifies that a same-named implementation cannot substitute for the original release. Keep the original JAR unchanged for recovery.

The project also includes `ManagedProgressVerification`, `ManagedProgressDisclosureVerification` and `ManagedOperationsVerification`. Each accepts the same four arguments and exercises its public progress or original-operation recovery API against a separate owned database. Use a fresh `longo_progress_<run>` database for each progress verifier and `longo_operations_<run>` for the operations verifier. In each case the login role must own the database and have the same name. Their output is independent evidence; one passing consumer is not a substitute for the others.

## Local owner lifecycle

For Local adoption, reuse `AgentHarness` and the existing `HarnessAgent` ownership contract. A process may share immutable infrastructure while creating explicitly bounded owners for its logical sessions/tenants; an Agent owner is not required to be a process-wide service singleton. Local session/turn bounds are lifetime admission limits, not a pool in which closing a borrowed `SessionHandle` silently refunds a slot. Closing a handle detaches it and does not cancel, seal, delete or persist its business session.

Choose owner boundaries and limits explicitly, stop borrowers before closing their owner, and create a fresh owner when the intended lifetime ends. Use Durable/Managed for sessions that must survive a process.
