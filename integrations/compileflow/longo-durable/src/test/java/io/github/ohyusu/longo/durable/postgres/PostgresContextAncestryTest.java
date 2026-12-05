package io.github.ohyusu.longo.durable.postgres;

import io.github.ohyusu.longo.api.Agent;
import io.github.ohyusu.longo.api.identity.RunId;
import io.github.ohyusu.longo.api.runtime.AgentRequest;
import io.github.ohyusu.longo.durable.DurableAgentDeployment;
import io.github.ohyusu.longo.durable.DurableAgentHostPolicy;
import io.github.ohyusu.longo.durable.binding.DurableModelBinding;
import io.github.ohyusu.longo.durable.protocol.DurableAgentContinuation;
import io.github.ohyusu.longo.durable.protocol.DurableAgentFrame;
import io.github.ohyusu.longo.durable.protocol.DurableAgentProcess;
import io.github.ohyusu.longo.harness.AgentHarness;
import io.github.ohyusu.longo.testkit.ScriptedModel;
import com.alibaba.compileflow.durable.api.effect.EffectRecoveryPlan;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import static org.junit.jupiter.api.Assertions.*;
import io.github.ohyusu.longo.api.identity.MessageId;
import io.github.ohyusu.longo.api.message.AgentMessage;
import io.github.ohyusu.longo.api.session.CommandRef;
import io.github.ohyusu.longo.durable.evidence.*;
import io.github.ohyusu.longo.durable.protocol.DurableStepEvidence;
import io.github.ohyusu.longo.harness.step.*;
import java.lang.reflect.*;
import java.util.*;
import org.junit.jupiter.api.Test;

