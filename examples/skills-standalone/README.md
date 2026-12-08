# Local Skills standalone consumer example

English | [简体中文](README.zh.md)

This application connects existing `SkillLoader`, `SkillCatalog`, Harness and common Session API into a reproducible consumer trajectory. One `HarnessAgent` hosts two Sessions. Each original SUBMIT explicitly selects Skills for the current Run. Without selection, only catalog metadata is present; previous Turn's selection never becomes next Turn's default.

`SelectionContributor` is the application's own selection policy. Host pins allowed package root, name and digest at startup and holds an immutable catalog after loading. `example.skills.selection.v1` request metadata represents only bounded selection intent, with up to 8 entries `{ "name": "…", "packageDigest": "…" }`; it is not authorization. Unknown fields, duplicates, unknown name, incorrect digest, arbitrary root/body are rejected. Contributor identity binds catalog digest and policy version `1`. This metadata key belongs to the example application, not a new Longo public protocol field.

Skill bodies are always CONTEXT. `allowed-tools`, body and package scripts neither create tools nor grant permissions. Application has only the Host-registered READ tool `read_policy`, returning policy from fixed published source. Changing Host policy or catalog requires new explicit configuration. No implicit latest lookup, file hot update or mutable shared activation list.

## One complete verification command

Use JDK 17+, Maven and Python 3.9+. From the Longo repository root, install matching source artifacts using `./mvnw -B -ntp -pl :longo-bom,:longo-skills,:longo-deepseek -am install`. The example POM imports the BOM without a repository parent. Then run the verifier from the root; it builds the standalone example without installing Longo or starting a database:

```sh
python3 scripts/verify_local_skills.py \
  --output /tmp/longo-local-skills-new-run \
  --maven mvn \
  --java java
```

`--output` must be a nonexistent directory outside repository. Add `--maven-repository /absolute/m2` to select a prepared Maven repository. Java 17 or later. Build/run commands, source copy, dependency JAR fingerprints and actual requests are retained in output. Random model credential is stored in a `0600` file there, outside `evidence/`. Archive only results and nonsensitive evidence, not credentials or entire run directory.

Verifier copies original example to output directory, packages independent POM and enumerates real dependencies. It rejects Durable, CF Core, database, Service, Product, testkit and conformance from runtime classpath. Actual `DeepSeekChatCompletionsModel` connects to local controlled SSE provider. No live model call or measurement of model answer quality.

## Exact pass criteria

1. Two original Sessions under one owner first each submit metadata-only Turn, then activate alpha/beta simultaneously. Controlled provider responds only after both requests enter, checking actual body and exact original package digest rather than representing sequential execution as concurrent isolation.
2. Each activated Turn executes one real READ; provider checks actual tool result before cited answer. A subsequent Turn in the same Session without selection exposes only metadata. Total: 8 provider requests, 2 tool calls.
3. Every SUBMIT uses original key to retrieve the same original receipt; 6 successful Turns and 8 invalid-selection Turns retain original Turn/Run identities. Invalid selection fails an admitted Turn at REQUIRED contributor, with no model or tool call; do not pretend SUBMIT was not admitted.
4. Verifier modifies only its own Skill copy: change file after loading; subsequent model steps of original catalog still use original body. New process started with old digest must reject changed/missing package with zero additional provider requests. Selecting new file digest in request cannot impersonate original catalog.
5. System instructions and tool catalog remain original Host definition. No package-script execution evidence. Step manifest records contributor identity, original package/body digest and request/step digest; all context must be preserved exactly.

`passed: true` in `result.json` means only that this exact run closes the trajectory. `evidence/provider-oracle.json`, original provider requests, `consumer-result.json` and dependency fingerprints provide support. Assistant message corresponding to tool invocation may be empty text; verifier preserves and exactly checks this public output shape. Failed execution retains `passed: false`; unexpected termination separately retains original Turn termination reason and diagnostic code.

## CLI and responsibility scope

`SkillsMain inspect OUTPUT ROOT...` uses existing loader to output catalog/package/body digest. `SkillsMain run CONFIG RESULT` accepts application configuration version `example.skills-consumer/v1`. Verifier generates complete inspectable `consumer.json`, where `packages` pins Host catalog and `waves` expresses test requests and expected termination; credentials enter only through local files.

This package verifies Local explicit per-Run activation and material consumption, not Managed Release closure, cross-JVM recovery, persistent Session default Skill, promotion/revocation, Memory authority or security sandbox qualification. The managed deployment, persistent lifecycle and security boundaries require their own verification.

## Pin complete package materials

`longo-skills` provides `SkillSnapshot` and `SkillReview`. Snapshot retains original bytes of entire package. Caller can reconstruct and validate package content using saved manifest and chunks.

```java
var origin = new SkillSnapshot.Origin(
    SkillSnapshot.Origin.Kind.INDEPENDENT_AUTHORED,
    new CommandIntentInput.IntentActor("host", "publisher", CommandIntentInput.ActorKind.SERVICE),
    "publication-1");
var snapshot = SkillSnapshot.capture(List.of(skillDirectory), Set.of("research"), origin);
byte[] manifest = snapshot.manifest().bytes();
Map<String, byte[]> chunks = snapshot.content();
var restored = SkillSnapshotCodec.read(manifest, chunks);
```

Classes are in `io.github.ohyusu.longo.skill`; `CommandIntentInput` is in `io.github.ohyusu.longo.api.wire`. Example `research` must match actual package name. Original file-content limit 64MiB/512 files, each chunk≤16MiB, at most 256 packages, actual manifest encoding limit 256KiB. Missing/extra chunks, incorrect digest, path conflict and noncanonical encoding reject. Keep manifest and chunks together; API neither automatically saves files nor executes package scripts.

`SkillReview`/`SkillReviewCodec` pin review subject, reviewer declaration, policy, individual check conclusions and validity interval. Structurally valid or PASS does not establish reviewer authentication, current source validity or execution authority. Typed Session/Memory-derived sources currently explicitly reject. Managed reviewed-skill publication, admission-policy promotion/rollback and permanent Release execution revocation are separate operations. See the [Managed application example](../managed-application-standalone/README.md) for those operations and the original-receipt recovery rules. Material readback alone grants no execution permission.
