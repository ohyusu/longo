package io.github.ohyusu.longo.producthost;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import io.github.ohyusu.longo.api.identity.RunId;
import io.github.ohyusu.longo.appserver.protocol.AppProtocol;
import io.github.ohyusu.longo.appserver.session.CodeSessionRunEvidence;
import io.github.ohyusu.longo.appserver.store.GitDeliveryService;
import io.github.ohyusu.longo.code.evidence.CodeWorkspaceDiffEntry;
import io.github.ohyusu.longo.code.execution.GitProcessBoundary;
import io.github.ohyusu.longo.harness.session.SessionId;
import io.github.ohyusu.longo.producthost.evidence.ProductRunEvidenceStore;
import io.github.ohyusu.longo.producthost.session.ProductSessionStore;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.ArrayList;
import java.util.HexFormat;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.TimeUnit;
import io.github.ohyusu.longo.appserver.task.CodeCollaborationMode;
import io.github.ohyusu.longo.appserver.task.CodeApprovalPolicy;
import io.github.ohyusu.longo.appserver.task.CodeQuestionProvider;
import io.github.ohyusu.longo.appserver.task.CodeRunIntent;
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
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class LongoCodeProductHostExecutionRecoveryTest {
    @TempDir
    Path workspace;
    @TempDir
    Path runtimeRoot;

    @Test
    void planCannotIgnoreOrSkipCleanupOfAnExistingContainerExecution() throws Exception {
        Path runtime = runtimeWithRecoverableFirstProbe();
        ScriptedModel model = new ScriptedModel("plan-registered-domain");
        failInitialProbe(configuration(runtime, workspace, true), model);
        ProductHostConfiguration local = configuration(runtime, workspace, false);
        CodeTaskRequest plan = new CodeTaskRequest(approval -> CompletableFuture.completedFuture(
                new ApprovalDecision(ApprovalDecision.Outcome.REJECTED, "test", "No model effects", Instant.now())),
                CodeQuestionProvider.unavailable(), Optional.empty(), CodeRunIntent.NORMAL,
                CodeApprovalPolicy.REQUEST_APPROVAL,
                CodeCollaborationMode.PLAN);
        assertThatThrownBy(() -> new LongoCodeProductHost(local, model).open(plan))
            .isInstanceOf(IllegalStateException.class)
            .hasMessageContaining("Prior OCI workspace execution could not be reconciled");
        assertThat(runtime.resolveSibling("docker." + firstId() + ".removed")).doesNotExist();
        assertThat(model.requests()).isEmpty();

        Files.createFile(runtime.resolveSibling("docker.allow-cleanup"));
        try (CodeTask task = new LongoCodeProductHost(local, model).open(plan)) {
            assertThat(runtime.resolveSibling("docker." + firstId() + ".removed")).exists();
            assertThat(Files.readString(runtime.resolveSibling("docker.count")).trim()).isEqualTo("1");
            assertThat(model.requests()).isEmpty();
            task.closeAsync().toCompletableFuture().join();
        }
    }

    @Test
    void unresolvedContainerExecutionBlocksLocalAndOverlappingWorkspaceAdmission() throws Exception {
        Path executionWorkspace = Files.createDirectory(workspace.resolve("scope"));
        Path nested = Files.createDirectory(executionWorkspace.resolve("nested"));
        Path runtime = runtimeWithRecoverableFirstProbe();
        ScriptedModel model = new ScriptedModel("blocked-local");
        failInitialProbe(configuration(runtime, executionWorkspace, true), model);
        ProductHostConfiguration local = configuration(runtime, executionWorkspace, false);
        assertThat(local.commandContainer()).isEmpty();

        assertAdmissionBlocked(local, model, "Prior OCI workspace execution could not be reconciled");
        assertAdmissionBlocked(configuration(runtime, workspace, false), model,
                "Another Longo task is active in this workspace");
        assertAdmissionBlocked(configuration(runtime, nested, false), model,
                "Another Longo task is active in this workspace");

        assertThat(Files.readString(runtime.resolveSibling("docker.count")).trim()).isEqualTo("1");
        assertThat(runtime.resolveSibling("docker." + firstId() + ".removed")).doesNotExist();
        assertThat(model.requests()).isEmpty();
    }

    @Test
    void reconcilesRegisteredDomainBeforeOpeningLocalTaskWithoutStartingAnotherContainer() throws Exception {
        Path runtime = runtimeWithRecoverableFirstProbe();
        ScriptedModel model = new ScriptedModel("recovered-local");
        failInitialProbe(configuration(runtime, workspace, true), model);
        Files.createFile(runtime.resolveSibling("docker.allow-cleanup"));

        try (CodeTask task = new LongoCodeProductHost(
                configuration(runtime, workspace, false), model).open(request())) {
            assertThat(runtime.resolveSibling("docker." + firstId() + ".removed")).exists();
            assertThat(Files.readString(runtime.resolveSibling("docker.count")).trim()).isEqualTo("1");
            try (var files = Files.list(runtimeRoot)) {
                assertThat(files.filter(path -> path.getFileName().toString().endsWith(".started")).count())
                    .isEqualTo(1);
            }
            try (var files = Files.list(workspace)) {
                assertThat(files.map(path -> path.getFileName().toString()).toList())
                    .noneMatch(name -> name.startsWith(".longo-bind-proof-"));
            }
            assertThat(model.requests()).isEmpty();
            task.closeAsync().toCompletableFuture().join();
        }
        try (CodeTask next = new LongoCodeProductHost(
                configuration(runtime, workspace, false), model).open(request())) {
            assertThat(Files.readString(runtime.resolveSibling("docker.count")).trim()).isEqualTo("1");
            next.closeAsync().toCompletableFuture().join();
        }
    }

    @Test
    void knownUndispatchedContainerSetupFailureDoesNotLeaveWorkspaceOccupied() throws Exception {
        Path absentRuntime = runtimeRoot.resolve("docker");
        ScriptedModel model = new ScriptedModel("not-dispatched");
        assertThatThrownBy(() -> new LongoCodeProductHost(
                configuration(absentRuntime, workspace, true), model).open(request()))
            .isInstanceOf(UncheckedIOException.class);
        assertThat(runtimeRoot.resolve("docker.count")).doesNotExist();

        try (CodeTask task = new LongoCodeProductHost(
                configuration(absentRuntime, workspace, false), model).open(request())) {
            assertThat(model.requests()).isEmpty();
            task.closeAsync().toCompletableFuture().join();
        }
    }


    @Test
    void unresolvedContainerExecutionBlocksPublicGitCommitUntilTheSameOwnerRecovers() throws Exception {
        git(workspace, "init", "-b", "main");
        git(workspace, "config", "user.name", "Longo Test");
        git(workspace, "config", "user.email", "longo@example.invalid");
        git(workspace, "config", "commit.gpgSign", "false");
        Files.writeString(workspace.resolve(".gitignore"), ".longo-bind-proof-*\n");
        String before = "class OrderService { int retries = 2; }\n";
        String after = "class OrderService { int retries = 3; }\n";
        Files.writeString(workspace.resolve("OrderService.java"), before);
        git(workspace, "add", ".");
        git(workspace, "commit", "-m", "baseline");
        String initialHead = git(workspace, "rev-parse", "HEAD").strip();
        Files.writeString(workspace.resolve("OrderService.java"), after);

        Path runtime = runtimeWithRecoverableFirstProbe();
        ProductHostConfiguration local = configuration(runtime, workspace, false);
        SessionId session = SessionId.of("session-oci-git");
        RunId run = RunId.of("run-oci-git");
        new ProductSessionStore(local.sessionDirectory(), workspace, local.modelProfile()).prepare(session);
        Map<String, Object> verification = Map.of("required", true, "relation", "CURRENT", "kind", "TEST",
                "commandDigest", "a".repeat(64), "workspaceDigest", "b".repeat(64), "currentWorkspaceDigest",
                "b".repeat(64), "scopeComplete", true, "evidenceComplete", true, "admitted", true);
        Map<String, Object> data = Map.ofEntries(Map.entry("status", "COMPLETED"),
                Map.entry("reasonCode", "code.completed"), Map.entry("runtimeTermination", "COMPLETED"),
                Map.entry("changeCount", 1), Map.entry("changeEvidenceTruncated", false),
                Map.entry("verification", verification), Map.entry("artifacts", List.of()),
                Map.entry("approvalReceipts", List.of()));
        new ProductRunEvidenceStore(local.sessionDirectory(), workspace).write(
                new CodeSessionRunEvidence(session, 2, run, Instant.now(),
                        CodeSessionRunEvidence.TerminalType.COMPLETED, data,
                        List.of(new CodeWorkspaceDiffEntry("OrderService.java", sha256(before), sha256(after),
                                -1, -1, "", "", 0, false, CodeWorkspaceDiffEntry.DIFF_UNAVAILABLE,
                                "No retained patch artifact in this fixture"))));
        ScriptedModel model = new ScriptedModel("blocked-git");
        GitDeliveryService delivery = new LongoCodeProductHost(local, model).gitDeliveryService().orElseThrow();
        AppProtocol.GitDeliveryPreviewParams previewParams =
                new AppProtocol.GitDeliveryPreviewParams(session.value(), run.value());
        AppProtocol.GitDeliveryPreviewResult preview = delivery.preview(previewParams);
        assertThat(preview.outcome()).isEqualTo(AppProtocol.GitDeliveryPreviewOutcome.READY);
        AppProtocol.GitDeliveryCommitParams commit = new AppProtocol.GitDeliveryCommitParams(UUID.randomUUID().toString(),
                session.value(), run.value(), preview.headOid(), preview.treeOid(), preview.previewDigest(),
                "Apply exact reviewed change");

        failInitialProbe(configuration(runtime, workspace, true), model);
        assertThat(delivery.preview(previewParams).outcome()).isEqualTo(AppProtocol.GitDeliveryPreviewOutcome.READY);
        assertThatThrownBy(() -> delivery.commit(commit))
            .isInstanceOf(IllegalStateException.class)
            .hasMessageContaining("Prior OCI workspace execution could not be reconciled");
        assertThat(git(workspace, "rev-parse", "HEAD").strip()).isEqualTo(initialHead);
        assertThat(runtime.resolveSibling("docker." + firstId() + ".removed")).doesNotExist();

        Files.createFile(runtime.resolveSibling("docker.allow-cleanup"));
        AppProtocol.GitDeliveryCommitResult committed = delivery.commit(commit);
        assertThat(committed.outcome()).isEqualTo(AppProtocol.GitDeliveryCommitOutcome.COMMITTED);
        assertThat(git(workspace, "rev-parse", "HEAD").strip()).isEqualTo(committed.receipt().get(0).commitOid());
        assertThat(runtime.resolveSibling("docker." + firstId() + ".removed")).exists();
        assertThat(Files.readString(runtime.resolveSibling("docker.count")).trim()).isEqualTo("1");
        assertThat(model.requests()).isEmpty();
    }

    private static String sha256(String value) throws Exception {
        return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256")
            .digest(value.getBytes(StandardCharsets.UTF_8)));
    }

    private static String git(Path directory, String... arguments) throws Exception {
        List<String> command = new ArrayList<>(List.of("git", "-C", directory.toString()));
        command.addAll(List.of(arguments));
        ProcessBuilder builder = new ProcessBuilder(command).redirectErrorStream(true);
        GitProcessBoundary.isolate(builder);
        Process process = builder.start();
        String output = new String(process.getInputStream().readAllBytes(), StandardCharsets.UTF_8);
        assertThat(process.waitFor(20, TimeUnit.SECONDS)).isTrue();
        assertThat(process.exitValue()).as(output).isZero();
        return output;
    }

    private void failInitialProbe(ProductHostConfiguration configuration, ScriptedModel model) {
        assertThatThrownBy(() -> new LongoCodeProductHost(configuration, model).open(request()))
            .isInstanceOf(UncheckedIOException.class)
            .satisfies(failure -> assertThat(failure.getCause())
                .isInstanceOf(IOException.class).hasMessage("OCI runtime control command timed out"));
        assertThat(runtimeRoot.resolve("docker." + firstId() + ".started")).exists();
        assertThat(runtimeRoot.resolve("docker." + firstId() + ".removed")).doesNotExist();
    }

    private static void assertAdmissionBlocked(ProductHostConfiguration configuration, ScriptedModel model,
            String message) {
        AtomicReference<CodeTask> admitted = new AtomicReference<>();
        try {
            assertThatThrownBy(() -> admitted.set(new LongoCodeProductHost(configuration, model).open(request())))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining(message);
        } finally {
            if (admitted.get() != null) {
                admitted.get().close();
            }
        }
    }

    private ProductHostConfiguration configuration(Path runtime, Path executionWorkspace, boolean container) {
        Map<String, String> values = new LinkedHashMap<>(Map.of(
                "LONGO_PROVIDER", "openai", "LONGO_MODEL", "fixture-model",
                "OPENAI_API_KEY", "fixture-secret", "LONGO_WORKSPACE", executionWorkspace.toString(),
                "LONGO_SESSION_DIRECTORY", runtimeRoot.resolve("sessions").toString()));
        if (container) {
            values.put("LONGO_COMMAND_CONTAINER_RUNTIME", runtime.toString());
            values.put("LONGO_COMMAND_CONTAINER_IMAGE",
                    "registry.example/fixture@sha256:" + "a".repeat(64));
            values.put("LONGO_COMMAND_CONTAINER_PLATFORM", "linux/amd64");
            values.put("LONGO_COMMAND_CONTAINER_WORKSPACE_PATH", "/testbed");
        }
        return ProductHostConfiguration.fromEnvironment(values, executionWorkspace);
    }

    private static CodeTaskRequest request() {
        return new CodeTaskRequest(approval -> CompletableFuture.completedFuture(
                new ApprovalDecision(ApprovalDecision.Outcome.REJECTED, "test", "No model effects", Instant.now())),
                CodeQuestionProvider.unavailable(), Optional.empty(), CodeRunIntent.NORMAL,
                CodeApprovalPolicy.FULL_ACCESS);
    }

    private static String firstId() {
        return "0".repeat(63) + "1";
    }

    private Path runtimeWithRecoverableFirstProbe() throws IOException {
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
                        [ "$id" != "$first_id" ] || [ -f "$0.allow-cleanup" ] || exit 42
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