/** Offset/identity oracle for original materialize-to-accepted-message association. */
class PostgresContextAncestryTest {
    @Test void laterAdoptionNeverContaminatesEarlierMessageAndEveryLaterSuffixKeepsSource() throws Exception {
        var sources = new HashMap<MessageId, String>(); var identities = new HashMap<MessageId, String>();
        var steps = List.of(step(1, 4, "a".repeat(64), false), step(2, 7, "b".repeat(64), true));
        for (int index = 4; index < 10; index++) bind(message(index, "body-" + index), index, steps, sources, identities);
        assertEquals(Set.of(MessageId.of("m7"), MessageId.of("m8"), MessageId.of("m9")), sources.keySet());
        assertTrue(sources.values().stream().allMatch("b".repeat(64)::equals));
        assertEquals(3, identities.size());
    }
    @Test void eachMessageUsesItsExactProducingStepNotWholeRunUnion() throws Exception {
        var sources = new HashMap<MessageId, String>(); var identities = new HashMap<MessageId, String>();
        var steps = List.of(step(1, 4, "a".repeat(64), true), step(2, 7, "b".repeat(64), true));
        bind(message(6, "earlier"), 6, steps, sources, identities);
        bind(message(7, "later"), 7, steps, sources, identities);
        assertEquals("a".repeat(64), sources.get(MessageId.of("m6")));
        assertEquals("b".repeat(64), sources.get(MessageId.of("m7")));
        assertEquals(SourceMessageDigests.messageDigest(message(6, "earlier")), identities.get(MessageId.of("m6")));
    }
    @Test void sameMessageIdCannotSilentlyChangeBodyOrProvenance() throws Exception {
        var sources = new HashMap<MessageId, String>(); var identities = new HashMap<MessageId, String>();
        var steps = List.of(step(1, 4, "a".repeat(64), true), step(2, 7, "b".repeat(64), true));
        var original = message(6, "original"); bind(original, 6, steps, sources, identities);
        assertThrows(IllegalStateException.class, () -> bind(message(6, "rewritten"), 6, steps, sources, identities));
        assertThrows(IllegalStateException.class, () -> bind(original, 7, steps, sources, identities));
    }
    @Test void resultProofRoundTripsOriginalNestedEligibilityIdentityWithoutCurrentTime() {
        var evidence = new TestEvidenceStore(); var docs = new EvidenceDocuments(evidence);
        var proof = new PostgresContextAdoptions.ResultProof(1, PostgresContextAdoptions.SCHEMA, "session", "turn",
                UUID.randomUUID().toString(), "effect", "materialize", "a".repeat(64), "b".repeat(64), "c".repeat(64),
                "d".repeat(64), "e".repeat(64), false, "context.source-invalidated");
        assertEquals(proof, docs.read(docs.save(proof), PostgresContextAdoptions.ResultProof.class));
    }
    @Test void outerDeadlineStopRetainsEarlierEligibilityAllowAndVerifiesItsOriginalFrame() {
        var f = new EligibleFixture();
        var proof = f.proof(false, "budget.duration");
        PostgresManagedRuntime.verifyEligibilityResult(proof, "ALLOW", "sha256:" + f.allowedRef, f.stoppedRef,
                f.run, f.frame.bindingDigest(), f.documents);
        f.store.content.remove(f.frameRef);
        assertThrows(IllegalStateException.class, () -> PostgresManagedRuntime.verifyEligibilityResult(proof, "ALLOW",
                "sha256:" + f.allowedRef, f.stoppedRef, f.run, f.frame.bindingDigest(), f.documents));
    }
    @Test void innerStopRemainsTheExactSelectedWinnerAndCannotBeOverridden() {
        var f = new EligibleFixture();
        var stop = f.proof(false, "release.execution-revoked");
        PostgresManagedRuntime.verifyEligibilityResult(stop, "STOP", "sha256:" + f.stoppedRef, f.stoppedRef,
                f.run, f.frame.bindingDigest(), f.documents);
        assertThrows(IllegalStateException.class, () -> PostgresManagedRuntime.verifyEligibilityResult(stop, "STOP",
                "sha256:" + f.allowedRef, f.stoppedRef, f.run, f.frame.bindingDigest(), f.documents));
        assertThrows(IllegalStateException.class, () -> PostgresManagedRuntime.verifyEligibilityResult(f.proof(true, null), "STOP",
                "sha256:" + f.stoppedRef, f.stoppedRef, f.run, f.frame.bindingDigest(), f.documents));
    }
    @Test void outerStopDoesNotTurnUnknownDecisionOrWrongRunIntoHistoricalAllow() {
        var f = new EligibleFixture(); var stop = f.proof(false, "budget.duration");
        assertThrows(IllegalStateException.class, () -> PostgresManagedRuntime.verifyEligibilityResult(stop, "UNKNOWN",
                "sha256:" + f.allowedRef, f.stoppedRef, f.run, f.frame.bindingDigest(), f.documents));
        assertThrows(IllegalStateException.class, () -> PostgresManagedRuntime.verifyEligibilityResult(stop, "ALLOW",
                "sha256:" + f.allowedRef, f.stoppedRef, UUID.randomUUID().toString(), f.frame.bindingDigest(), f.documents));
        assertThrows(IllegalStateException.class, () -> PostgresManagedRuntime.verifyEligibilityResult(stop, "ALLOW",
                "sha256:" + f.allowedRef, f.stoppedRef, f.run, "f".repeat(64), f.documents));
    }
    private static final class EligibleFixture {
        final TestEvidenceStore store = new TestEvidenceStore();
        final EvidenceDocuments documents = new EvidenceDocuments(store);
        final String run = UUID.randomUUID().toString();
        final DurableAgentFrame frame;
        final String frameRef, allowedRef, stoppedRef = "9".repeat(64);
        EligibleFixture() {
            var now = Instant.parse("2026-10-28T00:00:00Z");
            var agent = Agent.builder().id("eligibility-boundary").version("1")
                    .instructions("Answer").model(new ScriptedModel("model")).build();
            var deployment = new DurableAgentDeployment(agent,
                    AgentHarness.builder().clock(Clock.fixed(now, ZoneOffset.UTC)).build(),
                    "0".repeat(64), List.of(DurableModelBinding.agentDefault(agent, "a".repeat(64))), List.of(),
                    new DurableAgentHostPolicy(Optional.empty(), Optional.empty(), "c".repeat(64)));
            frame = DurableAgentProcess.initialFrame(deployment,
                    AgentRequest.text("original"), RunId.of(run), now);
            frameRef = documents.save(frame);
            allowedRef = documents.save(new DurableAgentContinuation(run, frameRef,
                    DurableAgentContinuation.Route.STEP,
                    EffectRecoveryPlan.manual(), Map.of()));
        }
        PostgresContextAdoptions.ResultProof proof(boolean allowed, String reason) {
            return new PostgresContextAdoptions.ResultProof(1, PostgresContextAdoptions.SCHEMA, "session", "turn", run,
                    "effect", "materialize", frameRef, "1".repeat(64), stoppedRef, frameRef, "2".repeat(64), allowed, reason);
        }
    }

