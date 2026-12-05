package io.github.ohyusu.longo.durable.postgres;

import static io.github.ohyusu.longo.durable.postgres.ChildCollectDeadlineProbe.*;

import io.github.ohyusu.longo.api.content.MessageContent;
import io.github.ohyusu.longo.api.message.MessageRole;
import io.github.ohyusu.longo.api.session.*;
import io.github.ohyusu.longo.api.wire.*;
import io.github.ohyusu.longo.durable.protocol.DurableAgentFrame;
import io.github.ohyusu.longo.protocol.decode.CommandReadContext;
import io.github.ohyusu.longo.protocol.json.StrictJsonReader;
import io.github.ohyusu.longo.protocol.runtime.AgentObservationCodec;
import com.alibaba.compileflow.engine.config.ProcessRuntimeMode;
import com.zaxxer.hikari.HikariConfig;
import com.zaxxer.hikari.HikariDataSource;
import java.lang.reflect.*;
import java.nio.ByteBuffer;
import java.nio.channels.FileChannel;
import java.nio.file.*;
import java.sql.*;
import java.time.temporal.ChronoUnit;
import java.util.*;
import java.util.concurrent.*;
import java.util.concurrent.atomic.*;
import javax.sql.DataSource;
import tools.jackson.databind.json.JsonMapper;

/**
 * Two actual child Sessions and Runs, original production receipts, and real PostgreSQL.
 * Only the model/tool peer and transport failure points are controlled by this consumer.
 */
public final class MultiChildRecoveryProbe {
    private static final JsonMapper JSON = JsonMapper.builder().build();

    public static void main(String[] args) throws Exception {
        require(args.length >= 2 && args.length <= 4, "Usage: scenario runtime-mode [owned-checkpoint [original-bundle]]");
        String scenario = args[0];
        ProcessRuntimeMode mode = ProcessRuntimeMode.valueOf(args[1]);
        Path checkpoint = args.length >= 3 ? Path.of(args[2]) : null;
        Path originalBundle = args.length == 4 ? Path.of(args[3]) : null;
        String url = System.getenv("LONGO_DURABLE_TEST_URL");
        require(url != null && url.startsWith("jdbc:postgresql://127.0.0.1:"), "Explicit owned loopback database required");
        var config = new HikariConfig();
        config.setJdbcUrl(url);
        config.setUsername(System.getenv().getOrDefault("LONGO_DURABLE_TEST_USER", "postgres"));
        config.setPassword(System.getenv().getOrDefault("LONGO_DURABLE_TEST_PASSWORD", ""));
        config.setMaximumPoolSize(20); config.setMinimumIdle(0); config.setConnectionTimeout(5000);
        config.setPoolName("multi-child-probe");
        try (var database = new HikariDataSource(config)) {
            migrate(database);
            var transport = new Transport(database);
            Map<String, Object> restored = scenario.endsWith("-resume")
                    ? JSON.readValue(Files.readAllBytes(Objects.requireNonNull(checkpoint)), Map.class) : Map.of();
            try (var f = new Fixture(transport.source, mode, restored, originalBundle)) {
                f.controls.multiple = true;
                var multiple = new Multiple(f, transport, restored);
                try {
                switch (scenario) {
                    case "both-pending" -> multiple.complete(false);
                    case "dispatch-ack-loss" -> multiple.complete(true);
                    case "mixed-unknown" -> multiple.unknown();
                    case "cancel-late" -> multiple.cancelLate();
                    case "adoption-crash-prepare" -> multiple.adoptionCrash(checkpoint);
                    case "adoption-crash-resume" -> multiple.adoptionResume();
                    case "dispatch-crash-prepare" -> multiple.dispatchCrash(checkpoint);
                    case "dispatch-crash-resume" -> multiple.dispatchResume();
                    default -> throw new IllegalArgumentException("Unknown multi-child scenario");
                }
                System.out.println("PASS " + scenario + " " + mode + " originalRun=" + f.run);
                } finally {
                    // Unblock JDBC before the application's bounded shutdown joins its workers.
                    transport.release.countDown();
                }
            }
        }
    }

