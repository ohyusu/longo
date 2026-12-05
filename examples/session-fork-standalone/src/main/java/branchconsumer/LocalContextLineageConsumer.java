package branchconsumer;

import io.github.ohyusu.longo.api.Agent;
import io.github.ohyusu.longo.api.identity.MessageId;
import io.github.ohyusu.longo.api.message.AgentMessage;
import io.github.ohyusu.longo.api.message.MessageRole;
import io.github.ohyusu.longo.api.model.*;
import io.github.ohyusu.longo.api.profile.EffectiveProfile;
import io.github.ohyusu.longo.api.session.*;
import io.github.ohyusu.longo.api.wire.CommandIntentInput;
import io.github.ohyusu.longo.client.AgentClient;
import io.github.ohyusu.longo.client.ClientOptions;
import io.github.ohyusu.longo.harness.AgentHarness;
import io.github.ohyusu.longo.harness.HarnessAgent;
import io.github.ohyusu.longo.harness.context.ContextRetrievalBinding;
import io.github.ohyusu.longo.harness.context.ContextRetrievedDocument;
import io.github.ohyusu.longo.harness.session.ContextOptions;
import io.github.ohyusu.longo.harness.session.MemoryOptions;
import io.github.ohyusu.longo.http.*;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.*;
import java.util.concurrent.*;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Consumer;

/** Public installed-JAR consumer: retained Context history, fork, and current source revocation. */
public final class LocalContextLineageConsumer {
    private static final String FACT = "retained source fact 2026-10-30";
    private static final Set<SessionPrincipal.Permission> PERMISSIONS = Set.copyOf(EnumSet.allOf(SessionPrincipal.Permission.class));
    private static final CommandIntentInput.IntentActor ACTOR = new CommandIntentInput.IntentActor(
            "lineage-consumer", "owner", CommandIntentInput.ActorKind.HUMAN);
    private static final Set<SessionEndpoint.Operation> COMMANDS = Set.of(
            SessionEndpoint.Operation.CREATE_SESSION, SessionEndpoint.Operation.SUBMIT,
            SessionEndpoint.Operation.PREPARE_CONTEXT, SessionEndpoint.Operation.FORK_SESSION);

    public static void main(String[] args) throws Exception {
        if (args.length != 1) throw new IllegalArgumentException("Provide one new evidence directory");
        Path output = Path.of(args[0]).toAbsolutePath();
        Files.createDirectories(output.getParent());
        Files.createDirectory(output);
        try {
            Map<String, Object> result = exercise(output);
            saveJson(output.resolve("result.json"), result);
            System.out.println("PASS: installed JARs; real HTTP Context adoption, lineage fork, source revocation and original receipt observation");
        } catch (Exception | AssertionError failure) {
            saveJson(output.resolve("failure.json"), Map.of("passed", false,
                    "exception", failure.getClass().getName(), "message", String.valueOf(failure.getMessage())));
            throw failure;
        }
    }

