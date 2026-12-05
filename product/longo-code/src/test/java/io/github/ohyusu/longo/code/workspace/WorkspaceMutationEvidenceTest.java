package io.github.ohyusu.longo.code.workspace;

import static org.assertj.core.api.Assertions.assertThat;
import io.github.ohyusu.longo.api.Tool;
import io.github.ohyusu.longo.api.identity.MessageId;
import io.github.ohyusu.longo.api.identity.RunId;
import io.github.ohyusu.longo.api.identity.ToolCallId;
import io.github.ohyusu.longo.api.identity.TurnId;
import io.github.ohyusu.longo.api.message.AgentMessage;
import io.github.ohyusu.longo.api.model.AgentModel;
import io.github.ohyusu.longo.api.model.ModelAttemptPolicy;
import io.github.ohyusu.longo.api.model.ModelAttemptStore;
import io.github.ohyusu.longo.api.model.ModelCallContext;
import io.github.ohyusu.longo.api.model.ModelCapabilities;
import io.github.ohyusu.longo.api.model.ModelRequest;
import io.github.ohyusu.longo.api.model.ModelResponse;
import io.github.ohyusu.longo.api.model.ModelStreamEvent;
import io.github.ohyusu.longo.api.tool.ToolCall;
import io.github.ohyusu.longo.api.tool.ToolExecutionContext;
import io.github.ohyusu.longo.api.tool.ToolInput;
import io.github.ohyusu.longo.api.tool.ToolInvocation;
import io.github.ohyusu.longo.api.tool.ToolResult;
import io.github.ohyusu.longo.api.tool.ToolResultFact;
import io.github.ohyusu.longo.code.CodeAgent;
import io.github.ohyusu.longo.code.evidence.CodeDigests;
import io.github.ohyusu.longo.code.evidence.CodeJson;
import io.github.ohyusu.longo.core.model.ModelAttemptEvidence;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionStage;
import java.util.function.Consumer;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class WorkspaceMutationEvidenceTest {
    private static final RunId RUN = RunId.of("original-run");
    private static final String MISSING = "code.full-replacement-evidence-required";
    @TempDir
    Path root;

    @Test
    void aCompleteReadMustReachTheExactRunAndTurnBeforeReplacement() throws Exception {
        String original = "first\nkeep\n";
        Files.writeString(root.resolve("file.txt"), original);
        try (CodeWorkspace workspace = workspace(root)) {
            Exchange read = invoke(workspace, RUN, "read-turn", "read", "read_file", Map.of("path", "file.txt"));
            assertMissing(replace(workspace, RUN, "next", "file.txt", original).result());
            observe(workspace, RUN, "next", read.messages());

            assertMissing(replace(workspace, RunId.of("another-run"), "next", "file.txt", original).result());
            assertMissing(replace(workspace, RUN, "different-turn", "file.txt", original).result());
            assertThat(Files.readString(root.resolve("file.txt"))).isEqualTo(original);
            assertThat(replace(workspace, RUN, "next", "file.txt", original).result().outcome())
                .isEqualTo(ToolResult.Outcome.SUCCEEDED);
        }
    }

    @Test
    void projectedOrChangedPayloadsCannotReuseARealReadReceipt() throws Exception {
        String original = "first\nkeep\n";
        Files.writeString(root.resolve("file.txt"), original);
        try (CodeWorkspace workspace = workspace(root)) {
            Exchange read = invoke(workspace, RUN, "read-turn", "read", "read_file", Map.of("path", "file.txt"));
            AgentMessage accepted = read.messages().get(1);
            AgentMessage projected = AgentMessage.tool(accepted.id(), read.invocation().callId(),
                    "[CompileFlow projected prior tool result]\nhead_preview: first",
                    accepted.toolResult().orElseThrow(), Map.of("context.projected", "true"));
            observe(workspace, RUN, "projected", List.of(read.messages().get(0), projected));
            assertMissing(replace(workspace, RUN, "projected", "file.txt", original).result());

            ToolResult changedPresentation = ToolResult.successStructured("summary",
                    read.result().structuredJson().orElseThrow());
            observe(workspace, RUN, "changed", List.of(read.messages().get(0),
                    message(read.invocation(), ToolResult.accepted(changedPresentation))));
            assertMissing(replace(workspace, RUN, "changed", "file.txt", original).result());

            observe(workspace, RUN, "restored", read.messages());
            assertThat(replace(workspace, RUN, "restored", "file.txt", original).result().outcome())
                .isEqualTo(ToolResult.Outcome.SUCCEEDED);
        }
    }

    @Test
    void rejectedResultsAndAnotherWorkspaceCannotMintReadAuthority() throws Exception {
        String original = "first\nkeep\n";
        Files.writeString(root.resolve("file.txt"), original);
        Path otherRoot = Files.createDirectory(root.resolve("other"));
        Files.writeString(otherRoot.resolve("file.txt"), original);
        try (CodeWorkspace workspace = workspace(root); CodeWorkspace other = workspace(otherRoot)) {
            Exchange read = invoke(workspace, RUN, "read-turn", "read", "read_file", Map.of("path", "file.txt"));
            observe(workspace, RUN, "rejected", List.of(read.messages().get(0),
                    message(read.invocation(), ToolResult.rejected(read.result(), "TOOL_OUTPUT_INVALID", "rejected"))));
            assertMissing(replace(workspace, RUN, "rejected", "file.txt", original).result());

            Exchange foreign = invoke(other, RUN, "foreign-read", "foreign", "read_file", Map.of("path", "file.txt"));
            observe(workspace, RUN, "forged", foreign.messages());
            assertMissing(replace(workspace, RUN, "forged", "file.txt", original).result());
            assertThat(Files.readString(root.resolve("file.txt"))).isEqualTo(original);
        }
    }

    @Test
    void onlyCompleteReturnedBatchEntriesAuthorizeReplacement() throws Exception {
        String original = "x".repeat(240 * 1_024);
        List<Map<String, Object>> files = new ArrayList<>();
        for (int index = 1; index <= 6; index++) {
            String path = "large-" + index + ".txt";
            Files.writeString(root.resolve(path), original);
            files.add(Map.of("path", path, "maxBytes", 240 * 1_024));
        }
        try (CodeWorkspace workspace = workspace(root)) {
            Exchange read = invoke(workspace, RUN, "batch-read", "batch", "read_files", Map.of("files", files));
            var output = CodeJson.object(read.result().structuredJson().orElseThrow());
            assertThat(output.get("filesReturned").intValue()).isGreaterThan(0).isLessThan(6);
            String omitted = output.get("omittedPaths").get(0).stringValue();
            String returned = output.get("files").get(0).get("path").stringValue();
            observe(workspace, RUN, "after-batch", read.messages());

            assertMissing(replace(workspace, RUN, "after-batch", omitted, original).result());
            assertThat(Files.readString(root.resolve(omitted))).isEqualTo(original);
            assertThat(replace(workspace, RUN, "after-batch", returned, original).result().outcome())
                .isEqualTo(ToolResult.Outcome.SUCCEEDED);
        }
    }

    @Test
    void authoredContentMustRemainInTheCurrentRequest() throws Exception {
        String original = "created in full\n";
        try (CodeWorkspace workspace = workspace(root)) {
            Exchange created = invoke(workspace, RUN, "create-turn", "create", "write_file",
                    Map.of("path", "file.txt", "expectedSha256", "absent", "content", original));
            assertThat(created.result().outcome()).isEqualTo(ToolResult.Outcome.SUCCEEDED);
            observe(workspace, RUN, "summary", List.of(
                    AgentMessage.assistant(MessageId.of("summary"), "Created file.txt", List.of()),
                    created.messages().get(1)));
            assertMissing(replace(workspace, RUN, "summary", "file.txt", original).result());

            observe(workspace, RUN, "visible", created.messages());
            assertThat(replace(workspace, RUN, "visible", "file.txt", original).result().outcome())
                .isEqualTo(ToolResult.Outcome.SUCCEEDED);
        }
    }

    @Test
    void aDifferentFileVersionDoesNotInheritTheCompleteRead() throws Exception {
        String original = "original\n";
        String external = "external change\n";
        Files.writeString(root.resolve("file.txt"), original);
        try (CodeWorkspace workspace = workspace(root)) {
            Exchange read = invoke(workspace, RUN, "read-turn", "read", "read_file", Map.of("path", "file.txt"));
            observe(workspace, RUN, "write-turn", read.messages());
            Files.writeString(root.resolve("file.txt"), external);

            assertMissing(replace(workspace, RUN, "write-turn", "file.txt", external).result());
            assertThat(replace(workspace, RUN, "write-turn", "file.txt", original).result().errorCode())
                .isEqualTo("code.patch-rejected");
            assertThat(Files.readString(root.resolve("file.txt"))).isEqualTo(external);
        }
    }

    @Test
    void oldReceiptsDoNotSurviveAWorkspaceReopen() throws Exception {
        String original = "original\n";
        Files.writeString(root.resolve("file.txt"), original);
        Exchange read;
        try (CodeWorkspace first = workspace(root)) {
            read = invoke(first, RUN, "read-turn", "read", "read_file", Map.of("path", "file.txt"));
        }
        try (CodeWorkspace reopened = workspace(root)) {
            observe(reopened, RUN, "write-turn", read.messages());
            assertMissing(replace(reopened, RUN, "write-turn", "file.txt", original).result());
        }
    }

    @Test
    void theModelBindingPreservesAccountingAndGenerationIdentity() throws Exception {
        try (CodeWorkspace workspace = workspace(root)) {
            AccountingModel original = new AccountingModel();
            AgentModel bound = CodeAgent.create(original, workspace).model();
            assertThat(workspace.bindModel(bound)).isSameAs(bound);
            assertThat(bound.id()).isEqualTo(original.id());
            assertThat(bound.capabilities()).isSameAs(original.capabilities());
            assertThat(bound).isInstanceOf(ModelAttemptEvidence.class);
            ModelAttemptEvidence evidence = (ModelAttemptEvidence) bound;
            assertThat(evidence.modelId()).isEqualTo(original.modelId());
            assertThat(evidence.policy()).isSameAs(original.policy());
            ModelRequest request = new ModelRequest(List.of(AgentMessage.user(MessageId.of("user"), "inspect")),
                    List.of(), Map.of());
            ModelCallContext context = context(RUN, "logical");
            assertThat(evidence.acceptedOutcome(request, context)).isSameAs(original.accepted);
            assertThat(evidence.physicalAttempts(request, context)).isSameAs(original.attempts);
            assertThat(original.acceptedReads).isEqualTo(1);
            assertThat(original.attemptReads).isEqualTo(1);
            assertThat(original.evidenceRequest).isSameAs(request);
            assertThat(original.evidenceContext).isSameAs(context);
            Consumer<ModelStreamEvent> sink = ignored -> {};
            assertThat(bound.generate(request, context, sink)).isSameAs(original.response);
            assertThat(original.request).isSameAs(request);
            assertThat(original.context).isSameAs(context);
            assertThat(original.sink).isSameAs(sink);
            assertThat(workspace.bindModel(new QuietModel())).isNotInstanceOf(ModelAttemptEvidence.class);
        }
    }

    private static CodeWorkspace workspace(Path path) throws Exception {
        return CodeWorkspace.builder(path).artifactDirectory(path.resolve(".artifacts")).build();
    }

    private static Exchange replace(CodeWorkspace workspace, RunId run, String turn, String path, String original) {
        return invoke(workspace, run, turn, "replace-" + turn + "-" + path, "write_file",
                Map.of("path", path, "expectedSha256", CodeDigests.sha256(original), "content", "replacement\n"));
    }

    private static void assertMissing(ToolResult result) {
        assertThat(result.outcome()).isEqualTo(ToolResult.Outcome.KNOWN_FAILURE);
        assertThat(result.errorCode()).isEqualTo(MISSING);
    }

    private static Exchange invoke(CodeWorkspace workspace, RunId run, String turn, String call, String name,
            Map<String, ?> arguments) {
        Tool tool = workspace.tools().stream().filter(value -> value.spec().name().equals(name)).findFirst().orElseThrow();
        ToolInvocation invocation = new ToolInvocation(run, TurnId.of(turn), ToolCallId.of(call), name,
                ToolInput.json(CodeJson.write(arguments)), Map.of());
        ToolResult result = tool.handler().execute(invocation,
                new ToolExecutionContext(Instant.now().plusSeconds(30), () -> false)).toCompletableFuture().join();
        return new Exchange(invocation, result);
    }

    private static void observe(CodeWorkspace workspace, RunId run, String turn, List<AgentMessage> messages) {
        workspace.bindModel(new QuietModel()).generate(new ModelRequest(messages, List.of(), Map.of()),
                context(run, turn), ignored -> {}).toCompletableFuture().join();
    }

    private static ModelCallContext context(RunId run, String turn) {
        return new ModelCallContext(run, TurnId.of(turn), Instant.now().plusSeconds(30), () -> false);
    }

    private static AgentMessage message(ToolInvocation invocation, ToolResult result) {
        return AgentMessage.tool(MessageId.of("result-" + invocation.callId().value()), invocation.callId(),
                result.payload(), ToolResultFact.from(invocation.toolName(), result), result.metadata());
    }

    private record Exchange(ToolInvocation invocation, ToolResult result) {
        List<AgentMessage> messages() {
            assertThat(result.outcome()).isEqualTo(ToolResult.Outcome.SUCCEEDED);
            return List.of(
                    AgentMessage.assistant(MessageId.of("call-" + invocation.callId().value()), "",
                            List.of(ToolCall.of(invocation.callId(), invocation.toolName(), invocation.input(), Map.of()))),
                    message(invocation, ToolResult.accepted(result)));
        }
    }

    private static class QuietModel implements AgentModel {
        private final ModelCapabilities capabilities = ModelCapabilities.toolCallingModel();
        final CompletionStage<ModelResponse> response = CompletableFuture.completedFuture(ModelResponse.completed(
                AgentMessage.assistant(MessageId.of("answer"), "done", List.of())));
        ModelRequest request;
        ModelCallContext context;
        Consumer<ModelStreamEvent> sink;

        public String id() {
            return "mutation-evidence-fixture";
        }

        public ModelCapabilities capabilities() {
            return capabilities;
        }

        public CompletionStage<ModelResponse> generate(ModelRequest request, ModelCallContext context,
                Consumer<ModelStreamEvent> sink) {
            this.request = request;
            this.context = context;
            this.sink = sink;
            return response;
        }
    }

    private static final class AccountingModel extends QuietModel implements ModelAttemptEvidence {
        private final ModelAttemptPolicy policy = new ModelAttemptPolicy("fixture", ModelAttemptPolicy.CostMode.STRICT,
                true, Duration.ofSeconds(5), 2, Set.of());
        private final Optional<AcceptedOutcome> accepted = Optional.of(new AcceptedOutcome(
                Optional.of(response.toCompletableFuture().join()), Optional.empty(), Instant.EPOCH));
        private final List<ModelAttemptStore.AttemptEvidence> attempts = new ArrayList<>();
        private int acceptedReads;
        private int attemptReads;
        private ModelRequest evidenceRequest;
        private ModelCallContext evidenceContext;

        public String modelId() {
            return id();
        }

        public ModelAttemptPolicy policy() {
            return policy;
        }

        public Optional<AcceptedOutcome> acceptedOutcome(ModelRequest request, ModelCallContext context) {
            acceptedReads++;
            evidenceRequest = request;
            evidenceContext = context;
            return accepted;
        }

        public List<ModelAttemptStore.AttemptEvidence> physicalAttempts(ModelRequest request, ModelCallContext context) {
            attemptReads++;
            evidenceRequest = request;
            evidenceContext = context;
            return attempts;
        }
    }
}
