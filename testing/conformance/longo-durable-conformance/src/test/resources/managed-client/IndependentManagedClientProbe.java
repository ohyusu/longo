import java.util.Locale;
import io.github.ohyusu.longo.api.content.MessageContent;
import io.github.ohyusu.longo.api.session.*;
import io.github.ohyusu.longo.client.AgentClient;
import io.github.ohyusu.longo.client.ClientOptions;
import java.net.URI;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Properties;
import java.util.UUID;
import java.util.concurrent.CompletionStage;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;

/** Compiled with API/Protocol/Client; execution adds Protocol's declared jackson-core library. */
public final class IndependentManagedClientProbe {
    public static void main(String[] args) throws Exception {
        if (System.getenv().keySet().stream().anyMatch(name -> name.startsWith("LONGO_") || name.startsWith("PG"))) {
            throw new AssertionError("HTTP consumer inherited database or host configuration");
        }
        for (String forbidden : List.of(
                "io.github.ohyusu.longo.core.AgentRunnerOptions",
                "io.github.ohyusu.longo.durable.postgres.PostgresSessionAuthority",
                "org.postgresql.ds.PGSimpleDataSource")) {
            try {
                Class.forName(forbidden);
                throw new AssertionError("Consumer leaked implementation dependency: " + forbidden);
            } catch (ClassNotFoundException expected) { }
        }
        Path stateFile = Path.of(args[3]);
        try (AgentClient client = AgentClient.open(ClientOptions.of(URI.create(args[0]), () -> "token-a",
                "managed-test-issuer", "managed-test-user-" + args[1], ClientOptions.ActorKind.HUMAN,
                Duration.ofSeconds(5), 4_194_304, 16_777_216))) {
            if (args[2].equals("enqueue")) enqueue(client, stateFile);
            else if (args[2].equals("consume")) consume(client, stateFile);
            else throw new IllegalArgumentException("Unknown mode");
        }
        System.out.println("TYPED_CLIENT_" + args[2].toUpperCase(Locale.ROOT) + "_PASSED");
    }

    private static void enqueue(AgentClient client, Path stateFile) throws Exception {
        ParentScopeRef parent = ParentScopeRef.of(await(client.creationScope()).scope());
        CommandKey createKey = key();
        CommandLookupRef retainedCreate = client.creationLookup(parent, createKey);
        var created = accepted(await(client.createSession(parent, CreateSessionRequest.defaults(), createKey)));
        require(created.lookupRef().equals(retainedCreate), "Creation lookup changed");
        SessionRef session = created.result().sessionRef();
        SessionHandle detached = client.session(session);
        CommandKey submitKey = key();
        var inFlight = detached.submit(SubmitRequest.text("typed-client-first"), submitKey);
        detached.close();
        var submitted = accepted(await(inFlight));
        try {
            detached.snapshot();
            throw new AssertionError("Detached handle still allowed a new read");
        } catch (ReadFailure expected) {
            require(expected.reason() == ReadFailure.Reason.DETACHED, "Wrong detach reason");
        }
        try (SessionHandle fresh = client.session(session)) {
            require(await(fresh.command(submitKey)).commandView().orElseThrow().receipt().equals(submitted.receipt()),
                    "Closing a borrowed handle changed the admitted command");
        }
        Properties state = new Properties();
        state.setProperty("parent", parent.value());
        state.setProperty("createKey", createKey.value());
        state.setProperty("createCommand", created.receipt().commandRef().commandId());
        state.setProperty("scope", session.scope());
        state.setProperty("session", session.sessionId());
        state.setProperty("submitKey", submitKey.value());
        state.setProperty("submitCommand", submitted.receipt().commandRef().commandId());
        state.setProperty("turn", submitted.result().turnRef().turnId());
        try (var out = Files.newOutputStream(stateFile)) { state.store(out, "Original consumer-owned identities"); }
    }

