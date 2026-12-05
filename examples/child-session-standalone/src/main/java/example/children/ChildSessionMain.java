package example.children;

import java.util.stream.Collectors;
import static example.children.ChildFixture.*;
import io.github.ohyusu.longo.api.Agent;
import io.github.ohyusu.longo.api.RunLimits;
import io.github.ohyusu.longo.api.session.*;
import io.github.ohyusu.longo.api.wire.*;
import io.github.ohyusu.longo.client.AgentClient;
import io.github.ohyusu.longo.client.ClientOptions;
import io.github.ohyusu.longo.harness.AgentHarness;
import io.github.ohyusu.longo.harness.HarnessAgent;
import io.github.ohyusu.longo.harness.session.*;
import io.github.ohyusu.longo.http.SessionPrincipal;
import io.github.ohyusu.longo.http.SessionHttpServer;
import java.nio.file.*;
import java.time.Duration;
import java.util.*;
import java.util.concurrent.*;
import java.util.concurrent.atomic.*;
import tools.jackson.databind.JsonNode;

/** Standalone public consumer; the same scenarios run against Java and HTTP SessionAccess. */
public final class ChildSessionMain {
    private static final CommandIntentInput.IntentActor ACTOR = new CommandIntentInput.IntentActor(
            "child-consumer", "operator", CommandIntentInput.ActorKind.SERVICE);
    private ChildSessionMain() {}
    public static void main(String[] args) {
        try {
            require(args.length == 2, "CONFIG_AND_RESULT_REQUIRED");
            run(JSON.readTree(read(Path.of(args[0]), 65536)), Path.of(args[1]));
        } catch (Exception failure) {
            System.err.println("CHILD_SESSION_CONSUMER_FAILED:" + failure.getClass().getSimpleName() + ":" + failure.getMessage());
            System.exit(1);
        }
    }

