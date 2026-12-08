# Managed App Server public consumer

English | [简体中文](README.zh.md)

This independent Maven consumer starts
`LongoAppServerMain` in a child JVM with the explicit
`ManagedSessionProductHost` class and drives:

`initialize → session/authority → session/creationScope → session/create → session/workspaceReadiness → session/submit → turn/read`.

The consumer reads the Managed authority's `defaultCreateRequest.releaseRef`
from `session/authority` and echoes that exact value into CREATE. It never
invents a Release digest or accepts one from an untrusted environment variable.
After CREATE it polls the read-only workspace readiness observation with a
two-minute loop deadline; each RPC wait is bounded by the smaller of 30 seconds and the remaining readiness budget. An immediate `NOT_READY` is not treated as a permanent failure
because Managed resource preparation is asynchronous.

The fixture does not instantiate a Product Host, service, store, test assembly or
second authority. It uses the public JSONL frames and the documented
`cfa.command-intent/1` request body. A successful run prints
`STATUS=PASS stage=CREATE_READY_SUBMIT_READ`; every configuration or protocol
failure is reported with a stage code. A printed
PASS covers the protocol sequence shown above, not successful model execution or completed workspace changes. The program uses fixed command keys for its original CREATE and SUBMIT. Use a dedicated test deployment and keep the original identities when investigating a lost response; do not treat repeating the example as a fresh independent task.

## Compile

The fixture has an independent POM. Use JDK 21+, [build the paired CompileFlow dependencies](../../integrations/compileflow/README.md), and retain the same Maven repository. From the Longo checkout, install the exact source artifacts with the Managed product profile, then build this example:

```sh
cd /absolute/path/to/longo
./mvnw -B -ntp -Pmanaged-product \
  -pl :longo-product-host,:longo-app-server -am install
./mvnw -B -ntp -f examples/managed-appserver-standalone/pom.xml package
```

`target/runtime-classpath.txt` is generated from the resolved dependency graph.
For a release-qualified run, set `LONGO_RUNTIME_CLASSPATH` to the measured ordered
JAR closure instead of using the current Maven process classpath.

## Real managed run

The managed configuration and worker home are deployment-owned. They must be the
same values used by the trusted managed service and by the worker; the fixture
does not create, migrate, infer or repair them. The configuration schema is
`cfa.product-managed-configuration/1` and includes the exact service endpoint,
credential file, actor, registered `releaseRef`/`executionDomainRef`, catalog and
workspace roots, worker JDK/JAR closure, model profile, store identity and
explicit command backend. The host rechecks private ownership and filesystem
identity on every operation.

The operator `modelProfile` object has exactly `provider`, `model`, `reasoningEffort`
and `maxOutputTokens`. Its integer `maxOutputTokens` declares a fixed budget in the
local resource profile; later process defaults cannot turn that value into a
Provider-managed profile. This local registration does not configure or override the
remote service's registered release and Provider. It is distinct from the Host's
persisted profile format, which also records the output budget mode. In ordinary
Host execution, Provider-managed profiles omit the default wire limit; their numeric
ceiling bounds explicit request overrides and does not promise the budget the
Provider will choose.

```sh
export LONGO_WORKER_HOME=/absolute/path/to/original/worker-home
export LONGO_MANAGED_CONFIGURATION_FILE=/absolute/path/to/product.json
export LONGO_RUNTIME_CLASSPATH="$(cat examples/managed-appserver-standalone/target/runtime-classpath.txt):$(pwd)/examples/managed-appserver-standalone/target/managed-appserver-public-consumer-1.0.0.jar"
java -cp "$LONGO_RUNTIME_CLASSPATH" \
  io.github.ohyusu.longo.examples.ManagedAppServerPublicConsumer
```

The managed host requires Java 21 or later, a current registered release, an
existing Product catalog, an existing workspace and the exact worker `user.home`.
An unsupported JDK or missing deployment input produces a blocking stage. If the App Server exits with an error, the consumer retains up to 8,192 characters of child stderr. It also reports stage diagnostics. Treat these as private because a custom Host can log sensitive details; the example does not automatically redact arbitrary child logs or protocol failure details.

Local integration can use the explicit `INTEGRATION_TEST_ONLY` assembly. Production deployment requires independent LIVE approval.
