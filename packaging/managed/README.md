# Managed product installation (PREVIEW)

English | [简体中文](README.zh.md)

This package contains one ordered CF/Longo runtime closure and the existing
`@ohyusu/longo-app-client` npm tarball. `bin/longo` launches the existing
Managed service or Managed App Server in the foreground. The service remains
the only Session authority; CF owns execution. There is no additional daemon,
worker runtime, command ledger or configuration generator.

## Assemble and install

Use an already resolved production JAR list from one isolated Maven repository
and the SDK tarball already selected by its package verification. Assembly only
copies these artifacts and checks their bytes. It does not invoke Maven, npm,
Java, PostgreSQL or OCI. The existing `package_managed.py --output ...` command
without `--product-classpath` retains its READ/Orders reference-package behavior.

```sh
python3 scripts/package_managed.py \
  --product-classpath "$LONGO_ORDERED_JAR_JSON" \
  --maven-repository "$LONGO_ISOLATED_MAVEN_REPOSITORY" \
  --sdk-package "$LONGO_VERIFIED_SDK_TARBALL" \
  --sdk-sha256 "$LONGO_VERIFIED_SDK_SHA256" \
  --output "$LONGO_FINAL_INSTALL_DIRECTORY"
"$LONGO_FINAL_INSTALL_DIRECTORY/bin/longo" verify
```

The parent directory must exist; the installation directory must be new.
Assembly atomically claims that directory, never overlays an old installation,
retains the input classpath order and rejects colliding JAR names or mixed
versions of the same artifact. `distribution.json` records coordinates and
hashes. `package.sha256.json` covers the payload; `SHA256SUMS` additionally
covers that manifest. Every command except help verifies the exact file set and hashes,
including the SDK, launch script, ordered classpath and metadata. Checksums
prove integrity relative to this unsigned package; they are not an origin
signature or runtime qualification.

The package uses POSIX shell and `sha256sum` or `shasum`; it does not require
Maven, Node, Bun or Python to start Java processes. Select a full JDK 21+ for
service/App Server with `JAVA_EXECUTABLE`, then `JAVA_HOME`, or finally `java`
on PATH. Native compiled execution requires the JDK compiler. The existing
workspace worker currently requires its separately configured JDK 17.
No JDK is copied or replaced by the package.

## Configure and launch

Deployment-owned configuration, tokens, keys, release bundles, qualification
registry, database state, catalog, workspace and worker home remain outside
the installation. Database migration and release preparation are explicit
external operations. The launcher only passes an existing absolute config
file to the fixed first-party Java entry; it neither creates identities nor
issues qualification. The selected `LONGO_WORKER_HOME` must be the real existing
`worker.homeDirectory` from the product configuration. Both processes receive
it as one `-Duser.home=...` argument, as required by the original bootstrap.

```sh
export JAVA_HOME="$LONGO_SERVICE_JDK"
export LONGO_WORKER_HOME="$LONGO_CONFIGURED_WORKER_HOME"

# Terminal 1: READY line on stdout; SIGTERM closes the original service owner.
"$LONGO_FINAL_INSTALL_DIRECTORY/bin/longo" serve /absolute/private/service.json

# Terminal 2: stdin/stdout are the existing App Protocol JSONL connection.
"$LONGO_FINAL_INSTALL_DIRECTORY/bin/longo" app-server /absolute/private/product.json

# Or open the same Managed Session authority through the bundled Web UI.
# The foreground process emits one private JSON startup frame. Open
# http://127.0.0.1:<port>/#token=<capability> using that frame; do not publish it.
"$LONGO_FINAL_INSTALL_DIRECTORY/bin/longo" web /absolute/private/product.json
```

Each launcher uses `exec`, preserving Java's PID, signals and exit code. App
Server stdout contains only protocol frames; integrity/version checks do not
print to that stream. The actual Java bootstrap continues to validate release,
runtime, permissions and qualification. There is no development bypass.