    private static Map<String, Object> exercise(Path output) throws Exception {
        var documentAllowed = new AtomicBoolean(true);
        var providerEntries = new AtomicInteger();
        var retrievalReads = new AtomicInteger();
        var httpCommands = new AtomicInteger();
        var forkCommands = new AtomicInteger();
        var requests = new CopyOnWriteArrayList<ModelRequest>();
        var providerFacts = new CopyOnWriteArrayList<Map<String, Object>>();
        var commandFacts = new CopyOnWriteArrayList<Map<String, Object>>();
        var firstEntered = new CompletableFuture<Void>();
        var firstResponse = new CompletableFuture<ModelResponse>();
        var blockedObservation = new AtomicReference<TurnRef>();
        var binding = new ContextRetrievalBinding("records", "generation-1", query -> true,
                query -> {
                    retrievalReads.incrementAndGet();
                    return CompletableFuture.completedFuture(List.of(new ContextRetrievedDocument(
                            "record", "version-1", FACT, Optional.empty())));
                }, (query, document) -> documentAllowed.get(), (query, document) -> 1.0);
        var context = ContextOptions.of(
                List.of(new ContextOptions.SummaryPolicy("summary", "generation-1", "Summarize", policy -> true)),
                List.of(new ContextOptions.RetrievalPolicy("retrieve", "generation-1", List.of(binding), policy -> true)));
        AgentModel model = new AgentModel() {
            public String id() { return "public-lineage-oracle"; }
            public ModelCapabilities capabilities() { return ModelCapabilities.minimal(); }
            public CompletionStage<ModelResponse> generate(ModelRequest request, ModelCallContext call,
                    Consumer<ModelStreamEvent> sink) {
                int number = providerEntries.incrementAndGet();
                requests.add(request);
                providerFacts.add(Map.of("entry", number, "runId", call.runId().value(),
                        "providerTurnId", call.turnId().value(), "messages", request.messages().stream().map(message -> Map.of(
                                "id", message.id().value(), "role", message.role().name(), "text", message.requireTextOnly())).toList()));
                if (number == 1) {
                    firstEntered.complete(null);
                    return firstResponse;
                }
                return CompletableFuture.completedFuture(response(number));
            }
        };
        var result = new LinkedHashMap<String, Object>();
        result.put("schema", "cfa.context-lineage-public-consumer/1");
        result.put("scope", "Local authority over real loopback HTTP; installed JARs; deterministic application model");
        try (var owner = HarnessAgent.builder(Agent.builder().id("public-lineage-agent").instructions("Answer").model(model).build(), AgentHarness.builder().build())
                .memory(MemoryOptions.enabled())
                .context(context)
                .forks(new EffectiveProfile.ForkLimits(3, 4096, 4096, 4_194_304))
                .build()) {
            try {
                var endpoint = new LocalSessionEndpoint(owner, "tenant", "app");
                SessionEndpoint recordedEndpoint = (principal, request, current) -> {
                    var reply = endpoint.handle(principal, request, current);
                    if (COMMANDS.contains(request.operation())) {
                        int sequence = httpCommands.incrementAndGet();
                        if (request.operation() == SessionEndpoint.Operation.FORK_SESSION) forkCommands.incrementAndGet();
                        String name = String.format(Locale.ROOT, "command-%02d-%s.json", sequence, request.operation().name().toLowerCase(Locale.ROOT));
                        try { Files.write(output.resolve(name), reply.body()); }
                        catch (java.io.IOException failure) { throw new java.io.UncheckedIOException(failure); }
                        commandFacts.add(Map.of("operation", request.operation().name(), "key", request.key().orElse(""),
                                "status", reply.status(), "responseFile", name));
                    }
                    var blocked = blockedObservation.get();
                    if (request.operation() == SessionEndpoint.Operation.CONTEXT_WORK) {
                        try { Files.write(output.resolve("context-work.json"), reply.body()); }
                        catch (java.io.IOException failure) { throw new java.io.UncheckedIOException(failure); }
                    }
                    if (blocked != null && request.operation() == SessionEndpoint.Operation.TURN
                            && request.sessionId().filter(blocked.sessionRef().sessionId()::equals).isPresent()
                            && request.turnId().filter(blocked.turnId()::equals).isPresent()) {
                        try { Files.write(output.resolve("blocked-turn.json"), reply.body()); }
                        catch (java.io.IOException failure) { throw new java.io.UncheckedIOException(failure); }
                    }
                    return reply;
                };
                try (var server = new SessionHttpServer(recordedEndpoint,
                        token -> token.equals("consumer-credential") ? Optional.of(new SessionPrincipal(
                                "tenant", "app", ACTOR, "sha256:" + "7".repeat(64), PERMISSIONS)) : Optional.empty(),
                        new InetSocketAddress("127.0.0.1", 0), 8, 32);
                     var client = AgentClient.open(ClientOptions.of(server.uri(), () -> "consumer-credential",
                             ACTOR.issuerId(), ACTOR.subjectId(), ClientOptions.ActorKind.HUMAN,
                             Duration.ofSeconds(10), 4_194_304, 1_048_576))) {
                    var parent = ParentScopeRef.of(await(client.creationScope()).scope());
                    var created = accepted(await(client.createSession(parent, CreateSessionRequest.defaults(), CommandKey.of("source"))));
                    try (var source = client.session(created.result().sessionRef())) {
                        result.put("sourceSession", sessionRef(source.ref()));
                        var origin = accepted(await(source.submit(SubmitRequest.text("origin"), CommandKey.of("origin"))));
                        result.put("originTurn", turnRef(origin.result().turnRef()));
                        firstEntered.get(10, TimeUnit.SECONDS);
                        var state = await(source.contextState());
                        var prepared = accepted(await(source.prepareContext(new ContextPreparationRequest.Retrieval(
                                origin.result().turnRef(), state.contextRevision(), state.committedHistoryHead(), "retrieve",
                                Optional.empty(), "find original record", 1), CommandKey.of("retrieve"))));
                        result.put("preparationCommand", commandRef(prepared.receipt().commandRef()));
                        var work = prepared(source, prepared.receipt().commandRef());
                        require(retrievalReads.get() == 1, "Preparation must perform one original source read");
                        var candidate = work.candidate().orElseThrow();
                        firstResponse.complete(response(1));
                        completed(source, origin.result().turnRef());

                        var derive = accepted(await(source.submit(SubmitRequest.text("derive").withContext(new ContextUse(
                                prepared.receipt().commandRef(), candidate.materialRef(), candidate.baseContextRevision())), CommandKey.of("derive"))));
                        result.put("derivedTurn", turnRef(derive.result().turnRef()));
                        completed(source, derive.result().turnRef());
                        require(providerEntries.get() == 2, "Two original source Turns must call the provider twice");
                        require(requests.get(1).messages().stream().anyMatch(message -> message.requireTextOnly().contains(FACT)),
                                "Derived provider request must contain the adopted retrieval material");
                        var adopted = await(source.contextWork(prepared.receipt().commandRef()));
                        require(adopted.adoptions().stream().anyMatch(value -> value.turn().equals(derive.result().turnRef())),
                                "Original preparation must record adoption by the derived Turn");
                        long cut = await(source.snapshot()).historyHead();
                        result.put("sourceCut", cut);

                        var suffix = accepted(await(source.submit(SubmitRequest.text("source-after-cut"), CommandKey.of("source-after-cut"))));
                        result.put("sourceSuffixTurn", turnRef(suffix.result().turnRef()));
                        completed(source, suffix.result().turnRef());
                        long sourceHead = await(source.snapshot()).historyHead();
                        result.put("sourceHeadAfterSuffix", sourceHead);
                        require(sourceHead > cut && providerEntries.get() == 3, "Source suffix must be real committed work after the selected cut");
                        var forkRequest = new ForkSessionRequest(source.ref(), new ForkSessionRequest.Prefix(cut), CreateSessionRequest.defaults());
                        var fork = accepted(await(client.forkSession(parent, forkRequest, CommandKey.of("lineage-fork"))));
                        result.put("forkCommand", commandRef(fork.receipt().commandRef()));
                        require(fork.result().targetInitialHistoryHead() == cut, "Fork must publish the selected original prefix");
                        require(providerEntries.get() == 3 && retrievalReads.get() == 1, "Fork must reuse original facts without provider or retrieval replay");
                        var targetRef = fork.result().sessionRef();
                        result.put("targetSession", sessionRef(targetRef));
                        TurnRef blockedRef;
                        long inheritedHead;
                        try (var target = client.session(targetRef)) {
                            require(await(target.snapshot()).collections().turns().count() == 0, "Inherited history must not become new execution obligations");
                            var inherited = accepted(await(target.submit(SubmitRequest.text("target-next"), CommandKey.of("target-next"))));
                            result.put("targetContinuationTurn", turnRef(inherited.result().turnRef()));
                            completed(target, inherited.result().turnRef());
                            require(providerEntries.get() == 4, "Target continuation must execute one new provider call");
                            var targetRequest = requests.get(3);
                            require(targetRequest.messages().stream().anyMatch(message -> message.id().equals(MessageId.of("lineage-answer-2"))),
                                    "Target must retain the original derived assistant message identity");
                            var users = targetRequest.messages().stream().filter(message -> message.role() == MessageRole.USER)
                                    .map(AgentMessage::requireTextOnly).toList();
                            require(users.containsAll(List.of("origin", "derive", "target-next")) && !users.contains("source-after-cut"),
                                    "Target request must contain only the selected source prefix and its own new input");
                            inheritedHead = await(target.snapshot()).historyHead();
                            result.put("targetHeadBeforeRevocation", inheritedHead);

                            documentAllowed.set(false);
                            var blocked = accepted(await(target.submit(SubmitRequest.text("blocked-after-revocation"), CommandKey.of("blocked"))));
                            blockedRef = blocked.result().turnRef();
                            blockedObservation.set(blockedRef);
                            result.put("blockedTurn", turnRef(blockedRef));
                            var terminal = settled(target, blockedRef);
                            var termination = terminal.progress().termination().orElseThrow();
                            result.put("blockedReason", termination.reason().name());
                            result.put("blockedCode", termination.code().orElse(""));
                            require(termination.reason() == TurnView.Termination.Reason.FAILED
                                            && termination.code().orElse("").equals("context.source-invalidated"),
                                    "Revoked inherited source must fail with context.source-invalidated");
                            require(providerEntries.get() == 4 && retrievalReads.get() == 1,
                                    "Revocation must be checked before another provider entry and cannot replay retrieval");
                            require(await(target.command(CommandKey.of("blocked"))).commandView().orElseThrow().receipt().equals(blocked.receipt()),
                                    "Failed execution must preserve its original accepted Turn receipt");
                        }

                        require(await(source.snapshot()).historyHead() == sourceHead, "Target execution and revocation must preserve the source journal head");
                        require(await(source.command(CommandKey.of("derive"))).commandView().orElseThrow().receipt().equals(derive.receipt()),
                                "Original source admission must remain observable after source revocation");
                        var afterRevocation = await(source.contextWork(prepared.receipt().commandRef()));
                        require(afterRevocation.preparation().equals(prepared.receipt()) && afterRevocation.execution() == ContextWorkResponse.Execution.SUCCEEDED,
                                "Current source revocation must preserve original successful preparation facts");
                        require(afterRevocation.adoptions().stream().anyMatch(value -> value.turn().equals(derive.result().turnRef())),
                                "Current source revocation must preserve original adoption history");
                        require(await(client.creationCommand(fork.lookupRef())).commandView().orElseThrow().receipt().equals(fork.receipt()),
                                "Original parent lookup must still return the same fork receipt");
                        require(accepted(await(client.forkSession(parent, forkRequest, CommandKey.of("lineage-fork")))).receipt().equals(fork.receipt()),
                                "Explicit same-key replay must return the original fork identity");
                        try (var reopened = client.session(targetRef)) {
                            require(await(reopened.snapshot()).historyHead() >= inheritedHead, "Reopening a borrowed handle must retain committed target history");
                            require(await(reopened.turn(blockedRef)).turn().progress().state() == TurnView.Progress.State.TERMINAL,
                                    "Reopened handle must observe the original blocked Turn");
                        }
                        require(providerEntries.get() == 4 && retrievalReads.get() == 1 && forkCommands.get() == 2,
                                "Readback and same-key recovery cannot start new provider or retrieval work");
                        result.put("oracles", List.of("retrieval-actually-adopted", "original-derived-message-identity", "selected-prefix-only",
                                "no-copied-execution", "no-retrieval-replay", "current-source-revocation-before-provider",
                                "accepted-blocked-turn-preserved", "original-preparation-and-adoption-preserved", "source-journal-preserved",
                                "original-fork-key-and-receipt", "borrowed-handle-reopen"));
                    }
                }
            } finally { firstResponse.complete(response(1)); }
        } finally {
            result.put("providerEntries", providerEntries.get());
            result.put("retrievalReads", retrievalReads.get());
            result.put("forkHttpEntries", forkCommands.get());
            result.put("httpCommandEntries", httpCommands.get());
            saveJson(output.resolve("provider-requests.json"), providerFacts);
            saveJson(output.resolve("http-commands.json"), commandFacts);
            saveJson(output.resolve("trace.json"), result);
        }
        result.put("passed", true);
        return result;
    }