    private static void run(JsonNode config, Path resultFile) throws Exception {
        fields(config, Set.of("schema", "driver", "endpointUri", "credentialFile", "controlDirectory"));
        require(text(config, "schema").equals("example.child-session-consumer/v1"), "CONFIG_SCHEMA");
        Path control = Path.of(text(config, "controlDirectory"));
        Path evidence = resultFile.resolveSibling("evidence");
        String driver = text(config, "driver");
        require(Set.of("direct", "http").contains(driver), "EXACT_DRIVER");
        List<Map<String, Object>> steps = Collections.synchronizedList(new ArrayList<>());
        List<Map<String, Object>> reads = Collections.synchronizedList(new ArrayList<>());
        List<Map<String, Object>> turns = new ArrayList<>();
        AtomicInteger readCount = new AtomicInteger();
        Map<String, Object> result = new LinkedHashMap<>();
        try (var childModel = model(config, "researcher"); var parentModel = model(config, "parent")) {
            var childDefinition = Agent.builder().id("researcher").version("1").instructions(CHILD_SYSTEM)
                    .model(childModel).tools(List.of(readRecord(readCount, reads))).build();
            var parentDefinition = Agent.builder().id("coordinator").version("1").instructions(PARENT_SYSTEM)
                    .model(parentModel).tools(List.of()).build();
            var childHarness = AgentHarness.builder().stepAdmissionGate(evidenceGate("child", steps, () -> {})).build();
            var parentHarness = AgentHarness.builder().stepAdmissionGate(evidenceGate("parent", steps, () -> {})).build();
            try (var researcher = HarnessAgent.builder(childDefinition, childHarness)
                .maxSessionUpdates(8)
                .maxSessionPauseCauses(8)
                .build()) {
                var childAccess = researcher.sessionAccess(ACTOR, "child-owner", ignored -> true);
                var scope = ParentScopeRef.of(await(childAccess.creationScope()).scope());
                var target = ChildSessionTarget.of("researcher", childAccess, scope, CreateSessionRequest.defaults(), RunLimits.defaults());
                write(control.resolve("target.json"), Map.of("target", ChildWorkCodec.target(target.ref())));
                try (var coordinator = HarnessAgent.builder(parentDefinition, parentHarness)
                .maxSessionUpdates(8)
                .maxSessionPauseCauses(8)
                .children(new ChildSessionOptions(List.of(target), 4, 16))
                .build();
                        var connection = new Connection(driver, coordinator)) {
                    var parent = create(connection.access, "parent-original");
                    try (parent) {
                        var first = submitOriginal(parent, "parent-normal-1", "PARENT_CASE normal-1");
                        Map<String, Object> firstTurn = turnEvidence(parent, first.result().turnRef(), evidence, "parent-normal-1");
                        require(firstTurn.get("termination").equals("COMPLETED"), "FIRST_PARENT_NOT_COMPLETED");
                        turns.add(firstTurn);
                        CommandRef work1 = readWork(control.resolve("normal-1-work.json"));
                        ChildWorkResponse source1 = await(parent.childWork(work1));
                        verifyAdoption(source1, first.result().turnRef(), firstTurn, "collect-normal-1");
                        Files.write(evidence.resolve("work1-adopted.json"), SessionObservationCodec.encode(source1).bytes(), StandardOpenOption.CREATE_NEW);
                        var second = submitOriginal(parent, "parent-normal-2", "PARENT_CASE normal-2");
                        waitFile(control.resolve("child2-entered.json"));
                        CommandRef work2 = readWorkAfterWait(control.resolve("normal-2-work.json"));
                        ChildWorkResponse pending = await(parent.childWork(work2));
                        require(pending.goalRevision() == 2 && pending.linkCommand().equals(source1.linkCommand())
                                && pending.delivery().isEmpty() && pending.adoption().isEmpty(), "NEW_GOAL_NOT_INDEPENDENT");
                        for (int n = 0; n < 3; n++) {
                            ChildWorkResponse old = await(parent.childWork(work1));
                            require(old.delivery().orElseThrow().deliveryRef().equals(source1.delivery().orElseThrow().deliveryRef()), "OLD_DELIVERY_CHANGED");
                            var current = await(parent.childWork(work2));
                            require(current.delivery().isEmpty() && current.adoption().isEmpty(), "OLD_GOAL_SETTLED_NEW_WORK");
                            require(await(parent.turn(second.result().turnRef())).turn().progress().state() != TurnView.Progress.State.TERMINAL,
                                    "PARENT_FINAL_BEFORE_NEW_CHILD_DELIVERY");
                        }
                        Files.createFile(control.resolve("child2-release"));
                        Map<String, Object> secondTurn = turnEvidence(parent, second.result().turnRef(), evidence, "parent-normal-2");
                        require(secondTurn.get("termination").equals("COMPLETED"), "SECOND_PARENT_NOT_COMPLETED");
                        turns.add(secondTurn);
                        ChildWorkResponse source2 = await(parent.childWork(work2));
                        verifyAdoption(source2, second.result().turnRef(), secondTurn, "collect-normal-2");
                        require(Arrays.equals(CommandReceiptCodec.encode(source1.creation().orElseThrow()).bytes(), CommandReceiptCodec.encode(source2.creation().orElseThrow()).bytes())
                                && !Arrays.equals(CommandReceiptCodec.encode(source1.submission().orElseThrow()).bytes(), CommandReceiptCodec.encode(source2.submission().orElseThrow()).bytes()), "CHILD_IDENTITY_OR_RECEIPT_CHANGED");
                        var firstChild = source1.delivery().orElseThrow().source().turn();
                        var secondChild = source2.delivery().orElseThrow().source().turn();
                        require(firstChild.turnRef().sessionRef().equals(secondChild.turnRef().sessionRef())
                                && !firstChild.turnRef().equals(secondChild.turnRef())
                                && !firstChild.binding().executionRef().equals(secondChild.binding().executionRef()), "PERSISTENT_CHILD_TURN_RUN_IDENTITY");
                        Files.write(evidence.resolve("work2-adopted.json"), SessionObservationCodec.encode(source2).bytes(), StandardOpenOption.CREATE_NEW);
                        result.put("sameChildSessionTwoGoals", true);
                        result.put("oldGoalDidNotSettleNewWork", true);
                    }
                }
                // Parent owner closed. The borrowed child owner must remain usable.
                try (var borrowed = create(childAccess, "borrowed-owner-probe")) {
                    var submitted = submitOriginal(borrowed, "borrowed-owner-submit", "CHILD_CASE borrowed-owner");
                    var observed = turnEvidence(borrowed, submitted.result().turnRef(), evidence, "borrowed-owner");
                    require(observed.get("termination").equals("COMPLETED")
                            && ((List<?>) observed.get("outputs")).contains("BORROWED_CHILD_OWNER_REMAINS_OPEN"), "PARENT_CLOSED_BORROWED_CHILD_OWNER");
                    result.put("borrowedChildOwnerRemainsOpen", true); turns.add(observed);
                }
            }
            failedSettlement(driver, parentDefinition, childDefinition, steps, control, evidence, turns, result);
        } finally {
            write(evidence.resolve("runtime-progress.json"), Map.of("steps", steps, "reads", reads, "turns", turns));
        }
        result.put("schema", "example.child-session-result/v1"); result.put("driver", driver);
        result.put("actualReadTools", readCount.get()); result.put("reads", reads); result.put("steps", steps); result.put("turns", turns);
        write(resultFile, result);
    }

