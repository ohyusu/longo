package io.github.ohyusu.longo.api.session;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

import io.github.ohyusu.longo.api.wire.ChildWorkCodec;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import org.junit.jupiter.api.Test;

class ChildDeliveryIntegrityTest {
    private static final Instant NOW = Instant.parse("2026-11-16T00:00:00Z");
    private static final String EVIDENCE = "sha256:" + "a".repeat(64);
    private static final long REVISION = 7;

    @Test
    void completeOriginalCollectionRetainsAllFourKnowledgeCounts() {
        var source = source(TurnView.EffectCollection.Coverage.COMPLETE, 1, 1, 1, 1);
        var effects = originalEffects();
        assertEquals(effects, delivery(source, effects).effects());
    }

    @Test
    void partialWorldCoverageStillRetainsTheWholeDeclaredCollection() {
        var source = source(TurnView.EffectCollection.Coverage.PARTIAL, 1, 1, 1, 1);
        var effects = originalEffects();
        assertEquals(effects, delivery(source, effects).effects());
        assertThrows(IllegalArgumentException.class,
                () -> delivery(source, effects.subList(0, 3)));
    }

    @Test
    void redigestingAnOmittedUnknownEffectCannotMakeTheDeliveryComplete() {
        var source = source(TurnView.EffectCollection.Coverage.PARTIAL, 1, 1, 1, 1);
        var incomplete = new ArrayList<>(originalEffects());
        incomplete.remove(2);
        assertThrows(IllegalArgumentException.class, () -> delivery(source, incomplete));
    }

    @Test
    void redigestingChangedKnowledgeCannotRewriteTheOriginalSummary() {
        var source = source(TurnView.EffectCollection.Coverage.COMPLETE, 1, 1, 1, 1);
        var changed = new ArrayList<>(originalEffects());
        changed.set(2, effect("unknown", REVISION, EffectObservation.EffectKnowledge.NOT_APPLIED,
                EffectObservation.DispatchKnowledge.ACKNOWLEDGED));
        assertThrows(IllegalArgumentException.class, () -> delivery(source, changed));
    }

    @Test
    void pendingAndUnknownCannotImpersonateEachOtherAtTheSameCount() {
        var source = source(TurnView.EffectCollection.Coverage.COMPLETE, 1, 1, 1, 1);
        var changed = new ArrayList<>(originalEffects());
        changed.set(3, effect("pending", REVISION, EffectObservation.EffectKnowledge.UNKNOWN,
                EffectObservation.DispatchKnowledge.MAY_HAVE_DISPATCHED));
        assertThrows(IllegalArgumentException.class, () -> delivery(source, changed));
    }

    @Test
    void laterEffectRevisionCannotBeSplicedIntoAnEarlierChildCut() {
        var source = source(TurnView.EffectCollection.Coverage.COMPLETE, 1, 1, 1, 1);
        var changed = new ArrayList<>(originalEffects());
        changed.set(2, effect("unknown", REVISION + 1, EffectObservation.EffectKnowledge.UNKNOWN,
                EffectObservation.DispatchKnowledge.MAY_HAVE_DISPATCHED));
        assertThrows(IllegalArgumentException.class, () -> delivery(source, changed));
    }

    @Test
    void emptyDeclaredCollectionDoesNotInventUnknownOrPendingWork() {
        var source = source(TurnView.EffectCollection.Coverage.PARTIAL, 0, 0, 0, 0);
        assertEquals(List.of(), delivery(source, List.of()).effects());
    }

    private static ChildWorkResponse.Delivery delivery(TurnResponse source, List<EffectObservation> effects) {
        // Recompute the digest for every candidate: integrity is more than matching its own bytes.
        String digest = ChildWorkCodec.deliveryMaterial(source, List.of(), effects, "").digest();
        return new ChildWorkResponse.Delivery(source, List.of(), effects, "", digest);
    }

    private static List<EffectObservation> originalEffects() {
        return List.of(
                effect("applied", REVISION - 2, EffectObservation.EffectKnowledge.APPLIED,
                        EffectObservation.DispatchKnowledge.IN_FLIGHT),
                effect("not-applied", REVISION - 1, EffectObservation.EffectKnowledge.NOT_APPLIED,
                        EffectObservation.DispatchKnowledge.IN_FLIGHT),
                effect("unknown", REVISION, EffectObservation.EffectKnowledge.UNKNOWN,
                        EffectObservation.DispatchKnowledge.MAY_HAVE_DISPATCHED),
                effect("pending", REVISION, EffectObservation.EffectKnowledge.UNKNOWN,
                        EffectObservation.DispatchKnowledge.IN_FLIGHT));
    }

    private static EffectObservation effect(String id, long revision,
            EffectObservation.EffectKnowledge knowledge, EffectObservation.DispatchKnowledge dispatch) {
        return EffectObservation.of(OperationRef.of("child-scope", id), revision,
                EffectObservation.EffectKind.WRITE, knowledge, dispatch, List.of(EVIDENCE));
    }

    private static TurnResponse source(TurnView.EffectCollection.Coverage coverage,
            long applied, long notApplied, long unknown, long pending) {
        var session = SessionRef.of("child-scope", "child-session");
        var turn = TurnView.of(TurnRef.of(session, "child-turn"), CommandRef.of("child-scope", "submit"),
                REVISION, NOW, TurnView.Binding.bound(NOW, 0,
                        TurnView.ExecutionRef.durable("00000000-0000-0000-0000-000000000001")),
                TurnView.Progress.terminal(TurnView.Termination.of(TurnView.Termination.Reason.COMPLETED,
                        NOW.plusSeconds(1), Optional.empty(), Optional.empty())),
                TurnView.OutputCollection.of(0, "original-outputs"),
                TurnView.EffectCollection.of(coverage, applied, notApplied, unknown, pending, "original-effects"),
                TurnView.Verification.notRequested(), TurnView.Delivery.notRequested());
        return TurnResponse.of(ReadCut.of("child-scope", REVISION, "original-cut", NOW.plusSeconds(1)), turn);
    }
}