    private static ContextWorkResponse prepared(SessionHandle session, CommandRef command) throws Exception {
        long end = System.nanoTime() + TimeUnit.SECONDS.toNanos(12);
        do {
            var value = await(session.contextWork(command));
            if (value.execution() == ContextWorkResponse.Execution.SUCCEEDED) return value;
            if (value.execution() == ContextWorkResponse.Execution.FAILED || value.execution() == ContextWorkResponse.Execution.CANCELLED)
                throw new AssertionError("Retrieval preparation failed: " + value.failureCode().orElse("unknown"));
            Thread.sleep(5);
        } while (System.nanoTime() < end);
        throw new AssertionError("Retrieval preparation did not settle");
    }

    private static TurnView settled(SessionHandle session, TurnRef turn) throws Exception {
        long end = System.nanoTime() + TimeUnit.SECONDS.toNanos(12);
        do {
            var value = await(session.turn(turn)).turn();
            if (value.progress().state() == TurnView.Progress.State.TERMINAL) return value;
            Thread.sleep(5);
        } while (System.nanoTime() < end);
        throw new AssertionError("Turn did not settle");
    }

    private static void completed(SessionHandle session, TurnRef turn) throws Exception {
        var value = settled(session, turn);
        require(value.progress().termination().orElseThrow().reason() == TurnView.Termination.Reason.COMPLETED,
                "Turn must complete: " + value.progress().termination().orElseThrow().reason());
    }

