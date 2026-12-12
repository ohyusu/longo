# Build the paired CompileFlow dependencies

English | [简体中文](README.zh.md)

The Process bridge, Managed service and Longo Code source launcher use CompileFlow
`2.0.0-SNAPSHOT` artifacts. [upstream.ref](upstream.ref) records the full public
CompileFlow commit for this Longo checkout. The embedded SDK builds independently.

From the Longo repository root, select JDK 21 (set JAVA_HOME and PATH to that JDK, including java and javac). The following commands use a separate checkout and Maven
repository, so another project's local SNAPSHOTs cannot satisfy the build.

```sh
pair_dir=$(mktemp -d /tmp/longo-pair.XXXXXXXX)
ref=$(cat integrations/compileflow/upstream.ref)
export MAVEN_ARGS="-Dmaven.repo.local=$pair_dir/repository"
(
  set -e
  git init -q "$pair_dir/compileflow"
  cd "$pair_dir/compileflow"
  git fetch --depth=1 https://github.com/alibaba/compileflow.git "$ref"
  git checkout -q --detach "$ref"
  ./mvnw -B -ntp -Dmaven.repo.local="$pair_dir/repository" \
    -pl :compileflow-bom,:compileflow-tbbpm,:compileflow-bpmn,:compileflow-durable-runtime,:compileflow-durable-postgresql \
    -am -DskipTests install
)
```

Keep `MAVEN_ARGS` set in the same shell for direct Maven builds of Longo or an independent consumer. For verification scripts that accept `--maven-repository`, explicitly pass `$pair_dir/repository`; scripts that launch Maven with a restricted environment do not inherit MAVEN_ARGS. To compile the Managed service and run its unit tests, use:

```sh
./mvnw -B -ntp -Pcompileflow-durable -pl :longo-service -am test
```

For a runnable application, follow the [Managed example](../../examples/managed-application-standalone/README.md#add-managed-when-recovery-is-required)
or the [Desktop source quickstart](../../product/clients/desktop/README.md#source-quickstart).
Database recovery tests require the PostgreSQL setup in the
[paired conformance workflow](../../.github/workflows/compileflow-upstream.yml).
A maintainer can dispatch that workflow with a candidate SHA before updating
`upstream.ref`. Evaluation, packaging and release checks use the committed pin.
