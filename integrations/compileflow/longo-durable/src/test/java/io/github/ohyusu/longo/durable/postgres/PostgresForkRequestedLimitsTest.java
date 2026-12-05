package io.github.ohyusu.longo.durable.postgres;

import io.github.ohyusu.longo.api.profile.EffectiveProfile;
import io.github.ohyusu.longo.api.session.*;
import io.github.ohyusu.longo.api.wire.*;
import io.github.ohyusu.longo.durable.session.SessionAuthorityException;
import io.github.ohyusu.longo.protocol.decode.ProfileReaderV1;
import java.util.*;
import org.junit.jupiter.api.Test;
import static org.junit.jupiter.api.Assertions.*;

/** The actual shared CREATE/FORK target negotiation seam; no database or authority substitute. */
final class PostgresForkRequestedLimitsTest {
    @Test void presentEmptyRequestPreservesTheExactForkProfileAndDigest() throws Exception {
        for (var base : bases()) {
            var fork = EffectiveProfile.withSessionForks(base, EffectiveProfile.ForkLimits.standard());
            var result = PostgresSessionCommands.negotiate(fork, request(OptionalLong.empty(), OptionalLong.empty(), OptionalLong.empty()));
            assertEquals(fork, result);
            assertEquals(fork.digest(), result.digest());
        }
    }

    @Test void nonDefaultCreateAndForkTargetLimitsPreserveEveryInheritedCapability() throws Exception {
        for (var base : bases()) {
            var profile = EffectiveProfile.withSessionForks(base, new EffectiveProfile.ForkLimits(3, 4096, 4096, 4194304));
            var create = CreateSessionRequest.of(Optional.empty(), Optional.empty(), Optional.of(
                    CreateSessionRequest.Limits.of(OptionalLong.of(1), OptionalLong.of(1), OptionalLong.of(128))));
            var branch = new ForkSessionRequest(SessionRef.of("source-scope", "source"), new ForkSessionRequest.Prefix(1), create);
            var createResult = PostgresSessionCommands.negotiate(profile, PostgresSessionAuthority.createRequest(create));
            var forkResult = PostgresSessionCommands.negotiate(profile, PostgresSessionAuthority.createRequest(branch.target()));
            assertEquals(createResult, forkResult);
            assertEquals(profile.value().capabilities(), forkResult.value().capabilities());
            assertTrue(forkResult.value().supports(EffectiveProfile.Capability.SESSION_FORKS));
            assertEquals(1, forkResult.value().limits().session().maxAcceptedTurns());
            assertEquals(1, forkResult.value().limits().session().maxQueuedTurns());
            assertEquals(128, forkResult.value().limits().session().maxInputBytesPerCommand());
            assertEquals(profile.value().limits().forks(), forkResult.value().limits().forks());
            assertEquals(profile.value().limits().memory(), forkResult.value().limits().memory());
            assertEquals(profile.value().limits().context(), forkResult.value().limits().context());
            assertEquals(profile.value().limits().materials(), forkResult.value().limits().materials());
            assertEquals(profile.value().limits().observation(), forkResult.value().limits().observation());
            assertEquals(profile.value().contextCapabilities(), forkResult.value().contextCapabilities());
            assertEquals(profile.value().execution(), forkResult.value().execution());
            assertEquals(profile.value().guarantees(), forkResult.value().guarantees());
            assertEquals(profile.value().formats(), forkResult.value().formats());
            assertEquals(profile.value().retention(), forkResult.value().retention());
            assertEquals(profile.value().controlRecovery(), forkResult.value().controlRecovery());
            var s = profile.value().limits().session();
            long expected = 12 + s.maxSessionUpdates() + 2 * s.maxSessionPauseCauses() + 2 * s.maxChildGoals()
                    + 2 * profile.value().limits().context().map(EffectiveProfile.ContextLimits::maxPreparations).orElse(0L)
                    + profile.value().limits().memory().map(m -> m.maxContributions() + m.maxSourceRevocations()).orElse(0L);
            assertEquals(expected, forkResult.value().limits().session().maxAcceptedCommands());
            assertEquals(s.maxChildSessions(), forkResult.value().limits().session().maxChildSessions());
            assertEquals(s.maxChildGoals(), forkResult.value().limits().session().maxChildGoals());
        }
    }

    @Test void forkNegotiationStillRejectsEveryLimitAboveTheOriginalCeiling() throws Exception {
        var profile = EffectiveProfile.withSessionForks(bases().get(0), EffectiveProfile.ForkLimits.standard());
        var s = profile.value().limits().session();
        for (var request : List.of(request(OptionalLong.of(s.maxAcceptedTurns() + 1), OptionalLong.empty(), OptionalLong.empty()),
                request(OptionalLong.empty(), OptionalLong.of(s.maxQueuedTurns() + 1), OptionalLong.empty()),
                request(OptionalLong.empty(), OptionalLong.empty(), OptionalLong.of(s.maxInputBytesPerCommand() + 1)))) {
            var failure = assertThrows(SessionAuthorityException.class, () -> PostgresSessionCommands.negotiate(profile, request));
            assertEquals(SessionAuthorityException.Reason.CAPACITY_EXCEEDED, failure.reason());
        }
    }

    private static CommandIntentInput.CreateRequest request(OptionalLong turns, OptionalLong queued, OptionalLong bytes) {
        return new CommandIntentInput.CreateRequest(Optional.empty(), Optional.empty(), Optional.of(
                new CommandIntentInput.RequestedLimits(turns, queued, bytes)));
    }

    private static List<EffectiveProfile> bases() throws Exception {
        EffectiveProfile read;
        try (var source = PostgresForkRequestedLimitsTest.class.getResourceAsStream("/profile-contract/effective-pg-session.json")) {
            assertNotNull(source); read = ProfileReaderV1.readEffective(source.readAllBytes(), 1_048_576);
        }
        var publication = EffectiveProfile.withTurnPublication(EffectiveProfile.withTurnPauseControls(
                EffectiveProfile.withSessionUpdates(read, 1), 1));
        var context = EffectiveProfile.withManagedRetrieval(publication, EffectiveProfile.ContextLimits.standard(), List.of("retrieval"));
        var summary = EffectiveProfile.withManagedSummaries(context, List.of("summary"));
        var complete = EffectiveProfile.withManagedChildSessions(EffectiveProfile.withManagedMemory(summary), 2, 5);
        return List.of(read, EffectiveProfile.withManagedMemory(read), EffectiveProfile.withManagedChildSessions(publication, 2, 5), complete);
    }
}
