package example.managedsummary;

import io.github.ohyusu.longo.api.profile.EffectiveProfile;
import java.security.MessageDigest;
import java.util.HexFormat;
import io.github.ohyusu.longo.api.content.MessageContent;
import io.github.ohyusu.longo.api.session.*;
import io.github.ohyusu.longo.api.wire.*;
import io.github.ohyusu.longo.client.AgentClient;
import io.github.ohyusu.longo.client.ClientOptions;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.nio.file.*;
import java.time.Duration;
import java.util.*;
import java.util.concurrent.*;
import java.util.function.Predicate;
import tools.jackson.core.StreamReadConstraints;
import tools.jackson.core.StreamReadFeature;
import tools.jackson.core.json.JsonFactory;
import tools.jackson.databind.DeserializationFeature;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

/** Independent HTTP consumer. The server owns every command, native Run and source execution. */
public final class ManagedSummaryClient {
    private static final JsonMapper JSON = JsonMapper.builder(JsonFactory.builder()
            .enable(StreamReadFeature.STRICT_DUPLICATE_DETECTION)
            .streamReadConstraints(StreamReadConstraints.builder().maxDocumentLength(1_048_576)
                    .maxNestingDepth(32).maxStringLength(262144).build()).build())
            .enable(DeserializationFeature.FAIL_ON_TRAILING_TOKENS).build();
    private ManagedSummaryClient() {}

    public static void main(String[] args) throws Exception {
        require(args.length == 3 || args.length == 4, "exercise CONFIG NEW_EVIDENCE | verify CONFIG ORIGINAL_EVIDENCE NEW_RESULT");
        JsonNode config = JSON.readTree(read(Path.of(args[1]), 65536));
        require(config.propertyNames().equals(Set.of("schema", "sessionBaseUri", "credentialFile", "issuerId",
                "subjectId", "policyId", "commandPrefix", "controlDirectory")), "CONFIG_FIELDS");
        require(text(config, "schema").equals("example.managed-context-http/1"), "CONFIG_SCHEMA");
        String credential = new String(read(Path.of(text(config, "credentialFile")), 16384), StandardCharsets.UTF_8).strip();
        var options = ClientOptions.of(URI.create(text(config, "sessionBaseUri")), () -> credential,
                text(config, "issuerId"), text(config, "subjectId"), ClientOptions.ActorKind.SERVICE,
                Duration.ofSeconds(20), 4194304, 1048576);
        try (AgentClient client = AgentClient.open(options)) {
            if (args[0].equals("exercise") && args.length == 3) exercise(client, config, Path.of(args[2]));
            else if (args[0].equals("verify") && args.length == 4) verify(client, config, Path.of(args[2]), Path.of(args[3]));
            else throw new IllegalArgumentException("EXACT_MODE_ARGUMENTS_REQUIRED");
        }
    }

