package io.github.ohyusu.longo.durable.postgres;

import static org.assertj.core.api.Assertions.assertThat;
import io.github.ohyusu.longo.api.session.EffectObservation.DispatchKnowledge;
import com.alibaba.compileflow.durable.api.effect.EffectExecutionStatus;
import com.alibaba.compileflow.durable.postgres.PostgresDurableStore.EffectAttemptObservation;
import com.alibaba.compileflow.durable.postgres.PostgresDurableStore.EffectObservation;
import com.alibaba.compileflow.durable.spi.store.DurableStore;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.List;
import java.util.UUID;
import org.junit.jupiter.api.Test;

/** Classifies native provenance only; native result receipts do not establish business application. */
class PostgresSessionEffectsNativeObservationTest {
    private static final UUID EFFECT = UUID.fromString("612269de-7991-4809-beb3-dcb1b583873e");
    private static final UUID CURRENT = UUID.fromString("ad185b4e-c4f1-43cc-808c-1ac7525a1b38");
    private static final UUID OLD = UUID.fromString("6133ac5d-aaf4-4051-b93e-2084d5953632");
    private static final Instant STARTED = Instant.parse("2026-11-16T10:00:00Z");
    private static final DurableStore.Envelope INPUT =
            new DurableStore.Envelope("{}".getBytes(StandardCharsets.UTF_8));

    @Test
    void aClaimWithoutInvocationDoesNotInventDispatch() {
        assertThat(PostgresSessionEffects.nativeDispatch(observation(
                EffectExecutionStatus.PENDING, null, null, null, List.of())))
                .isEqualTo(DispatchKnowledge.NOT_DISPATCHED);
        assertThat(PostgresSessionEffects.nativeDispatch(observation(
                EffectExecutionStatus.RUNNING, DurableStore.EffectOperation.DISPATCH, null, CURRENT,
                List.of(attempt(CURRENT, null, null, null, null)))))
                .isEqualTo(DispatchKnowledge.NOT_DISPATCHED);
    }

    @Test
    void begunResultFreeOriginalAttemptIsInFlightOnlyForItsCurrentDispatchIdentity() {
        var begun = attempt(CURRENT, STARTED, null, null, null);
        assertThat(PostgresSessionEffects.nativeDispatch(observation(
                EffectExecutionStatus.RUNNING, DurableStore.EffectOperation.DISPATCH, null, CURRENT, List.of(begun))))
                .isEqualTo(DispatchKnowledge.IN_FLIGHT);
        assertThat(PostgresSessionEffects.nativeDispatch(observation(
                EffectExecutionStatus.RUNNING, DurableStore.EffectOperation.DISPATCH, null, OLD, List.of(begun))))
                .isEqualTo(DispatchKnowledge.MAY_HAVE_DISPATCHED);
        assertThat(PostgresSessionEffects.nativeDispatch(observation(
                EffectExecutionStatus.RUNNING, DurableStore.EffectOperation.RECONCILE, STARTED, CURRENT, List.of(begun))))
                .isEqualTo(DispatchKnowledge.MAY_HAVE_DISPATCHED);
    }

    @Test
    void finishedOrNotExecutedAttemptCannotRemainInFlight() {
        assertThat(PostgresSessionEffects.nativeDispatch(observation(
                EffectExecutionStatus.RUNNING, DurableStore.EffectOperation.DISPATCH, null, CURRENT,
                List.of(attempt(CURRENT, STARTED, STARTED.plusSeconds(1), null, null)))))
                .isEqualTo(DispatchKnowledge.MAY_HAVE_DISPATCHED);
        assertThat(PostgresSessionEffects.nativeDispatch(observation(
                EffectExecutionStatus.RUNNING, DurableStore.EffectOperation.DISPATCH, null, CURRENT,
                List.of(attempt(CURRENT, STARTED, null, STARTED.plusSeconds(1),
                        DurableStore.EffectResultReceipt.RETAINED)))))
                .isEqualTo(DispatchKnowledge.MAY_HAVE_DISPATCHED);
    }

    @Test
    void historicalDispatchAndUncertainOutcomeSurviveAClaimThatHasNotBegun() {
        assertThat(PostgresSessionEffects.nativeDispatch(observation(
                EffectExecutionStatus.RUNNING, DurableStore.EffectOperation.DISPATCH, null, CURRENT,
                List.of(attempt(OLD, STARTED, null, null, null), attempt(CURRENT, null, null, null, null)))))
                .isEqualTo(DispatchKnowledge.MAY_HAVE_DISPATCHED);
        assertThat(PostgresSessionEffects.nativeDispatch(observation(
                EffectExecutionStatus.UNKNOWN, null, STARTED, null, List.of())))
                .isEqualTo(DispatchKnowledge.MAY_HAVE_DISPATCHED);
    }

    @Test
    void originalResultReceiptDoesNotAcknowledgeBusinessApplication() {
        for (var receipt : DurableStore.EffectResultReceipt.values()) {
            assertThat(PostgresSessionEffects.nativeDispatch(observation(
                    EffectExecutionStatus.COMPLETED, null, null, null,
                    List.of(attempt(CURRENT, STARTED, null, STARTED.plusSeconds(1), receipt)))))
                    .as("native receipt %s", receipt).isEqualTo(DispatchKnowledge.MAY_HAVE_DISPATCHED);
        }
    }

    private static EffectObservation observation(EffectExecutionStatus status, DurableStore.EffectOperation operation,
            Instant unknownSince, UUID current, List<EffectAttemptObservation> attempts) {
        return new EffectObservation(EFFECT, INPUT, status, operation, unknownSince, current, attempts);
    }

    private static EffectAttemptObservation attempt(UUID token, Instant started, Instant notExecuted, Instant recorded,
            DurableStore.EffectResultReceipt receipt) {
        return new EffectAttemptObservation(token, DurableStore.EffectOperation.DISPATCH, "a".repeat(64),
                started, notExecuted, recorded, receipt);
    }
}
