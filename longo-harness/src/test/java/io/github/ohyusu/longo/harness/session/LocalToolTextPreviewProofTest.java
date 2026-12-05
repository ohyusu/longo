package io.github.ohyusu.longo.harness.session;

import io.github.ohyusu.longo.api.session.CommandReceipt;
import io.github.ohyusu.longo.api.Agent;
import io.github.ohyusu.longo.api.Tool;
import io.github.ohyusu.longo.api.identity.*;
import io.github.ohyusu.longo.api.message.*;
import io.github.ohyusu.longo.api.model.*;
import io.github.ohyusu.longo.api.session.*;
import io.github.ohyusu.longo.api.tool.*;
import io.github.ohyusu.longo.api.wire.*;
import io.github.ohyusu.longo.harness.*;
import io.github.ohyusu.longo.harness.context.ToolTextPreviewProjector;
import io.github.ohyusu.longo.harness.step.*;
import io.github.ohyusu.longo.harness.tool.ToolProvider;
import java.nio.charset.StandardCharsets;
import java.util.*;
import java.util.concurrent.*;
import java.util.concurrent.atomic.*;
import java.util.function.Consumer;
import org.junit.jupiter.api.Test;
import static org.assertj.core.api.Assertions.*;

/** Actual Local owner oracles: no minted provenance, synthetic permit, or direct projector call. */
class LocalToolTextPreviewProofTest {
    private static final String ORIGINAL = "HEAD-" + "汉🙂é".repeat(650) + "MIDDLE-ONLY-812" + "字🚀ø".repeat(650) + "-TAIL";

    @Test void originalReadRemainsEligibleAfterSameNameToolBecomesWrite() throws Exception {
        binding(EffectKind.READ_ONLY, EffectKind.WRITE, true);
    }
    @Test void originalWriteNeverBorrowsLaterSameNameReadBinding() throws Exception {
        binding(EffectKind.WRITE, EffectKind.READ_ONLY, false);
    }
    private void binding(EffectKind originalKind, EffectKind laterKind, boolean preview) throws Exception {
        try (Fixture f = new Fixture(originalKind, false)) {
            TurnRef first = f.submit(f.target, SubmitRequest.text("read-long"), "first");
            completed(f.target, first);
            AgentSession owned = f.original(f.target);
            SessionEntry original;
            synchronized (owned.lock) { original = owned.committed.stream().filter(e -> e.message().role() == MessageRole.TOOL).findFirst().orElseThrow(); }
            OutputRef output = originalOutput(f.target, first, original.sequence());
            f.liveTool.set(f.tool(laterKind));
            completed(f.target, f.submit(f.target, SubmitRequest.text("follow-up"), "second"));
            AgentMessage actual = toolMessage(f.requests.get(f.requests.size() - 1));
            assertThat(actual.id()).isEqualTo(original.message().id());
            assertThat(actual.inResponseTo()).isEqualTo(original.message().inResponseTo());
            assertThat(actual.toolResult()).isEqualTo(original.message().toolResult());
            assertThat(actual.metadata()).isEqualTo(original.message().metadata());
            if (preview) {
                assertThat(actual.toolResultPayload().orElseThrow().requireTextOnly().getBytes(StandardCharsets.UTF_8).length).isLessThan(ORIGINAL.getBytes(StandardCharsets.UTF_8).length);
                assertThat(actual.toolResultPayload().orElseThrow().requireTextOnly()).contains(output.contentRef(), output.outputId()).doesNotContain("MIDDLE-ONLY-812");
            } else assertThat(actual).isEqualTo(original.message());
            assertExactReadback(f.target, output);
            synchronized (owned.lock) { assertThat(owned.committed.get(Math.toIntExact(original.sequence() - 1))).isEqualTo(original); }
            assertThat(f.toolEntries.get()).isOne();
        }
    }

