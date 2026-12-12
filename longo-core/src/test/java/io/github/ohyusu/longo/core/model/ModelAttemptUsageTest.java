package io.github.ohyusu.longo.core.model;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import io.github.ohyusu.longo.api.identity.MessageId;
import io.github.ohyusu.longo.api.message.AgentMessage;
import io.github.ohyusu.longo.api.model.ModelAttemptCost;
import io.github.ohyusu.longo.api.model.ModelAttemptPolicy;
import io.github.ohyusu.longo.api.model.ModelAttemptStore;
import io.github.ohyusu.longo.api.model.ModelResponse;
import io.github.ohyusu.longo.api.model.ModelResponseStatus;
import io.github.ohyusu.longo.api.model.ModelUsage;
import java.math.BigDecimal;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.util.Collections;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import org.junit.jupiter.api.Test;

class ModelAttemptUsageTest {
    @Test
    void noAttemptAndReservedAttemptWithoutUsageAreNotVerifiedZero() {
        var empty = ModelAttemptUsage.project(List.of());
        assertThat(empty.usage()).isEqualTo(ModelUsage.unreported());
        assertThat(empty.unreported()).isTrue();
        assertThat(empty.attempts()).isZero();
        var fixture = new Fixture();
        fixture.reserve(1);
        var source = fixture.facts();
        var projected = ModelAttemptUsage.project(source);
        assertThat(projected.usage()).isEqualTo(ModelUsage.unreported());
        assertThat(projected.unreported()).isTrue();
        assertThat(projected.conflicting()).isFalse();
        assertThat(projected.attempts()).isEqualTo(1);
        assertThat(projected.observations()).isZero();
        assertThat(fixture.facts()).isEqualTo(source);
    }

    @Test
    void lateAttemptUsageAndAcceptedRetryUsageAreAdditiveWithoutDecisionOrResponseDoubleCount() {
        var fixture = new Fixture();
        var first = fixture.reserve(1);
        fixture.clock.now = fixture.clock.now.plusSeconds(1);
        fixture.store.closeWindow(first);
        var second = fixture.reserve(2);
        fixture.store.respond(first, response("late", new ModelUsage(100, 10, new BigDecimal("0.3"))));
        fixture.store.respond(second, response("winner", new ModelUsage(1, 2, new BigDecimal("0.2"))));
        var source = fixture.facts();
        var billing = fixture.store.usage("run");
        var projected = ModelAttemptUsage.project(source);
        assertThat(projected.usage()).isEqualTo(new ModelUsage(101, 12, new BigDecimal("0.5")));
        assertThat(projected.attempts()).isEqualTo(2);
        assertThat(projected.observations()).isEqualTo(2);
        assertThat(projected.overflow()).isFalse();
        assertThat(projected.conflicting()).isFalse();
        assertThat(projected.unreported()).isFalse();
        assertThat(source.get(0).attempt().outcome()).isEqualTo(ModelAttemptStore.Outcome.NO_USABLE_RESPONSE);
        assertThat(source.get(0).attempt().response()).isEmpty();
        assertThat(source.get(1).attempt().response().orElseThrow().message().requireTextOnly()).isEqualTo("winner");
        assertThat(fixture.facts()).isEqualTo(source);
        assertThat(fixture.store.usage("run")).isEqualTo(billing);
    }

    @Test
    void oneChargeRefinementReplacesKnownPortionAndDoesNotAddVersions() {
        var fixture = new Fixture();
        var id = fixture.reserve(1);
        fixture.store.recordUsage(id, "charge", new ModelUsage(2, 0, BigDecimal.ZERO, false, false, false));
        fixture.store.recordUsage(id, "charge", new ModelUsage(5, 3, new BigDecimal("0.4")));
        var projected = ModelAttemptUsage.project(fixture.facts().get(0));
        assertThat(projected.usage()).isEqualTo(new ModelUsage(5, 3, new BigDecimal("0.4")));
        assertThat(projected.observations()).isEqualTo(2);
        assertThat(projected.conflicting()).isFalse();
        assertThat(projected.unreported()).isFalse();
    }

    @Test
    void conflictingChargeFieldsStayIncompleteWhileUnaffectedFieldsStayComplete() {
        var fixture = new Fixture();
        var id = fixture.reserve(1);
        fixture.store.recordUsage(id, "charge", new ModelUsage(2, 1, new BigDecimal("0.2")));
        fixture.store.recordUsage(id, "charge", new ModelUsage(5, 1, new BigDecimal("0.3")));
        var projected = ModelAttemptUsage.project(fixture.facts());
        assertThat(projected.usage()).isEqualTo(new ModelUsage(5, 1, new BigDecimal("0.3"), false, true, false));
        assertThat(projected.conflicting()).isTrue();
        assertThat(projected.unreported()).isFalse();
        assertThat(projected.overflow()).isFalse();
    }

    @Test
    void knownPortionAboveReportedTotalIsAConflictAndMissingFieldsRemainMissing() {
        var fixture = new Fixture();
        var id = fixture.reserve(1);
        fixture.store.recordUsage(id, "charge", ModelUsage.tokens(5, 3));
        fixture.store.recordUsage(id, "charge", new ModelUsage(7, 2, BigDecimal.ZERO, false, false, false));
        var projected = ModelAttemptUsage.project(fixture.facts());
        assertThat(projected.usage()).isEqualTo(new ModelUsage(7, 3, BigDecimal.ZERO, false, true, false));
        assertThat(projected.conflicting()).isTrue();
        assertThat(projected.unreported()).isTrue();
    }

