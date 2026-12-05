package io.github.ohyusu.longo.producthost;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import io.github.ohyusu.longo.appserver.task.CodeTask;
import io.github.ohyusu.longo.appserver.task.CodeTaskRequest;
import io.github.ohyusu.longo.governance.approval.ApprovalDecision;
import io.github.ohyusu.longo.producthost.configuration.ProductHostConfiguration;
import io.github.ohyusu.longo.testkit.ScriptedModel;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.PosixFilePermission;
import java.time.Instant;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class LongoCodeProductHostExecutionAdmissionTest {
    @TempDir
    Path workspace;
    @TempDir
    Path runtimeRoot;

    @Test
    void failedContainerProbeCannotReleaseWorkspaceForAnUnrelatedTask() throws Exception {
        Path runtime = runtimeWithUnsettledFirstProbe();
        ProductHostConfiguration configuration = ProductHostConfiguration.fromEnvironment(
                Map.of("LONGO_PROVIDER", "openai", "LONGO_MODEL", "fixture-model",
                        "OPENAI_API_KEY", "fixture-secret", "LONGO_WORKSPACE", workspace.toString(),
                        "LONGO_COMMAND_CONTAINER_RUNTIME", runtime.toString(),
                        "LONGO_COMMAND_CONTAINER_IMAGE", "registry.example/fixture@sha256:" + "a".repeat(64),
                        "LONGO_COMMAND_CONTAINER_PLATFORM", "linux/amd64",
                        "LONGO_COMMAND_CONTAINER_WORKSPACE_PATH", "/testbed",
                        "LONGO_SESSION_DIRECTORY", runtimeRoot.resolve("sessions").toString()),
                workspace);
        assertThat(configuration.artifactDirectory()).isEmpty();
        ScriptedModel model = new ScriptedModel("unsettled-probe");
        CodeTaskRequest request = CodeTaskRequest.normal(approval -> CompletableFuture.completedFuture(
                new ApprovalDecision(ApprovalDecision.Outcome.REJECTED, "test", "No model effects", Instant.now())));

        assertThatThrownBy(() -> new LongoCodeProductHost(configuration, model).open(request))
            .isInstanceOf(UncheckedIOException.class)
            .satisfies(failure -> {
                assertThat(failure.getCause()).isInstanceOf(IOException.class)
                    .hasMessage("OCI runtime control command timed out");
                assertThat(failure.getCause().getStackTrace())
                    .extracting(StackTraceElement::getMethodName)
                    .contains("proveWorkspaceBinding");
            });
        String firstId = "0".repeat(63) + "1";
        assertThat(runtime.resolveSibling("docker." + firstId + ".started")).exists();
        assertThat(runtime.resolveSibling("docker." + firstId + ".removed")).doesNotExist();
        assertThat(model.requests()).isEmpty();

        AtomicReference<CodeTask> admitted = new AtomicReference<>();
        try {
            assertThatThrownBy(() -> admitted.set(
                    new LongoCodeProductHost(configuration, model).open(request)))
                .isInstanceOf(Exception.class);
            assertThat(Files.readString(runtime.resolveSibling("docker.count")).trim()).isEqualTo("1");
            assertThat(runtime.resolveSibling("docker." + firstId + ".removed")).doesNotExist();
            assertThat(model.requests()).isEmpty();
        } finally {
            if (admitted.get() != null) {
                admitted.get().close();
            }
        }
    }

    private Path runtimeWithUnsettledFirstProbe() throws IOException {
        Path runtime = runtimeRoot.resolve("docker");
        Files.writeString(runtime,
                """
                #!/bin/sh
                set -eu
                if [ "$1" = "context" ]; then
                    printf 'unix:///var/run/fake-docker.sock\\n'
                    exit 0
                fi
                case "$1" in --host=*) shift ;; esac
                action=$1
                shift
                first_id=$(printf '%064d' 1)
                case "$action" in
                    start)
                        id=$3
                        proof="$0.$id.proof"
                        input=$(sed -n '1p' "$proof")
                        output=$(sed -n '2p' "$proof")
                        expected=$(sed -n '3p' "$proof")
                        produced=$(sed -n '4p' "$proof")
                        [ "$(cat "$input")" = "$expected" ]
                        printf '%s' "$produced" > "$output"
                        touch "$0.$id.started"
                        exit 0
                        ;;
                    kill|wait|rm)
                        if [ "$action" = "kill" ]; then id=$2; else id=$1; fi
                        [ "$id" != "$first_id" ] || exit 42
                        if [ "$action" = "wait" ]; then printf '0\\n'; fi
                        if [ "$action" = "rm" ]; then touch "$0.$id.removed"; fi
                        exit 0
                        ;;
                    ps)
                        id=
                        for arg in "$@"; do
                            case "$arg" in --filter=id=*) id=${arg#--filter=id=} ;; esac
                        done
                        if [ -f "$0.$id.created" ] && [ ! -f "$0.$id.removed" ]; then printf '%s\\n' "$id"; fi
                        exit 0
                        ;;
                    inspect)
                        target=
                        for arg in "$@"; do target=$arg; done
                        if [ -f "$0.name-$target" ]; then target=$(cat "$0.name-$target"); fi
                        [ -f "$0.$target.created" ] && [ ! -f "$0.$target.removed" ]
                        printf '%s\\n' "$target"
                        exit 0
                        ;;
                esac
                [ "$action" = "create" ]
                count=0
                if [ -f "$0.count" ]; then count=$(cat "$0.count"); fi
                count=$((count + 1))
                printf '%s\\n' "$count" > "$0.count"
                id=$(printf '%064d' "$count")
                name=
                cid_file=
                host_workspace=
                while [ "$#" -gt 0 ]; do
                    case "$1" in
                        --name=*) name=${1#--name=} ;;
                        --cidfile=*) cid_file=${1#--cidfile=} ;;
                        --mount)
                            shift
                            case "$1" in
                                *target=/testbed,*)
                                    host_workspace=${1#*source=}
                                    host_workspace=${host_workspace%%,target=*}
                                    ;;
                            esac
                            ;;
                        --*) ;;
                        *) shift; break ;;
                    esac
                    shift
                done
                [ -n "$cid_file" ] && [ -n "$host_workspace" ] && [ "$#" -ge 7 ]
                host_input="$host_workspace${4#/testbed}"
                host_output="$host_workspace${5#/testbed}"
                printf '%s\\n' "$host_input" "$host_output" "$6" "$7" > "$0.$id.proof"
                touch "$0.$id.created"
                printf '%s\\n' "$id" > "$0.name-$name"
                printf '%s\\n' "$id" > "$cid_file"
                printf '%s\\n' "$id"
                """);
        Files.setPosixFilePermissions(runtime,
                Set.of(PosixFilePermission.OWNER_READ, PosixFilePermission.OWNER_WRITE,
                        PosixFilePermission.OWNER_EXECUTE));
        return runtime;
    }
}