    @Test void completeHistoryRetainsIndependentProofWithoutAssigningLaterSources() throws Exception {
        var sources = new HashMap<MessageId, String>();
        var identities = new HashMap<MessageId, String>();
        var earlier = message(1, "independent");
        var later = message(2, "derived");
        var steps = List.of(step(1, 2, "a".repeat(64), false), step(2, 4, "b".repeat(64), true));
        bindComplete(earlier, 2, steps, sources, identities);
        bindComplete(later, 4, steps, sources, identities);
        assertEquals("a".repeat(64), sources.get(earlier.id()));
        assertEquals("b".repeat(64), sources.get(later.id()));
        var lineage = List.of(
                new MessageSourceLineage(earlier.id(), identities.get(earlier.id()), "sha256:" + sources.get(earlier.id()), List.of(), true, true),
                new MessageSourceLineage(later.id(), identities.get(later.id()), "sha256:" + sources.get(later.id()), List.of(), true, false));
        var conversation = List.of(AgentMessage.system(MessageId.of("system"), "runtime"),
                AgentMessage.user(MessageId.of("user"), "input"), earlier, later);
        var projected = SourceHistoryProjection.project(conversation, lineage);
        assertEquals(conversation, projected.conversation());
        assertTrue(projected.omitted().isEmpty());
    }

    @Test void completeHistoryRejectsMissingOriginalStepAndReusedMessageWithDifferentProof() throws Exception {
        var sources = new HashMap<MessageId, String>();
        var identities = new HashMap<MessageId, String>();
        var message = message(1, "original");
        assertThrows(IllegalStateException.class, () -> bindComplete(message, 2, List.of(), sources, identities));
        bindComplete(message, 2, List.of(step(1, 2, "a".repeat(64), false)), sources, identities);
        assertThrows(IllegalStateException.class, () -> bindComplete(message, 3,
                List.of(step(2, 3, "b".repeat(64), false)), sources, identities));
    }


    @Test void historyReadStopsAtFirstOverBudgetRowBeforeRetainingItsIdentity() throws Exception {
        byte[] payload = new byte[512 * 1024];
        var queries = new HistoryQueries(130, index -> historyFact(index, payload), false);
        var failure = assertThrows(IllegalStateException.class, () -> history(queries.connection(), 131));
        assertEquals("Context original provenance mismatch", failure.getMessage());
        assertEquals(129, queries.payloadReads);
        assertEquals(129, queries.emissionNextCalls);
        assertEquals(128, queries.retainedIdentities,
                "The first over-budget payload must not become another retained history row");
        assertEquals(1, queries.fetchSize);
        assertTrue(queries.resultClosed);
        assertTrue(queries.statementClosed);
        assertEquals(0, queries.transactionChanges);
    }

    @Test void historyReadAcceptsExactByteBudgetAndKeepsOriginalOrderAndHorizon() throws Exception {
        byte[] payload = new byte[512 * 1024];
        var queries = new HistoryQueries(128, index -> historyFact(index, payload), false);
        List<?> actual = history(queries.connection(), 129);
        assertEquals(128, actual.size());
        for (int index = 0; index < actual.size(); index++) {
            var fact = ownedFact(actual.get(index));
            assertEquals(new UUID(0, index + 1).toString(), fact.text("run_id"));
            assertSame(payload, fact.bytes("payload"));
        }
        assertEquals(Map.of(1, "execution", 2, "session", 3, 129L), queries.emissionParameters);
        assertTrue(queries.emissionSql.endsWith("ORDER BY position"));
        assertEquals(1, queries.fetchSize);
        assertEquals(128, queries.payloadReads);
        assertEquals(128, queries.retainedIdentities);
        assertTrue(queries.resultClosed);
        assertTrue(queries.statementClosed);
        assertEquals(0, queries.transactionChanges);
    }