    private static final class Multiple {
        final Fixture f;
        final Transport transport;
        CommandRef second;
        String secondKey;
        byte[] secondBody, secondReceipt;
        Multiple(Fixture fixture, Transport transport, Map<String, Object> state) {
            this.f = fixture; this.transport = transport;
            if (!state.isEmpty()) {
                second = CommandRef.of(f.session.scope(), (String) state.get("secondWork"));
                secondKey = (String) state.get("secondKey");
                secondBody = Base64.getDecoder().decode((String) state.get("secondBody"));
                secondReceipt = Base64.getDecoder().decode((String) state.get("secondReceipt"));
            }
        }
        void submitSecond() throws Exception {
            var request = new ChildSubmitRequest(new ChildDestination.NewSession(f.childTarget),
                    SubmitRequest.of(List.of(MessageContent.text("SECOND_CHILD")), Optional.empty(), Optional.empty(),
                            OptionalLong.empty(), Optional.of(f.databaseNow().plusSeconds(120).truncatedTo(ChronoUnit.MILLIS))));
            secondBody = CommandIntentCodec.encodeRequest(
                    new CommandIntentInput.SubmitChild(f.turn, ACTOR, request, Optional.empty())).bytes();
            secondKey = "second-child-" + UUID.randomUUID();
            var receipt = f.application.sessionAuthority().command(OWNER_AUTHORITY, secondKey,
                    StrictJsonReader.read(secondBody, 1_048_576), new CommandReadContext.SubmitChild(f.turn, ACTOR, Optional.empty()));
            second = receipt.commandRef(); secondReceipt = CommandReceiptCodec.encode(receipt).bytes();
            require(((CommandReceipt.ChildWorkAccepted) receipt.result()).goalRevision() == 1, "Second goal changed");
        }
        void begin(boolean loseAck) throws Exception {
            f.startOriginal();
            if (loseAck) transport.dispatchMode = "ack-loss";
            submitSecond();
            String firstRun = f.controls.childEntered.get(20, TimeUnit.SECONDS);
            String secondRun = f.controls.secondChildEntered.get(20, TimeUnit.SECONDS);
            require(!firstRun.equals(secondRun), "Two children reused a Run");
            require(f.controls.childCalls.get() == 2 && !f.controls.childReply.isDone()
                    && !f.controls.secondChildReply.isDone(), "Two independent children were not simultaneously pending");
            assertOriginalTopology();
            f.controls.collectBoth(f.work, second);
        }
        void complete(boolean loseAck) throws Exception {
            begin(loseAck);
            f.controls.deliverChild();
            await(() -> row(f.work).text("delivery_ref") != null, "first child delivery while sibling pending");
            require(row(second).text("delivery_ref") == null && !f.controls.secondChildReply.isDone(),
                    "Pending sibling became delivered");
            f.controls.deliverSecond();
            finishAndVerify();
            if (loseAck) require(transport.lostAcks.get() == 1, "Committed dispatch ACK-loss injection was not exercised");
        }
        void unknown() throws Exception {
            begin(false);
            f.controls.deliverChild(); f.controls.deliverUnknownSecond();
            String secondRun = f.controls.secondChildEntered.get(20, TimeUnit.SECONDS);
            await(() -> !f.rows("SELECT 1 FROM cf_durable_effect WHERE run_id=? AND element_id='tool' AND status='UNKNOWN'",
                    UUID.fromString(secondRun)).isEmpty(), "second child original UNKNOWN native Tool Effect");
            await(() -> row(f.work).text("delivery_ref") != null
                    && f.rows("SELECT 1 FROM cfa_durable_receipt WHERE tenant=? AND run_id=? AND operation='child-collect-prepare'",
                            f.namespace, f.run).size() == 2
                    && !f.rows("SELECT 1 FROM cfa_durable_inbox WHERE tenant=? AND child_run_id=? AND child_wait_kind='COLLECT' AND resolved=false",
                            f.namespace, UUID.fromString(f.run)).isEmpty(),
                    "completed sibling retained while parent waits for the original uncertain child");
            var success = work(f.work).delivery().orElseThrow();
            require(success.text().contains("ORIGINAL_CHILD_DELIVERY"), "Completed sibling output was overwritten");
            require(row(second).text("delivery_ref") == null && work(second).delivery().isEmpty(),
                    "UNKNOWN was incorrectly turned into a terminal child delivery");
            require(!f.rows("SELECT 1 FROM cf_durable_run WHERE run_id=? AND completed_at IS NULL AND termination_kind IS NULL",
                    UUID.fromString(secondRun)).isEmpty(), "Uncertain original child is no longer active");
            require(!f.rows("SELECT 1 FROM cf_durable_run WHERE run_id=? AND completed_at IS NULL",
                    UUID.fromString(f.run)).isEmpty(), "Parent completed with an unresolved required child");
            require(row(f.work).text("adoption_ref") == null && row(second).text("adoption_ref") == null,
                    "An incomplete Tool batch acquired a parent Step adoption");
            require(f.controls.unknownToolCalls.get() == 1 && f.controls.childCalls.get() == 2
                    && f.controls.parentCalls.get() == 1 && !f.controls.afterCollect.isDone(),
                    "UNKNOWN caused a redispatch or a successful successor model");
            assertOriginalTopology();
            // UNKNOWN remains pending verification. The separate cancel-late scenario proves parent cancellation.
        }
        void cancelLate() throws Exception {
            begin(false);
            f.application.sessionAuthority().command(OWNER_AUTHORITY, "cancel-" + UUID.randomUUID(), raw(Map.of()),
                    new CommandReadContext.Cancel(f.turn, ACTOR, Optional.empty()));
            require(f.only("SELECT first_cancel_command_id FROM cfa_durable_submission WHERE scope_id=? AND session_id=? AND turn_id=?",
                    f.domain, f.session.sessionId(), f.turn.turnId()).text("first_cancel_command_id") != null,
                    "Parent cancellation was not committed before late provider responses");
            f.controls.deliverChild(); f.controls.deliverSecond();
            await(() -> "CANCELLED".equals(f.only("SELECT status FROM cf_durable_run WHERE run_id=?",
                    UUID.fromString(f.run)).text("status")), "original parent cancellation terminal");
            await(() -> row(f.work).text("cancel_evidence_ref") != null && row(second).text("cancel_evidence_ref") != null,
                    "both original child cancellation obligations");
            require(row(f.work).text("adoption_ref") == null && row(second).text("adoption_ref") == null,
                    "Late child callback created a new parent adoption");
            require(f.controls.parentCalls.get() == 1, "Cancelled parent dispatched a successor model");
            assertOriginalTopology();
        }
        void adoptionCrash(Path checkpoint) throws Exception {
            begin(false);
            await(() -> !f.rows("SELECT 1 FROM cfa_durable_receipt WHERE tenant=? AND run_id=? AND operation='child-collect-prepare'",
                    f.namespace, f.run).isEmpty(), "original child collect prepared");
            transport.parentRun = f.run; transport.selectionArmed.set(true);
            f.controls.deliverChild(); f.controls.deliverSecond();
            require(transport.selectionReached.await(35, TimeUnit.SECONDS), "Adoption selection barrier not reached");
            require(row(f.work).text("adoption_ref") == null && row(second).text("adoption_ref") == null,
                    "Children already adopted before crash");
            var inputReceipt = f.only("SELECT request_digest FROM cfa_durable_receipt WHERE tenant=? AND run_id=? AND effect_id=? AND operation='materialize'",
                    f.namespace, f.run, transport.selectionEffect);
            var input = f.document(inputReceipt.text("request_digest"), DurableAgentFrame.class);
            assertTwoMessages(AgentObservationCodec.decodeMessages(input.agentState().get("messages")));
            require(f.only("SELECT count(*) AS count FROM cfa_durable_receipt r JOIN cf_durable_effect e ON e.run_id=CAST(r.run_id AS uuid) AND e.effect_id=CAST(r.effect_id AS uuid) WHERE r.tenant=? AND r.run_id=? AND r.operation='child-collect-accept' AND e.status='COMPLETED' AND e.consumed_at IS NOT NULL",
                    f.namespace, f.run).number("count") == 2, "Both original child accepts must be in a committed native checkpoint");
            save(checkpoint, false);
            System.out.println("CHECKPOINT two-child-results-committed adoption-pending"); System.out.flush();
            Runtime.getRuntime().halt(71);
        }
        void adoptionResume() throws Exception { finishAndVerify(); }
        void dispatchCrash(Path checkpoint) throws Exception {
            f.startOriginal(); f.prepareCollect();
            transport.dispatchMode = "crash";
            submitSecond();
            require(transport.dispatchReached.await(30, TimeUnit.SECONDS), "Second dispatch transaction barrier not reached");
            save(checkpoint, true);
            transport.release.countDown();
            // The worker halts only after delegate.commit() succeeds, before its ACK reaches the controller.
            new CountDownLatch(1).await(15, TimeUnit.SECONDS);
            throw new AssertionError("Committed second dispatch did not halt the JVM");
        }
        void dispatchResume() throws Exception {
            assertOriginalTopology(); replay();
            await(() -> !f.rows("SELECT 1 FROM cf_durable_effect WHERE run_id=? AND effect_id=? AND status='COMPLETED'",
                    UUID.fromString(f.run), UUID.fromString(row(second).text("dispatch_effect_id"))).isEmpty(),
                    "original committed second dispatch reconciled without reissuing child commands");
            require(row(f.work).text("adoption_ref") == null && row(second).text("adoption_ref") == null,
                    "Uncertain child execution acquired an invented adoption");
            require(f.controls.firstChildCalls.get() == 1 && f.controls.secondChildCalls.get() <= 1,
                    "Original child provider was redispatched after abrupt death");
            assertOriginalTopology();
            // A model in flight at crash remains UNKNOWN. This scenario proves identity/recovery safety, not success.
        }
        void finishAndVerify() throws Exception {
            var request = f.controls.afterCollect.get(35, TimeUnit.SECONDS);
            assertTwoMessages(request.messages());
            await(() -> row(f.work).text("adoption_ref") != null && row(second).text("adoption_ref") != null,
                    "both original child results adopted");
            List<String> refs = adoptionRefs();
            var first = f.document(refs.get(0), PostgresChildSelections.AdoptionProof.class);
            var next = f.document(refs.get(1), PostgresChildSelections.AdoptionProof.class);
            require(!refs.get(0).equals(refs.get(1)) && first.stepRef().equals(next.stepRef())
                    && Set.of(first.callId(), next.callId()).equals(Set.of("original-collect", "second-collect")),
                    "Both child sources were not bound to the same exact successor Step");
            f.controls.finishParent();
            await(() -> !f.rows("SELECT 1 FROM cfa_durable_admission WHERE scope_id=? AND run_id=? AND settled_final_seq IS NOT NULL",
                    f.domain, UUID.fromString(f.run)).isEmpty(), "parent original reusable settlement");
            require(f.only("SELECT count(*) AS count FROM cfa_durable_session_revision_fact WHERE scope_id=? AND session_id=? AND kind='CHILD_ADOPTED'",
                    f.domain, f.session.sessionId()).number("count") == 1, "Original adoption was duplicated");
            f.stop(); f.open(); replay();
            require(adoptionRefs().equals(refs), "Restart changed original adoption identities");
            assertTwoMessages(f.application.sessionAuthority().history(OWNER_AUTHORITY, f.session, 256).messages());
            require(f.controls.childCalls.get() == 2 && f.controls.parentCalls.get() == 2,
                    "Restart repeated a provider call");
            assertOriginalTopology();
        }
        List<String> adoptionRefs() { return List.of(row(f.work).text("adoption_ref"), row(second).text("adoption_ref")); }
        void assertTwoMessages(List<io.github.ohyusu.longo.api.message.AgentMessage> messages) {
            for (String id : List.of("original-collect", "second-collect")) {
                var found = messages.stream().filter(message -> message.role() == MessageRole.TOOL
                        && message.inResponseTo().map(call -> call.value().equals(id)).orElse(false)).toList();
                require(found.size() == 1, "Missing or duplicated original child TOOL " + id);
                require(JSON.writeValueAsString(AgentObservationCodec.encodeMessage(found.get(0)))
                        .contains(id.equals("original-collect") ? "ORIGINAL_CHILD_DELIVERY" : "SECOND_CHILD_DELIVERY"),
                        "Child source content changed");
            }
        }
        void assertOriginalTopology() {
            require(f.rows("SELECT work_command_id FROM cfa_durable_child_work WHERE scope_id=? AND session_id=? AND parent_turn_id=?",
                    f.domain, f.session.sessionId(), f.turn.turnId()).size() == 2, "Child work count changed");
            var links = f.rows("SELECT child_session_id FROM cfa_durable_child_link WHERE scope_id=? AND session_id=?",
                    f.domain, f.session.sessionId());
            require(links.size() == 2 && links.stream().map(row -> row.text("child_session_id")).distinct().count() == 2,
                    "Expected exactly two original child Sessions");
            require(f.rows("SELECT s.run_id FROM cfa_durable_submission s JOIN cfa_durable_child_work w ON w.child_submit_command_id=s.submit_command_id WHERE w.scope_id=? AND w.session_id=?",
                    f.domain, f.session.sessionId()).size() == 2, "Original child submissions were lost or duplicated");
        }
        void replay() throws Exception {
            f.replayOriginalChildCommand();
            var receipt = f.application.sessionAuthority().command(OWNER_AUTHORITY, secondKey,
                    StrictJsonReader.read(secondBody, 1_048_576), new CommandReadContext.SubmitChild(f.turn, ACTOR, Optional.empty()));
            require(Arrays.equals(secondReceipt, CommandReceiptCodec.encode(receipt).bytes()), "Second original receipt changed");
        }
        PostgresSessionAuthority.Row row(CommandRef work) {
            return f.only("SELECT * FROM cfa_durable_child_work WHERE scope_id=? AND work_command_id=?", f.domain, work.commandId());
        }
        ChildWorkResponse work(CommandRef work) { return f.application.sessionAuthority().childWork(OWNER_AUTHORITY, f.session, work); }
        void save(Path checkpoint, boolean dispatchCrash) throws Exception {
            var state = new LinkedHashMap<String, Object>();
            state.put("schema", "example.multi-child-checkpoint/1"); state.put("multiple", true);
            state.put("dispatchCrash", dispatchCrash); state.put("runtimeMode", f.mode.name());
            state.put("domain", f.domain); state.put("namespace", f.namespace);
            state.put("parentRelease", f.parent.releaseRef()); state.put("targetRelease", f.target.releaseRef());
            state.put("targetParent", f.targetParent.value()); state.put("targetBinding", f.childTarget.bindingRef());
            state.put("sessionScope", f.session.scope()); state.put("sessionId", f.session.sessionId());
            state.put("turnId", f.turn.turnId()); state.put("workId", f.work.commandId()); state.put("run", f.run);
            state.put("childKey", f.childKey); state.put("childBody", Base64.getEncoder().encodeToString(f.childBody));
            state.put("childReceipt", Base64.getEncoder().encodeToString(f.childReceipt));
            state.put("secondWork", second.commandId()); state.put("secondKey", secondKey);
            state.put("secondBody", Base64.getEncoder().encodeToString(secondBody));
            state.put("secondReceipt", Base64.getEncoder().encodeToString(secondReceipt));
            try (var channel = FileChannel.open(Objects.requireNonNull(checkpoint), StandardOpenOption.CREATE_NEW, StandardOpenOption.WRITE)) {
                ByteBuffer bytes = ByteBuffer.wrap(InternalMaterialCodec.encode(state, 1_048_576).bytes());
                while (bytes.hasRemaining()) channel.write(bytes); channel.force(true);
            }
        }
    }