    private static ModelResponse response(int number) {
        return ModelResponse.completed(AgentMessage.assistant(MessageId.of("lineage-answer-" + number), "answer " + number, List.of()));
    }
    private static Map<String, Object> sessionRef(SessionRef ref) { return Map.of("scope", ref.scope(), "sessionId", ref.sessionId()); }
    private static Map<String, Object> turnRef(TurnRef ref) { return Map.of("session", sessionRef(ref.sessionRef()), "turnId", ref.turnId()); }
    private static Map<String, Object> commandRef(CommandRef ref) { return Map.of("scope", ref.scope(), "commandId", ref.commandId()); }
    private static <T> T await(CompletionStage<T> future) throws Exception { return future.toCompletableFuture().get(15, TimeUnit.SECONDS); }
    private static <R extends CommandReceipt.Result> CommandReply.Accepted<R> accepted(CommandReply<R> reply) {
        if (reply instanceof CommandReply.Accepted<R> value) return value;
        throw new AssertionError("Expected verified acceptance, got " + reply.getClass().getName());
    }
    private static void require(boolean condition, String message) { if (!condition) throw new AssertionError(message); }
    private static void saveJson(Path path, Object value) throws java.io.IOException { Files.writeString(path, json(value) + "\n", StandardCharsets.UTF_8); }
    private static String json(Object value) {
        if (value instanceof Map<?, ?> map) return map.entrySet().stream().map(entry -> json(String.valueOf(entry.getKey())) + ":" + json(entry.getValue()))
                .collect(java.util.stream.Collectors.joining(",", "{", "}"));
        if (value instanceof Collection<?> values) return values.stream().map(LocalContextLineageConsumer::json)
                .collect(java.util.stream.Collectors.joining(",", "[", "]"));
        if (value instanceof Number || value instanceof Boolean) return value.toString();
        if (!(value instanceof String text)) throw new IllegalArgumentException("Unsupported evidence value: " + value);
        var out = new StringBuilder("\"");
        for (int i = 0; i < text.length(); i++) {
            char c = text.charAt(i);
            if (c == '"' || c == '\\') out.append('\\').append(c);
            else if (c < 0x20) out.append(String.format(Locale.ROOT, "\\u%04x", (int)c));
            else out.append(c);
        }
        return out.append('"').toString();
    }
}
