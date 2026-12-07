#!/usr/bin/env sh

set -eu

project_root=$(CDPATH= cd -- "$(dirname "$0")/.." && pwd)
cd "$project_root"

for command_name in mvn diff cmp python3; do
    if ! command -v "$command_name" >/dev/null 2>&1; then
        echo "Release consumer verification requires: $command_name" >&2
        exit 1
    fi
done

# Select one explicit JDK for Maven, Java and javac. The Maven package launcher
# must not choose a different default JDK from the acceptance processes.
if [ -z "${JAVA_HOME:-}" ] || [ ! -x "$JAVA_HOME/bin/java" ] || [ ! -x "$JAVA_HOME/bin/javac" ]; then
    echo "Release consumer verification requires an explicit JAVA_HOME containing java and javac" >&2
    exit 1
fi
consumer_java_home=$(CDPATH= cd -- "$JAVA_HOME" && pwd -P)
java_command="$consumer_java_home/bin/java"
javac_command="$consumer_java_home/bin/javac"
maven_command=$(command -v mvn)
consumer_env_command=$(command -v env)
case "$maven_command:$consumer_env_command" in
    /*:/*) ;;
    *) echo "Release consumer requires absolute Maven and env executable paths" >&2; exit 1 ;;
esac

if command -v sha1sum >/dev/null 2>&1; then
    sha1_command=sha1sum
elif command -v shasum >/dev/null 2>&1; then
    sha1_command='shasum -a 1'
else
    echo "Release consumer verification requires sha1sum or shasum" >&2
    exit 1
fi

if command -v sha256sum >/dev/null 2>&1; then
    sha256_command=sha256sum
elif command -v shasum >/dev/null 2>&1; then
    sha256_command='shasum -a 256'
else
    echo "Release consumer verification requires sha256sum or shasum" >&2
    exit 1
fi

add_sha1() {
    artifact=$1
    # shellcheck disable=SC2086
    $sha1_command "$artifact" | awk '{ print $1 }' > "$artifact.sha1"
}

sha256_value() {
    artifact=$1
    # shellcheck disable=SC2086
    $sha256_command "$artifact" | awk '{ print $1 }'
}

# Version admission precedes every Maven invocation, including version discovery.
if [ "$#" -ne 1 ]; then
    echo "Usage: verify-release-consumer.sh <explicit-non-SNAPSHOT-version>" >&2
    exit 1
fi
project_version=$1
case "$project_version" in
    ''|*-SNAPSHOT|*[!0-9A-Za-z._-]*)
        echo "Release consumer verification requires a non-SNAPSHOT version: $project_version" >&2
        exit 1
        ;;
esac

release_dir=${RELEASE_STAGING_DIR:-$project_root/target/release-staging}
if [ -d "$release_dir" ]; then
    release_dir=$(CDPATH= cd -- "$release_dir" && pwd)
fi
if [ ! -s "$release_dir/SHA256SUMS" ]; then
    echo "Verified release staging is missing: $release_dir" >&2
    exit 1
fi

evidence_dir=$(mktemp -d /tmp/longo-release-consumer.XXXXXX)
cleanup() {
    cleanup_status=$?
    trap - 0
    # Export only the helper's closed evidence allowlist, including partial failures.
    if python3 "$project_root/scripts/release_artifacts.py" consumer-evidence \
        --root "$project_root" --version "$project_version" \
        --evidence-source "$evidence_dir" --consumer-exit "$cleanup_status"; then
        archive_status=0
    else
        archive_status=$?
        printf 'Release consumer evidence export failed (original exit=%s, export exit=%s)\n' \
            "$cleanup_status" "$archive_status" >&2
        if [ "$cleanup_status" -eq 0 ]; then cleanup_status=$archive_status; fi
    fi
    if [ "$cleanup_status" -ne 0 ] || [ "${RELEASE_CONSUMER_KEEP_EVIDENCE:-0}" = 1 ]; then
        printf 'Release consumer evidence retained: %s\n' "$evidence_dir" >&2
    else
        case "$evidence_dir" in
            /tmp/longo-release-consumer.*) rm -rf "$evidence_dir" || cleanup_status=$? ;;
            *) echo "Refusing to remove unexpected temporary path: $evidence_dir" >&2; cleanup_status=1 ;;
        esac
    fi
    exit "$cleanup_status"
}
trap cleanup 0
trap 'exit 130' INT TERM HUP

# Keep the admitted input list, manifest and verification output after any failure.
release_modules="$evidence_dir/release-modules.txt"
cp scripts/release-modules.txt "$release_modules"
staging_manifest="$evidence_dir/staging-SHA256SUMS"
cp "$release_dir/SHA256SUMS" "$staging_manifest"
if ! LC_ALL=C awk '
    length($1) != 64 || $1 !~ /^[0-9a-f]+$/ || NF != 2 ||
    substr($0, 65, 2) != "  " || $2 !~ /^[0-9A-Za-z][0-9A-Za-z._-]*$/ || seen[$2]++ {
        print "Invalid or duplicate release checksum entry at line " NR > "/dev/stderr"
        bad = 1
    }
    END { if (NR == 0 || bad) exit 1 }
' "$staging_manifest" > "$evidence_dir/staging-manifest-shape.stdout" \
    2> "$evidence_dir/staging-manifest-shape.stderr"; then
    cat "$evidence_dir/staging-manifest-shape.stderr" >&2
    echo "Release staging checksum manifest is malformed" >&2
    printf '1\n' > "$evidence_dir/staging-manifest-shape.exit"
    exit 1
fi
printf '0\n' > "$evidence_dir/staging-manifest-shape.exit"

run_file_consumer_command() {
    file_command_label=$1
    shift
    printf '%s\n' "$@" > "$evidence_dir/$file_command_label.argv"
    date -u '+%Y-%m-%dT%H:%M:%SZ' > "$evidence_dir/$file_command_label.started"
    if "$@" > "$evidence_dir/$file_command_label.stdout" 2> "$evidence_dir/$file_command_label.stderr"; then
        file_command_exit=0
    else
        file_command_exit=$?
    fi
    printf '%s\n' "$file_command_exit" > "$evidence_dir/$file_command_label.exit"
    date -u '+%Y-%m-%dT%H:%M:%SZ' > "$evidence_dir/$file_command_label.finished"
    cat "$evidence_dir/$file_command_label.stdout"
    cat "$evidence_dir/$file_command_label.stderr" >&2
    if [ "$file_command_exit" -ne 0 ]; then
        exit "$file_command_exit"
    fi
}


verify_staging_manifest() {
    (
        cd "$release_dir" || exit 1
        # shellcheck disable=SC2086
        $sha256_command -c "$staging_manifest"
    )
}
run_file_consumer_command staging-manifest-verify verify_staging_manifest
printf '%s  %s\n' "$(sha256_value "$staging_manifest")" "$staging_manifest" \
    > "$evidence_dir/staging-manifest.sha256"
: > "$evidence_dir/staging-consumed.sha256"
copy_verified_staging_artifact() {
    staging_name=$1
    staging_destination=$2
    staging_expected=$(awk -v name="$staging_name" '$2 == name { print $1 }' "$staging_manifest")
    if [ -z "$staging_expected" ] || [ ! -s "$release_dir/$staging_name" ]; then
        echo "Consumed first-party staging artifact lacks manifest coverage: $staging_name" >&2
        exit 1
    fi
    if [ "$(sha256_value "$release_dir/$staging_name")" != "$staging_expected" ]; then
        echo "Staging artifact changed after manifest admission: $staging_name" >&2
        exit 1
    fi
    cp "$release_dir/$staging_name" "$staging_destination"
    if [ "$(sha256_value "$staging_destination")" != "$staging_expected" ]; then
        echo "Copied staging artifact does not match its frozen manifest: $staging_name" >&2
        exit 1
    fi
    printf '%s  %s\n' "$staging_expected" "$staging_name" >> "$evidence_dir/staging-consumed.sha256"
}

# Existing fixture POMs contain local-cache repositories. Route all repositories
# except the explicit staged candidate to Central, including plugin repositories.
# Neither a user settings file nor installation-wide settings may alter this run.
global_settings="$evidence_dir/empty-global-settings.xml"
cp scripts/release-consumer-settings.xml "$global_settings"
consumer_settings="$evidence_dir/consumer-settings.xml"
cat > "$consumer_settings" <<EOF
<settings xmlns="http://maven.apache.org/SETTINGS/1.2.0">
  <mirrors>
    <mirror>
      <id>consumer-central-only</id>
      <mirrorOf>*,!longo-candidate</mirrorOf>
      <url>https://repo.maven.apache.org/maven2</url>
    </mirror>
  </mirrors>
  <profiles>
    <profile>
      <id>consumer-candidate</id>
      <repositories>
        <repository>
          <id>longo-candidate</id>
          <url>file://$evidence_dir/candidate-repository</url>
          <releases><enabled>true</enabled><checksumPolicy>fail</checksumPolicy></releases>
          <snapshots><enabled>false</enabled></snapshots>
        </repository>
      </repositories>
    </profile>
  </profiles>
  <activeProfiles><activeProfile>consumer-candidate</activeProfile></activeProfiles>
</settings>
EOF

candidate_repository="$evidence_dir/candidate-repository"
local_repository="$evidence_dir/local-repository"
coordinate_root="$candidate_repository/io/github/ohyusu/longo"
mkdir -p "$coordinate_root" "$local_repository"

# This consumer owns its startup inputs only; upstream staging/build is separate.
consumer_user_home="$evidence_dir/user-home"
consumer_tmp="$evidence_dir/tmp"
consumer_maven_user_home="$evidence_dir/maven-user-home"
consumer_maven_base="$evidence_dir/maven-startup"
consumer_tool_path="$consumer_java_home/bin:/usr/bin:/bin"
consumer_maven_opts="-Duser.home=$consumer_user_home -Djava.io.tmpdir=$consumer_tmp"
mkdir -p "$consumer_user_home" "$consumer_tmp" "$consumer_maven_user_home" "$consumer_maven_base/.mvn"
{
    printf '%s\n' 'environment-mode=empty-then-allowlist' \
        "PATH=$consumer_tool_path" "JAVA_HOME=$consumer_java_home" 'LC_ALL=C' \
        "TMPDIR=$consumer_tmp" 'MAVEN_SKIP_RC=true' \
        "MAVEN_USER_HOME=$consumer_maven_user_home" "MAVEN_BASEDIR=$consumer_maven_base" \
        "MAVEN_OPTS=$consumer_maven_opts"
    printf '%s\n' 'all-other-inherited-environment=absent' \
        'project-maven-config=run-private-empty-.mvn; caller/repository .mvn is not selected'
} > "$evidence_dir/consumer-launch-environment.txt"
printf '%s\n' "$maven_command" "$java_command" "$javac_command" "$consumer_env_command" \
    > "$evidence_dir/consumer-tool-paths.txt"
for consumer_tool in "$maven_command" "$java_command" "$javac_command" "$consumer_env_command"; do
    printf '%s  %s\n' "$(sha256_value "$consumer_tool")" "$consumer_tool"
done > "$evidence_dir/consumer-tools.sha256"

# All Maven and acceptance JVM commands pass through this one small entry point.
# env -i drops inherited JVM/CLI inputs, including a package wrapper's BASH_ENV.
# MAVEN_SKIP_RC=true disables the Maven launcher's rc loading.
# The explicit empty Maven base overrides launcher discovery for every -f POM.
run_consumer_tool() {
    consumer_label=$1
    consumer_kind=$2
    shift 2
    case "$consumer_kind" in
        maven)
            if [ -L "$consumer_maven_base/.mvn" ] || [ ! -d "$consumer_maven_base/.mvn" ]; then
                echo "Consumer Maven startup directory was replaced" >&2
                exit 1
            fi
            if ! find "$consumer_maven_base/.mvn" -mindepth 1 -print \
                > "$evidence_dir/$consumer_label.maven-config-entries"; then
                echo "Cannot inspect consumer Maven startup configuration" >&2
                exit 1
            fi
            if [ -s "$evidence_dir/$consumer_label.maven-config-entries" ]; then
                echo "Consumer Maven startup configuration must remain empty" >&2
                exit 1
            fi
            set -- "$maven_command" -B -ntp -gs "$global_settings" -s "$consumer_settings" \
                -Dmaven.repo.local="$local_repository" "$@"
            ;;
        java)
            set -- "$java_command" "-Duser.home=$consumer_user_home" "-Djava.io.tmpdir=$consumer_tmp" "$@"
            ;;
        javac)
            set -- "$javac_command" "-J-Duser.home=$consumer_user_home" "-J-Djava.io.tmpdir=$consumer_tmp" "$@"
            ;;
        *) echo "Unknown release consumer tool kind: $consumer_kind" >&2; exit 1 ;;
    esac
    printf '%s\n' "$@" > "$evidence_dir/$consumer_label.tool.argv"
    set -- "PATH=$consumer_tool_path" "JAVA_HOME=$consumer_java_home" 'LC_ALL=C' \
        "TMPDIR=$consumer_tmp" 'MAVEN_SKIP_RC=true' \
        "MAVEN_USER_HOME=$consumer_maven_user_home" "MAVEN_BASEDIR=$consumer_maven_base" \
        "MAVEN_OPTS=$consumer_maven_opts" "$@"
    run_file_consumer_command "$consumer_label" "$consumer_env_command" -i "$@"
}

parent_artifact=longo-parent
parent_directory="$coordinate_root/$parent_artifact/$project_version"
bom_artifact=longo-bom
bom_directory="$coordinate_root/$bom_artifact/$project_version"
python3 scripts/release_artifacts.py inventory --root "$project_root" \
    --version "$project_version" --staging "$release_dir" --output "$evidence_dir/artifact-inventory.json"
python3 - "$evidence_dir/artifact-inventory.json" > "$evidence_dir/repository-payloads.txt" <<'PYINVENTORY'
import json, sys
for row in json.load(open(sys.argv[1], encoding='utf-8')):
    print(row['stagedName'] + '|' + row['repositoryPath'])
PYINVENTORY
while IFS='|' read -r staging_name repository_path; do
    destination_artifact="$candidate_repository/$repository_path"
    mkdir -p "$(dirname "$destination_artifact")"
    copy_verified_staging_artifact "$staging_name" "$destination_artifact"
    add_sha1 "$destination_artifact"
done < "$evidence_dir/repository-payloads.txt"

run_consumer_tool file-java-version java -version
run_consumer_tool file-javac-version javac -version
run_consumer_tool file-maven-version maven -version

dependency_tree="$evidence_dir/dependency-tree.txt"
run_consumer_tool all-modules-resolve maven \
    -f scripts/release-consumer-pom.xml \
    -Pall-modules \
    -Dlongo.version="$project_version" \
    -Drelease.repository.url="file://$candidate_repository" \
    -Drelease.consumer.build.directory="$evidence_dir/build" \
    compile \
    dependency:resolve \
    dependency:tree \
    -Dincludes=io.github.ohyusu.longo \
    -DoutputFile="$dependency_tree" \
    -DoutputType=text

python3 scripts/release_artifacts.py graph --root "$project_root" --version "$project_version" \
    --graph "$dependency_tree" --lane all > "$evidence_dir/all-modules-identities.json"

while IFS='|' read -r module module_name module_path; do
    [ -n "$module" ] || continue
    resolved_directory="$local_repository/io/github/ohyusu/longo/$module/$project_version"
    if [ ! -s "$resolved_directory/$module-$project_version.jar" ] \
        || [ ! -s "$resolved_directory/$module-$project_version.pom" ]; then
        echo "Consumer did not resolve candidate coordinate: $module:$project_version" >&2
        exit 1
    fi
    if ! cmp -s \
        "$coordinate_root/$module/$project_version/$module-$project_version.jar" \
        "$resolved_directory/$module-$project_version.jar" \
        || ! cmp -s \
        "$coordinate_root/$module/$project_version/$module-$project_version.pom" \
        "$resolved_directory/$module-$project_version.pom"; then
        echo "Consumer resolved bytes outside the staged candidate: $module:$project_version" >&2
        exit 1
    fi
done < "$release_modules"

resolved_parent="$local_repository/io/github/ohyusu/longo/$parent_artifact/$project_version/$parent_artifact-$project_version.pom"
if [ ! -s "$resolved_parent" ] \
    || ! cmp -s "$parent_directory/$parent_artifact-$project_version.pom" "$resolved_parent"; then
    echo "Consumer did not resolve the staged candidate parent: $parent_artifact:$project_version" >&2
    exit 1
fi

minimal_dependency_tree="$evidence_dir/minimal-dependency-tree.txt"
minimal_runtime_classpath="$evidence_dir/minimal-runtime-classpath.txt"
run_consumer_tool minimal-resolve maven \
    -f scripts/release-consumer-pom.xml \
    -Dlongo.version="$project_version" \
    -Drelease.repository.url="file://$candidate_repository" \
    -Drelease.consumer.source.directory="$project_root/testing/fixtures/release-consumer/runtime-src" \
    -Drelease.consumer.build.directory="$evidence_dir/minimal-build" \
    compile \
    dependency:tree \
    dependency:build-classpath \
    -Dincludes=io.github.ohyusu.longo \
    -DoutputFile="$minimal_dependency_tree" \
    -DoutputType=text \
    -Dmdep.outputFile="$minimal_runtime_classpath"

if [ ! -s "$minimal_runtime_classpath" ]; then
    echo "Minimal release consumer module path was not generated" >&2
    exit 1
fi
python3 scripts/release_artifacts.py graph --root "$project_root" --version "$project_version" \
    --graph "$minimal_dependency_tree" --lane minimal > "$evidence_dir/minimal-identities.json"
run_consumer_tool minimal-runtime java \
    --add-modules ALL-MODULE-PATH \
    --module-path "$evidence_dir/minimal-build/classes:$(cat "$minimal_runtime_classpath")" \
    --module longo.release.runtime.consumer/org.example.RuntimeConsumer

# Exercise the SDK mapper with only the published adapter on an application's classpath.
openai_fixture="$project_root/testing/fixtures/release-openai-consumer"
openai_classpath="$evidence_dir/openai-runtime-classpath.txt"
run_consumer_tool openai-resolve maven -f "$openai_fixture/pom.xml" \
    -DcandidateVersion="$project_version" \
    org.apache.maven.plugins:maven-dependency-plugin:3.9.0:build-classpath \
    -DincludeScope=runtime -Dmdep.outputFile="$openai_classpath"
run_consumer_tool openai-runtime java -cp "$(cat "$openai_classpath")" "$openai_fixture/OpenAiConsumer.java"

# Resolve the unchanged File-only consumer and a BOM-managed variant separately.
# Neither POM names codec/API/Harness directly or consults a shared local repository.
file_fixture="$project_root/testing/fixtures/release-file-consumer"
for file_input in pom.xml pom-bom.xml jpms/module-info.java src/main/java/example/fileconsumer/FileConsumer.java; do
    if [ ! -s "$file_fixture/$file_input" ]; then
        echo "File-only release consumer input is missing: $file_input" >&2
        exit 1
    fi
done

for file_lane in direct bom; do
    file_project="$evidence_dir/file-consumer-$file_lane"
    mkdir -p "$file_project"
    cp -R "$file_fixture/src" "$file_fixture/jpms" "$file_project/"
    case "$file_lane" in
        direct) cp "$file_fixture/pom.xml" "$file_project/pom.xml" ;;
        bom) cp "$file_fixture/pom-bom.xml" "$file_project/pom.xml" ;;
    esac
    run_consumer_tool "file-$file_lane-resolve" maven \
        -f "$file_project/pom.xml" \
        -DcandidateVersion="$project_version" \
        compile dependency:tree dependency:build-classpath \
        -DincludeScope=runtime \
        -DoutputFile="$file_project/dependency-tree.txt" -DoutputType=text \
        -Dmdep.outputFile="$file_project/runtime-classpath.txt"
    if [ ! -s "$file_project/runtime-classpath.txt" ]; then
        echo "File-only $file_lane runtime classpath was not generated" >&2
        exit 1
    fi
    tr ':' '\n' < "$file_project/runtime-classpath.txt" > "$file_project/runtime-jars.txt"
    : > "$file_project/runtime-jars.sha256"
    : > "$file_project/candidate-poms.sha256"
    while IFS= read -r file_jar || [ -n "$file_jar" ]; do
        case "$file_jar" in
            "$local_repository"/*.jar) ;;
            *) echo "File-only consumer resolved outside its private repository: $file_jar" >&2; exit 1 ;;
        esac
        file_jar_sha=$(sha256_value "$file_jar")
        case "$file_jar_sha" in
            ''|*[!0-9a-f]*) echo "Invalid runtime JAR digest: $file_jar" >&2; exit 1 ;;
        esac
        if [ "${#file_jar_sha}" -ne 64 ]; then
            echo "Missing runtime JAR digest: $file_jar" >&2
            exit 1
        fi
        printf '%s  %s\n' "$file_jar_sha" "$file_jar" >> "$file_project/runtime-jars.sha256"
        case "$file_jar" in
            "$local_repository/io/github/ohyusu/longo/"*)
                file_coordinate=${file_jar#"$local_repository/"}
                file_pom=${file_jar%.jar}.pom
                if ! cmp -s "$candidate_repository/$file_coordinate" "$file_jar" \
                    || ! cmp -s "$candidate_repository/${file_coordinate%.jar}.pom" "$file_pom"; then
                    echo "File-only consumer resolved non-candidate bytes: $file_coordinate" >&2
                    exit 1
                fi
                printf '%s  %s\n' "$(sha256_value "$file_pom")" "$file_pom" >> "$file_project/candidate-poms.sha256"
                ;;
        esac
    done < "$file_project/runtime-jars.txt"
    LC_ALL=C sort "$file_project/runtime-jars.sha256" > "$file_project/runtime-jars.sorted.sha256"
    if ! grep -F -x -q "$local_repository/io/github/ohyusu/longo/longo-session-codec/$project_version/longo-session-codec-$project_version.jar" \
        "$file_project/runtime-jars.txt"; then
        echo "File-only consumer did not resolve the candidate codec transitively" >&2
        exit 1
    fi
done
if ! cmp -s "$bom_directory/$bom_artifact-$project_version.pom" \
    "$local_repository/io/github/ohyusu/longo/$bom_artifact/$project_version/$bom_artifact-$project_version.pom"; then
    echo "BOM-managed File consumer did not resolve the staged candidate BOM" >&2
    exit 1
fi
# Preserve the sorted inventory for audit, but never use set equality as
# evidence of ordered runtime graph equality.
file_graph_equal=1
for file_graph_part in dependency-tree.txt runtime-jars.txt runtime-jars.sha256 runtime-jars.sorted.sha256; do
    if diff -u "$evidence_dir/file-consumer-direct/$file_graph_part" \
        "$evidence_dir/file-consumer-bom/$file_graph_part" \
        > "$evidence_dir/file-graph-$file_graph_part.diff" 2>&1; then
        printf '0\n' > "$evidence_dir/file-graph-$file_graph_part.exit"
    else
        file_graph_diff_exit=$?
        printf '%s\n' "$file_graph_diff_exit" > "$evidence_dir/file-graph-$file_graph_part.exit"
        file_graph_equal=0
        cat "$evidence_dir/file-graph-$file_graph_part.diff" >&2
    fi
done
printf '%s  %s\n' "$(sha256_value "$bom_directory/$bom_artifact-$project_version.pom")" \
    "$bom_directory/$bom_artifact-$project_version.pom" > "$evidence_dir/file-consumer-bom/bom.sha256"

run_file_acceptance_lane() {
    file_acceptance_lane=$1
    file_project="$evidence_dir/file-consumer-$file_acceptance_lane"
    file_classpath=$(cat "$file_project/runtime-classpath.txt")
    run_consumer_tool "file-$file_acceptance_lane-classpath-write" java \
        -cp "$file_project/target/classes:$file_classpath" \
        example.fileconsumer.FileConsumer write "$evidence_dir/file-$file_acceptance_lane-classpath-journal"
    run_consumer_tool "file-$file_acceptance_lane-classpath-verify" java \
        -cp "$file_project/target/classes:$file_classpath" \
        example.fileconsumer.FileConsumer verify "$evidence_dir/file-$file_acceptance_lane-classpath-journal"
    mkdir -p "$file_project/target/module-classes" || exit 1
    run_consumer_tool "file-$file_acceptance_lane-jpms-compile" javac --release 17 -encoding UTF-8 \
        --module-path "$file_classpath" -d "$file_project/target/module-classes" \
        "$file_project/jpms/module-info.java" \
        "$file_project/src/main/java/example/fileconsumer/FileConsumer.java"
    run_consumer_tool "file-$file_acceptance_lane-jpms-write" java --add-modules ALL-MODULE-PATH \
        --module-path "$file_project/target/module-classes:$file_classpath" \
        --module cfa.file.consumer/example.fileconsumer.FileConsumer write "$evidence_dir/file-$file_acceptance_lane-jpms-journal"
    run_consumer_tool "file-$file_acceptance_lane-jpms-verify" java --add-modules ALL-MODULE-PATH \
        --module-path "$file_project/target/module-classes:$file_classpath" \
        --module cfa.file.consumer/example.fileconsumer.FileConsumer verify "$evidence_dir/file-$file_acceptance_lane-jpms-journal"
    for file_mode in write verify; do
        case "$file_mode" in
            write) file_expected='FILE_CONSUMER_WRITE_OK version=2' ;;
            verify) file_expected='FILE_CONSUMER_VERIFY_OK version=2' ;;
        esac
        for file_path_mode in classpath jpms; do
            if ! grep -F -x -q "$file_expected" "$evidence_dir/file-$file_acceptance_lane-$file_path_mode-$file_mode.stdout"; then
                echo "File-only $file_acceptance_lane/$file_path_mode/$file_mode did not emit its success receipt" >&2
                exit 1
            fi
        done
    done
}

if [ "$file_graph_equal" -eq 1 ]; then
    # Only identical ordered paths/bytes, dependency graph and unchanged source
    # may share acceptance. BOM resolution/compilation still ran independently.
    run_file_acceptance_lane direct
    printf '%s\n' 'File consumer verified: direct-dependencies=1 bom-managed-version=1 ordered-runtime-equivalent=1 accepted-lanes=direct,bom shared-runtime-evidence=1 classpath-jvms=2 jpms-jvms=2' \
        > "$evidence_dir/file-consumer-summary.txt"
else
    echo "File direct/BOM resolved graphs differ; running each lane independently and retaining both outcomes" >&2
    for file_acceptance in direct bom; do
        # The subshell contains a failed command; the other lane still runs.
        if (trap - 0; run_file_acceptance_lane "$file_acceptance"); then
            file_acceptance_exit=0
        else
            file_acceptance_exit=$?
        fi
        printf '%s\n' "$file_acceptance_exit" > "$evidence_dir/file-$file_acceptance-acceptance.exit"
    done
    printf 'File consumer graph mismatch: shared-runtime-evidence=0 direct-exit=%s bom-exit=%s independent-lanes-run=2 qualification=requires-review\n' \
        "$(cat "$evidence_dir/file-direct-acceptance.exit")" "$(cat "$evidence_dir/file-bom-acceptance.exit")" \
        > "$evidence_dir/file-consumer-summary.txt"
    cat "$evidence_dir/file-consumer-summary.txt" >&2
    # Independent passes do not silently turn an unexpected graph difference
    # into an equivalence claim. Root must adjudicate the retained difference.
    exit 1
fi
cat "$evidence_dir/file-consumer-summary.txt"

# Independent BOM-only consumers must resolve their own exact closure and execute
# against staged bytes, not classes or dependencies inherited from the reactor.
run_bom_consumer() {
    bom_lane=$1
    case "$bom_lane" in
        protocol-bom)
            bom_fixture=release-protocol-consumer
            bom_main=example.protocolconsumer.ProtocolConsumer
            bom_module=longo.release.protocol.consumer
            bom_source=src/main/java/example/protocolconsumer/ProtocolConsumer.java
            bom_receipt=PROTOCOL_BOM_CONSUMER_OK
            ;;
        http-bom)
            bom_fixture=release-http-consumer
            bom_main=example.httpconsumer.HttpConsumer
            bom_module=longo.release.http.consumer
            bom_source=src/main/java/example/httpconsumer/HttpConsumer.java
            bom_receipt=HTTP_BOM_CONSUMER_OK
            ;;
        *) echo "Unknown independent BOM lane: $bom_lane" >&2; exit 1 ;;
    esac
    bom_project="$evidence_dir/$bom_lane-consumer"
    bom_previous_repository=$local_repository
    local_repository="$evidence_dir/$bom_lane-local-repository"
    mkdir "$bom_project" "$local_repository"
    cp "$project_root/testing/fixtures/$bom_fixture/pom.xml" "$bom_project/"
    cp -R "$project_root/testing/fixtures/$bom_fixture/src" \
        "$project_root/testing/fixtures/$bom_fixture/jpms" "$bom_project/"
    run_consumer_tool "$bom_lane-resolve" maven -f "$bom_project/pom.xml" \
        -DcandidateVersion="$project_version" compile dependency:tree dependency:build-classpath \
        -DincludeScope=runtime -DoutputFile="$bom_project/dependency-tree.txt" -DoutputType=text \
        -Dmdep.outputFile="$bom_project/runtime-classpath.txt"
    python3 scripts/release_artifacts.py graph --root "$project_root" --version "$project_version" \
        --graph "$bom_project/dependency-tree.txt" --lane "$bom_lane" > "$bom_project/identities.json"
    python3 scripts/release_artifacts.py resolved --root "$project_root" --version "$project_version" \
        --classpath "$bom_project/runtime-classpath.txt" --local-repository "$local_repository" \
        --repository "$candidate_repository" --lane "$bom_lane" --output "$bom_project/resolved-bytes.json"
    # A private local repository also makes POM provenance independently observable.
    for assembly_artifact in "$parent_artifact" "$bom_artifact"; do
        assembly_path="io/github/ohyusu/longo/$assembly_artifact/$project_version/$assembly_artifact-$project_version.pom"
        if ! cmp -s "$candidate_repository/$assembly_path" "$local_repository/$assembly_path"; then
            echo "$bom_lane did not resolve the staged $assembly_artifact POM" >&2
            exit 1
        fi
        printf '%s  %s\n' "$(sha256_value "$local_repository/$assembly_path")" "$assembly_path"
    done > "$bom_project/assembly-poms.sha256"

    bom_classpath=$(cat "$bom_project/runtime-classpath.txt")
    run_consumer_tool "$bom_lane-classpath" java -cp "$bom_project/target/classes:$bom_classpath" "$bom_main"
    mkdir "$bom_project/target/module-classes"
    run_consumer_tool "$bom_lane-jpms-compile" javac --release 17 -encoding UTF-8 \
        --module-path "$bom_classpath" -d "$bom_project/target/module-classes" \
        "$bom_project/jpms/module-info.java" "$bom_project/$bom_source"
    run_consumer_tool "$bom_lane-jpms" java --add-modules ALL-MODULE-PATH \
        --module-path "$bom_project/target/module-classes:$bom_classpath" --module "$bom_module/$bom_main"
    for bom_mode in classpath jpms; do
        if ! grep -F -x -q "$bom_receipt" "$evidence_dir/$bom_lane-$bom_mode.stdout"; then
            echo "$bom_lane $bom_mode did not emit its success receipt" >&2
            exit 1
        fi
    done
    local_repository=$bom_previous_repository
}

run_bom_consumer protocol-bom
run_bom_consumer http-bom

external_alpha_build="$evidence_dir/external-alpha-build"
external_beta_build="$evidence_dir/external-beta-build"
for external_project in external-extension-alpha external-extension-beta; do
    case "$external_project" in
        external-extension-alpha) external_build=$external_alpha_build ;;
        external-extension-beta) external_build=$external_beta_build ;;
    esac
    run_consumer_tool "$external_project-install" maven \
        -f "testing/fixtures/extensions/$external_project/pom.xml" \
        -Dlongo.version="$project_version" \
        -Drelease.repository.url="file://$candidate_repository" \
        -Dexternal.build.directory="$external_build" \
        install
done

external_coordinate_root="$local_repository/org/example/longo/extension"
alpha_jar="$external_coordinate_root/external-extension-alpha/1.0.0/external-extension-alpha-1.0.0.jar"
beta_jar="$external_coordinate_root/external-extension-beta/1.0.0/external-extension-beta-1.0.0.jar"
if [ ! -s "$alpha_jar" ] || [ ! -s "$beta_jar" ]; then
    echo "Independent external Extension artifacts were not installed" >&2
    exit 1
fi
alpha_digest=$(sha256_value "$alpha_jar")
beta_digest=$(sha256_value "$beta_jar")

external_consumer_build="$evidence_dir/external-consumer-build"
external_runtime_classpath="$evidence_dir/external-runtime-classpath.txt"
run_consumer_tool external-consumer-resolve maven \
    -f testing/fixtures/extensions/external-extension-consumer/pom.xml \
    -Dlongo.version="$project_version" \
    -Drelease.repository.url="file://$candidate_repository" \
    -Dexternal.build.directory="$external_consumer_build" \
    compile \
    dependency:build-classpath \
    -Dmdep.outputFile="$external_runtime_classpath"
if [ ! -s "$external_runtime_classpath" ]; then
    echo "External Extension consumer classpath was not generated" >&2
    exit 1
fi
run_consumer_tool external-consumer-runtime java \
    -cp "$external_consumer_build/classes:$(cat "$external_runtime_classpath")" \
    org.example.longo.extension.consumer.ExternalExtensionConsumer \
    "$alpha_digest" \
    "$beta_digest"

# Internal tests are resolved in their own repository and only on a test classpath.
tests_project="$evidence_dir/harness-tests-consumer"
cp -R testing/fixtures/release-harness-tests-consumer "$tests_project"
main_local_repository=$local_repository
local_repository="$evidence_dir/harness-tests-local-repository"
mkdir -p "$local_repository"
run_consumer_tool harness-tests-compile maven -f "$tests_project/pom.xml" \
    -Dlongo.version="$project_version" \
    -Drelease.repository.url="file://$candidate_repository" test-compile \
    org.apache.maven.plugins:maven-dependency-plugin:3.9.0:tree \
    org.apache.maven.plugins:maven-dependency-plugin:3.9.0:build-classpath \
    -DincludeScope=test -DoutputType=text -DoutputFile="$tests_project/dependency-tree.txt" \
    -Dmdep.outputFile="$tests_project/test-classpath.txt"
python3 scripts/release_artifacts.py graph --root "$project_root" --version "$project_version" \
    --graph "$tests_project/dependency-tree.txt" --lane tests > "$tests_project/identities.json"
python3 scripts/release_artifacts.py resolved --root "$project_root" --version "$project_version" \
    --classpath "$tests_project/test-classpath.txt" --local-repository "$local_repository" \
    --repository "$candidate_repository" --output "$tests_project/resolved-bytes.json"
tests_jar="$candidate_repository/io/github/ohyusu/longo/longo-harness/$project_version/longo-harness-$project_version-tests.jar"
main_harness_jar="$candidate_repository/io/github/ohyusu/longo/longo-harness/$project_version/longo-harness-$project_version.jar"
run_consumer_tool harness-tests-load java -cp "$tests_project/target/test-classes:$(cat "$tests_project/test-classpath.txt")" \
    example.harnesstests.HarnessTestsLink "$(sha256_value "$tests_jar")" "$(sha256_value "$main_harness_jar")"
local_repository=$main_local_repository

published_count=$(wc -l < "$release_modules" | tr -d ' ')
printf 'Release consumer verified: version=%s parent=1 libraries=%s isolated-local-repository=1 minimal-direct-libraries=2 minimal-first-party-closure=3 owned-tool-loop=1 external-extension-artifacts=2 openai-sdk-runtime=1 file-only-direct-and-bom=1 file-classpath-and-jpms=1 protocol-bom=1 http-bom=1 independent-bom-classpath-and-jpms=1\n' \
    "$project_version" "$published_count"
