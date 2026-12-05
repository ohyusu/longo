package io.github.ohyusu.longo.durable.postgres;

import io.github.ohyusu.longo.durable.session.SessionAuthorityException;
import com.alibaba.compileflow.durable.api.run.ProcessRun;
import com.alibaba.compileflow.durable.api.run.ProcessRunControl;
import com.alibaba.compileflow.durable.api.run.ProcessRunControlState;
import com.alibaba.compileflow.durable.api.run.ProcessRunId;
import com.alibaba.compileflow.durable.api.run.ProcessRunStatus;
import com.alibaba.compileflow.durable.api.run.ProcessRunTermination;
import com.alibaba.compileflow.durable.api.run.ProcessStopPolicy;
import com.alibaba.compileflow.durable.api.run.ActiveWorkSummary;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.*;

/** Native closure contracts only; the public PostgreSQL consumer verifies actual terminal adoption. */
class PostgresSessionTurnLifecycleTest {
    private static final Instant AT = Instant.parse("2026-11-18T08:00:00Z");
    private static final UUID RUN = UUID.fromString("7c48398f-2e35-4acf-9871-1bd485f50720");
    private static final UUID INTENT = UUID.fromString("3ed2e814-ab94-4e91-bfc6-6452e330b56e");
    private static final UUID EFFECT = UUID.fromString("18db088b-c85e-4c8f-a852-d13a79cf0e5e");
    private static final ActiveWorkSummary UNKNOWN = new ActiveWorkSummary(0, 0, 1, 0, 1, 1);

    @Test void ordinaryCompletionRetainsEmptyClosureWithoutInventingAStopIntent() {
        var closure = PostgresSessionTurnLifecycle.executionClosure(
                run(ProcessRunStatus.SUCCEEDED, ActiveWorkSummary.NONE, null), false);
        assertEquals("SUCCEEDED", closure.get("status"));
        assertEquals("0", closure.get("effects"));
        assertEquals("0", closure.get("unknownEffects"));
        assertEquals("NONE_SUPPORTED", closure.get("requiredChildWork"));
        assertFalse(closure.containsKey("terminationSeal"));
    }

    @Test void boundedCancellationSealsExecutionWithoutPretendingTheEffectSettled() {
        var original = bounded(List.of(EFFECT));
        var closure = PostgresSessionTurnLifecycle.executionClosure(
                run(ProcessRunStatus.CANCELLED, UNKNOWN, original), true);
        assertEquals("CANCELLED", closure.get("status"));
        assertEquals("1", closure.get("effects"));
        assertEquals("1", closure.get("unknownEffects"));
        assertEquals("1", closure.get("reviewRequiredEffects"));
        assertEquals("0", closure.get("runningEffects"));
        assertEquals("ORIGINAL_DISPOSITIONS_RETAINED", closure.get("requiredChildWork"));
        var seal = seal(closure);
        assertEquals(INTENT.toString(), seal.get("intentId"));
        assertEquals("APPLICATION_CANCEL", seal.get("origin"));
        assertEquals("CANCELLED", seal.get("kind"));
        assertEquals(List.of(EFFECT.toString()), seal.get("unresolvedAtSeal"));
        assertEquals(Map.of("mode", "BOUNDED_DRAIN", "drainDuration", "PT1S",
                "authorizationRef", "fixture-original-stop-authorization"), seal.get("policy"));
    }

    @Test void lateKnowledgeDoesNotRewriteTheOriginalSealOrCompletionTime() {
        var original = bounded(List.of(EFFECT));
        var before = PostgresSessionTurnLifecycle.executionClosure(
                run(ProcessRunStatus.CANCELLED, UNKNOWN, original), false);
        var after = PostgresSessionTurnLifecycle.executionClosure(
                run(ProcessRunStatus.CANCELLED, ActiveWorkSummary.NONE, original), false);
        assertEquals("1", before.get("effects"));
        assertEquals("0", after.get("effects"));
        assertEquals(before.get("terminationSeal"), after.get("terminationSeal"));
        assertEquals(before.get("completedAt"), after.get("completedAt"));
        assertEquals(before.get("status"), after.get("status"));
        assertEquals(List.of(EFFECT.toString()), seal(after).get("unresolvedAtSeal"));
    }