    @Test void historyCursorClosesAndPreservesDatabaseFailureWithoutPartialResult() throws Exception {
        var failure = new java.sql.SQLException("original history read failure", "08006");
        var queries = new HistoryQueries(3, index -> historyFact(index, new byte[32]), false);
        queries.payloadFailure = failure;
        assertSame(failure, assertThrows(java.sql.SQLException.class, () -> history(queries.connection(), 4)));
        assertEquals(2, queries.payloadReads);
        assertEquals(1, queries.retainedIdentities);
        assertTrue(queries.resultClosed);
        assertTrue(queries.statementClosed);
        assertEquals(0, queries.transactionChanges);
    }

    @Test void historyReadRequiresOriginalTransactionBeforeOpeningAnyStatement() {
        var queries = new HistoryQueries(0, index -> historyFact(index, new byte[0]), true);
        assertThrows(IllegalArgumentException.class, () -> history(queries.connection(), 0));
        assertEquals(0, queries.statements);
        assertEquals(0, queries.transactionChanges);
    }

    private static Map<String, Object> historyFact(int index, byte[] payload) {
        return Map.of("run_id", new UUID(0, index + 1), "payload", payload,
                "digest", "a".repeat(64));
    }

    private static List<?> history(java.sql.Connection connection, long horizon) throws Exception {
        var method = PostgresContextAdoptions.class.getDeclaredMethod("historyEmissions",
                java.sql.Connection.class, PostgresSessionAuthority.Row.class, long.class);
        method.setAccessible(true);
        var head = new PostgresSessionAuthority.Row(Map.of("command_scope_ref", "scope", "session_id", "session"));
        try {
            return (List<?>) method.invoke(new PostgresContextAdoptions("execution", null, null),
                    connection, head, horizon);
        } catch (InvocationTargetException failure) {
            if (failure.getCause() instanceof Exception known) throw known;
            if (failure.getCause() instanceof Error known) throw known;
            throw failure;
        }
    }

    private static PostgresSessionAuthority.Row ownedFact(Object owned) throws Exception {
        var method = owned.getClass().getDeclaredMethod("fact");
        method.setAccessible(true);
        return (PostgresSessionAuthority.Row) method.invoke(owned);
    }

    /** JDBC cursor fixture: payloads are shared opaque byte arrays, not a PG or Agent lifecycle claim. */
    private static final class HistoryQueries {
        final int count;
        final java.util.function.IntFunction<Map<String, Object>> fact;
        final boolean autoCommit;
        int payloadReads, emissionNextCalls, retainedIdentities, statements, transactionChanges;
        int fetchSize;
        boolean resultClosed, statementClosed;
        String emissionSql;
        Map<Integer, Object> emissionParameters;
        java.sql.SQLException payloadFailure;

        HistoryQueries(int count, java.util.function.IntFunction<Map<String, Object>> fact, boolean autoCommit) {
            this.count = count; this.fact = fact; this.autoCommit = autoCommit;
        }

        java.sql.Connection connection() {
            return proxy(java.sql.Connection.class, (method, args) -> switch (method) {
                case "getAutoCommit" -> autoCommit;
                case "prepareStatement" -> statement((String) args[0]);
                case "commit", "rollback", "setAutoCommit" -> { transactionChanges++; throw new AssertionError("Borrowed transaction changed"); }
                case "close" -> null;
                default -> throw new AssertionError("Unexpected Connection call: " + method);
            });
        }

        private java.sql.PreparedStatement statement(String sql) {
            statements++;
            boolean emissions = sql.contains("origin_kind='EMISSION'");
            var parameters = new HashMap<Integer, Object>();
            if (emissions) { emissionSql = sql; emissionParameters = parameters; }
            else assertTrue(sql.endsWith("position=1"), sql);
            return proxy(java.sql.PreparedStatement.class, (method, args) -> switch (method) {
                case "setObject", "setString", "setLong" -> { parameters.put((Integer) args[0], args[1]); yield null; }
                case "setFetchSize" -> { if (emissions) fetchSize = (Integer) args[0]; yield null; }
                case "executeQuery" -> result(emissions);
                case "close" -> { if (emissions) statementClosed = true; yield null; }
                default -> throw new AssertionError("Unexpected PreparedStatement call: " + method);
            });
        }