    @Test void previewedNoneHistoryKeepsMemoryAncestryAndRejectsRevokedLateFinal() throws Exception {
        try (Fixture f = new Fixture(EffectKind.READ_ONLY, true)) {
            SessionHandle source = create(f.access, "source");
            var sourceReceipt = accepted(get(source.submit(SubmitRequest.text("independent source"), CommandKey.of("input"))));
            completed(source, ((CommandReceipt.TurnAccepted) sourceReceipt.result()).turnRef());
            var scope = get(source.memory()).scope();
            var sourceRef = new MemorySourceRef.SubmissionSource(source.ref(), sourceReceipt.commandRef());
            var claim = ((CommandReceipt.MemoryClaimCommitted) accepted(get(source.contributeMemory(
                new MemoryWriteRequest(scope, Optional.empty(), MemoryWriteRequest.Kind.PREFERENCE, "source P", Optional.empty(), Optional.empty(), List.of(sourceRef)), CommandKey.of("claim")))).result()).claim();
            TurnRef first = f.submit(f.target, SubmitRequest.text("read-long").withMemory(new MemoryUse(scope, List.of(claim.version()))), "first");
            completed(f.target, first);
            TurnRef none = f.submit(f.target, SubmitRequest.text("follow-up"), "none");
            completed(f.target, none);
            assertThat(toolMessage(f.requests.get(f.requests.size() - 1)).toolResultPayload().orElseThrow().requireTextOnly()).doesNotContain("MIDDLE-ONLY-812");
            var outputs = get(f.target.outputs(OutputCursor.first(get(f.target.turn(none))), PageReadLimits.maximum()));
            OutputRef answer = outputs.items().stream().filter(o -> o.kind() == OutputRef.Kind.MESSAGE).reduce((a,b) -> b).orElseThrow();
            var derived = ((CommandReceipt.MemoryClaimCommitted) accepted(get(f.target.contributeMemory(
                new MemoryWriteRequest(scope, Optional.empty(), MemoryWriteRequest.Kind.PREFERENCE, "derived from preview", Optional.empty(), Optional.empty(), List.of(new MemorySourceRef.OutputSource(none, answer))), CommandKey.of("derived")))).result()).claim();
            assertThat(derived.sources()).singleElement().satisfies(s -> assertThat(s.inheritedClaims()).contains(claim.version()));
            // Actual model entry is held; the original source is revoked before its final response returns.
            TurnRef late = f.submit(f.target, SubmitRequest.text("late"), "late");
            ModelRequest pending = f.lateEntered.get(5, TimeUnit.SECONDS);
            assertThat(toolMessage(pending).toolResultPayload().orElseThrow().requireTextOnly()).doesNotContain("MIDDLE-ONLY-812");
            accepted(get(source.revokeMemorySource(new MemoryRevokeRequest(scope, sourceRef, 1), CommandKey.of("revoke"))));
            f.lateResponse.complete(f.response("late-final", List.of()));
            TurnView stopped = settle(f.target, late);
            assertThat(stopped.progress().termination().orElseThrow().code()).contains("memory.source-invalidated");
            assertThat(get(f.target.outputs(OutputCursor.first(get(f.target.turn(late))), PageReadLimits.maximum())).items()).isEmpty();
            var owned = f.original(f.target);
            synchronized (owned.lock) { assertThat(owned.committed).noneMatch(e -> e.message().id().value().equals("late-final")); }
            assertThat(f.toolEntries.get()).isOne();
        }
    }

