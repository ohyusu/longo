package io.github.ohyusu.longo.producthost;

import io.github.ohyusu.longo.appserver.session.CodeSessionFork;
import java.util.HashMap;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import io.github.ohyusu.longo.api.identity.MessageId;
import io.github.ohyusu.longo.api.identity.RunId;
import io.github.ohyusu.longo.api.message.AgentMessage;
import io.github.ohyusu.longo.api.message.MessageRole;
import io.github.ohyusu.longo.api.model.AgentModel;
import io.github.ohyusu.longo.api.model.ModelCapabilities;
import io.github.ohyusu.longo.api.model.ModelCallContext;
import io.github.ohyusu.longo.api.model.ModelRequest;
import io.github.ohyusu.longo.api.model.ModelResponse;
import io.github.ohyusu.longo.api.model.ModelStreamEvent;
import io.github.ohyusu.longo.api.runtime.AgentRequest;
import io.github.ohyusu.longo.api.runtime.RunTermination;
import io.github.ohyusu.longo.appserver.protocol.AppProtocol;
import io.github.ohyusu.longo.appserver.session.CodeSessionForkModelProfile;
import io.github.ohyusu.longo.appserver.task.CodeProductCapability;
import io.github.ohyusu.longo.appserver.task.CodeTaskRequest;
import io.github.ohyusu.longo.appserver.task.CodeRunIntent;
import io.github.ohyusu.longo.governance.approval.ApprovalDecision;
import io.github.ohyusu.longo.harness.session.SessionId;
import io.github.ohyusu.longo.harness.session.SessionEntry;
import io.github.ohyusu.longo.producthost.configuration.ProductHostConfiguration;
import io.github.ohyusu.longo.producthost.evidence.ProductArtifactIngressStore;
import io.github.ohyusu.longo.testkit.ScriptedModel;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Base64;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionStage;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.Consumer;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class ProductHostCompositionRegressionTest {
    @TempDir
    Path root;

    @Test
    void forkAndRecoveryAuthorizeOnlyTheExactCopiedArtifactsAtRealStepMaterialization() throws Exception {
        Path workspace = Files.createDirectory(root.resolve("workspace"));
        List<ModelRequest> observed = new ArrayList<>();
        AtomicInteger responses = new AtomicInteger();
        AgentModel model = new AgentModel() {
            public String id() {
                return "artifact-inheritance-model";
            }

            public ModelCapabilities capabilities() {
                return ModelCapabilities.toolCallingModel();
            }

            public CompletionStage<ModelResponse> generate(ModelRequest request, ModelCallContext context,
                    Consumer<ModelStreamEvent> sink) {
                observed.add(request);
                return CompletableFuture.completedFuture(ModelResponse.completed(AgentMessage.assistant(MessageId.of(
                                "artifact-answer-" + responses.incrementAndGet()), "Attachment reviewed", List.of())));
            }
        };
        LongoCodeProductHost host = new LongoCodeProductHost(configuration(workspace, Map.of()), model);
        SessionId source = SessionId.of("artifact-source");
        SessionId branch = SessionId.of("artifact-branch");
        SessionId recovery = SessionId.of("artifact-recovery");
        host.prepareSession(source);
        var attachment = upload(host, source, "inherited-only-content");
        var submission = new AppProtocol.ProductPromptSubmission(1,
                List.of(
                        new AppProtocol.ProductPromptPart(AppProtocol.ProductPromptPartKind.TEXT, "Review attachment",
                                "", "", "", Map.of())), List.of(attachment), Map.of());
        var prompt = host.resolvePrompt(submission, source.value(), CodeRunIntent.NORMAL);
        AgentMessage input = AgentMessage
            .builder(MessageId.of("artifact-input"), MessageRole.USER)
            .text(prompt.text())
            .metadata(prompt.messageMetadata())
            .build();
        host
            .sessionStore()
            .append(source, 0,
                    List.of(new SessionEntry(1, RunId.of("source-run"), input, Instant.now(), Map.of()),
                            new SessionEntry(2, RunId.of("source-run"),
                                    AgentMessage.assistant(MessageId.of("source-answer"), "Read", List.of()),
                                    Instant.now(), Map.of())))
            .toCompletableFuture()
            .join();
        host.forkSession(source, branch);
        var futureAttachment = upload(host, source, "future-private-content");
        ProductArtifactIngressStore artifacts = (ProductArtifactIngressStore) host
            .productArtifactStore()
            .orElseThrow();
        assertThat(artifacts.resolveAttachment(attachment, branch.value()).sha256()).isNotBlank();
        assertThatThrownBy(() -> artifacts.resolveAttachment(attachment, "unrelated-session"))
            .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> artifacts.resolveAttachment(futureAttachment, branch.value()))
            .isInstanceOf(IllegalArgumentException.class);
        run(host, branch, CodeRunIntent.NORMAL);
        host
            .sessionStore()
            .append(source, 2,
                    List.of(
                            new SessionEntry(3, RunId.of("interrupted-run"),
                                    AgentMessage.user(MessageId.of("interrupted-input"), "Continue"), Instant.now(),
                                    Map.of())))
            .toCompletableFuture()
            .join();
        host.recoverSession(source, recovery, CodeSessionForkModelProfile.INHERIT);
        run(host, recovery, CodeRunIntent.RECOVERY);
        assertThat(observed).hasSize(2).allSatisfy(request -> {
            assertThat(String.join("\n", request.messages().stream().map(AgentMessage::requireTextOnly).toList()))
                .contains("inherited-only-content")
                .doesNotContain("future-private-content");
        });
        host.deleteSession(branch);
        assertThatThrownBy(() -> artifacts.resolveAttachment(attachment, branch.value()))
            .isInstanceOf(IllegalArgumentException.class);
        SessionId orphan = SessionId.of("orphan-grant-target");
        artifacts.inheritSessionArtifacts(new CodeSessionFork(source,
                        orphan, 2, "deepseek", "deepseek-v4-flash", "max", 1_024, Instant.now()), List.of(input));
        host.prepareSession(orphan);
        assertThatThrownBy(() -> artifacts.resolveAttachment(attachment, orphan.value()))
            .isInstanceOf(IllegalArgumentException.class);
        String rawId = attachment.artifactUri().substring("product-artifact://".length());
        try (var files = Files.walk(root.resolve("state/artifacts"))) {
            Path artifact =
                    files
                .filter(path -> path.getFileName().toString().equals(rawId + ".data"))
                .findFirst()
                .orElseThrow();
            Files.writeString(artifact, "tampered");
        }
        SessionId failed = SessionId.of("failed-artifact-branch");
        assertThatThrownBy(() -> host.forkSession(source, failed, 2, CodeSessionForkModelProfile.INHERIT))
            .isInstanceOf(RuntimeException.class);
        assertThat(host.sessionStore().transcript(failed, -1, 0, 1)).isEmpty();
        try (var staged = Files.list(root.resolve("sessions/catalog-v11/staging"))) {
            assertThat(staged).isEmpty();
        }
    }

    @Test
    void ociBackendRejectsManagedWorktreesBeforeCreatingOrBindingAnything() throws Exception {
        Path workspace = Files.createDirectory(root.resolve("repository-oci"));
        git(workspace, "init");
        LongoCodeProductHost host = new LongoCodeProductHost(configuration(workspace,
                        Map.of("LONGO_COMMAND_CONTAINER_RUNTIME", "/usr/bin/false",
                                "LONGO_COMMAND_CONTAINER_IMAGE",
                                "example.invalid/image@sha256:" + "a".repeat(64),
                                "LONGO_COMMAND_CONTAINER_PLATFORM", "linux/amd64")),
                new ScriptedModel("unused"));
        assertThat(host.capabilities())
            .doesNotContain(CodeProductCapability.MANAGED_WORKTREES, CodeProductCapability.PARALLEL_RUNS);
        SessionId session = SessionId.of("oci-worktree");
        assertThatThrownBy(() -> host.createManagedWorktree(session))
            .isInstanceOf(IllegalStateException.class)
            .hasMessageContaining("OCI");
    }

    @Test
    void realHostRequiresCompleteDeliveryForNewPullRequestsWhileAllowingReconciliation() throws Exception {
        Path workspace = Files.createDirectory(root.resolve("repository-pr"));
        git(workspace, "init");
        git(workspace, "-c", "user.name=Fixture", "-c", "user.email=fixture@example.invalid", "commit", "--allow-empty",
                "-m", "Initial");
        LongoCodeProductHost host =
                new LongoCodeProductHost(configuration(workspace, Map.of()), new ScriptedModel("unused"));
        for (boolean worktree : List.of(false, true)) {
            SessionId session = SessionId.of(worktree ? "pr-worktree" : "pr-local");
            if (worktree) {
                host.createManagedWorktree(session).orElseThrow();
            } else {
                host.prepareSession(session);
            }
            var service = host.gitDeliveryService().orElseThrow();
            var delivery = service.preview(new AppProtocol.GitDeliveryPreviewParams(session.value(), "missing-run"));
            assertThat(delivery.outcome()).isEqualTo(AppProtocol.GitDeliveryPreviewOutcome.UNAVAILABLE);
            assertThat(delivery.reasonCode()).isEqualTo("git.run-evidence-missing");
            assertThat(delivery.receipt()).isEmpty();
            assertThat(delivery.deliveryComplete()).isFalse();
            var preview = service.previewPullRequest(
                    new AppProtocol.GitPullRequestPreviewParams(session.value(), "missing-run"));
            assertThat(preview.outcome()).isEqualTo(AppProtocol.GitPullRequestPreviewOutcome.UNAVAILABLE);
            assertThat(preview.reasonCode()).isEqualTo("git.delivery-incomplete");
            var params = new AppProtocol.GitPullRequestParams(UUID.randomUUID().toString(), session.value(),
                    "missing-run", "github.com", "fixture/repository", "main", "feature", "a".repeat(40), 0, "Fixture",
                    "Body", true, "b".repeat(64));
            var created = service.createPullRequest(params);
            assertThat(created.outcome()).isEqualTo(AppProtocol.GitPullRequestOutcome.NOT_CREATED);
            assertThat(created.reasonCode()).isEqualTo("git.delivery-incomplete");
            var reconciled = service.reconcilePullRequest(params);
            assertThat(reconciled.outcome()).isEqualTo(AppProtocol.GitPullRequestOutcome.UNKNOWN);
            assertThat(reconciled.operationId()).isEqualTo(params.operationId());
            assertThat(reconciled.sessionId()).isEqualTo(params.sessionId());
            assertThat(reconciled.runId()).isEqualTo(params.runId());
        }
    }

    private void run(LongoCodeProductHost host, SessionId session, CodeRunIntent intent) {
        host.prepareSession(session, intent);
        try (var task = host.open(CodeTaskRequest.forSession(ignored -> CompletableFuture.completedFuture(
                        new ApprovalDecision(ApprovalDecision.Outcome.REJECTED, "fixture", "No mutation expected",
                                Instant.now())), session, intent))) {
            assertThat(task
                .start(AgentRequest.text("Explain the inherited attachment"))
                .await()
                .runtimeResult()
                .termination())
                .isEqualTo(RunTermination.COMPLETED);
        }
    }

    private AppProtocol.ProductPromptAttachment upload(LongoCodeProductHost host, SessionId owner, String text)
            throws Exception {
        byte[] bytes = text.getBytes(StandardCharsets.UTF_8);
        String digest = HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(bytes));
        var staged = host
            .productArtifactStore()
            .orElseThrow()
            .stage(
                    new AppProtocol.ProductArtifactStageParams("", "pasted-text",
                            AppProtocol.ProductArtifactScope.SESSION, owner.value(), "Fixture", "text/plain",
                            bytes.length, digest, 0, Base64.getEncoder().encodeToString(bytes)));
        return new AppProtocol.ProductPromptAttachment(staged.artifactId(), "pasted-text", "Fixture", "text/plain",
                bytes.length, staged.artifactUri(), staged.preview());
    }

    private ProductHostConfiguration configuration(Path workspace, Map<String, String> additions) {
        var environment = new HashMap<>(Map.of("LONGO_PROVIDER", "deepseek",
                "LONGO_MODEL", "deepseek-v4-flash", "DEEPSEEK_API_KEY", "fixture-secret",
                "LONGO_WORKSPACE", workspace.toString(), "LONGO_SESSION_DIRECTORY",
                root.resolve("sessions").toString(), "LONGO_PRODUCT_STATE_FILE",
                root.resolve("state/ui.json").toString()));
        environment.putAll(additions);
        return ProductHostConfiguration.fromEnvironment(environment, workspace);
    }

    private static void git(Path workspace, String... arguments) throws Exception {
        var command = new ArrayList<String>(List.of("git", "-C", workspace.toString()));
        command.addAll(List.of(arguments));
        Process child = new ProcessBuilder(command).redirectErrorStream(true).start();
        String output = new String(child.getInputStream().readAllBytes(), StandardCharsets.UTF_8);
        assertThat(child.waitFor()).as(output).isZero();
    }
}
