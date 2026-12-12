package example.managedmemory;

import io.github.ohyusu.longo.api.content.MessageContent;
import io.github.ohyusu.longo.api.profile.EffectiveProfile;
import io.github.ohyusu.longo.api.session.*;
import io.github.ohyusu.longo.api.wire.*;
import io.github.ohyusu.longo.client.AgentClient;
import io.github.ohyusu.longo.client.ClientOptions;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.nio.file.*;
import java.security.MessageDigest;
import java.time.Duration;
import java.util.*;
import java.util.concurrent.*;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

/** Independent public HTTP consumer; original keys and artifacts survive Host and client restart. */
public final class ManagedMemoryClient {
    private static final JsonMapper JSON = JsonMapper.builder().build();
    private ManagedMemoryClient() {}
    public static void main(String[] args) throws Exception {
        require(args.length == 3 || args.length == 4, "exercise CONFIG NEW_EVIDENCE | verify CONFIG ORIGINAL_EVIDENCE NEW_RESULT");
        var config = JSON.readTree(read(Path.of(args[1]), 65536));
        require(config.propertyNames().equals(Set.of("schema", "sessionBaseUri", "credentialFile", "issuerId",
                "subjectId", "commandPrefix", "controlDirectory")), "CONFIG_FIELDS");
        require(text(config, "schema").equals("example.managed-memory-http/1"), "CONFIG_SCHEMA");
        String credential = new String(read(Path.of(text(config, "credentialFile")), 16384), StandardCharsets.UTF_8).strip();
        var options = ClientOptions.of(URI.create(text(config, "sessionBaseUri")), () -> credential,
                text(config, "issuerId"), text(config, "subjectId"), ClientOptions.ActorKind.SERVICE,
                Duration.ofSeconds(20), 4194304, 1048576);
        try (var client = AgentClient.open(options)) {
            if (args[0].equals("exercise") && args.length == 3) exercise(client, config, Path.of(args[2]));
            else if (args[0].equals("verify") && args.length == 4) verify(client, config, Path.of(args[2]), Path.of(args[3]));
            else throw new IllegalArgumentException("EXACT_MODE_ARGUMENTS_REQUIRED");
        }
    }
    private static void exercise(AgentClient client, JsonNode config, Path evidence) throws Exception {
        Files.createDirectory(evidence);
        var prefix = text(config, "commandPrefix"); var parent = await(client.creationScope());
        save(evidence, "parent.json", SessionObservationCodec.encode(parent).bytes());
        var createdS = accepted(await(client.createSession(ParentScopeRef.of(parent.scope()), CreateSessionRequest.defaults(), key(prefix, "create-source"))));
        var createdT = accepted(await(client.createSession(ParentScopeRef.of(parent.scope()), CreateSessionRequest.defaults(), key(prefix, "create-consumer"))));
        saveReceipt(evidence, "create-source", createdS.receipt()); saveReceipt(evidence, "create-consumer", createdT.receipt());
        for (var created : List.of(createdS, createdT)) {
            var profile = created.receipt().effectiveProfile().value();
            require(profile.execution() instanceof EffectiveProfile.PgExecution && profile.supports(EffectiveProfile.Capability.MEMORY), "EXPLICIT_MANAGED_MEMORY_PROFILE_REQUIRED");
        }
        var sRef = createdS.result().sessionRef(); var tRef = createdT.result().sessionRef();
        json(evidence.resolve("original.json"), Map.of("schema", "example.managed-memory-original/1", "parentScope", parent.scope(),
                "sourceScope", sRef.scope(), "sourceSessionId", sRef.sessionId(), "consumerScope", tRef.scope(),
                "consumerSessionId", tRef.sessionId(), "commandPrefix", prefix));
        try (var s = client.session(sRef); var t = client.session(tRef)) {
            var scope = await(s.memory()).scope(); require(scope.equals(await(t.memory()).scope()), "SAME_OWNER_TWO_SESSION_SCOPE");
            var seed = submit(s, prefix, "seed", SubmitRequest.text("MANAGED_MEMORY seed ORIGINAL_P"), evidence);
            completed(s, seed.result().turnRef(), evidence, "seed", "SEED_ACCEPTED");
            var source = new MemorySourceRef.SubmissionSource(sRef, seed.receipt().commandRef());
            var a = contribute(s, prefix, "claim-a", new MemoryWriteRequest(scope, Optional.empty(), MemoryWriteRequest.Kind.FACT_ASSERTION,
                    "CLAIM_A:source-P", Optional.empty(), Optional.empty(), List.of(source)), evidence);
            require(a.sources().size() == 1 && a.sources().get(0).origin() == MemorySourceBinding.Origin.USER_INPUT
                    && a.sources().get(0).inheritedClaims().isEmpty(), "ORIGINAL_SOURCE_KIND");
            var turnA = submit(t, prefix, "use-a", SubmitRequest.text("MANAGED_MEMORY use-a INDEPENDENT_USER_CONSTRAINT")
                    .withMemory(new MemoryUse(scope, List.of(a.version()))), evidence);
            completed(t, turnA.result().turnRef(), evidence, "use-a", "MEMORY_A");
            // A no-Memory request still inherits lineage from earlier assistant history.
            var turnB = submit(t, prefix, "history-b", SubmitRequest.text("MANAGED_MEMORY history-b").withoutMemory(), evidence);
            OutputRef bOutput = completed(t, turnB.result().turnRef(), evidence, "history-b", "MEMORY_B");
            var bSource = new MemorySourceRef.OutputSource(turnB.result().turnRef(), bOutput);
            var derived = contribute(t, prefix, "claim-derived", new MemoryWriteRequest(scope, Optional.empty(), MemoryWriteRequest.Kind.INFERENCE,
                    "DERIVED_FROM_B", Optional.empty(), Optional.empty(), List.of(bSource)), evidence);
            require(derived.sources().get(0).origin() == MemorySourceBinding.Origin.ASSISTANT_OUTPUT
                    && derived.sources().stream().flatMap(value -> value.inheritedClaims().stream()).anyMatch(a.version()::equals), "HISTORY_ONLY_LINEAGE_WASHED");
            require(state(await(t.memory()), derived.version()).usable(), "DERIVED_NOT_CURRENT_BEFORE_REVOCATION");
            var request = new MemoryRevokeRequest(scope, source, 1);
            var revoke = accepted(await(t.revokeMemorySource(request, key(prefix, "revoke-p"))));
            saveReceipt(evidence, "revoke-p", revoke.receipt());
            require(revoke.receipt().equals(accepted(await(t.revokeMemorySource(request, key(prefix, "revoke-p")))).receipt()), "REVOKE_REPLAY_CHANGED");
            var invalid = await(t.memory());
            require(!state(invalid, a.version()).usable() && !state(invalid, derived.version()).usable(), "TRANSITIVE_REVOCATION_NOT_APPLIED");
            save(evidence, "after-revocation.json", MemoryCodec.encode(invalid).bytes());
            var late = await(t.contributeMemory(new MemoryWriteRequest(scope, Optional.empty(), MemoryWriteRequest.Kind.INFERENCE,
                    "LATE_DERIVED_COPY", Optional.empty(), Optional.empty(), List.of(bSource)), key(prefix, "late-derived")));
            require(late instanceof CommandReply.Rejected<?>, "INVALID_DERIVED_CONTRIBUTION_ACCEPTED");
            var rejection = ((CommandReply.Rejected<?>) late).error();
            require(rejection.code().equals("PRECONDITION_FAILED") && rejection.phase().name().equals("ADMIT")
                    && rejection.admissionKnowledge().name().equals("NOT_ACCEPTED_THIS_ATTEMPT"), "WRONG_LATE_REJECTION");
            require(await(t.command(key(prefix, "late-derived"))).status() == CommandLookup.Status.ABSENT_AT_READ, "REJECTED_KEY_ADMITTED");
            json(evidence.resolve("late-derived-rejection.json"), Map.of("code", rejection.code(), "phase", rejection.phase().name(),
                    "admissionKnowledge", rejection.admissionKnowledge().name(), "absentAtRead", true));
            var clean = submit(t, prefix, "clean", SubmitRequest.text("MANAGED_MEMORY clean").withoutMemory(), evidence);
            completed(t, clean.result().turnRef(), evidence, "clean", "CLEAN_INDEPENDENT");
            unchanged(t, evidence, "use-a"); unchanged(t, evidence, "history-b"); unchanged(s, evidence, "seed");
            var snapshot = providerSnapshot(Path.of(text(config, "controlDirectory")));
            require(snapshot.size() == 8, "EXACT_FOUR_PROVIDER_REQUEST_RESPONSE_PAIRS_REQUIRED");
            json(evidence.resolve("result.json"), Map.of("schema", "example.managed-memory-result/1", "passed", true,
                    "chain", "same-owner-two-sessions:P->A->history-only-B->Output(B)->transitive-revoke", "sharedOwner", true,
                    "fullMemoryQualification", false, "providerFiles", snapshot));
        }
    }
    private static void verify(AgentClient client, JsonNode config, Path original, Path result) throws Exception {
        var saved = JSON.readTree(read(original.resolve("original.json"), 65536));
        require(text(saved, "schema").equals("example.managed-memory-original/1"), "ORIGINAL_SCHEMA");
        String prefix = text(saved, "commandPrefix"); require(prefix.equals(text(config, "commandPrefix")), "ORIGINAL_KEYS_REQUIRED");
        Path controls = Path.of(text(config, "controlDirectory")); var before = providerSnapshot(controls);
        var exercise = JSON.readTree(read(original.resolve("result.json"), 65536));
        verifyProviderFiles(exercise, before);
        var prior = JSON.readTree(read(original.resolve("after-revocation.json"), SessionObservationCodec.MAX_BYTES));
        for (String name : List.of("create-source", "create-consumer")) originalReceipt(await(client.creationCommand(
                CommandLookupRef.of(text(saved, "parentScope"), key(prefix, name)))), original.resolve(name + "-receipt.json"));
        var sRef = SessionRef.of(text(saved, "sourceScope"), text(saved, "sourceSessionId"));
        var tRef = SessionRef.of(text(saved, "consumerScope"), text(saved, "consumerSessionId"));
        try (var s = client.session(sRef); var t = client.session(tRef)) {
            for (String name : List.of("seed", "claim-a")) originalReceipt(await(s.command(key(prefix, name))), original.resolve(name + "-receipt.json"));
            for (String name : List.of("use-a", "history-b", "claim-derived", "revoke-p", "clean")) originalReceipt(await(t.command(key(prefix, name))), original.resolve(name + "-receipt.json"));
            require(await(t.command(key(prefix, "late-derived"))).status() == CommandLookup.Status.ABSENT_AT_READ, "REJECTED_KEY_RECOVERED_AS_ACCEPTED");
            var memory = await(t.memory()); require(memory.scope().equals(await(s.memory()).scope()), "RECOVERED_SCOPE_CHANGED");
            require(memory.claims().size() == 2 && memory.claims().stream().noneMatch(MemoryScopeResponse.ClaimState::usable), "RECOVERED_REVOCATION_CHANGED");
            var restored = JSON.readTree(MemoryCodec.encode(memory).bytes());
            for (String field : List.of("schema", "sessionRef", "memoryScope", "claims", "sources"))
                require(restored.path(field).equals(prior.path(field)), "RECOVERED_REVOCATION_CHANGED:" + field);
            unchanged(s, original, "seed"); for (String name : List.of("use-a", "history-b", "clean")) unchanged(t, original, name);
            require(before.equals(providerSnapshot(controls)), "RECOVERY_DISPATCHED_NEW_PROVIDER_CALL");
            json(result, Map.of("schema", "example.managed-memory-recovery/1", "passed", true, "originalCommands", 9,
                    "replacementCommands", 0, "memory", restored));
        }
    }
    private static MemoryClaim contribute(SessionHandle session, String prefix, String name, MemoryWriteRequest request, Path evidence) throws Exception {
        var result = accepted(await(session.contributeMemory(request, key(prefix, name)))); saveReceipt(evidence, name, result.receipt());
        require(result.receipt().equals(accepted(await(session.contributeMemory(request, key(prefix, name)))).receipt()), "CONTRIBUTION_REPLAY_CHANGED");
        return result.result().claim();
    }
    private static CommandReply.Accepted<CommandReceipt.TurnAccepted> submit(SessionHandle session, String prefix, String name, SubmitRequest request, Path evidence) throws Exception {
        var result = accepted(await(session.submit(request, key(prefix, name)))); saveReceipt(evidence, name, result.receipt());
        require(result.receipt().equals(accepted(await(session.submit(request, key(prefix, name)))).receipt()), "SUBMIT_REPLAY_CHANGED"); return result;
    }
    private static OutputRef completed(SessionHandle session, TurnRef ref, Path evidence, String name, String expected) throws Exception {
        long until = System.nanoTime() + TimeUnit.SECONDS.toNanos(45); TurnResponse response;
        do { response = await(session.turn(ref)); if (response.turn().progress().state() == TurnView.Progress.State.TERMINAL) break; Thread.sleep(25); }
        while (System.nanoTime() < until);
        save(evidence, name + "-turn.json", SessionObservationCodec.encode(response).bytes());
        require(response.turn().progress().state() == TurnView.Progress.State.TERMINAL
                && response.turn().progress().termination().orElseThrow().reason() == TurnView.Termination.Reason.COMPLETED, "TURN_DID_NOT_COMPLETE:" + name);
        Optional<OutputCursor> cursor = Optional.of(OutputCursor.first(response)); OutputRef selected = null;
        var originals = new ArrayList<Map<String, Object>>();
        for (int page = 0; cursor.isPresent(); page++) {
            require(page < 16, "OUTPUT_PAGE_BOUND"); var outputs = await(session.outputs(cursor.orElseThrow(), PageReadLimits.maximum()));
            save(evidence, name + "-outputs-" + page + ".json", SessionObservationCodec.encode(outputs).bytes());
            for (var output : outputs.items()) {
                var texts = texts(await(session.content(PublicMaterialRef.from(output), ContentReadOptions.of(262144))));
                originals.add(Map.of("digest", output.contentRef(), "byteLength", output.byteLength(), "texts", texts));
                if (texts.contains(expected)) { require(selected == null, "DUPLICATE_EXPECTED_OUTPUT"); selected = output; }
            }
            cursor = cursor.orElseThrow().next(outputs);
        }
        json(evidence.resolve(name + "-content.json"), originals); require(selected != null, "EXPECTED_OUTPUT_MISSING:" + expected); return selected;
    }
    private static void unchanged(SessionHandle session, Path evidence, String name) throws Exception {
        for (var saved : JSON.readTree(read(evidence.resolve(name + "-content.json"), 1048576))) {
            var material = PublicMaterialRef.of(text(saved, "digest"), PublicMaterialRef.Kind.MESSAGE, saved.get("byteLength").longValue());
            require(JSON.valueToTree(texts(await(session.content(material, ContentReadOptions.of(262144))))).equals(saved.get("texts")), "OLD_OUTPUT_CHANGED");
        }
    }
    private static List<String> texts(PublicContent material) {
        require(material instanceof PublicContent.Message, "MESSAGE_OUTPUT_REQUIRED"); var texts = new ArrayList<String>();
        for (var content : ((PublicContent.Message) material).content()) {
            require(content instanceof MessageContent.Text, "TEXT_OUTPUT_REQUIRED"); texts.add(((MessageContent.Text) content).value());
        }
        return List.copyOf(texts);
    }
    private static MemoryScopeResponse.ClaimState state(MemoryScopeResponse response, MemoryClaimVersion version) {
        return response.claims().stream().filter(value -> value.claim().version().equals(version)).findFirst().orElseThrow();
    }
    static void verifyProviderFiles(JsonNode exercise, Map<String, String> before) {
        require("example.managed-memory-result/1".equals(text(exercise, "schema"))
                && exercise.path("passed").isBoolean() && exercise.path("passed").asBoolean()
                && before.size() == 8 && exercise.path("providerFiles").equals(JSON.valueToTree(before)),
                "PROVIDER_FILES_CHANGED_DURING_RESTART");
    }

