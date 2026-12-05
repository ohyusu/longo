package io.github.ohyusu.longo.api.session;

import java.time.Instant;
import java.util.Optional;
import java.util.Iterator;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.FutureTask;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import static org.junit.jupiter.api.Assertions.*;

@Timeout(15)
class EffectObservationSnapshotContractTest {
    private static final String EVIDENCE = "sha256:" + "a".repeat(64);

    @Test
    void appliedEffectCannotBorrowEvidenceAddedAfterItsSnapshot() throws Exception {
        assertCapturedEvidenceRequired(EffectObservation.EffectKnowledge.APPLIED);
    }

    @Test
    void notAppliedEffectCannotBorrowEvidenceAddedAfterItsSnapshot() throws Exception {
        assertCapturedEvidenceRequired(EffectObservation.EffectKnowledge.NOT_APPLIED);
    }

    @Test
    void unknownEffectStillAllowsAnEmptyEvidenceSnapshot() {
        var observation = observation(EffectObservation.EffectKnowledge.UNKNOWN, List.of());
        assertEquals(EffectObservation.EffectKnowledge.UNKNOWN, observation.effectKnowledge());
        assertTrue(observation.evidenceRefs().isEmpty());
    }

    @Test
    void effectPageKeepsAnotherAuthorityRevisionIndependentOfThePageCut() {
        var item = effect("another-scope", "operation", Long.MAX_VALUE);
        assertEquals(List.of(item), EffectPage.of("effects", cut(), List.of(item), Optional.empty()).items());
    }

    @Test
    void effectPageRejectsARevisionAfterItsReadCut() {
        assertThrows(IllegalArgumentException.class,
                () -> EffectPage.of("effects", cut(), List.of(effect("scope", "operation", 3)), Optional.empty()));
    }

    @Test
    void effectPageAcceptsOlderAndCurrentRevisionsAtTheSameAuthorityCut() {
        var items = List.of(effect("scope", "older", 1), effect("scope", "current", 2));
        assertEquals(items, EffectPage.of("effects", cut(), items, Optional.empty()).items());
    }

    private static ReadCut cut() {
        return ReadCut.of("scope", 2, "view", Instant.parse("2026-10-25T00:00:00.000000Z"));
    }

    private static EffectObservation effect(String scope, String operation, long revision) {
        return EffectObservation.of(OperationRef.of(scope, operation), revision,
                EffectObservation.EffectKind.WRITE, EffectObservation.EffectKnowledge.UNKNOWN,
                EffectObservation.DispatchKnowledge.MAY_HAVE_DISPATCHED, List.of());
    }

    private static void assertCapturedEvidenceRequired(EffectObservation.EffectKnowledge knowledge) throws Exception {
        var snapshotTaken = new CountDownLatch(1);
        var snapshotAllowed = new CountDownLatch(1);
        var evidence = new CopyOnWriteArrayList<String>() {
            @Override
            public Iterator<String> iterator() {
                Iterator<String> captured = super.iterator();
                snapshotTaken.countDown();
                try {
                    if (!snapshotAllowed.await(5, TimeUnit.SECONDS)) {
                        throw new AssertionError("Evidence snapshot was not released");
                    }
                } catch (InterruptedException interrupted) {
                    Thread.currentThread().interrupt();
                    throw new AssertionError("Evidence snapshot was interrupted", interrupted);
                }
                return captured;
            }
        };
        var task = new FutureTask<>(() -> observation(knowledge, evidence));
        var worker = new Thread(task, "effect-evidence-snapshot");
        worker.start();
        try {
            assertTrue(snapshotTaken.await(5, TimeUnit.SECONDS), "Evidence copy did not capture its iterator");
            evidence.add(EVIDENCE);
            assertEquals(1, evidence.size());
            snapshotAllowed.countDown();
            var failed = assertThrows(ExecutionException.class, () -> task.get(5, TimeUnit.SECONDS));
            var cause = assertInstanceOf(IllegalArgumentException.class, failed.getCause());
            assertEquals("Inconsistent observation declaration", cause.getMessage());
        } finally {
            snapshotAllowed.countDown();
            worker.interrupt();
            worker.join(2_000);
            assertFalse(worker.isAlive(), "Evidence snapshot worker did not terminate");
        }
    }

    private static EffectObservation observation(EffectObservation.EffectKnowledge knowledge, List<String> evidence) {
        return EffectObservation.of(OperationRef.of("scope", "operation"), 1,
                EffectObservation.EffectKind.WRITE, knowledge,
                EffectObservation.DispatchKnowledge.ACKNOWLEDGED, evidence);
    }
}
