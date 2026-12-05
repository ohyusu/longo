package io.github.ohyusu.longo.durable.postgres;

import static org.junit.jupiter.api.Assertions.*;
import io.github.ohyusu.longo.api.RunLimits;
import io.github.ohyusu.longo.api.profile.EffectiveProfile;
import io.github.ohyusu.longo.api.wire.CommandIntentInput;
import io.github.ohyusu.longo.api.wire.SessionConfigurationCodec;
import io.github.ohyusu.longo.protocol.decode.ProfileReaderV1;
import java.math.BigDecimal;
import java.time.Duration;
import java.time.Instant;
import java.util.*;
import org.junit.jupiter.api.Test;

/** Exercises the actual original UPDATE/CREATE negotiation contracts, without a database double. */
final class PostgresChildAdmissionContractTest {
    @Test void everyAcceptedTargetBudgetIsExactlyTheOriginalUpdateResult() {
        var defaults=RunLimits.defaults();
        var reduced=defaults.toBuilder().maxProviderTurns(2).maxToolCalls(3).maxOutputCharacters(256).maxInputMessages(4).build();
        for(var limits:List.of(defaults,reduced)) {
            var update=PostgresChildTarget.initialUpdate(limits);
            assertEquals(0,update.expectedRevision());
            assertEquals(SessionConfigurationCodec.limits(limits),
                    SessionConfigurationCodec.limits(update.apply(defaults,defaults)));
        }
    }
    @Test void nonExpressibleAndAboveCeilingBudgetsFailBeforeTargetRegistration() {
        var defaults=RunLimits.defaults();
        for(var limits:List.of(defaults.toBuilder().maxCost(BigDecimal.ZERO).build(),
                defaults.toBuilder().maxDuration(Duration.ofSeconds(1)).build(),
                defaults.toBuilder().maxInputTokens(1).build(),
                defaults.toBuilder().maxOutputTokens(1).build(),
                defaults.toBuilder().maxInputCharacters(1).build(),
                defaults.toBuilder().maxProviderTurns(defaults.maxProviderTurns()+1).build()))
            assertThrows(IllegalArgumentException.class,()->PostgresChildTarget.initialUpdate(limits));
    }
    @Test void emptyRequestedLimitsPreserveExactPg9CapabilityAndLifetimeAllowances() throws Exception {
        var original=profile();var actual=PostgresSessionCommands.negotiate(original,request(OptionalLong.empty()));
        assertEquals(original.digest(),actual.digest());assertEquals(original.value(),actual.value());
    }
    @Test void reducingTurnsDoesNotReduceOrDeleteOriginalChildLifetimesAndSettlementReserve() throws Exception {
        var original=profile();var actual=PostgresSessionCommands.negotiate(original,request(OptionalLong.of(1)));
        var limits=actual.value().limits().session();
        assertEquals(1,limits.maxAcceptedTurns());assertEquals(2,limits.maxChildSessions());assertEquals(5,limits.maxChildGoals());
        assertEquals(25,limits.maxAcceptedCommands()); // 12 original turn/control + 1 update + 2 pause + 10 child slots.
        assertEquals(original.value().execution(),actual.value().execution());
        assertEquals(original.value().guarantees(),actual.value().guarantees());
        assertEquals(original.value().formats(),actual.value().formats());
    }
    @Test void reducingTurnsPreservesChildContextAndMemoryReservationsTogether() throws Exception {
        // PG9 is constructed once over the fully capable base, never by version-based capability inference.
        var publication=base();
        var source=EffectiveProfile.withManagedMemory(EffectiveProfile.withManagedRetrieval(publication,
                EffectiveProfile.ContextLimits.standard(),List.of("retrieval-policy")));
        var original=EffectiveProfile.withManagedChildSessions(source,2,5);
        var actual=PostgresSessionCommands.negotiate(original,request(OptionalLong.of(1)));
        assertEquals(537,actual.value().limits().session().maxAcceptedCommands());
        assertEquals(original.value().limits().context(),actual.value().limits().context());
        assertEquals(original.value().limits().memory(),actual.value().limits().memory());
        assertEquals(original.value().contextCapabilities(),actual.value().contextCapabilities());
    }
    @Test void queuedWorkWithoutExplicitDeadlineKeepsOriginalAdmissionBoundAcrossTimeAndConfigChanges() {
        Instant admitted=Instant.parse("2026-10-29T00:00:00Z");
        var original=RunLimits.defaults();
        Instant frozen=PostgresSessionChildren.authorizedDeadline(admitted,original,Optional.empty());
        assertEquals(admitted.plus(original.maxDuration()),frozen);
        // A later configuration and a retry do not replace the original SUBMIT arguments.
        var later=original.toBuilder().maxDuration(Duration.ofSeconds(1)).build();
        assertNotEquals(PostgresSessionChildren.authorizedDeadline(admitted,later,Optional.empty()),frozen);
        assertEquals(frozen,PostgresSessionChildren.workDeadline(frozen,Optional.empty()));
        assertEquals(frozen,PostgresSessionChildren.workDeadline(frozen,Optional.of(frozen.plusSeconds(60))));
        assertEquals(admitted.plusSeconds(5),PostgresSessionChildren.workDeadline(frozen,Optional.of(admitted.plusSeconds(5))));
        Instant explicit=admitted.plusSeconds(20);
        assertEquals(explicit,PostgresSessionChildren.authorizedDeadline(admitted,original,Optional.of(explicit)));
    }
    private static CommandIntentInput.CreateRequest request(OptionalLong turns) {
        return new CommandIntentInput.CreateRequest(Optional.empty(),Optional.empty(),Optional.of(
                new CommandIntentInput.RequestedLimits(turns,OptionalLong.empty(),OptionalLong.empty())));
    }
    private static EffectiveProfile profile() throws Exception {return EffectiveProfile.withManagedChildSessions(base(),2,5);}
    private static EffectiveProfile base() throws Exception {
        try(var input=PostgresChildAdmissionContractTest.class.getResourceAsStream("/profile-contract/effective-pg-session.json")) {
            assertNotNull(input);return EffectiveProfile.withTurnPublication(EffectiveProfile.withTurnPauseControls(
                    EffectiveProfile.withSessionUpdates(ProfileReaderV1.readEffective(input.readAllBytes(),1048576),1),1));
        }
    }
}