    private static void exercise(AgentClient client, JsonNode config, Path evidence) throws Exception {
        Files.createDirectory(evidence);
        Path control = Path.of(text(config, "controlDirectory"));
        String prefix = text(config, "commandPrefix"), policy = text(config, "policyId");
        var parent = await(client.creationScope());
        write(evidence.resolve("parent.json"), SessionObservationCodec.encode(parent).bytes());
        var creation = accepted(await(client.createSession(ParentScopeRef.of(parent.scope()),
                CreateSessionRequest.defaults(), key(prefix, "create"))));
        write(evidence.resolve("create-receipt.json"), CommandReceiptCodec.encode(creation.receipt()).bytes());
        var profile = creation.receipt().effectiveProfile().value();
        require(profile.contextCapabilities().orElseThrow().policies().equals(List.of(
                new EffectiveProfile.ContextPolicy(ContextPreparationRequest.Kind.SUMMARY, policy))),
                "EXACT_SUMMARY_ONLY_POLICY_REQUIRED");
        require(profile.capabilities().equals(List.of(EffectiveProfile.Capability.CONTEXT,
                EffectiveProfile.Capability.TURN_PUBLICATION)), "EXACT_SUMMARY_PUBLICATION_CAPABILITIES_REQUIRED");
        require(profile.limits().session().maxSessionUpdates() == 0
                && profile.limits().session().maxSessionPauseCauses() == 0, "NO_SESSION_CONTROLS_REQUIRED");
        require(profile.execution() instanceof EffectiveProfile.PgExecution, "MANAGED_PROFILE_REQUIRED");
        var ref = creation.result().sessionRef();
        json(evidence.resolve("original.json"), Map.of("schema", "example.managed-context-original/1",
                "parentScope", parent.scope(), "scope", ref.scope(), "sessionId", ref.sessionId(), "commandPrefix", prefix));
        try (SessionHandle session = client.session(ref)) {
            var origin = submit(session, prefix, "origin", SubmitRequest.text("MANAGED_SUMMARY origin"), evidence);
            waitFile(control.resolve("origin-entered"));
            var cut = await(session.contextState());
            var request = new ContextPreparationRequest.Summary(origin.result().turnRef(), cut.contextRevision(),
                    cut.committedHistoryHead(), policy, Optional.empty(), 1024);
            // All eight exchanges retain one original command key and exact intent.
            List<CompletionStage<CommandReply<CommandReceipt.ContextWorkAccepted>>> pending = new ArrayList<>();
            for (int i = 0; i < 8; i++) pending.add(session.prepareContext(request, key(prefix, "prepare")));
            CommandReceipt preparation = null;
            for (var stage : pending) {
                var receipt = accepted(await(stage)).receipt();
                if (preparation == null) preparation = receipt;
                else require(preparation.equals(receipt), "CONCURRENT_ORIGINAL_RECEIPT_CHANGED");
            }
            write(evidence.resolve("prepare-receipt.json"), CommandReceiptCodec.encode(preparation).bytes());
            waitFile(control.resolve("summary-entered"));
            require(await(session.contextWork(preparation.commandRef())).execution() == ContextWorkResponse.Execution.RUNNING,
                    "ORIGINAL_SUMMARY_MUST_STILL_BE_RUNNING");
            release(control.resolve("origin-release"));
            var published = waitTurn(session, origin.result().turnRef(), value -> value.turn().publication()
                    .filter(p -> p.state() == TurnView.Publication.State.SEALED).isPresent(), evidence, "origin-published");
            var seal = (TurnView.Publication.Sealed) published.turn().publication().orElseThrow();
            require(seal.foregroundResult().reason() == TurnView.Publication.Reason.COMPLETED, "FOREGROUND_COMPLETION_REQUIRED");
            require(published.turn().progress().state() == TurnView.Progress.State.RUNNING, "PUBLICATION_MUST_PRECEDE_SETTLEMENT");
            var successor = submit(session, prefix, "successor", SubmitRequest.text("MANAGED_SUMMARY successor"), evidence);
            completed(session, successor.result().turnRef(), evidence, "successor");
            require(await(session.contextWork(preparation.commandRef())).execution() == ContextWorkResponse.Execution.RUNNING,
                    "SUCCESSOR_MUST_FINISH_WHILE_SUMMARY_PENDING");
            long successorHead = await(session.contextState()).committedHistoryHead();
            require(successorHead > seal.historyHead(), "SUCCESSOR_DID_NOT_APPEND_HISTORY");
            release(control.resolve("summary-release"));
            var ready = waitWork(session, preparation.commandRef(), evidence);
            var settled = completed(session, origin.result().turnRef(), evidence, "origin-settled");
            require(settled.turn().publication().orElseThrow().equals(seal), "OLD_PUBLICATION_CHANGED_AFTER_SETTLEMENT");
            require(await(session.contextState()).committedHistoryHead() == successorHead, "OLD_SETTLEMENT_CHANGED_SUCCESSOR_HISTORY");
            require(ready.modelAttempts().size() == 1 && ready.modelAttempts().get(0).responseRef().isPresent()
                    && ready.attemptObservation().isPresent() && ready.adoptions().isEmpty(), "ORIGINAL_SUMMARY_ATTEMPT_CUT_REQUIRED");
            var candidate = ready.candidate().orElseThrow();
            require(candidate.state() == ContextWorkResponse.CandidateState.AVAILABLE, "CURRENT_CANDIDATE_REQUIRED");
            var use = new ContextUse(preparation.commandRef(), candidate.materialRef(), ready.request().expectedContextRevision());
            var adopting = submit(session, prefix, "adopt", SubmitRequest.text("MANAGED_SUMMARY adopt").withContext(use), evidence);
            var adoptedTurn = completed(session, adopting.result().turnRef(), evidence, "adopt");
            var texts = outputTexts(session, adoptedTurn, evidence);
            require(texts.contains("SUMMARY_APPLIED:complete"), "ACTUAL_SUMMARY_DID_NOT_REACH_PROVIDER_RESULT");
            var adopted = await(session.contextWork(preparation.commandRef()));
            require(adopted.adoptions().size() == 1 && adopted.adoptions().get(0).turn().equals(adopting.result().turnRef()),
                    "EXACT_PUBLIC_ADOPTION_REQUIRED");
            require(await(session.contextState()).contextRevision() == cut.contextRevision() + 1, "ADOPTION_REVISION_MISMATCH");
            write(evidence.resolve("adopted-work.json"), ContextWorkCodec.encode(adopted).bytes());
            var probe = providerSnapshot(control);
            require(probe.size() == 8, "EXACT_FOUR_PROVIDER_REQUEST_RESPONSE_PAIRS_REQUIRED");
            json(evidence.resolve("result.json"), Map.of("schema", "example.managed-context-result/1",
                    "passed", true, "scope", "HTTP_PUBLICATION_SUCCESSOR_SUMMARY_SUFFIX_ADOPTION",
                    "fullO1ToO5Qualification", false, "probe", probe));
        }
    }