    private static AgentMessage toolMessage(ModelRequest request) { return request.messages().stream().filter(m -> m.role() == MessageRole.TOOL).findFirst().orElseThrow(); }
    private static OutputRef originalOutput(SessionHandle session, TurnRef turn, long sequence) throws Exception {
        var page = get(session.outputs(OutputCursor.first(get(session.turn(turn))), PageReadLimits.maximum()));
        return page.items().stream().filter(o -> o.outputId().equals("output_" + sequence)).findFirst().orElseThrow();
    }
    private static void assertExactReadback(SessionHandle session, OutputRef output) throws Exception {
        var original = PublicContentCodec.toolResultPayload(ToolResultPayload.text(ORIGINAL));
        assertThat(output.contentRef()).isEqualTo(original.digest());
        assertThat(output.byteLength()).isEqualTo(original.byteLength());
        var ref = PublicMaterialRef.of(output.contentRef(), PublicMaterialRef.Kind.TOOL_RESULT, output.byteLength());
        var content = get(session.content(ref, ContentReadOptions.of(1_048_576)));
        assertThat(content).isInstanceOf(PublicContent.ToolResult.class);
        assertThat(((PublicContent.ToolResult)content).payload()).isEqualTo(ToolResultPayload.text(ORIGINAL));
    }
    private static <T> T get(CompletionStage<T> stage) throws Exception { return stage.toCompletableFuture().get(10, TimeUnit.SECONDS); }
    private static CommandReceipt accepted(CommandReply<?> reply) {
        assertThat(reply).isInstanceOf(CommandReply.Accepted.class);return ((CommandReply.Accepted<?>)reply).receipt();
    }
    private static SessionHandle create(LocalSessionAccess access, String key) throws Exception {
        var receipt = accepted(get(access.createSession(ParentScopeRef.of(get(access.creationScope()).scope()), CreateSessionRequest.defaults(), CommandKey.of(key))));
        return access.session(((CommandReceipt.SessionCreated)receipt.result()).sessionRef());
    }
    private static TurnView settle(SessionHandle session, TurnRef turn) throws Exception {
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(8);
        while (System.nanoTime() < deadline) { var view = get(session.turn(turn)).turn();if (view.progress().state() == TurnView.Progress.State.TERMINAL) return view; Thread.sleep(5); }
        throw new AssertionError("Original Turn did not settle");
    }
    private static void completed(SessionHandle session, TurnRef turn) throws Exception { assertThat(settle(session, turn).progress().termination().orElseThrow().reason()).isEqualTo(TurnView.Termination.Reason.COMPLETED); }
    private static final class Fixture implements AutoCloseable {
        final AtomicReference<Tool> liveTool = new AtomicReference<>();
        final AtomicInteger toolEntries = new AtomicInteger(), providerEntries = new AtomicInteger();
        final List<ModelRequest> requests = new CopyOnWriteArrayList<>();
        final CompletableFuture<ModelRequest> lateEntered = new CompletableFuture<>();
        final CompletableFuture<ModelResponse> lateResponse = new CompletableFuture<>();
        final HarnessAgent owner; final LocalSessionAccess access; final SessionHandle target;
        Fixture(EffectKind kind, boolean memory) throws Exception {
            liveTool.set(tool(kind));
            var provider = new ToolProvider() {
                public ContributionIdentity identity() { return ContributionIdentity.of("preview-proof-tools", "1"); }
                public CompletionStage<List<Tool>> tools(HarnessStepContext context) { return CompletableFuture.completedFuture(List.of(liveTool.get())); }
            };
            var model = new AgentModel() {
                public String id() { return "preview-proof-model"; }
                public ModelCapabilities capabilities() { return ModelCapabilities.toolCallingModel(); }
                public CompletionStage<ModelResponse> generate(ModelRequest request, ModelCallContext context, Consumer<ModelStreamEvent> sink) {
                    requests.add(request); int n = providerEntries.incrementAndGet();
                    String user = request.messages().stream().filter(m -> m.role() == MessageRole.USER).reduce((a,b) -> b).orElseThrow().requireTextOnly();
                    if (user.equals("late")) { lateEntered.complete(request);return lateResponse; }
                    boolean call = user.equals("read-long") && request.messages().stream().noneMatch(m -> m.role() == MessageRole.TOOL);
                    return CompletableFuture.completedFuture(response("reply_" + n, call ? List.of(new ToolCall(ToolCallId.of("long_call"), "lookup", "{}")) : List.of()));
                }
            };
            var harness = AgentHarness.builder().toolProvider(provider).contextProjector(ToolTextPreviewProjector.of(1024, 0)).build();
            var agent = Agent.builder().id("preview-proof-agent").instructions("Use original inputs").model(model).build();
            owner = memory ? HarnessAgent.builder(agent, harness)
                .memory(MemoryOptions.enabled())
                .build() : HarnessAgent.of(agent, harness);
            access = owner.sessionAccess(new CommandIntentInput.IntentActor("host", "proof", CommandIntentInput.ActorKind.HUMAN), "preview-proof-owner", ignored -> true);
            target = create(access, "target");
        }
        Tool tool(EffectKind kind) { return Tool.builder("lookup").description("same logical name; exact original binding matters").effect(kind).handler((i,c) -> { toolEntries.incrementAndGet();return CompletableFuture.completedFuture(ToolResult.success(ORIGINAL)); }).build(); }
        ModelResponse response(String id, List<ToolCall> calls) { return new ModelResponse(AgentMessage.assistant(MessageId.of(id), calls.isEmpty() ? "answer" : "", calls), Optional.empty(), ModelResponseStatus.COMPLETE, calls.isEmpty() ? "stop" : "tool_calls", ModelUsage.tokens(9, 2), Map.of()); }
        TurnRef submit(SessionHandle session, SubmitRequest request, String key) throws Exception { return ((CommandReceipt.TurnAccepted)accepted(get(session.submit(request, CommandKey.of(key)))).result()).turnRef(); }
        AgentSession original(SessionHandle session) throws Exception { var method = LocalSessionAccess.class.getDeclaredMethod("resolve", SessionRef.class, LocalSessionAccess.Permission.class);method.setAccessible(true);return (AgentSession)method.invoke(access, session.ref(), LocalSessionAccess.Permission.READ); }
        public void close() { lateResponse.complete(response("closed-late", List.of()));owner.close(); }
    }
}