    private static void consume(AgentClient client, Path stateFile) throws Exception {
        Properties state = new Properties();
        try (var in = Files.newInputStream(stateFile)) { state.load(in); }
        SessionRef session = SessionRef.of(state.getProperty("scope"), state.getProperty("session"));
        CommandLookupRef creation = CommandLookupRef.of(state.getProperty("parent"), CommandKey.of(state.getProperty("createKey")));
        CommandReceipt createReceipt = await(client.creationCommand(creation)).commandView().orElseThrow().receipt();
        require(createReceipt.commandRef().commandId().equals(state.getProperty("createCommand")), "Creation receipt replaced across JVM restart");
        require(((CommandReceipt.SessionCreated) createReceipt.result()).sessionRef().equals(session), "Creation target changed");
        try (SessionHandle handle = client.session(session)) {
            CommandKey originalKey = CommandKey.of(state.getProperty("submitKey"));
            CommandReceipt original = await(handle.command(originalKey)).commandView().orElseThrow().receipt();
            require(original.commandRef().commandId().equals(state.getProperty("submitCommand")), "Submit receipt replaced across JVM restart");
            TurnRef first = TurnRef.of(session, state.getProperty("turn"));
            require(((CommandReceipt.TurnAccepted) original.result()).turnRef().equals(first), "Turn identity changed");
            TurnResponse firstRead = completed(handle, first);
            // Repeated current reads may advance observedAt while reusing the same immutable prefix.
            TurnResponse repeated = await(handle.turn(first));
            require(firstRead.readCut().samePrefix(repeated.readCut()), "Stable terminal prefix changed unexpectedly");
            assertOutputs(handle, repeated, "A:first:1200");
            require(repeated.turn().effects().coverage() == TurnView.EffectCollection.Coverage.PARTIAL,
                    "Covered effects must not claim a complete external-work inventory");
            require(repeated.turn().effects().knownApplied() == 1, "Actual SQL read was not observed");
            var effectPage = await(handle.effects(EffectCursor.first(repeated), PageReadLimits.maximum()));
            require(effectPage.items().size() == 1, "Expected exactly the original SQL read operation");
            var effect = effectPage.items().get(0);
            require(effect.effectKind() == EffectObservation.EffectKind.READ
                    && effect.effectKnowledge() == EffectObservation.EffectKnowledge.APPLIED
                    && effect.dispatchKnowledge() == EffectObservation.DispatchKnowledge.ACKNOWLEDGED,
                    "SQL read knowledge or dispatch evidence changed");
            require(effect.evidenceRefs().size() == 1, "Actual read evidence is missing");
            var proof = await(handle.content(PublicMaterialRef.of(effect.evidenceRefs().get(0),
                    PublicMaterialRef.Kind.EFFECT_EVIDENCE), ContentReadOptions.of(16_384)));
            require(proof instanceof PublicContent.EffectEvidence, "Wrong public effect material type");
            var evidence = ((PublicContent.EffectEvidence) proof).evidence();
            require(evidence.operationRef().equals(effect.operationRef()) && evidence.basis() == EffectEvidence.Basis.READ_RESULT,
                    "Public proof is not bound to the original SQL read");

            SessionSnapshot snapshot = await(handle.snapshot());
            SnapshotPageRef commandsRef = SnapshotPageRef.first(snapshot, SnapshotPageRef.Collection.COMMANDS);
            SnapshotPage oldCommands = await(handle.snapshotPage(commandsRef));
            require(oldCommands instanceof SnapshotPage.Commands, "Wrong command page type");
            require(((SnapshotPage.Commands) oldCommands).items().stream().anyMatch(v -> v.receipt().equals(original)), "Snapshot lost original receipt");
            SnapshotPage turns = await(handle.snapshotPage(SnapshotPageRef.first(snapshot, SnapshotPageRef.Collection.TURNS)));
            require(turns instanceof SnapshotPage.Turns && ((SnapshotPage.Turns) turns).items().size() == 1, "Wrong fixed Turn page");
            SnapshotPage interactions = await(handle.snapshotPage(SnapshotPageRef.first(snapshot, SnapshotPageRef.Collection.INTERACTIONS)));
            require(interactions instanceof SnapshotPage.Interactions && ((SnapshotPage.Interactions) interactions).items().isEmpty(), "Wrong empty Interaction page");
            EventCursor tail = EventCursor.after(snapshot);
            var second = accepted(await(handle.submit(SubmitRequest.text("typed-client-second"), key())));
            assertOutputs(handle, completed(handle, second.result().turnRef()), "A:second:3400");
            require(oldCommands.equals(await(handle.snapshotPage(commandsRef))), "Fixed snapshot changed after subsequent command");
            EventPage events = await(handle.events(tail, PageReadLimits.maximum()));
            require(!events.events().isEmpty(), "Snapshot tail omitted subsequent facts");
            require(events.events().stream().anyMatch(e -> e.subject().commandRef().map(second.receipt().commandRef()::equals).orElse(false)),
                    "Event page lost second command identity");
            require(await(handle.events(tail.next(events), PageReadLimits.maximum())).events().isEmpty(), "Caught-up tail replayed facts");
            try {
                await(handle.interaction(InteractionRef.of(first, "missing-interaction")));
                throw new AssertionError("Missing Interaction fabricated as present");
            } catch (ExecutionException failure) {
                require(failure.getCause() instanceof ReadFailure, "Untyped observation failure");
                ReadFailure read = (ReadFailure) failure.getCause();
                require(read.reason() == ReadFailure.Reason.AUTHORITY_ERROR
                        && read.errorDeclaration().orElseThrow().code().equals("NOT_FOUND"), "Wrong missing Interaction error");
            }
            require(await(handle.command(originalKey)).commandView().orElseThrow().receipt().equals(original),
                    "Read error changed known original receipt");
        }
    }