    @Test
    void sameChargeNameOnDifferentAttemptsIsDistinctAndReservationCostIsNotUsage() {
        var fixture = new Fixture();
        var first = fixture.reserve(1);
        fixture.store.recordUsage(first, "response", new ModelUsage(5, 2, new BigDecimal("0.1")));
        fixture.clock.now = fixture.clock.now.plusSeconds(1);
        fixture.store.closeWindow(first);
        var second = fixture.reserve(2);
        fixture.store.recordUsage(second, "response", new ModelUsage(7, 3, new BigDecimal("0.2")));
        var projection = ModelAttemptUsage.project(fixture.facts());
        assertThat(projection.usage()).isEqualTo(new ModelUsage(12, 5, new BigDecimal("0.3")));
        assertThat(fixture.store.usage("run").decisionCost()).isEqualByComparingTo("2");
    }

    @Test
    void overflowIsExplicitAndPreservesOriginalFactsAndIndependentFieldCompleteness() {
        var fixture = new Fixture();
        var id = fixture.reserve(1);
        fixture.store.recordUsage(id, "first", new ModelUsage(Long.MAX_VALUE, 2, new BigDecimal("0.1")));
        fixture.store.recordUsage(id, "second", new ModelUsage(1, 3, new BigDecimal("0.2")));
        var source = fixture.facts();
        var projection = ModelAttemptUsage.project(source);
        assertThat(projection.usage()).isEqualTo(new ModelUsage(Long.MAX_VALUE, 5, new BigDecimal("0.3"), false, true, true));
        assertThat(projection.overflow()).isTrue();
        assertThat(projection.conflicting()).isFalse();
        assertThat(projection.unreported()).isFalse();
        assertThat(fixture.facts()).isEqualTo(source);
    }

    @Test
    void usageOnlyProjectionAppliesChargeAndVersionLimitsPerAttempt() {
        var charges = new java.util.ArrayList<ModelAttemptStore.UsageObservation>();
        for (int i = 0; i < 256; i++) {
            charges.add(new ModelAttemptStore.UsageObservation("charge-" + i, ModelUsage.tokens(1, 0)));
        }
        var versions = new java.util.ArrayList<ModelAttemptStore.UsageObservation>();
        for (int i = 1; i <= 16; i++) {
            versions.add(new ModelAttemptStore.UsageObservation("charge-0", ModelUsage.tokens(i, 0)));
        }
        var projection = ModelAttemptUsage.projectObservations(List.of(charges, versions));
        assertThat(projection.usage().inputTokens()).isEqualTo(256 + 16);
        charges.add(new ModelAttemptStore.UsageObservation("extra", ModelUsage.tokens(1, 0)));
        versions.add(new ModelAttemptStore.UsageObservation("charge-0", ModelUsage.tokens(17, 0)));
        assertThatThrownBy(() -> ModelAttemptUsage.projectObservations(List.of(charges)))
                .isInstanceOf(IllegalArgumentException.class).hasMessageContaining("bound");
        assertThatThrownBy(() -> ModelAttemptUsage.projectObservations(List.of(versions)))
                .isInstanceOf(IllegalArgumentException.class).hasMessageContaining("bound");
    }

    @Test
    void duplicatePhysicalIdentityAndOversizedAttemptSetAreRejected() {
        var fixture = new Fixture();
        fixture.reserve(1);
        var fact = fixture.facts().get(0);
        assertThatThrownBy(() -> ModelAttemptUsage.project(List.of(fact, fact)))
                .isInstanceOf(IllegalArgumentException.class).hasMessageContaining("Duplicate");
        assertThatThrownBy(() -> ModelAttemptUsage.project(Collections.nCopies(17, fact)))
                .isInstanceOf(IllegalArgumentException.class).hasMessageContaining("bound");
    }

    private static ModelResponse response(String value, ModelUsage usage) {
        return new ModelResponse(AgentMessage.assistant(MessageId.of(value), value, List.of()), Optional.of(value),
                ModelResponseStatus.COMPLETE, "stop", usage, Map.of());
    }

    private static final class Fixture {
        final MutableClock clock = new MutableClock();
        final InMemoryModelAttemptStore store = new InMemoryModelAttemptStore(clock);
        final ModelAttemptPolicy policy = new ModelAttemptPolicy("usage", ModelAttemptPolicy.CostMode.STRICT,
                true, Duration.ofMillis(10), 16, Set.of());
        ModelAttemptStore.Identity reserve(int number) {
            var id = new ModelAttemptStore.Identity("run", "call", number);
            assertThat(store.reserve(new ModelAttemptStore.Reservation(id, "a".repeat(64), policy,
                    new ModelAttemptCost(BigDecimal.ONE, true), BigDecimal.TEN,
                    clock.now.plusMillis(10)))).isTrue();
            return id;
        }
        List<ModelAttemptStore.AttemptEvidence> facts() { return store.observeCall("run", "call"); }
    }

    private static final class MutableClock extends Clock {
        Instant now = Instant.parse("2026-10-27T00:00:00Z");
        @Override public ZoneId getZone() { return ZoneOffset.UTC; }
        @Override public Clock withZone(ZoneId zone) { return this; }
        @Override public Instant instant() { return now; }
    }
}