    /** A second JVM reads only original commands and content; it does not create replacement work. */
    private static void verify(AgentClient client, JsonNode config, Path original, Path result) throws Exception {
        var saved = JSON.readTree(read(original.resolve("original.json"), 65536));
        require(text(saved, "schema").equals("example.managed-context-original/1"), "ORIGINAL_SCHEMA");
        String prefix = text(saved, "commandPrefix");
        require(prefix.equals(text(config, "commandPrefix")), "ORIGINAL_KEYS_REQUIRED");
        Path probe = Path.of(text(config, "controlDirectory"));
        var entriesBefore = providerSnapshot(probe);
        var creation = await(client.creationCommand(CommandLookupRef.of(text(saved, "parentScope"), key(prefix, "create"))));
        originalReceipt(creation, original.resolve("create-receipt.json"));
        var ref = SessionRef.of(text(saved, "scope"), text(saved, "sessionId"));
        try (var session = client.session(ref)) {
            for (String name : List.of("origin", "successor", "prepare", "adopt"))
                originalReceipt(await(session.command(key(prefix, name))), original.resolve(name + "-receipt.json"));
            var preparation = await(session.command(key(prefix, "prepare"))).commandView().orElseThrow().receipt();
            var work = await(session.contextWork(preparation.commandRef()));
            require(work.preparation().equals(preparation) && work.adoptions().size() == 1, "ORIGINAL_ADOPTION_NOT_RECOVERED");
            for (String name : List.of("origin", "successor", "adopt")) {
                var receipt = await(session.command(key(prefix, name))).commandView().orElseThrow().receipt();
                var turn = ((CommandReceipt.TurnAccepted) receipt.result()).turnRef();
                require(await(session.turn(turn)).turn().progress().state() == TurnView.Progress.State.TERMINAL, "ORIGINAL_TURN_NOT_SETTLED");
            }
            var materials = JSON.readTree(read(original.resolve("adopt-content.json"), 1048576));
            require(materials.isArray() && !materials.isEmpty(), "ORIGINAL_MATERIALS_REQUIRED");
            for (var savedMaterial : materials) {
                var reference = PublicMaterialRef.of(text(savedMaterial, "digest"), PublicMaterialRef.Kind.MESSAGE,
                        savedMaterial.get("byteLength").longValue());
                var recovered = await(session.content(reference, ContentReadOptions.of(262144)));
                require(JSON.valueToTree(messageTexts(recovered)).equals(savedMaterial.get("texts")),
                        "ORIGINAL_CONTENT_NOT_RECOVERED");
            }
            require(entriesBefore.equals(providerSnapshot(probe)), "PURE_RECOVERY_DISPATCHED_WORK");
            json(result, Map.of("schema", "example.managed-context-recovery/1", "passed", true,
                    "originalCommands", 5, "replacementCommands", 0, "originalMaterials", materials.size(),
                    "work", JSON.readTree(ContextWorkCodec.encode(work).bytes())));
        }
    }

