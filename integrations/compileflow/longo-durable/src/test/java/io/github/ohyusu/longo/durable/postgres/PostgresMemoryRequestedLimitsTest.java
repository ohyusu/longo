package io.github.ohyusu.longo.durable.postgres;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertSame;

import io.github.ohyusu.longo.api.profile.EffectiveProfile;
import io.github.ohyusu.longo.api.wire.CommandIntentInput.CreateRequest;
import io.github.ohyusu.longo.api.wire.CommandIntentInput.RequestedLimits;
import io.github.ohyusu.longo.protocol.decode.ProfileReaderV1;
import java.io.IOException;
import java.util.List;
import java.util.Optional;
import java.util.OptionalLong;
import org.junit.jupiter.api.Test;

/** Pure CREATE negotiation: no authority construction, connection, or command execution. */
final class PostgresMemoryRequestedLimitsTest {
    @Test
    void absentRequestedLimitsReturnsOriginalMemoryProfile() throws IOException {
        var base = EffectiveProfile.withManagedMemory(baseProfile());

        assertSame(base, PostgresSessionCommands.negotiate(base,
                new CreateRequest(Optional.empty(), Optional.empty(), Optional.empty())));
    }

    @Test
    void presentEmptyRequestedLimitsPreservesMemoryBudgetAndDigest() throws IOException {
        var base = EffectiveProfile.withManagedMemory(baseProfile());

        var actual = PostgresSessionCommands.negotiate(base, request(OptionalLong.empty()));

        assertEquals(770L, actual.value().limits().session().maxAcceptedCommands());
        assertEquals(base.value(), actual.value());
        assertEquals(base.digest(), actual.digest());
    }

    @Test
    void shrinkingTurnsPreservesBothMemoryCommandReserves() throws IOException {
        var base = EffectiveProfile.withManagedMemory(baseProfile());

        var actual = PostgresSessionCommands.negotiate(base, request(OptionalLong.of(1)));

        assertEquals(1L, actual.value().limits().session().maxAcceptedTurns());
        assertEquals(1L, actual.value().limits().session().maxQueuedTurns());
        assertEquals(8L, actual.value().limits().session().maxExtraCancelCommands());
        // 2 turn commands + 8 extra cancels + 2 closures + 128 contributions + 256 revocations.
        assertEquals(396L, actual.value().limits().session().maxAcceptedCommands());
        assertEquals(base.value().limits().memory(), actual.value().limits().memory());
    }

    @Test
    void shrinkingTurnsWithoutMemoryKeepsOriginalBudgetFormula() throws IOException {
        var actual = PostgresSessionCommands.negotiate(baseProfile(), request(OptionalLong.of(1)));

        assertEquals(12L, actual.value().limits().session().maxAcceptedCommands());
        assertEquals(Optional.empty(), actual.value().limits().memory());
    }

    @Test
    void shrinkingTurnsRetainsContextAndMemoryReservesTogether() throws IOException {
        var context = EffectiveProfile.withManagedRetrieval(
                EffectiveProfile.withTurnPublication(EffectiveProfile.withTurnPauseControls(
                        EffectiveProfile.withSessionUpdates(baseProfile(), 1), 1)),
                EffectiveProfile.ContextLimits.standard(), List.of("retrieval-policy"));
        var base = EffectiveProfile.withManagedMemory(context);

        var actual = PostgresSessionCommands.negotiate(base, request(OptionalLong.of(1)));

        // 12 turn/control slots + 1 update + 2 pause slots + 128 Context slots + 384 Memory slots.
        assertEquals(527L, actual.value().limits().session().maxAcceptedCommands());
        assertEquals(base.value().limits().context(), actual.value().limits().context());
        assertEquals(base.value().limits().memory(), actual.value().limits().memory());
        assertEquals(base.value().contextCapabilities(), actual.value().contextCapabilities());
    }

    private static CreateRequest request(OptionalLong turns) {
        return new CreateRequest(Optional.empty(), Optional.empty(), Optional.of(
                new RequestedLimits(turns, OptionalLong.empty(), OptionalLong.empty())));
    }

    private static EffectiveProfile baseProfile() throws IOException {
        try (var input = PostgresMemoryRequestedLimitsTest.class.getResourceAsStream(
                "/profile-contract/effective-pg-session.json")) {
            assertNotNull(input);
            return ProfileReaderV1.readEffective(input.readAllBytes(), 1_048_576);
        }
    }
}