    private static void verifyAdoption(ChildWorkResponse work, TurnRef parent, Map<String, Object> outcome, String call) {
        require(work.parentTurn().equals(parent) && work.settlement().isEmpty(), "ORIGINAL_PARENT_WORK");
        var adopted = work.adoption().orElseThrow();
        require(adopted.runId().equals(outcome.get("runId")) && adopted.callId().equals(call)
                && work.delivery().isPresent(), "ACTUAL_ORIGINAL_RUN_ADOPTION_REQUIRED");
    }

    private static void failedSettlement(String driver, Agent parentDefinition, Agent childDefinition,
            List<Map<String, Object>> steps, Path control, Path evidence, List<Map<String, Object>> turns,
            Map<String, Object> result) throws Exception {
        CountDownLatch entered = new CountDownLatch(1), releaseParent = new CountDownLatch(1);
        AtomicBoolean first = new AtomicBoolean(true);
        var gate = evidenceGate("parent", steps, () -> {
            if (first.compareAndSet(true, false)) {
                entered.countDown();
                try { require(releaseParent.await(20, TimeUnit.SECONDS), "ORIGINAL_PARENT_GATE_TIMEOUT"); }
                catch (InterruptedException e) { Thread.currentThread().interrupt(); throw new IllegalStateException("PARENT_GATE_INTERRUPTED", e); }
            }
        });
        try (var childOwner = HarnessAgent.builder(childDefinition, AgentHarness.builder().stepAdmissionGate(evidenceGate("child", steps, () -> {})).build())
                .maxSessionUpdates(8)
                .maxSessionPauseCauses(8)
                .build()) {
            var exactAccess = childOwner.sessionAccess(ACTOR, "failure-child-owner", ignored -> true);
            var held = new HeldCreationAccess(exactAccess);
            var target = ChildSessionTarget.of("researcher", held, ParentScopeRef.of(await(held.creationScope()).scope()), CreateSessionRequest.defaults(), RunLimits.defaults());
            try (var parentOwner = HarnessAgent.builder(parentDefinition, AgentHarness.builder().stepAdmissionGate(gate).build())
                .maxSessionUpdates(8)
                .maxSessionPauseCauses(8)
                .children(new ChildSessionOptions(List.of(target), 4, 16))
                .build();
                    var connection = new Connection(driver, parentOwner);
                    var parent = create(connection.access, "failed-parent")) {
                try {
                var parentSubmit = submitOriginal(parent, "premature-parent", "PARENT_CASE premature");
                require(entered.await(20, TimeUnit.SECONDS), "ORIGINAL_PARENT_STEP_NOT_ENTERED");
                var childIntent = new ChildSubmitRequest(new ChildDestination.NewSession(target.ref()), SubmitRequest.text("CHILD_CASE must-not-start"));
                connection.childCommandsAllowed.set(false);
                try {
                    var denied = await(parent.submitChild(parentSubmit.result().turnRef(), childIntent, CommandKey.of("denied-original-child")));
                    require(denied instanceof CommandReply.AcceptanceUnconfirmed<?> refusal
                            && refusal.errorDeclaration().orElseThrow().code().equals("FORBIDDEN")
                            && held.createCalls.get() == 0, "CURRENT_PARENT_AUTHORITY_NOT_ENFORCED");
                } finally { connection.childCommandsAllowed.set(true); }
                var unknownTarget = new ChildSubmitRequest(new ChildDestination.NewSession(
                        new ChildTargetRef("unregistered", "sha256:" + "0".repeat(64))), SubmitRequest.text("CHILD_CASE must-not-start"));
                var deniedTarget = await(parent.submitChild(parentSubmit.result().turnRef(), unknownTarget, CommandKey.of("unknown-child-target")));
                require(deniedTarget instanceof CommandReply.Rejected<?> && held.createCalls.get() == 0, "UNREGISTERED_TARGET_STARTED_CHILD");
                result.put("currentParentAuthorizationChecked", true); result.put("unregisteredTargetRejected", true);
                var submitted = accepted(await(parent.submitChild(parentSubmit.result().turnRef(), childIntent, CommandKey.of("held-child-create"))));
                var original = submitted.receipt();
                require(held.accepted.await(20, TimeUnit.SECONDS), "REAL_CHILD_CREATE_WAS_NOT_ADMITTED");
                releaseParent.countDown();
                TurnResponse blocked = until(parent, parentSubmit.result().turnRef(), r -> r.turn().progress().state() == TurnView.Progress.State.BLOCKED);
                Files.write(evidence.resolve("failed-parent-blocked.json"), SessionObservationCodec.encode(blocked).bytes(), StandardOpenOption.CREATE_NEW);
                var next = submitOriginal(parent, "after-failed-parent", "PARENT_CASE after-settlement");
                require(await(parent.turn(next.result().turnRef())).turn().binding().kind() == TurnView.Binding.Kind.UNBOUND, "NEXT_PARENT_TURN_ESCAPED");
                ChildWorkResponse before = await(parent.childWork(original.commandRef()));
                var settlement = new ChildSettlementRequest(before.workRevision(), List.of(new ChildSettlementRequest.Item(
                        original.commandRef(), before.delivery().map(ChildWorkResponse.Delivery::deliveryRef),
                        ChildSettlementRequest.Disposition.NOT_ADOPTED, "EXAMPLE_FAILURE_CLEANUP")));
                Files.createFile(control.resolve("settlement-started"));
                var settled = accepted(await(parent.settleChildWork(parentSubmit.result().turnRef(), settlement, CommandKey.of("settle-original-failure"))));
                Files.createFile(control.resolve("failed-work-settled"));
                var replay = accepted(await(parent.settleChildWork(parentSubmit.result().turnRef(), settlement, CommandKey.of("settle-original-failure"))));
                require(Arrays.equals(CommandReceiptCodec.encode(settled.receipt()).bytes(), CommandReceiptCodec.encode(replay.receipt()).bytes()), "SETTLEMENT_RECEIPT_CHANGED");
                Map<String, Object> failed = turnEvidence(parent, parentSubmit.result().turnRef(), evidence, "failed-parent-settled");
                require(failed.get("termination").equals("FAILED"), "UNADOPTED_CHILD_BECAME_SUCCESS");
                turns.add(failed); turns.add(turnEvidence(parent, next.result().turnRef(), evidence, "after-settlement"));
                held.releaseOriginal();
                // Wait on the original lookup and then read its original child Session; no substitute key.
                await(exactAccess.creationCommand(before.createLookup()));
                long lateEnd = System.nanoTime() + TimeUnit.SECONDS.toNanos(20);
                ChildWorkResponse late;
                do { late = await(parent.childWork(original.commandRef())); if (late.creation().isPresent()) break; Thread.sleep(20); }
                while (System.nanoTime() < lateEnd);
                require(late.creation().isPresent(), "ORIGINAL_LATE_CREATE_FACT_NOT_OBSERVED");
                try (var child = exactAccess.session(held.actualSession)) {
                    var snapshot = await(child.snapshot());
                    require(snapshot.historyHead() == 0 && snapshot.collections().turns().count() == 0, "SETTLED_WORK_STARTED_CHILD_BUSINESS");
                    Files.write(evidence.resolve("created-child-after-settlement.json"), SessionObservationCodec.encode(snapshot).bytes(), StandardOpenOption.CREATE_NEW);
                }
                ChildWorkResponse after = await(parent.childWork(original.commandRef()));
                require(after.admissionClosed() && after.adoption().isEmpty() && after.submission().isEmpty()
                        && held.createCalls.get() == 1 && new HashSet<>(held.createKeys).size() == 1, "LATE_REPLY_REOPENED_WORK");
                var finalTurn = await(parent.turn(parentSubmit.result().turnRef()));
                require(finalTurn.turn().progress().termination().orElseThrow().reason() == TurnView.Termination.Reason.FAILED
                        && finalTurn.turn().binding().executionRef().orElseThrow().id().equals(failed.get("runId")), "LATE_REPLY_REOPENED_PARENT");
                var lateTurnEvidence = turnEvidence(parent, parentSubmit.result().turnRef(), evidence, "failed-parent-after-late-create");
                require(lateTurnEvidence.get("outputs").equals(failed.get("outputs")) && lateTurnEvidence.get("code").equals(failed.get("code")), "LATE_REPLY_CHANGED_ORIGINAL_FINAL_BYTES_OR_REASON");
                Files.write(evidence.resolve("work-after-late-create.json"), SessionObservationCodec.encode(after).bytes(), StandardOpenOption.CREATE_NEW);
                result.put("lateCreateReplyDidNotLaunchChild", true); result.put("failedParentNotReopened", true);
                } finally { releaseParent.countDown(); held.releaseOriginal(); }
            }
        }
    }