    /** Faults affect JDBC transport only; all writes, locks and commits run through the production provider. */
    private static final class Transport {
        final DataSource source;
        volatile String dispatchMode, parentRun, selectionEffect;
        final AtomicInteger lostAcks = new AtomicInteger();
        final AtomicBoolean dispatchClaimed = new AtomicBoolean(), selectionArmed = new AtomicBoolean();
        final CountDownLatch dispatchReached = new CountDownLatch(1), selectionReached = new CountDownLatch(1),
                release = new CountDownLatch(1);
        Transport(DataSource database) {
            source = (DataSource) Proxy.newProxyInstance(DataSource.class.getClassLoader(), new Class<?>[] {DataSource.class},
                    (ignored, method, args) -> {
                        Object result = invoke(database, method, args);
                        return result instanceof Connection connection ? connection(connection) : result;
                    });
        }
        Connection connection(Connection delegate) {
            var dispatched = new AtomicBoolean();
            return (Connection) Proxy.newProxyInstance(Connection.class.getClassLoader(), new Class<?>[] {Connection.class},
                    (ignored, method, args) -> {
                        Object result = invoke(delegate, method, args);
                        if (method.getName().equals("commit") && dispatched.getAndSet(false)) {
                            if ("crash".equals(dispatchMode)) {
                                System.out.println("CHECKPOINT second-dispatch-committed before-parent-ack"); System.out.flush();
                                Runtime.getRuntime().halt(71);
                            }
                            if ("ack-loss".equals(dispatchMode) && lostAcks.compareAndSet(0, 1))
                                throw new SQLException("Injected committed second-child dispatch ACK loss", "08006");
                        }
                        if (method.getName().equals("rollback")) dispatched.set(false);
                        if (method.getName().equals("prepareStatement") && result instanceof PreparedStatement statement)
                            return statement(statement, args[0].toString(), dispatched);
                        return result;
                    });
        }
        PreparedStatement statement(PreparedStatement delegate, String sql, AtomicBoolean dispatched) {
            var parameters = new HashMap<Integer, Object>();
            return (PreparedStatement) Proxy.newProxyInstance(PreparedStatement.class.getClassLoader(),
                    new Class<?>[] {PreparedStatement.class}, (ignored, method, args) -> {
                        if (method.getName().equals("setString")) parameters.put((Integer) args[0], args[1]);
                        if (method.getName().equals("executeQuery")
                                && sql.startsWith("SELECT request_digest,result_digest,adoption_ref FROM cfa_durable_receipt ")
                                && Objects.equals(parentRun, parameters.get(2)) && "materialize:result".equals(parameters.get(4))
                                && selectionArmed.compareAndSet(true, false)) {
                            selectionEffect = (String) parameters.get(3); selectionReached.countDown();
                            if (!release.await(90, TimeUnit.SECONDS)) throw new SQLException("Selection barrier expired");
                        }
                        Object result = invoke(delegate, method, args);
                        if (method.getName().equals("executeUpdate") && dispatchMode != null
                                && sql.startsWith("UPDATE cfa_durable_child_work SET state='DISPATCHED'")
                                && Integer.valueOf(1).equals(result) && dispatchClaimed.compareAndSet(false, true)) {
                            dispatched.set(true); dispatchReached.countDown();
                            if ("crash".equals(dispatchMode) && !release.await(90, TimeUnit.SECONDS))
                                throw new SQLException("Dispatch barrier expired");
                        }
                        return result;
                    });
        }
    }
    private static Object invoke(Object target, Method method, Object[] args) throws Throwable {
        try { return method.invoke(target, args); }
        catch (InvocationTargetException failure) { throw failure.getCause(); }
    }
}