    private static Map<String,String> providerSnapshot(Path control) throws Exception {
        var result = new TreeMap<String,String>();
        try (var files = Files.list(control.resolve("provider-entries"))) {
            for (var file : files.filter(p -> p.getFileName().toString().matches("(?:request|response)-[0-9]{6}\\.json")).toList()) {
                result.put(file.getFileName().toString(), HexFormat.of().formatHex(
                        MessageDigest.getInstance("SHA-256").digest(Files.readAllBytes(file))));
            }
        }
        return Map.copyOf(result);
    }

    private static CommandReply.Accepted<CommandReceipt.TurnAccepted> submit(SessionHandle session, String prefix,
            String name, SubmitRequest request, Path evidence) throws Exception {
        var result = accepted(await(session.submit(request, key(prefix, name))));
        write(evidence.resolve(name + "-receipt.json"), CommandReceiptCodec.encode(result.receipt()).bytes());
        require(result.receipt().equals(accepted(await(session.submit(request, key(prefix, name)))).receipt()), "SUBMIT_REPLAY_CHANGED");
        return result;
    }
    private static TurnResponse completed(SessionHandle session, TurnRef turn, Path evidence, String name) throws Exception {
        var result = waitTurn(session, turn, r -> r.turn().progress().state() == TurnView.Progress.State.TERMINAL, evidence, name);
        require(result.turn().progress().termination().orElseThrow().reason() == TurnView.Termination.Reason.COMPLETED, "TURN_NOT_COMPLETED:" + name);
        return result;
    }
    private static TurnResponse waitTurn(SessionHandle session, TurnRef turn, Predicate<TurnResponse> condition,
            Path evidence, String name) throws Exception {
        long until = System.nanoTime() + TimeUnit.SECONDS.toNanos(40);
        TurnResponse result;
        do {
            result = await(session.turn(turn));
            if (condition.test(result)) { write(evidence.resolve(name + "-turn.json"), SessionObservationCodec.encode(result).bytes()); return result; }
            Thread.sleep(25);
        } while (System.nanoTime() < until);
        write(evidence.resolve(name + "-last-turn.json"), SessionObservationCodec.encode(result).bytes());
        throw new IllegalStateException("TURN_BOUNDARY_NOT_REACHED:" + name);
    }
    private static ContextWorkResponse waitWork(SessionHandle session, CommandRef ref, Path evidence) throws Exception {
        long until = System.nanoTime() + TimeUnit.SECONDS.toNanos(40);
        ContextWorkResponse value;
        do {
            value = await(session.contextWork(ref));
            if (value.execution() != ContextWorkResponse.Execution.QUEUED && value.execution() != ContextWorkResponse.Execution.RUNNING) {
                write(evidence.resolve("ready-work.json"), ContextWorkCodec.encode(value).bytes());
                require(value.execution() == ContextWorkResponse.Execution.SUCCEEDED, "SOURCE_DID_NOT_SUCCEED"); return value;
            }
            Thread.sleep(25);
        } while (System.nanoTime() < until);
        write(evidence.resolve("last-work.json"), ContextWorkCodec.encode(value).bytes());
        throw new IllegalStateException("SOURCE_BOUNDARY_NOT_REACHED");
    }
    private static List<String> outputTexts(SessionHandle session, TurnResponse response, Path evidence) throws Exception {
        List<String> texts = new ArrayList<>(); Optional<OutputCursor> cursor = Optional.of(OutputCursor.first(response));
        List<Map<String, Object>> originals = new ArrayList<>();
        for (int index = 0; cursor.isPresent(); index++) {
            require(index < 16, "OUTPUT_PAGE_BOUND"); var page = await(session.outputs(cursor.orElseThrow(), PageReadLimits.maximum()));
            write(evidence.resolve("adopt-outputs-" + index + ".json"), SessionObservationCodec.encode(page).bytes());
            for (var output : page.items()) {
                var material = await(session.content(PublicMaterialRef.from(output), ContentReadOptions.of(262144)));
                var content = messageTexts(material);
                texts.addAll(content);
                originals.add(Map.of("digest", output.contentRef(), "byteLength", output.byteLength(), "texts", content));
            }
            cursor = cursor.orElseThrow().next(page);
        }
        json(evidence.resolve("adopt-content.json"), originals);
        return List.copyOf(texts);
    }
    private static List<String> messageTexts(PublicContent material) {
        require(material instanceof PublicContent.Message, "EXPECTED_CONTROLLED_MESSAGE_OUTPUT");
        List<String> texts = new ArrayList<>();
        for (var content : ((PublicContent.Message) material).content()) {
            require(content instanceof MessageContent.Text, "EXPECTED_CONTROLLED_TEXT_OUTPUT");
            texts.add(((MessageContent.Text) content).value());
        }
        return List.copyOf(texts);
    }
    private static void originalReceipt(CommandLookup lookup, Path file) throws Exception {
        require(lookup.status() == CommandLookup.Status.FOUND && Arrays.equals(read(file, 1048576),
                CommandReceiptCodec.encode(lookup.commandView().orElseThrow().receipt()).bytes()), "ORIGINAL_RECEIPT_NOT_RECOVERED");
    }
    private static void waitFile(Path path) throws Exception {
        long until = System.nanoTime() + TimeUnit.SECONDS.toNanos(40);
        while (!Files.isRegularFile(path, LinkOption.NOFOLLOW_LINKS) && System.nanoTime() < until) Thread.sleep(25);
        require(Files.isRegularFile(path, LinkOption.NOFOLLOW_LINKS), "HOST_GATE_NOT_ENTERED:" + path.getFileName());
    }
    private static void release(Path path) throws Exception { write(path, new byte[0]); }
    private static CommandKey key(String prefix, String name) { return CommandKey.of(prefix + "-" + name); }
    private static <T> T await(CompletionStage<T> stage) throws Exception { return stage.toCompletableFuture().get(20, TimeUnit.SECONDS); }
    @SuppressWarnings("unchecked") private static <T extends CommandReceipt.Result> CommandReply.Accepted<T> accepted(CommandReply<T> reply) {
        require(reply instanceof CommandReply.Accepted<?>, "COMMAND_NOT_ACCEPTED:key=" + reply.lookupRef().key().value());
        return (CommandReply.Accepted<T>) reply;
    }
    private static String text(JsonNode node, String key) {
        var value = node.get(key); require(value != null && value.isString() && !value.stringValue().isBlank(), "TEXT_REQUIRED:" + key);
        return value.stringValue();
    }
    private static byte[] read(Path path, int bound) throws Exception {
        require(Files.isRegularFile(path, LinkOption.NOFOLLOW_LINKS), "REGULAR_FILE_REQUIRED");
        try (var stream = Files.newInputStream(path, LinkOption.NOFOLLOW_LINKS)) {
            byte[] bytes = stream.readNBytes(bound + 1); require(bytes.length <= bound, "INPUT_BOUND"); return bytes;
        }
    }
    private static void json(Path path, Object value) throws Exception { write(path, JSON.writeValueAsBytes(value)); }
    private static void write(Path path, byte[] value) throws Exception { Files.write(path, value, StandardOpenOption.CREATE_NEW); }
    private static void require(boolean value, String code) { if (!value) throw new IllegalStateException(code); }
}