    private static SessionHandle create(SessionAccess access, String key) throws Exception {
        var scope = ParentScopeRef.of(await(access.creationScope()).scope());
        var created = accepted(await(access.createSession(scope, CreateSessionRequest.defaults(), CommandKey.of(key))));
        return access.session(created.result().sessionRef());
    }
    private static CommandRef readWorkAfterWait(Path file) throws Exception { waitFile(file); return readWork(file); }
    private static CommandRef readWork(Path file) throws Exception {
        var value = JSON.readTree(read(file, 1048576)).get("workCommand");
        return CommandRef.of(text(value, "scope"), text(value, "commandId"));
    }
    private static void waitFile(Path file) throws Exception {
        long end = System.nanoTime() + TimeUnit.SECONDS.toNanos(30);
        while (!Files.isRegularFile(file)) { require(System.nanoTime() < end, "ORIGINAL_CONTROL_FILE_TIMEOUT"); Thread.sleep(20); }
    }

    private static final class Connection implements AutoCloseable {
        final SessionAccess access;
        final AtomicBoolean childCommandsAllowed = new AtomicBoolean(true);
        private final SessionHttpServer server;
        private final AgentClient client;

        Connection(String mode, HarnessAgent owner) throws Exception {
            if (mode.equals("direct")) {
                access = owner.sessionAccess(ACTOR, "parent-owner", permission -> childCommandsAllowed.get() || !permission.name().equals("SUBMIT_CHILD"));
                server = null;
                client = null;
                return;
            }
            String token = UUID.randomUUID().toString();
            SessionHttpServer acquiredServer = SessionHttpServer.localV1(owner,
                    supplied -> supplied.equals(token) ? Optional.of(new SessionPrincipal(
                            "child-tenant", "child-app", ACTOR, "sha256:" + "a".repeat(64),
                            EnumSet.allOf(SessionPrincipal.Permission.class).stream()
                                    .filter(permission -> childCommandsAllowed.get() || !permission.name().equals("SUBMIT_CHILD"))
                                    .collect(Collectors.toUnmodifiableSet()))) : Optional.empty(),
                    "child-tenant", "child-app", 0, 8, 32);
            try {
                client = AgentClient.open(ClientOptions.of(acquiredServer.uri(), () -> token,
                        ACTOR.issuerId(), ACTOR.subjectId(), ClientOptions.ActorKind.SERVICE,
                        Duration.ofSeconds(20), 4194304, 1048576));
            } catch (Exception | Error failure) {
                try {
                    acquiredServer.close();
                } catch (Exception | Error cleanupFailure) {
                    if (cleanupFailure != failure) {
                        failure.addSuppressed(cleanupFailure);
                    }
                }
                throw failure;
            }
            access = client;
            server = acquiredServer;
        }

        @Override
        public void close() {
            Throwable primaryFailure = null;
            try {
                if (client != null) {
                    client.close();
                }
            } catch (RuntimeException | Error failure) {
                primaryFailure = failure;
                throw failure;
            } finally {
                if (server != null) {
                    try {
                        server.close();
                    } catch (RuntimeException | Error cleanupFailure) {
                        if (primaryFailure == null) {
                            throw cleanupFailure;
                        }
                        if (cleanupFailure != primaryFailure) {
                            primaryFailure.addSuppressed(cleanupFailure);
                        }
                    }
                }
            }
        }
    }
}