        private java.sql.ResultSet result(boolean emissions) {
            int[] row = {-1};
            List<String> columns = emissions ? List.of("run_id", "payload", "digest") : List.of("origin_kind");
            var metadata = proxy(java.sql.ResultSetMetaData.class, (method, args) -> switch (method) {
                case "getColumnCount" -> columns.size();
                case "getColumnLabel" -> columns.get((Integer) args[0] - 1);
                default -> throw new AssertionError("Unexpected metadata call: " + method);
            });
            return proxy(java.sql.ResultSet.class, (method, args) -> switch (method) {
                case "next" -> { if (emissions) emissionNextCalls++; yield ++row[0] < (emissions ? count : 1); }
                case "getMetaData" -> metadata;
                case "getObject", "getBytes", "getString" -> {
                    String name = args[0] instanceof Integer index ? columns.get(index - 1) : (String) args[0];
                    if (emissions && name.equals("payload")) {
                        payloadReads++;
                        if (payloadFailure != null && row[0] == 1) throw payloadFailure;
                    }
                    if (emissions && name.equals("run_id")) retainedIdentities++;
                    Object value = emissions ? fact.apply(row[0]).get(name) : "INPUT";
                    yield method.equals("getString") && value != null ? value.toString() : value;
                }
                case "close" -> { if (emissions) resultClosed = true; yield null; }
                default -> throw new AssertionError("Unexpected ResultSet call: " + method);
            });
        }
    }

    @FunctionalInterface private interface JdbcCall { Object invoke(String method, Object[] args) throws Throwable; }
    private static <T> T proxy(Class<T> type, JdbcCall call) {
        return type.cast(Proxy.newProxyInstance(type.getClassLoader(), new Class<?>[] {type},
                (ignored, method, args) -> call.invoke(method.getName(), args)));
    }

    private static void bindComplete(AgentMessage message, int index, List<?> steps,
            Map<MessageId, String> sources, Map<MessageId, String> identities) throws Exception {
        var method = PostgresContextAdoptions.class.getDeclaredMethod("bindMessage", AgentMessage.class,
                int.class, List.class, Map.class, Map.class, boolean.class);
        method.setAccessible(true);
        try { method.invoke(null, message, index, steps, sources, identities, true); }
        catch (InvocationTargetException failure) {
            if (failure.getCause() instanceof RuntimeException known) throw known;
            throw failure;
        }
    }

    private static AgentMessage message(int index, String text) { return AgentMessage.assistant(MessageId.of("m" + index), text, List.of()); }
    private static Object step(int turn, int from, String proof, boolean sourced) throws Exception {
        var projected = AgentMessage.context(MessageId.of("context" + turn), "source", Map.of());
        var op = new ContextOperationEvidence(ContextOperationEvidence.Kind.RETRIEVAL, CommandRef.of("scope", "prepare" + turn),
                "sha256:" + "1".repeat(64), "sha256:" + "2".repeat(64), turn, projected.id(), SourceMessageDigests.messageDigest(projected), List.of());
        StepSourceEvidence sources = sourced ? new StepSourceEvidence(List.of(), List.of(), List.of(), List.of(), List.of(op)) : StepSourceEvidence.NONE;
        Class<?> type = Class.forName(PostgresContextAdoptions.class.getName() + "$StepBinding");
        var constructor = type.getDeclaredConstructor(int.class, int.class, String.class, String.class, List.class, boolean.class); constructor.setAccessible(true);
        return constructor.newInstance(turn, from, proof, "4".repeat(64), sources.claims(), !sources.isEmpty());
    }
    private static void bind(AgentMessage message, int index, List<?> steps, Map<MessageId, String> sources,
            Map<MessageId, String> identities) throws Exception {
        var method = PostgresContextAdoptions.class.getDeclaredMethod("bindMessage", AgentMessage.class, int.class, List.class, Map.class, Map.class);
        method.setAccessible(true);
        try { method.invoke(null, message, index, steps, sources, identities); }
        catch (InvocationTargetException failure) {
            if (failure.getCause() instanceof RuntimeException known) throw known;
            throw failure;
        }
    }
}
