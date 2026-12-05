package example.children;

import java.security.NoSuchAlgorithmException;
import io.github.ohyusu.longo.api.Agent;
import io.github.ohyusu.longo.api.Tool;
import io.github.ohyusu.longo.api.admission.AdmissionDecision;
import io.github.ohyusu.longo.api.content.MessageContent;
import io.github.ohyusu.longo.api.message.MessageRole;
import io.github.ohyusu.longo.api.session.*;
import io.github.ohyusu.longo.api.tool.*;
import io.github.ohyusu.longo.api.wire.CommandReceiptCodec;
import io.github.ohyusu.longo.api.wire.SessionObservationCodec;
import io.github.ohyusu.longo.deepseek.DeepSeekChatCompletionsModel;
import io.github.ohyusu.longo.deepseek.DeepSeekReasoningEffort;
import io.github.ohyusu.longo.harness.step.*;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.nio.file.*;
import java.security.MessageDigest;
import java.time.Duration;
import java.util.*;
import java.util.concurrent.*;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.Predicate;
import tools.jackson.core.StreamReadConstraints;
import tools.jackson.core.StreamReadFeature;
import tools.jackson.core.json.JsonFactory;
import tools.jackson.databind.DeserializationFeature;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

/** Independent application's evidence helpers; no runtime state or product test classes. */
final class ChildFixture {
    static final String PARENT_SYSTEM = "Coordinate the approved researcher through child_submit and child_collect. Cite the exact child result.";
    static final String CHILD_SYSTEM = "Research the fixed records with read_record. Preserve your own committed Session history.";
    static final JsonMapper JSON = JsonMapper.builder(JsonFactory.builder()
            .enable(StreamReadFeature.STRICT_DUPLICATE_DETECTION)
            .streamReadConstraints(StreamReadConstraints.builder().maxDocumentLength(1048576)
                    .maxNestingDepth(32).maxStringLength(262144).maxNameLength(256).build()).build())
            .enable(DeserializationFeature.FAIL_ON_TRAILING_TOKENS).build();
    private ChildFixture() {}

    static DeepSeekChatCompletionsModel model(JsonNode config, String role) throws Exception {
        String key = new String(read(Path.of(text(config, "credentialFile")), 16384), StandardCharsets.UTF_8).strip();
        return new DeepSeekChatCompletionsModel(URI.create(text(config, "endpointUri")), key,
                "child-" + role + "-fixture", 2048, DeepSeekReasoningEffort.OFF, Duration.ofSeconds(30));
    }

    static Tool readRecord(AtomicInteger count, List<Map<String, Object>> receipts) {
        return new Tool(ToolSpec.builder("read_record").description("Read one fixed public research record.")
                .inputSchema("{\"type\":\"object\",\"additionalProperties\":false,\"required\":[\"goal\"],\"properties\":{\"goal\":{\"type\":\"string\",\"enum\":[\"goal-1\",\"goal-2\"]}}}")
                .outputSchema("{\"type\":\"object\",\"additionalProperties\":false,\"required\":[\"sourceId\",\"amount\"],\"properties\":{\"sourceId\":{\"type\":\"string\"},\"amount\":{\"type\":\"integer\"}}}")
                .build(), EffectKind.READ_ONLY, Duration.ofSeconds(10), (call, context) -> {
                    context.cancellationToken().throwIfCancellationRequested();
                    JsonNode input = JSON.readTree(call.input().raw());
                    fields(input, Set.of("goal"));
                    String goal = text(input, "goal");
                    require(Set.of("goal-1", "goal-2").contains(goal), "EXACT_READ_GOAL");
                    int amount = goal.equals("goal-1") ? 17 : 23;
                    String output = JSON.writeValueAsString(Map.of("sourceId", goal.equals("goal-1") ? "alpha" : "beta", "amount", amount));
                    count.incrementAndGet();
                    receipts.add(Map.of("callId", call.callId().value(), "goal", goal, "payloadSha256", sha(output), "payload", output));
                    return CompletableFuture.completedFuture(ToolResult.successStructured(output, output));
                });
    }