    private static Map<String, String> providerSnapshot(Path controls) throws Exception {
        var result = new TreeMap<String, String>();
        try (var files = Files.list(controls.resolve("provider-entries"))) {
            for (var file : files.filter(p -> p.getFileName().toString().matches("(?:request|response)-[0-9]{6}\\.json")).toList())
                result.put(file.getFileName().toString(), HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(Files.readAllBytes(file))));
        }
        return result;
    }
    private static void originalReceipt(CommandLookup lookup, Path file) throws Exception {
        require(lookup.status() == CommandLookup.Status.FOUND && Arrays.equals(read(file, 1048576),
                CommandReceiptCodec.encode(lookup.commandView().orElseThrow().receipt()).bytes()), "ORIGINAL_RECEIPT_CHANGED");
    }
    private static void saveReceipt(Path path, String name, CommandReceipt receipt) throws Exception { save(path, name + "-receipt.json", CommandReceiptCodec.encode(receipt).bytes()); }
    private static CommandKey key(String prefix, String name) { return CommandKey.of(prefix + "-" + name); }
    private static <T> T await(CompletionStage<T> stage) throws Exception { return stage.toCompletableFuture().get(20, TimeUnit.SECONDS); }
    @SuppressWarnings("unchecked") private static <T extends CommandReceipt.Result> CommandReply.Accepted<T> accepted(CommandReply<T> reply) {
        require(reply instanceof CommandReply.Accepted<?>, "COMMAND_NOT_ACCEPTED:" + reply.lookupRef().key().value()); return (CommandReply.Accepted<T>) reply;
    }
    private static String text(JsonNode node, String key) { var value = node.get(key); require(value != null && value.isString() && !value.stringValue().isBlank(), "TEXT_REQUIRED:" + key); return value.stringValue(); }
    private static byte[] read(Path path, int bound) throws Exception {
        require(Files.isRegularFile(path, LinkOption.NOFOLLOW_LINKS), "REGULAR_FILE_REQUIRED");
        try (var input = Files.newInputStream(path, LinkOption.NOFOLLOW_LINKS)) { var bytes = input.readNBytes(bound + 1); require(bytes.length <= bound, "FILE_BOUND"); return bytes; }
    }
    private static void save(Path parent, String name, byte[] bytes) throws Exception { Files.write(parent.resolve(name), bytes, StandardOpenOption.CREATE_NEW); }
    private static void json(Path file, Object value) throws Exception { Files.write(file, JSON.writeValueAsBytes(value), StandardOpenOption.CREATE_NEW); }
    private static void require(boolean condition, String message) { if (!condition) throw new IllegalStateException(message); }
}