    @Test void nativeSealDoesNotDependOnASecondWallClockDeadlineDecision() {
        // The native authority may seal early after settlement or observe clock rollback.
        var source = run(ProcessRunStatus.CANCELLED, UNKNOWN, bounded(List.of(EFFECT)));
        assertTrue(source.completedAt().isBefore(source.termination().drainDeadline()));
        assertDoesNotThrow(() -> PostgresSessionTurnLifecycle.requireExecutionSealed(source));
        assertEquals("2026-11-18T08:00:01.000000Z",
                seal(PostgresSessionTurnLifecycle.executionClosure(source, false)).get("drainDeadline"));
    }

    @Test void aRunningOrPendingOccurrenceCannotUseTheUnknownEffectException() {
        for (var remaining : List.of(
                new ActiveWorkSummary(1, 0, 0, 0, 0, 0),
                new ActiveWorkSummary(0, 1, 0, 0, 0, 0),
                new ActiveWorkSummary(0, 0, 1, 1, 0, 0),
                new ActiveWorkSummary(0, 0, 1, 0, 0, 1))) {
            assertNotQuiescent(run(ProcessRunStatus.CANCELLED, remaining, bounded(List.of(EFFECT))));
        }
    }

    @Test void cancellationAdmissionAndAnEmptyUnsealedRunAreNotTerminalProof() {
        assertNotQuiescent(run(ProcessRunStatus.WAITING, UNKNOWN, bounded(List.of())));
        assertNotQuiescent(run(ProcessRunStatus.RUNNABLE, ActiveWorkSummary.NONE, null));
        assertNotQuiescent(run(ProcessRunStatus.CANCELLED, UNKNOWN, bounded(List.of())));
    }

    @Test void confirmedCancellationKeepsItsOriginalPolicyAndHasNoSyntheticDrainSeal() {
        var original = new ProcessRunTermination(ProcessRunTermination.Kind.CANCELLED, AT, null, null,
                INTENT, "APPLICATION_CANCEL", ProcessStopPolicy.waitConfirmed(), null, List.of());
        var closure = PostgresSessionTurnLifecycle.executionClosure(
                run(ProcessRunStatus.CANCELLED, ActiveWorkSummary.NONE, original), false);
        assertEquals(List.of(), seal(closure).get("unresolvedAtSeal"));
        assertEquals(Map.of("mode", "WAIT_CONFIRMED", "authorizationRef", "kernel-default"),
                seal(closure).get("policy"));
        assertFalse(seal(closure).containsKey("drainDeadline"));
    }

    private static void assertNotQuiescent(ProcessRun source) {
        var failure = assertThrows(SessionAuthorityException.class,
                () -> PostgresSessionTurnLifecycle.requireExecutionSealed(source));
        assertEquals(SessionAuthorityException.Reason.NOT_QUIESCENT, failure.reason());
    }

    @SuppressWarnings("unchecked")
    private static Map<String, Object> seal(Map<String, Object> closure) {
        return (Map<String, Object>) closure.get("terminationSeal");
    }

    private static ProcessRunTermination bounded(List<UUID> unresolved) {
        return new ProcessRunTermination(ProcessRunTermination.Kind.CANCELLED, AT, null, null, INTENT,
                "APPLICATION_CANCEL", ProcessStopPolicy.boundedDrain(Duration.ofSeconds(1),
                        "fixture-original-stop-authorization"), AT.plusSeconds(1), unresolved);
    }

    private static ProcessRun run(ProcessRunStatus status, ActiveWorkSummary work, ProcessRunTermination termination) {
        return new ProcessRun(new ProcessRunId(RUN.toString()), "closure-fixture", "fixture", null, status,
                new ProcessRunControl(ProcessRunControlState.ACTIVE, 0), work, AT, null, null, null,
                termination, AT, AT, status.isTerminal() ? AT : null);
    }
}