    static HarnessStepAdmissionGate evidenceGate(String role, List<Map<String, Object>> steps,
            Runnable beforeAdmit) {
        return new HarnessStepAdmissionGate() {
            public ContributionIdentity identity() { return new ContributionIdentity("child-consumer-" + role, "1", Optional.empty()); }
            public CompletionStage<AdmissionDecision> admit(Agent definition, HarnessStepSnapshot snapshot, HarnessStepContext context) {
                require(definition.id().value().equals(role.equals("parent") ? "coordinator" : "researcher"), "EXACT_AGENT_IDENTITY");
                require(snapshot.providerRequest().messages().stream().filter(m -> m.role() == MessageRole.SYSTEM)
                        .allMatch(m -> m.content().equals(List.of(MessageContent.text(role.equals("parent") ? PARENT_SYSTEM : CHILD_SYSTEM)))),
                        "ORIGINAL_SYSTEM_INSTRUCTIONS");
                var tools = snapshot.tools().stream().map(t -> t.tool().spec().name()).sorted().toList();
                require(tools.equals(role.equals("parent") ? List.of("child_collect", "child_submit") : List.of("read_record")),
                        "EXACT_HOST_TOOL_CAPABILITIES");
                steps.add(Map.of("role", role, "agentId", definition.id().value(), "runId", context.runId().value(),
                        "providerTurnId", context.turnId().value(), "sessionId", context.sessionId().orElseThrow().value(),
                        "stepDigest", snapshot.digest(), "requestDigest", snapshot.manifest().requestEvidence().sha256(),
                        "tools", tools));
                beforeAdmit.run();
                return CompletableFuture.completedFuture(AdmissionDecision.accept());
            }
        };
    }

    static CommandReply.Accepted<CommandReceipt.TurnAccepted> submitOriginal(SessionHandle handle, String key, String input) throws Exception {
        SubmitRequest request = SubmitRequest.text(input);
        var original = accepted(await(handle.submit(request, CommandKey.of(key))));
        var repeat = accepted(await(handle.submit(request, CommandKey.of(key))));
        require(Arrays.equals(CommandReceiptCodec.encode(original.receipt()).bytes(), CommandReceiptCodec.encode(repeat.receipt()).bytes()),
                "ORIGINAL_SUBMIT_RECEIPT_CHANGED");
        return original;
    }

    static TurnResponse until(SessionHandle handle, TurnRef turn, Predicate<TurnResponse> predicate) throws Exception {
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(45);
        TurnResponse last = null;
        do {
            TurnResponse value = await(handle.turn(turn)); last = value;
            if (predicate.test(value)) return value;
            Thread.sleep(20);
        } while (System.nanoTime() < deadline);
        throw new TurnBoundaryTimeout(last);
    }

    private static final class TurnBoundaryTimeout extends IllegalStateException {
        final TurnResponse last;
        TurnBoundaryTimeout(TurnResponse last) { super("ORIGINAL_TURN_NOT_AT_EXPECTED_BOUNDARY"); this.last = last; }
    }

    static Map<String, Object> turnEvidence(SessionHandle handle, TurnRef turn, Path evidence, String label) throws Exception {
        TurnResponse response;
        try { response = until(handle, turn, r -> r.turn().progress().state() == TurnView.Progress.State.TERMINAL); }
        catch (TurnBoundaryTimeout failure) {
            if (failure.last != null) {
                Files.write(evidence.resolve(label + "-last-turn.json"), SessionObservationCodec.encode(failure.last).bytes(), StandardOpenOption.CREATE_NEW);
                var effects = await(handle.effects(EffectCursor.first(failure.last), PageReadLimits.maximum()));
                Files.write(evidence.resolve(label + "-last-effects.json"), SessionObservationCodec.encode(effects).bytes(), StandardOpenOption.CREATE_NEW);
                var outputs = await(handle.outputs(OutputCursor.first(failure.last), PageReadLimits.maximum()));
                Files.write(evidence.resolve(label + "-last-outputs.json"), SessionObservationCodec.encode(outputs).bytes(), StandardOpenOption.CREATE_NEW);
            }
            throw failure;
        }
        Files.write(evidence.resolve(label + "-turn.json"), SessionObservationCodec.encode(response).bytes(), StandardOpenOption.CREATE_NEW);
        List<String> output = new ArrayList<>();
        Optional<OutputCursor> cursor = Optional.of(OutputCursor.first(response));
        int pages = 0;
        while (cursor.isPresent()) {
            require(++pages <= 16, "OUTPUT_PAGE_BOUND");
            var page = await(handle.outputs(cursor.orElseThrow(), PageReadLimits.maximum()));
            for (var item : page.items()) {
                var content = await(handle.content(PublicMaterialRef.from(item), ContentReadOptions.of(262144)));
                if (content instanceof PublicContent.Message message)
                    for (var part : message.content()) if (part instanceof MessageContent.Text text) output.add(text.value());
            }
            cursor = cursor.orElseThrow().next(page);
        }
        return Map.of("turn", Map.of("sessionRef", session(handle.ref()), "turnId", turn.turnId()),
                "runId", response.turn().binding().executionRef().map(TurnView.ExecutionRef::id).orElse(""),
                "termination", response.turn().progress().termination().orElseThrow().reason().name(),
                "code", response.turn().progress().termination().orElseThrow().code().orElse(""),
                "outputs", output, "observationSha256", sha(SessionObservationCodec.encode(response).bytes()));
    }