    private static TurnResponse completed(SessionHandle handle, TurnRef turn) throws Exception {
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(25);
        while (System.nanoTime() < deadline) {
            TurnResponse value = await(handle.turn(turn));
            if (value.turn().progress().state() == TurnView.Progress.State.TERMINAL) {
                require(value.turn().progress().termination().orElseThrow().reason() == TurnView.Termination.Reason.COMPLETED,
                        "Real Turn did not complete successfully");
                return value;
            }
            Thread.sleep(30);
        }
        throw new AssertionError("Actual worker did not complete bounded Turn");
    }

    private static void assertOutputs(SessionHandle handle, TurnResponse turn, String expected) throws Exception {
        OutputCursor cursor = OutputCursor.first(turn);
        List<String> messages = new ArrayList<>();
        int tools = 0;
        int count = 0;
        for (int pageNumber = 0; pageNumber < 100; pageNumber++) {
            OutputPage page = await(handle.outputs(cursor, PageReadLimits.maximum()));
            for (OutputRef output : page.items()) {
                PublicContent value = await(handle.content(PublicMaterialRef.from(output), ContentReadOptions.of(16_777_216)));
                if (value instanceof PublicContent.Message message) {
                    require(message.content().size() == 1 && message.content().get(0) instanceof MessageContent.Text,
                            "Unexpected message shape; no implicit text coercion");
                    messages.add(((MessageContent.Text) message.content().get(0)).value());
                } else if (value instanceof PublicContent.ToolResult tool) {
                    require(tool.payload().requireTextOnly().equals(expected), "Actual tool payload differs from SQL fixture");
                    tools++;
                }
                else throw new AssertionError("Unexpected output kind");
                count++;
            }
            var next = cursor.next(page);
            if (next.isEmpty()) break;
            cursor = next.orElseThrow();
            require(pageNumber < 99, "Unbounded page chain");
        }
        require(count == turn.turn().outputs().count(), "Output collection incomplete");
        // The tool proposal has an explicit empty text message; it must survive the
        // public projection instead of being dropped or conflated with absent content.
        require(messages.equals(List.of("", expected)) && tools == 1 && count == 3, "Actual output mismatch");
    }

    private static CommandKey key() { return CommandKey.of(UUID.randomUUID().toString()); }
    private static <T> T await(CompletionStage<T> stage) throws Exception { return stage.toCompletableFuture().get(8, TimeUnit.SECONDS); }
    private static <R extends CommandReceipt.Result> CommandReply.Accepted<R> accepted(CommandReply<R> reply) {
        if (reply instanceof CommandReply.Accepted<R> accepted) return accepted;
        throw new AssertionError("Expected admitted command, received " + reply);
    }
    private static void require(boolean condition, String message) { if (!condition) throw new AssertionError(message); }
}
