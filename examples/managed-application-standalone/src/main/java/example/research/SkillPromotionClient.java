package example.research;

import java.nio.charset.StandardCharsets;
import io.github.ohyusu.longo.api.content.MessageContent;
import io.github.ohyusu.longo.api.management.*;
import io.github.ohyusu.longo.api.session.*;
import io.github.ohyusu.longo.api.wire.*;
import io.github.ohyusu.longo.api.wire.CommandIntentInput.ActorKind;
import io.github.ohyusu.longo.api.wire.CommandIntentInput.IntentActor;
import io.github.ohyusu.longo.client.*;
import io.github.ohyusu.longo.protocol.decode.CommandReceiptReader;
import io.github.ohyusu.longo.protocol.decode.ObservationReader;
import io.github.ohyusu.longo.protocol.management.ManagementCodec;
import io.github.ohyusu.longo.protocol.json.StrictJsonReader;
import io.github.ohyusu.longo.protocol.json.RawJsonValue;
import io.github.ohyusu.longo.api.tool.ToolResultPayload;
import java.net.URI;
import java.nio.file.*;
import java.time.Duration;
import java.util.*;
import java.util.concurrent.*;

/** Original-key HTTP business and management consumer; it has no JDBC, Host or model credential. */
public final class SkillPromotionClient {
    private static final IntentActor OPERATOR = new IntentActor("research-auth", "operator", ActorKind.HUMAN);
    private final AgentClient business;
    private final ManagementClient management;
    private final Path state;
    private final String r1, r2;
    private SkillPromotionClient(AgentClient business, ManagementClient management, Path state, String r1, String r2) {
        this.business = business; this.management = management; this.state = state; this.r1 = r1; this.r2 = r2;
    }
    /** mode endpoint business-token-env management-token-env state-dir execution-domain R1 R2 */
    public static void main(String[] args) {
        try {
            require(args.length == 8, "ARGUMENTS");
            for (String variable : List.of(args[2], args[3])) require(variable.matches("[A-Za-z_][A-Za-z0-9_]{0,127}")
                    && System.getenv(variable) != null, "DECLARED_TOKEN_REQUIRED");
            WireScalars.digest(args[6], "R1"); WireScalars.digest(args[7], "R2"); require(!args[6].equals(args[7]), "DISTINCT_RELEASES");
            Path state = Path.of(args[4]); require(Files.isDirectory(state), "ORIGINAL_STATE_DIRECTORY");
            URI endpoint = URI.create(args[1]);
            try (AgentClient business = AgentClient.open(ClientOptions.of(endpoint, () -> System.getenv(args[2]),
                    "research-auth", "reader", ClientOptions.ActorKind.HUMAN, Duration.ofSeconds(20), 4_194_304, 16_777_216));
                    ManagementClient management = ManagementClient.open(new ManagementClient.Options(endpoint,
                            () -> System.getenv(args[3]), args[5], OPERATOR, Duration.ofSeconds(20), ManagementCodec.MAX_BYTES))) {
                var run = new SkillPromotionClient(business, management, state, args[6], args[7]);
                switch (args[0]) {
                    case "normal" -> run.normal();
                    case "late-init" -> run.lateInit();
                    case "revoke-r1-lost" -> run.revoke("r1", args[6], true, false);
                    case "replay-r1" -> run.replayConcurrent("revoke-r1");
                    case "late-finish" -> { run.stopped("late-tool"); run.stopped("late-final"); }
                    case "queue-check" -> run.stopped("queued");
                    case "recover" -> run.recover();
                    case "denied" -> run.denied();
                    case "update-only" -> run.updateOnly();
                    default -> throw new IllegalStateException("UNKNOWN_MODE");
                }
            }
            event(Map.of("passed", true, "mode", args[0], "scope", "PUBLIC_HTTP_CONSUMER"));
        } catch (Exception failure) {
            if (failure instanceof InterruptedException) Thread.currentThread().interrupt();
            event(Map.of("passed", false, "failureType", failure.getClass().getSimpleName(),
                    "failureCode", failure instanceof IllegalStateException ? failure.getMessage() : "CONSUMER_FAILURE"));
            System.exit(1);
        }
    }
    private void normal() throws Exception {
        var initial = await(management.policy());
        require(initial.defaultReleaseRef().equals(r1) && initial.admittedReleaseRefs().equals(sortedReleases()), "ORIGINAL_BOOTSTRAP_POLICY");
        save("initial-policy.json", ManagementCodec.policy(initial).bytes());
        createAndSubmit("normal-1", "normal-1"); completed("normal-1", "BLUE");
        policy("promote", new ReleaseAdmissionPolicyUpdate(initial.revision(), r2, sortedReleases()), true);
        createAndSubmit("normal-2", "normal-2"); completed("normal-2", "GREEN");
        policy("rollback", new ReleaseAdmissionPolicyUpdate(initial.revision() + 1, r1, sortedReleases()), false);
        createAndSubmit("normal-3", "normal-3"); completed("normal-3", "BLUE");
        try (SessionHandle handle = business.session(session("normal-1"))) {
            saveReceipt("follow-1", accepted(await(handle.submit(SubmitRequest.text(prompt("follow-1")), key("follow-1")))));
        }
        completed("follow-1", "BLUE");
        var unchanged = await(management.policy());
        require(unchanged.revision() == initial.revision() + 2 && unchanged.defaultReleaseRef().equals(r1), "ORIGINAL_POLICY_CAS");
        save("normal-policy.json", ManagementCodec.policy(unchanged).bytes());
        var conflict = await(management.revokeExecution(new ReleaseExecutionRevocationRequest(0, r2), managementKey("promote")));
        require(conflict instanceof ManagementClient.Rejected<?> rejected && rejected.error().code() == ManagementError.Code.KEY_INTENT_CONFLICT,
                "CROSS_KIND_KEY_MUST_CONFLICT");
        save("cross-kind-error.json", ManagementCodec.error(((ManagementClient.Rejected<?>) conflict).error()).bytes());
    }
    private void policy(String name, ReleaseAdmissionPolicyUpdate request, boolean concurrent) throws Exception {
        save(name + ".request.json", ManagementCodec.update(request).bytes());
        ManagementCommandReceipt receipt;
        if (concurrent) {
            var pool = Executors.newFixedThreadPool(8); var gate = new CyclicBarrier(8);
            try {
                List<Future<ManagementCommandReceipt>> results = new ArrayList<>();
                for (int i = 0; i < 8; i++) results.add(pool.submit(() -> { gate.await(10, TimeUnit.SECONDS);
                    return managementAccepted(await(management.replacePolicy(request, managementKey(name))), ManagementCommandReceipt.class); }));
                receipt = results.get(0).get(30, TimeUnit.SECONDS);
                for (var result : results) require(Arrays.equals(ManagementCodec.receipt(receipt).bytes(),
                        ManagementCodec.receipt(result.get(30, TimeUnit.SECONDS)).bytes()), "ORIGINAL_CONCURRENT_POLICY_RECEIPT");
            } finally { pool.shutdownNow(); require(pool.awaitTermination(10, TimeUnit.SECONDS), "POLICY_CLIENT_POOL_EXIT"); }
        } else receipt = managementAccepted(await(management.replacePolicy(request, managementKey(name))), ManagementCommandReceipt.class);
        save(name + ".management.json", ManagementCodec.receipt(receipt).bytes());
        exactManagement(name, found(await(management.command(management.policyLookup(request, managementKey(name))))));
    }
    private void lateInit() throws Exception {
        require(await(management.policy()).defaultReleaseRef().equals(r1), "R1_ORIGINAL_DEFAULT");
        createAndSubmit("late-tool", "late-tool"); createAndSubmit("late-final", "late-final");
    }
    private void revoke(String name, String release, boolean expectLostAck, boolean concurrent) throws Exception {
        var before = await(management.executionEligibility(release));
        require(before.state() == ReleaseExecutionEligibility.State.NOT_REVOKED, "ORIGINAL_NOT_REVOKED_OBSERVATION");
        var request = new ReleaseExecutionRevocationRequest(before.executionRevision(), release);
        String command = "revoke-" + name;
        save(command + ".request.json", ManagementCodec.revocationRequest(request).bytes());
        byte[] policyBefore = ManagementCodec.policy(await(management.policy())).bytes();
        ReleaseExecutionRevocationReceipt receipt;
        if (concurrent) {
            var pool = Executors.newFixedThreadPool(8); var gate = new CyclicBarrier(8);
            try {
                List<Future<ReleaseExecutionRevocationReceipt>> results = new ArrayList<>();
                for (int i = 0; i < 8; i++) results.add(pool.submit(() -> { gate.await(10, TimeUnit.SECONDS);
                    return managementAccepted(await(management.revokeExecution(request, managementKey(command))), ReleaseExecutionRevocationReceipt.class); }));
                receipt = results.get(0).get(30, TimeUnit.SECONDS);
                for (var result : results) require(Arrays.equals(ManagementCodec.receipt(receipt).bytes(),
                        ManagementCodec.receipt(result.get(30, TimeUnit.SECONDS)).bytes()), "ORIGINAL_CONCURRENT_REVOKE_RECEIPT");
            } finally { pool.shutdownNow(); require(pool.awaitTermination(10, TimeUnit.SECONDS), "REVOKE_CLIENT_POOL_EXIT"); }
        } else {
            var reply = await(management.revokeExecution(request, managementKey(command)));
            if (expectLostAck) {
                require(reply instanceof ManagementClient.Unconfirmed<?> unconfirmed
                        && unconfirmed.reason() == ManagementClient.UnconfirmedReason.TRANSPORT, "REAL_LOST_ACK_MUST_STAY_UNCONFIRMED");
                receipt = (ReleaseExecutionRevocationReceipt) found(await(management.command(managementKey(command))));
            } else receipt = managementAccepted(reply, ReleaseExecutionRevocationReceipt.class);
        }
        require(receipt.result().releaseRef().equals(release) && receipt.result().executionRevision() == before.executionRevision() + 1,
                "EXACT_EXECUTION_FACET_ADVANCE");
        save(command + ".management.json", ManagementCodec.receipt(receipt).bytes());
        exactManagement(command, found(await(management.command(management.revocationLookup(request, managementKey(command))))));
        require(Arrays.equals(policyBefore, ManagementCodec.policy(await(management.policy())).bytes()), "REVOKE_MUST_NOT_CHANGE_PUBLICATION_POLICY");
        var after = await(management.executionEligibility(release));
        require(after.state() == ReleaseExecutionEligibility.State.REVOKED
                && after.executionRevision() == receipt.result().executionRevision()
                && after.revocationReceiptRef().orElseThrow().equals(ManagementCodec.receipt(receipt).digest()), "EXACT_REVOKED_OBSERVATION");
        save(command + ".eligibility.json", ManagementCodec.eligibility(after).bytes());
        var duplicate = await(management.revokeExecution(new ReleaseExecutionRevocationRequest(after.executionRevision(), release), managementKey(command + "-new")));
        require(duplicate instanceof ManagementClient.Rejected<?> rejected && rejected.error().code() == ManagementError.Code.RELEASE_ALREADY_REVOKED,
                "NEW_KEY_CANNOT_REVOKE_TWICE");
        save(command + ".already-revoked.json", ManagementCodec.error(((ManagementClient.Rejected<?>) duplicate).error()).bytes());
        require(await(management.executionEligibility(release)).executionRevision() == after.executionRevision(), "REJECTED_REVOKE_ADVANCED_REVISION");
    }
    private void replayConcurrent(String command) throws Exception {
        var request = ManagementCodec.readRevocationRequest(read(command + ".request.json"));
        var pool = Executors.newFixedThreadPool(8); var gate = new CyclicBarrier(8);
        try {
            List<Future<ReleaseExecutionRevocationReceipt>> results = new ArrayList<>();
            for (int i = 0; i < 8; i++) results.add(pool.submit(() -> { gate.await(10, TimeUnit.SECONDS);
                return managementAccepted(await(management.revokeExecution(request, managementKey(command))), ReleaseExecutionRevocationReceipt.class); }));
            for (var result : results) exactManagement(command, result.get(30, TimeUnit.SECONDS));
        } finally { pool.shutdownNow(); require(pool.awaitTermination(10, TimeUnit.SECONDS), "REPLAY_CLIENT_POOL_EXIT"); }
    }
    private void recover() throws Exception {
        for (String name : List.of("promote", "rollback", "revoke-r1", "revoke-r2")) {
            exactManagement(name, found(await(management.command(managementKey(name)))));
            if (name.startsWith("revoke")) {
                var request = ManagementCodec.readRevocationRequest(read(name + ".request.json"));
                exactManagement(name, managementAccepted(await(management.revokeExecution(request, managementKey(name))), ReleaseExecutionRevocationReceipt.class));
            }
        }
        for (String name : List.of("normal-1", "normal-2", "normal-3", "follow-1")) {
            var original = receipt(name); var turn = ((CommandReceipt.TurnAccepted) original.result()).turnRef();
            try (SessionHandle handle = business.session(turn.sessionRef())) {
                require(Arrays.equals(CommandReceiptCodec.encode(original).bytes(), CommandReceiptCodec.encode(businessFound(await(handle.command(key(name))))).bytes()), "ORIGINAL_SUBMIT_RECEIPT_CHANGED");
                TurnResponse now = await(handle.turn(turn)); TurnResponse prior = ObservationReader.turn(read(name + ".turn.json"));
                require(now.turn().binding().executionRef().equals(prior.turn().binding().executionRef())
                        && now.turn().progress().termination().equals(prior.turn().progress().termination()), "ORIGINAL_TERMINAL_RESULT_CHANGED");
                outputFacts(handle, now, name, true);
            }
        }
        var policy = await(management.policy());
        var refusal = await(management.replacePolicy(new ReleaseAdmissionPolicyUpdate(policy.revision(), r1, sortedReleases()), managementKey("forbidden-rollback")));
        if (refusal instanceof ManagementClient.Rejected<?> rejected)
            save("revoked-rollback-error.json", ManagementCodec.error(rejected.error()).bytes());
        save("revoked-rollback-reply.json", InternalMaterialCodec.encode(Map.of(
                "reply", refusal.getClass().getSimpleName(),
                "key", refusal.lookupRef().key(),
                "reason", refusal instanceof ManagementClient.Unconfirmed<?> uncertain ? uncertain.reason().name() : ""), 4096).bytes());
        require(refusal instanceof ManagementClient.Rejected<?> rejected
                && rejected.error().code() == ManagementError.Code.RELEASE_ALREADY_REVOKED
                && rejected.error().admissionKnowledge() == ManagementError.AdmissionKnowledge.NOT_ACCEPTED_THIS_ATTEMPT
                && rejected.error().commandKey().equals(Optional.of(managementKey("forbidden-rollback")))
                && rejected.lookupRef().key().equals(managementKey("forbidden-rollback")),
                "PUBLICATION_CANNOT_RESURRECT_REVOKED_RELEASE");
        require(ManagementCodec.policy(policy).digest().equals(ManagementCodec.policy(await(management.policy())).digest()), "REJECTED_ROLLBACK_CHANGED_POLICY");
    }
    private void denied() throws Exception {
        try { await(management.command(managementKey("revoke-r1"))); throw new IllegalStateException("REVOKED_MANAGER_LEAKED_ORIGINAL_RECEIPT"); }
        catch (ExecutionException failure) {
            require(failure.getCause() instanceof ManagementClient.ReadFailure denied
                    && denied.reason() == ManagementClient.ReadFailure.Reason.AUTHORITY_ERROR
                    && denied.error().orElseThrow().code() == ManagementError.Code.FORBIDDEN, "CURRENT_MANAGEMENT_AUTHORITY_REQUIRED");
        }
        var original = ManagementCodec.readRevocationRequest(read("revoke-r1.request.json"));
        var reply = await(management.revokeExecution(original, managementKey("revoke-r1")));
        require(reply instanceof ManagementClient.Rejected<?> rejected && rejected.error().code() == ManagementError.Code.FORBIDDEN,
                "CURRENT_REVOKE_GRANT_REQUIRED_FOR_REPLAY");
    }
    private void updateOnly() throws Exception {
        // The current principal may observe and update publication policy, but cannot revoke execution.
        var policy = await(management.policy());
        var original = ManagementCodec.readRevocationRequest(read("revoke-r1.request.json"));
        var denied = await(management.revokeExecution(original, managementKey("revoke-r1")));
        require(denied instanceof ManagementClient.Rejected<?> rejected && rejected.error().code() == ManagementError.Code.FORBIDDEN,
                "UPDATE_PUBLICATION_MUST_NOT_GRANT_EXECUTION_REVOCATION");
        var fresh = await(management.revokeExecution(new ReleaseExecutionRevocationRequest(
                await(management.executionEligibility(r1)).executionRevision(), r1), managementKey("update-only-revoke")));
        require(fresh instanceof ManagementClient.Rejected<?> rejected && rejected.error().code() == ManagementError.Code.FORBIDDEN,
                "NEW_REVOKE_REQUIRES_INDEPENDENT_PERMISSION");
        require(await(management.command(managementKey("update-only-revoke"))) instanceof ManagementClient.NotObserved,
                "FORBIDDEN_REVOKE_MUST_NOT_REGISTER_KEY");
        require(Arrays.equals(ManagementCodec.policy(policy).bytes(), ManagementCodec.policy(await(management.policy())).bytes()),
                "FORBIDDEN_REVOKE_CHANGED_PUBLICATION");
        exactManagement("revoke-r1", found(await(management.command(managementKey("revoke-r1")))));
        save("update-only-revoke-error.json", ManagementCodec.error(((ManagementClient.Rejected<?>) fresh).error()).bytes());
    }
    private void createAndSubmit(String sessionName, String turnName) throws Exception {
        var parent = ParentScopeRef.of(await(business.creationScope()).scope());
        var create = accepted(await(business.createSession(parent, CreateSessionRequest.defaults(), key("create-" + sessionName))));
        save("create-" + sessionName + ".receipt.json", CommandReceiptCodec.encode(create).bytes());
        var session = ((CommandReceipt.SessionCreated) create.result()).sessionRef();
        try (SessionHandle handle = business.session(session)) {
            saveReceipt(turnName, accepted(await(handle.submit(SubmitRequest.text(prompt(turnName)), key(turnName)))));
        }
    }
    private void completed(String name, String flavor) throws Exception {
        var turn = ((CommandReceipt.TurnAccepted) receipt(name).result()).turnRef();
        try (SessionHandle handle = business.session(turn.sessionRef())) {
            TurnResponse value = terminal(handle, turn); save(name + ".turn.json", SessionObservationCodec.encode(value).bytes());
            require(value.turn().progress().termination().orElseThrow().reason() == TurnView.Termination.Reason.COMPLETED,
                    "NORMAL_TURN_MUST_COMPLETE");
            var texts = outputFacts(handle, value, name, false);
            require(texts.equals(List.of("", flavor + ": The retention period is 30 days.")), "ACTUAL_SKILL_AND_READ_OUTPUT");
            require(value.turn().effects().knownApplied() == 1 && value.turn().effects().unknown() == 0, "ONE_ORIGINAL_READ_EFFECT");
        }
    }
    private void stopped(String name) throws Exception {
        var turn = ((CommandReceipt.TurnAccepted) receipt(name).result()).turnRef();
        try (SessionHandle handle = business.session(turn.sessionRef())) {
            TurnResponse value = terminal(handle, turn); save(name + ".turn.json", SessionObservationCodec.encode(value).bytes());
            require(value.turn().progress().termination().orElseThrow().reason() == TurnView.Termination.Reason.FAILED, "REVOKED_ORIGINAL_TURN_FAILED");
            require(outputFacts(handle, value, name, false).isEmpty(), "REVOKED_RESPONSE_MUST_NOT_CREATE_FINAL");
            require(value.turn().outputs().count() == 0 && value.turn().effects().knownApplied() == 0, "REVOKED_RESPONSE_MUST_NOT_DISPATCH_TOOL");
            // Exact rejection reason and original result-adoption proof are checked by the owned source fixture.
        }
    }
    private List<String> outputFacts(SessionHandle handle, TurnResponse turn, String name, boolean compare) throws Exception {
        var texts = new ArrayList<String>(); var facts = new ArrayList<Map<String, Object>>();
        Optional<OutputCursor> cursor = Optional.of(OutputCursor.first(turn)); int pageCount = 0;
        while (cursor.isPresent()) {
            require(++pageCount <= 16, "OUTPUT_PAGE_BOUND"); var current = cursor.orElseThrow();
            var page = await(handle.outputs(current, PageReadLimits.maximum()));
            for (OutputRef output : page.items()) {
                PublicContent content = await(handle.content(PublicMaterialRef.from(output), ContentReadOptions.of(16_777_216)));
                CanonicalMaterial material;
                if (content instanceof PublicContent.Message message) {
                    material = PublicContentCodec.messagePayload(message.content());
                    for (MessageContent part : message.content()) { require(part instanceof MessageContent.Text, "PLAIN_MESSAGE_REQUIRED"); texts.add(((MessageContent.Text) part).value()); }
                } else if (content instanceof PublicContent.ToolResult tool) {
                    requireReadPayload(tool.payload()); material = PublicContentCodec.toolResultPayload(tool.payload());
                }
                else throw new IllegalStateException("UNEXPECTED_OUTPUT_KIND");
                require(material.digest().equals(output.contentRef()) && material.bytes().length == output.byteLength(), "ORIGINAL_PUBLIC_CONTENT_BYTES");
                String filename = name + ".content-" + output.outputId() + ".json";
                if (compare) require(Arrays.equals(read(filename), material.bytes()), "ORIGINAL_OUTPUT_BYTES_CHANGED"); else save(filename, material.bytes());
                facts.add(Map.of("outputId", output.outputId(), "kind", output.kind().name(), "contentRef", output.contentRef(), "byteLength", Long.toString(output.byteLength())));
            }
            cursor = current.next(page);
        }
        byte[] bytes = InternalMaterialCodec.encode(Map.of("outputs", facts), 1_048_576).bytes();
        if (compare) require(Arrays.equals(read(name + ".outputs.json"), bytes), "ORIGINAL_OUTPUT_IDENTITIES_CHANGED"); else save(name + ".outputs.json", bytes);
        if (turn.turn().progress().termination().orElseThrow().reason() == TurnView.Termination.Reason.COMPLETED)
            requireCompletedSequence(texts, facts);
        return texts;
    }
    private static void requireCompletedSequence(List<String> texts, List<Map<String, Object>> facts) {
        require(facts.stream().map(fact -> fact.get("kind")).toList().equals(List.of("MESSAGE", "TOOL_RESULT", "MESSAGE"))
                && facts.stream().map(fact -> fact.get("outputId")).distinct().count() == 3,
                "EXACT_PROPOSAL_READ_FINAL_OUTPUT_SEQUENCE");
        // The empty assistant text is a retained Tool proposal fact; it is not a final answer and is not discarded.
        require(texts.size() == 2 && texts.get(0).isEmpty() && !texts.get(1).isEmpty(), "EXACT_EMPTY_PROPOSAL_AND_FINAL");
    }
    private static void requireReadPayload(ToolResultPayload payload) {
        String structured = payload.structuredJson().orElseThrow();
        require(payload.parts().size() == 1 && payload.parts().get(0) instanceof ToolResultPayload.Text text
                && text.value().equals(structured), "EXACT_READ_TEXT_AND_STRUCTURED_PAYLOAD");
        var fields = StrictJsonReader.read(structured.getBytes(StandardCharsets.UTF_8), 16_384).root().members();
        var expected = Map.of("sourceId", "policy", "title", "Retention policy", "uri", "https://example.org/policy",
                "text", "The retention period is 30 days.");
        require(fields.keySet().equals(expected.keySet()), "EXACT_READ_SOURCE_FIELDS");
        for (var entry : expected.entrySet()) require(fields.get(entry.getKey()) instanceof RawJsonValue.StringValue value
                && value.value().equals(entry.getValue()), "EXACT_ORIGINAL_READ_SOURCE_VALUE");
    }
    private TurnResponse terminal(SessionHandle handle, TurnRef turn) throws Exception {
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(120);
        while (true) {
            var response = await(handle.turn(turn));
            if (response.turn().progress().state() == TurnView.Progress.State.TERMINAL) return response;
            if (System.nanoTime() >= deadline) { save("timeout-" + turn.turnId() + ".json", SessionObservationCodec.encode(response).bytes()); throw new IllegalStateException("ORIGINAL_TURN_NOT_TERMINAL"); }
            Thread.sleep(100);
        }
    }
    private SessionRef session(String name) throws Exception { return ((CommandReceipt.SessionCreated) CommandReceiptReader.read(read("create-" + name + ".receipt.json")).result()).sessionRef(); }
    private CommandReceipt receipt(String name) throws Exception { return CommandReceiptReader.read(read(name + ".receipt.json")); }
    private void saveReceipt(String name, CommandReceipt receipt) throws Exception { save(name + ".receipt.json", CommandReceiptCodec.encode(receipt).bytes()); }
    private void exactManagement(String name, ManagementReceipt receipt) throws Exception { require(Arrays.equals(read(name + ".management.json"), ManagementCodec.receipt(receipt).bytes()), "ORIGINAL_MANAGEMENT_RECEIPT_CHANGED"); }
    private byte[] read(String name) throws Exception { Path file = state.resolve(name); require(Files.size(file) <= 16_777_216, "STATE_BOUND"); return Files.readAllBytes(file); }
    private void save(String name, byte[] bytes) throws Exception { Files.write(state.resolve(name), bytes, StandardOpenOption.CREATE_NEW); }
    private List<String> sortedReleases() { return new TreeSet<>(List.of(r1, r2)).stream().toList(); }
    private static String prompt(String marker) { return "Read the retention source and apply the active release skill. [skill-promotion:" + marker + "]"; }
    private static CommandKey key(String label) { return CommandKey.of("skill-promotion-" + label); }
    private static String managementKey(String label) { return "skill-promotion-" + label; }
    private static CommandReceipt accepted(CommandReply<?> reply) { require(reply instanceof CommandReply.Accepted<?>, "BUSINESS_ACCEPTANCE_UNCONFIRMED_KEEP_ORIGINAL_KEY"); return ((CommandReply.Accepted<?>) reply).receipt(); }
    private static CommandReceipt businessFound(CommandLookup value) { require(value.status() == CommandLookup.Status.FOUND, "ORIGINAL_BUSINESS_COMMAND_NOT_FOUND"); return value.commandView().orElseThrow().receipt(); }
    private static ManagementReceipt found(ManagementClient.Lookup lookup) { require(lookup instanceof ManagementClient.Found, "ORIGINAL_MANAGEMENT_COMMAND_NOT_OBSERVED"); return ((ManagementClient.Found) lookup).receipt(); }
    private static <R extends ManagementReceipt> R managementAccepted(ManagementClient.Reply<R> reply, Class<R> expected) { require(reply instanceof ManagementClient.Accepted<?>, "MANAGEMENT_ACCEPTANCE_UNCONFIRMED_KEEP_ORIGINAL_KEY"); return expected.cast(((ManagementClient.Accepted<?>) reply).receipt()); }
    private static <T> T await(CompletionStage<T> stage) throws Exception { return stage.toCompletableFuture().get(30, TimeUnit.SECONDS); }
    private static void require(boolean okay, String code) { if (!okay) throw new IllegalStateException(code); }
    private static void event(Map<String, ?> value) { System.out.println(new String(InternalMaterialCodec.encode(value, 16_384).bytes(), StandardCharsets.UTF_8)); }
}