    /** A real authority whose CREATE reply is delayed; no fabricated receipt or business state. */
    static final class HeldCreationAccess implements SessionAccess {
        private final SessionAccess delegate;
        private final CompletableFuture<Void> release = new CompletableFuture<>();
        final CountDownLatch accepted = new CountDownLatch(1);
        final AtomicInteger createCalls = new AtomicInteger();
        final List<String> createKeys = Collections.synchronizedList(new ArrayList<>());
        volatile SessionRef actualSession;
        HeldCreationAccess(SessionAccess delegate) { this.delegate = Objects.requireNonNull(delegate); }
        public CompletionStage<ParentScopeView> creationScope() { return delegate.creationScope(); }
        public CompletionStage<CommandReply<CommandReceipt.SessionCreated>> createSession(ParentScopeRef scope, CreateSessionRequest request, CommandKey key) {
            createCalls.incrementAndGet(); createKeys.add(key.value());
            return delegate.createSession(scope, request, key).thenCompose(reply -> {
                if (reply instanceof CommandReply.Accepted<CommandReceipt.SessionCreated> value) {
                    actualSession = value.result().sessionRef(); accepted.countDown();
                }
                return release.thenApply(ignored -> reply);
            });
        }
        public CompletionStage<CommandLookup> creationCommand(CommandLookupRef lookup) {
            return release.thenCompose(ignored -> delegate.creationCommand(lookup));
        }
        public SessionHandle session(SessionRef ref) { return delegate.session(ref); }
        void releaseOriginal() { release.complete(null); }
    }

    static Map<String, String> session(SessionRef value) { return Map.of("scope", value.scope(), "sessionId", value.sessionId()); }
    static Map<String, String> command(CommandRef value) { return Map.of("scope", value.scope(), "commandId", value.commandId()); }
    static void fields(JsonNode value, Set<String> expected) { require(value != null && value.isObject() && value.propertyNames().equals(expected), "EXACT_JSON_FIELDS"); }
    static String text(JsonNode value, String name) {
        JsonNode item = value.get(name);
        require(item != null && item.isString() && !item.stringValue().isBlank() && item.stringValue().length() <= 262144, "BOUNDED_TEXT");
        return item.stringValue();
    }
    static <R extends CommandReceipt.Result> CommandReply.Accepted<R> accepted(CommandReply<R> value) {
        require(value instanceof CommandReply.Accepted<?>, "ORIGINAL_COMMAND_NOT_ACCEPTED");
        return (CommandReply.Accepted<R>) value;
    }
    static <T> T await(CompletionStage<T> value) throws Exception { return value.toCompletableFuture().get(20, TimeUnit.SECONDS); }
    static byte[] read(Path path, int max) throws Exception {
        require(Files.isRegularFile(path, LinkOption.NOFOLLOW_LINKS) && !Files.isSymbolicLink(path), "REGULAR_INPUT_REQUIRED");
        try (var stream = Files.newInputStream(path, StandardOpenOption.READ, LinkOption.NOFOLLOW_LINKS)) {
            byte[] value = stream.readNBytes(max + 1); require(value.length <= max, "INPUT_BOUND"); return value;
        }
    }
    static void write(Path path, Object value) throws Exception { Files.write(path, JSON.writeValueAsBytes(value), StandardOpenOption.CREATE_NEW); }
    static String sha(String value) { return sha(value.getBytes(StandardCharsets.UTF_8)); }
    static String sha(byte[] value) {
        try { return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(value)); }
        catch (NoSuchAlgorithmException impossible) { throw new IllegalStateException(impossible); }
    }
    static void require(boolean value, String code) { if (!value) throw new IllegalStateException(code); }
}
