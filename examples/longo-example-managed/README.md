# Managed reference package

English | [简体中文](README.zh.md)

This is a standalone CF/Longo **PREVIEW** reference package. The default `read` application uses the actual `OpenAiResponsesModel`, official Java SDK and durable Session service. Its `lookup_document` reads a non-secret document catalog in the original Release. SDK retries are disabled; execution and recovery remain managed by CF/Longo. `orders` is a separate fixed application reusing the existing target database, native approval and refund receipt contracts.

This first-party reference implementation ships in the same version as the Longo artifacts. Internal encoding and validation types used in Release preparation, Profile preview and evidence output are not application extension APIs. Independent business applications should use supported contracts such as the public `ManagedApplicationFactory`.

This entry point accepts only `mode: "PREVIEW"` and does not establish production qualification. Ordinary READ does not require a refund database, RESPOND or refund RuntimeCompatibility. Access to the entire document catalog is granted by the current Session owner's READ permission; do not put data requiring separate target authorization there. No file path or URL is opened according to model input.

## 1. Build the standalone distribution

With an existing distribution, start directly at section 2; execution requires neither Maven nor repository source. To rebuild from source, first install the same-version in-house CF artifacts (TBBPM, Durable runtime/PostgreSQL and reactor dependencies) according to the [Paired dependency build guide](https://github.com/ohyusu/longo/blob/main/integrations/compileflow/README.md). Formal release qualification has not yet been obtained; do not assume these snapshot artifacts are published in a public repository.

Requires JDK 21+, Maven 3.9+, Python 3, POSIX shell and `unzip`. Run the following commands from the repository root; the output directory must not exist. Source may compile with Java 17, but publication and runtime checks require actual JDK 21 or later.

```sh
export LONGO_HOME="$HOME/cfa-managed-preview"
python3 scripts/package_managed.py --output "$LONGO_HOME"
```

The script runs Maven `package` on the `compileflow-durable` reactor and does not skip tests by default. To provide Maven settings or the repository containing the paired artifacts, append `-- -s /absolute/path/settings.xml -Dmaven.repo.local=/absolute/path/to/maven-repository`. On success the package contains `bin/longo`, `classpath.list`, `lib/` and `package.sha256.json`, independently of workspace `target/classes`.

`classpath.list` is the actual ordered JAR set. Both Release preparation and service startup use that set, rejecting extra, missing or altered published bytes. Do not use `lib/*` to prepare or start a Release. For upgrades create a new package and Release, retaining original registration and materials needed to recover old Sessions.

## 2. Prepare a READ Release

First supply an actual available model ID and API key with the appropriate permission. `LONGO_MODEL_ENDPOINT` may be HTTPS; ordinary HTTP is allowed only on loopback for explicit local protocol testing. Publication files record logical credential references, not keys.

```sh
export LONGO_WORK="$HOME/cfa-read-demo"
mkdir -p "$LONGO_WORK/releases" "$LONGO_WORK/state"
export LONGO_MODEL_ENDPOINT='https://api.openai.com/v1'
export LONGO_MODEL_ID='REPLACE_WITH_YOUR_ENABLED_MODEL_ID'
# Set LONGO_MODEL_API_KEY using your credential manager; never include the key in release files.
unzip -p "$LONGO_HOME/lib/io.github.ohyusu.longo.longo-example-managed-0.1.0-alpha.1.jar" \
  managed-starter/read-release.example.json > "$LONGO_WORK/read.json"

python3 - <<'PY'
import json, os
from pathlib import Path
p = Path(os.environ['LONGO_WORK']) / 'read.json'
s = json.loads(p.read_bytes())
assert os.environ['LONGO_MODEL_ID'] != 'REPLACE_WITH_YOUR_ENABLED_MODEL_ID'
s['model']['endpointUri'] = os.environ['LONGO_MODEL_ENDPOINT']
s['model']['modelId'] = os.environ['LONGO_MODEL_ID']
# This spec contains strings, objects and ASCII field/document IDs, with no JSON numbers.
p.write_bytes(json.dumps(s, ensure_ascii=False, sort_keys=True, separators=(',', ':')).encode('utf-8'))
PY

"$LONGO_HOME/bin/longo" prepare read "$LONGO_WORK/read.json" "$LONGO_WORK/releases/r1" \
  > "$LONGO_WORK/release-summary.json"
"$LONGO_HOME/bin/longo" inspect "$LONGO_WORK/releases/r1"
```

Spec requires exact canonical bytes without a trailing newline; time windows are decimal strings too. Changing documents, model configuration or code creates a new Release. Preparation does not invoke the model, migrate the database, grant qualification or change the online default version. Use the returned `releaseRef` in subsequent configuration; the bundle consists of `release.json` and `content/<bare SHA-256>`.

## 3. Configure credentials, database and identity

First have a database administrator provide an isolated empty PostgreSQL database, for example `cfa_read`, and a LOGIN user with migration and runtime permissions on that source database. Reference acceptance uses PostgreSQL 17; `admin-install` does not create the database, user or password. Ordinary READ uses only this source database.

Set these environment variables:

- `LONGO_SOURCE_URL`: for example `jdbc:postgresql://127.0.0.1:5432/cfa_read`. Current configuration rejects URL queries, embedded credentials and additional connection properties.
- `LONGO_SOURCE_USER`, `LONGO_SOURCE_PASSWORD`: actual source database user and password.
- `LONGO_MODEL_API_KEY`: actual model credential.
- `LONGO_READ_TOKEN`, `LONGO_MANAGEMENT_TOKEN`: two distinct service access tokens.
- `LONGO_INBOX_KEY`, `LONGO_MATERIAL_KEY`: independent random 32-byte values in standard Base64.

The last four items can be generated for a first demonstration. Preserve and reuse original inbox key, material decryption key and stable identity on restart and recovery; do not regenerate them at each startup.

```sh
export LONGO_READ_TOKEN="$(python3 -c 'import secrets; print(secrets.token_urlsafe(32))')"
export LONGO_MANAGEMENT_TOKEN="$(python3 -c 'import secrets; print(secrets.token_urlsafe(32))')"
export LONGO_INBOX_KEY="$(python3 -c 'import base64,secrets; print(base64.b64encode(secrets.token_bytes(32)).decode())')"
export LONGO_MATERIAL_KEY="$(python3 -c 'import base64,secrets; print(base64.b64encode(secrets.token_bytes(32)).decode())')"
```

The following script writes references and non-secret configuration only. It generates ownerBindingRef once as the trusted configuration's stable identifier for that owner in this deployment, not as a token or permission. Both output files must be new files and retained unchanged thereafter.

```sh
python3 - <<'PY'
import json, os, secrets
from pathlib import Path
work = Path(os.environ['LONGO_WORK'])
for name in ['LONGO_SOURCE_URL', 'LONGO_SOURCE_USER', 'LONGO_SOURCE_PASSWORD', 'LONGO_MODEL_API_KEY',
             'LONGO_READ_TOKEN', 'LONGO_MANAGEMENT_TOKEN', 'LONGO_INBOX_KEY', 'LONGO_MATERIAL_KEY']:
    assert os.environ.get(name), 'Missing ' + name
spec = json.loads((work / 'read.json').read_bytes())
release = json.loads((work / 'release-summary.json').read_bytes())['releaseRef']
source = {'url': os.environ['LONGO_SOURCE_URL'], 'user': os.environ['LONGO_SOURCE_USER'],
          'password': {'env': 'LONGO_SOURCE_PASSWORD'}}
actor = {'issuer': 'demo-auth', 'subject': 'demo-user', 'kind': 'HUMAN'}
config = {
    'schema': 'cfa.managed-starter/v1', 'application': 'read', 'mode': 'PREVIEW',
    'scope': spec['source'], 'executionScope': 'read-demo-execution', 'source': source,
    'stateDirectory': 'state', 'inboxKey': {'env': 'LONGO_INBOX_KEY'},
    'material': {'namespace': 'read-demo-content', 'keyAuthorityId': 'deployment-keys', 'writeKeyId': 'key-1',
                 'keys': [{'keyId': 'key-1', 'secret': {'env': 'LONGO_MATERIAL_KEY'}}]},
    'releases': [{'bundle': 'releases/r1', 'modelSecret': {'env': 'LONGO_MODEL_API_KEY'}}],
    'defaultReleaseRef': release,
    'auth': {
        'business': [{'actor': actor, 'ownerBindingRef': 'sha256:' + secrets.token_hex(32),
                      'permissions': ['CREATE_SESSION', 'SUBMIT', 'READ', 'CANCEL_TURN', 'CLOSE_NEW_WORK', 'SEAL_COMMANDS'],
                      'tokens': [{'env': 'LONGO_READ_TOKEN'}]}],
        'management': [{'actor': {'issuer': 'demo-auth', 'subject': 'demo-operator', 'kind': 'HUMAN'},
                        'permissions': ['READ_OPERATIONS', 'UPDATE_PUBLICATION_POLICY'],
                        'tokens': [{'env': 'LONGO_MANAGEMENT_TOKEN'}]}],
        'approvers': []
    },
    'listen': {'host': '127.0.0.1', 'port': 8080}
}
for filename, value in [('serve.json', config), ('install.json', {'schema': 'cfa.managed-starter-install/v1', 'source': source})]:
    with (work / filename).open('x', encoding='utf-8') as out:
        json.dump(value, out, ensure_ascii=False, indent=2)
        out.write('\n')
PY
```

Any secret reference may use `{"file":"secrets/model-key"}` instead of `env`, but not both. Paths are relative to the configuration directory and must refer to regular files without group/other permissions; for example, `chmod 600`. Content is a single UTF-8 line, with an optional final newline. AES/inbox files still contain standard Base64 text. The material key ring may retain multiple old keys; `writeKeyId` selects the current write key.

Auth is a trusted in-memory authorization table activated at process startup. Editing the configuration file does not revoke access online; redeploy the process. Credential rotation may configure multiple tokens for the same actor. Business and management tokens are independent and must not reuse a token. The READ application rejects RESPOND and approver configuration.

## 4. Install and start

```sh
"$LONGO_HOME/bin/longo" admin-install "$LONGO_WORK/install.json"
"$LONGO_HOME/bin/longo" serve "$LONGO_WORK/serve.json"
```

Installation migrates only explicitly configured databases; service startup does not migrate automatically. Successful startup prints `READY http://127.0.0.1:8080/`; use the actual ready URI. With port `0`, the operating system assigns the port. The HTTP listener binds loopback only; external access requires a separately deployed trusted TLS gateway.

The first startup initializes online admission policy from the configured Release set. Existing policy is not overwritten by `defaultReleaseRef` on restart. Editing the release list is not hot reload either; restart to register new code/handles. Old Sessions always bind their original Release and cannot fall back to the latest version.

## 5. Use the public Java client

Open another terminal, using the same distribution and `LONGO_READ_TOKEN`. Retain original keys and intent at the caller. The example prints and flushes original scope/key before sending commands. The following append logs retain those recovery identities and the Java process exit code.

```sh
LONGO_CLASSPATH="$(python3 - "$LONGO_HOME" <<'PY'
import sys
from pathlib import Path
root = Path(sys.argv[1]).resolve()
print(':'.join(str(root / line) for line in (root / 'classpath.list').read_text().splitlines()))
PY
)"
if "${JAVA_HOME:+$JAVA_HOME/bin/}java" -cp "$LONGO_CLASSPATH" \
  io.github.ohyusu.longo.example.managed.ManagedClientExample \
  http://127.0.0.1:8080 LONGO_READ_TOKEN demo-auth demo-user HUMAN \
  demo-create-1 demo-submit-1 'Read getting-started and recovery, then explain command recovery.' \
  >> "$LONGO_WORK/client.jsonl"; then LONGO_CLIENT_STATUS=0; else LONGO_CLIENT_STATUS=$?; fi
cat "$LONGO_WORK/client.jsonl"
printf 'Client exit: %s\n' "$LONGO_CLIENT_STATUS"
```

The example uses only public `AgentClient`: CREATE, SUBMIT, Turn observation, fixed-cut output pagination and typed content. With uncertain command response, only look up the original key and check original intent fingerprint. `ABSENT_AT_READ` is not proof that a new key is safe. Repeat the above command with unchanged original create/submit key and text; choose a new submit key only for a new business Turn.

In current source, ordinary Turn outputs/effects reconstruct a fixed cut from the original immutable prefix and do not consume the explicit Session snapshot's 32-slot budget. Explicit snapshots of multiple Sessions still share the budget under the same owner. Collection references retain original cut and expiry; subsequent reads do not renew them. On explicit snapshot `OBSERVATION_CAPACITY`, retain original receipt and key; ordinary Turn reads can continue without creating duplicate business tasks or undoing execution. Old frozen packages follow their own contract. This three-Turn acceptance does not establish complete qualification for persistent long-session PG observation or cross-JVM recovery of old references.

Command accepted means admitted, not execution complete. The example prints progress, termination and effect knowledge separately. WAITING/BLOCKED, failed terminal state or local wait expiry exits `2`; client closure does not cancel server execution. When output pagination or permissions change, observe again rather than joining different cuts. Original-key replay produces no new task; retain the identity printed before each command until its outcome is confirmed.

Management uses separate management credentials. Current operations include `GET /v1/management/release-admission-policy`, `PUT` with original key/CAS revision, original management command receipt lookup, and `GET /v1/management/releases/{releaseRef}/dependencies`. Closing admission of new Sessions for a Release does not terminate existing Sessions. Dependency counts cover only an explicit source database snapshot and local registration observation; they do not justify deleting a Release. There are no HTTP drain, retire or delete endpoints.

## Optional Orders boundary

`bin/longo prepare orders SPEC NEW_BUNDLE` uses `cfa.example.orders-release-spec/v1`; renaming READ configuration is insufficient. It requires independent source/target databases, actual restricted broker role and `PostgresRefundDeployment.Binding`, original target request and current H/A/B permissions, encrypted target material, external trusted qualification registry and corresponding RuntimeCompatibility. Administrators explicitly install target tables/ACL with `targetAdmin` and `targetDeployment` in installation configuration; runtime configuration holds only broker connection. The full broker is a trusted computing boundary; this package does not promise OS process isolation.

The orders spec also contains `target`, `accountId`, `operationNamespace`, logical `targetBroker` credential reference and `approvalWindowMillis`. The source and target share the same `tenantId` and `applicationId`. Remaining model/source fields have the READ shape, but no documents. Each orders Release in service configuration requires `compatibilityRef`, with additional `orders.target/targetDeployment/targetMaterial/executor/security/qualificationRegistry/qualificationAuthorities`. `executor` must be SERVICE; target scope/account/credential exactly match original spec. Preparation does not generate qualification, issue ALLOWED or create a business refund request. Actual refund key comes only from original SUBMIT `metadata.refundRequestId`; model input cannot select another.

The current starter remains PREVIEW. The Orders qualification reader uses explicit integration-test mode; test qualification records are not production LIVE. If original qualification, target authorization or material is missing, complete those deployment prerequisites rather than fabricate records to pass startup. Formal production deployment, online IAM, remote Host/KMS isolation and independent qualification issuance are not commitments of this reference package.

### External Orders package integration consumer

The repository provides `scripts/verify_managed_orders_package.py`, directly consuming a frozen distribution without rebuilding with Maven or copying the distribution. Use an unedited formal or frozen private package; SHA-256 of all published files and original Release is checked before and after execution. The output directory must be outside the checkout and must not exist. Verification requires JDK 21+, Python 3, `psql` and an isolated PostgreSQL 17 test cluster.

A database administrator first creates two fresh databases and four distinct roles. The source database is owned by source LOGIN, and target database by the administrator. Target owner is NOLOGIN; broker/source/workload are LOGIN, all without elevated privileges, role membership or `session_replication_role` parameter privilege. Connections use SCRAM and distinct random passwords. Do not grant source/workload target access or manually create target tables. The script does not create, clear or delete databases/roles. Set before execution:

- `JAVA_HOME`: actual JDK 21+ home.
- `LONGO_PACKAGE_TEST_URL`, `LONGO_PACKAGE_TEST_USER`, `LONGO_PACKAGE_TEST_PASSWORD`: isolated source database and source role.
- `LONGO_PACKAGE_TARGET_TEST_URL`, `LONGO_PACKAGE_TARGET_USER`, `LONGO_PACKAGE_TARGET_PASSWORD`: isolated target database and broker role.
- `LONGO_PACKAGE_ADMIN_USER`, `LONGO_PACKAGE_ADMIN_PASSWORD`: administrator for target database migration, ACL installation and test seeding.
- `LONGO_PACKAGE_OWNER_ROLE`, `LONGO_PACKAGE_WORKLOAD_USER`: target NOLOGIN owner and workload LOGIN with no target access.

```sh
python3 scripts/verify_managed_orders_package.py \
  --runtime /absolute/path/to/frozen-managed-preview \
  --output /absolute/path/to/new-orders-evidence \
  --psql /absolute/path/to/psql
```

`admin-install` migrates source/target schemas and installs target object ownership and exact SQL ACLs. Independent `OrdersPackageFixture.java` is compiled and run only in the evidence directory, preparing actual orders, H/A/B permissions, original refund request and `INTEGRATION_TEST_ONLY` qualification material. The service still loads only published JARs from original `classpath.list`, not fixture classes. Administrator password does not enter the service environment. Tests make no paid model calls; the actual official SDK consumes a controlled Responses protocol. Actual `lookup_order` reads version 7 from target SQL and proposes a same-version refund.

The same scenario verifies A CREATE/SUBMIT, B reading the original Interaction/Pview under B's own identity, original WAIT across JVMs, native approval adoption, exactly one refund to balance 400/version 8, original receipt preserved after another terminal-state restart, and the four existing management operations. The proxy loses only the RESPOND reply for which HTTP 202 was observed, then recovers by original key; this does not establish injection of target commit-ACK loss or package-level UNKNOWN recovery. B does not inherit A's ownerBinding and cannot read A's Turn or private PreparedCall.

Results go to `result.json`; original HTTP, SQL facts, material digests and service exit evidence go to `evidence/`. Service restart reuses the same durable material directory and original keys. Actual full JDK measurement stages an archive; before startup, remaining space is checked against actual JDK size. Failure neither fabricates qualification nor skips measurement. Observation occurs every 2 seconds; this case does not cover sustained high-frequency observation. Test material grants no production LIVE qualification and does not substitute for actual model quality, HA/PITR or process isolation acceptance.

### Continue preparation when the service has not started

If verification completed preparation but never started the service, use the same-version verifier to continue the original phase:

```sh
python3 scripts/verify_managed_orders_package.py \
  --runtime /absolute/path/to/original-frozen-runtime \
  --resume-prepared-run /absolute/path/to/original-unstarted-run \
  --output /absolute/path/to/new-resume-evidence \
  --psql /absolute/path/to/psql
```

Reuse original database environment and role credentials. The entry point checks original complete runtime, Release, retained materials, source files, database binding and external qualification registry, then uses actual SQL to verify the source database has no Sessions, commands or execution facts. Target original order/refund request and current permissions must match, with no approval, refund or receipt. It does not remigrate, seed, prepare, issue qualification or generate business requests. The original provider port must be bindable; do not switch ports and rewrite the Release. Current fixture targets current Service package. Consuming an old frozen runtime requires retaining its matching verifier adaptation, not rewriting old JARs.

This entry point restores only preparation before first service startup. A failed run that already admitted commands, generated materials or executed a Tool must retain original keys and identities and follow the original run's recovery path; do not replace keys or recreate business requests with this entry point. Subsequent service JVMs still use the same keys. When waiting for target state fails, the verifier retains the last actual Turn observation in `*-last.json`, to distinguish blockage, failed terminal state and observation timeout.