The trusted deployment can obtain the installed ordered artifacts and SDK:

```sh
"$LONGO_FINAL_INSTALL_DIRECTORY/bin/longo" classpath  # one explicit colon-separated JVM classpath
"$LONGO_FINAL_INSTALL_DIRECTORY/bin/longo" jars       # one absolute JAR path per line, in original order
npm install --ignore-scripts "$("$LONGO_FINAL_INSTALL_DIRECTORY/bin/longo" sdk)"
```

The SDK retains its normal package-name exports and package-local declarations.
Its package installation is independent of any particular service deployment.
No npm publish occurs during assembly.

## Manage the same service from a user application

Connect the public Java `ManagementClient` to the trusted HTTP authority started
by `bin/longo serve`. The service owns the same management policy and original-key
receipts; administration does not require another daemon or a `longo manage` command.
Supply management credentials separately from business Session credentials, with
current grants for the intended operation. Keep the configured execution domain,
authenticated actor and exact Release digests fixed; a display name or the current
default Release cannot replace an original identity.

A user-owned Java application depends on `longo-client` and its
API/Protocol/Jackson Core dependencies, using one explicitly selected artifact
set. The management setup is the existing public API:

```java
try (ManagementClient management = ManagementClient.open(new ManagementClient.Options(
        serviceUri, managementCredentials::currentToken, executionDomain,
        new IntentActor(issuer, operatorId, ActorKind.HUMAN),
        Duration.ofSeconds(20), ManagementCodec.MAX_BYTES))) {
    ReleaseAdmissionPolicy policy = management.policy().toCompletableFuture().join();
    ReleaseExecutionEligibility execution = management.executionEligibility(releaseRef)
            .toCompletableFuture().join();
    // Construct an explicit operation only after retaining its original request and key.
}
```

The fragment uses the public `api.management`, `api.wire.CommandIntentInput`,
`client` and `protocol.management` types, plus `java.time.Duration`; its URI,
credential supplier and identity values come from the user's deployment.

| Intent | Existing public operation and recovery boundary |
| --- | --- |
| Promote a default or roll it back | Read `policy()`, then use `replacePolicy(new ReleaseAdmissionPolicyUpdate(expectedRevision, targetRelease, admittedReleases), originalKey)`. Both are policy CAS operations; existing Sessions keep their original Release. |
| Revoke execution for an exact Release | Read `executionEligibility(releaseRef)`, then use `revokeExecution(new ReleaseExecutionRevocationRequest(expectedExecutionRevision, releaseRef), originalKey)`. This independent revision and permission are not granted by publication-update authority; revocation is permanent. |
| Recover an uncertain original command, including in another JVM | Persist authority/domain/actor, exact request and key before sending. Reopen the client with that identity and use `command(originalKey)` or `command(originalLookup)`, retaining the lookup produced by `policyLookup`/`revocationLookup` before sending. Explicit replay retains the same request and key. `NotObserved` is not proof of permanent non-admission. |
| Observe dependency counts | `dependencies(releaseRef)` uses the existing read endpoint and checks the exact domain/Release. `SOURCE_DATABASE_ONLY`, zero counts and `NOT_EVALUATED` grant neither retirement/deletion permission nor qualification; source and local samples are not atomic. |

A known CAS conflict requires a deliberate new intent and key after reading the
new revision. An uncertain outcome does not. Changing publication policy cannot
restore a revoked Release or prove that prior external work stopped.

`examples/managed-application-standalone/src/main/java/example/research/SkillPromotionClient.java`
is an existing user-side consumer of these management and business APIs. Its
class is **not included** in the package's runtime classpath. To compile that consumer
separately, supply four exact, matching API/Protocol/Client/Jackson Core JARs and
a new private output directory whose parent already exists:

```sh
LONGO_CLIENT_CLASSPATH="$LONGO_API_JAR:$LONGO_PROTOCOL_JAR:$LONGO_CLIENT_JAR:$LONGO_JACKSON_CORE_JAR"
mkdir "$LONGO_CONSUMER_OUTPUT" "$LONGO_CONSUMER_OUTPUT/classes"
"$JAVA_HOME/bin/javac" --release 17 -cp "$LONGO_CLIENT_CLASSPATH" \
  -d "$LONGO_CONSUMER_OUTPUT/classes" \
  "$LONGO_CHECKOUT/examples/managed-application-standalone/src/main/java/example/research/SkillPromotionClient.java"
"$JAVA_HOME/bin/jar" --create --file "$LONGO_CONSUMER_OUTPUT/skill-promotion-client.jar" \
  -C "$LONGO_CONSUMER_OUTPUT/classes" .
```

The existing main takes eight positional arguments: `mode endpoint
business-token-env management-token-env state-dir execution-domain R1 R2`.
Token arguments are environment-variable **names**, not token values. Its
`normal` mode performs the prepared R1 → R2 → R1 Research scenario; `recover`
requires the original state from the complete promotion/revocation scenario.
The source fixes the `research-auth` actors, command labels and BLUE/GREEN output
assertions, so reuse its client calls in another application instead of treating
those scenario modes as generic administration. Full scenario preparation and
second-JVM recovery commands are in the example README and existing
`scripts/verify_skill_promotion.py`; that verifier owns its test assembly and is
not a launcher for an arbitrary installed production service.

**Artifact boundary:** a method present in current source is not automatically
available in an older Client JAR. Select matching Client, API and Protocol
artifacts from the intended source version and verify the consumer against those
actual bytes. Do not overlay the immutable
installation or infer compatibility from a version label alone.
The unchanged `bin/longo serve` production qualification checks still apply;
client compilation, management credentials and example success issue no grant.

## First deployment and recovery

For a **new deployment**, first fix the final installation directory. Supply
`longo jars` output as the ordered classpath to the existing release/deployment
preparation procedure. The service, App Server and worker then bind the actual
installed JARs. For the repository integration runner, create its JSON input:

```sh
"$LONGO_FINAL_INSTALL_DIRECTORY/bin/longo" jars |
  python3 -c 'import json,sys; json.dump(sys.stdin.read().splitlines(),sys.stdout)' \
  > "$LONGO_NEW_PRIVATE_DIRECTORY/installed-classpath.json"
```

For an **existing deployment**, preserve its exact configuration and original
worker JDK/JAR paths. The worker build digest includes absolute paths as well
as bytes; automatically rewriting `worker.classpath` would invalidate original
workspace/delivery attempts. Service/App Server artifact identity allows
same-byte, same-order JAR relocation, but this alone does not prove worker
migration. The measured Java runtime also includes `java.home` real path;
keep the selected JDK unchanged when consuming existing runtime bindings.
Upgrades require explicit new release/runtime qualification and retention of
materials required by existing Sessions.

## Verification boundary

`longo verify` reports package integrity only, with `qualification: NOT_GRANTED`.
Source tests, SDK package tests, the complete installed Coding scenario and
production qualification are separate results. The repository's
`scripts/verify_managed_workspace.py prepare|run` supplies the existing bounded
Coding/approval/command/delivery/restart scenario. Use the installed classpath
for a new deployment and the installed launcher when the runner is configured
to consume it; do not silently fall back to source or repository JARs.

`INTEGRATION_TEST_ONLY` remains explicitly confined to the existing integration
assembly. The `serve` command always uses the unmodified production
bootstrap, including its refusal of test-only qualification. `app-server` starts
the fixed Managed facade against the explicitly configured service; connecting
to a test assembly does not grant qualification. `LIVE` requires
external ACTIVE/LIVE materials; packaging or passing a controlled model
fixture never grants production or model-quality qualification. Absence of
such approval does not prevent artifact assembly or offline package checks.
