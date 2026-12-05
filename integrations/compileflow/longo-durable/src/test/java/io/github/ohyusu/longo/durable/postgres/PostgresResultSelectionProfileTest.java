package io.github.ohyusu.longo.durable.postgres;

import static org.junit.jupiter.api.Assertions.*;
import io.github.ohyusu.longo.api.profile.EffectiveProfile;
import io.github.ohyusu.longo.protocol.decode.ProfileReaderV1;
import java.util.List;
import org.junit.jupiter.api.Test;

final class PostgresResultSelectionProfileTest {
    @Test void publicationWithoutSourcesIsIndependentOfCoResidentChildCapability()throws Exception {
        var controls=controls();var publication=EffectiveProfile.withTurnPublication(controls);
        assertFalse(PostgresManagedRuntime.requiresResultSelection(controls));
        assertFalse(PostgresManagedRuntime.requiresResultSelection(publication));
        var children=EffectiveProfile.withManagedChildSessions(publication,2,5);
        assertTrue(PostgresManagedRuntime.requiresResultSelection(children));
        assertFalse(PostgresManagedRuntime.requiresResultSelection(publication));
    }
    @Test void existingSourceAndReviewedProfilesKeepSelection()throws Exception {
        var controls=controls();var publication=EffectiveProfile.withTurnPublication(controls);
        var memory=EffectiveProfile.withManagedMemory(publication);
        var context=EffectiveProfile.withManagedRetrieval(publication,EffectiveProfile.ContextLimits.standard(),List.of("retrieval-policy"));
        var reviewed=EffectiveProfile.withReviewedSkills(controls);
        for(var profile:List.of(memory,context,reviewed,EffectiveProfile.withTurnPublication(reviewed)))
            assertTrue(PostgresManagedRuntime.requiresResultSelection(profile),profile.value().capabilities()+":"+profile.digest());
    }
    @Test void forkPreservesEachActualCapabilityAndItsResultSelectionParticipant()throws Exception {
        var controls=controls();var publication=EffectiveProfile.withTurnPublication(controls);
        var memory=EffectiveProfile.withManagedMemory(publication);
        var retrieval=EffectiveProfile.withManagedRetrieval(publication,EffectiveProfile.ContextLimits.standard(),List.of("retrieval-policy"));
        var summaries=EffectiveProfile.withManagedSummaries(retrieval,List.of("summary-policy"));
        var child=EffectiveProfile.withManagedChildSessions(publication,2,5);
        var reviewed=EffectiveProfile.withReviewedSkills(controls);
        for(var original:List.of(controls,publication,memory,retrieval,summaries,child,EffectiveProfile.withManagedChildSessions(memory,2,5),reviewed)) {
            var fork=EffectiveProfile.withSessionForks(original,EffectiveProfile.ForkLimits.standard());
            assertTrue(fork.value().supports(EffectiveProfile.Capability.SESSION_FORKS));
            assertEquals(capabilities(original),capabilities(fork),"Fork must preserve exact base capability participants");
            assertEquals(PostgresManagedRuntime.requiresResultSelection(original),PostgresManagedRuntime.requiresResultSelection(fork));
        }
    }
    @Test void forkOfReadOnlyProfileDoesNotAcquireChildMemoryOrContext()throws Exception {
        var fork=EffectiveProfile.withSessionForks(EffectiveProfile.withTurnPublication(controls()),EffectiveProfile.ForkLimits.standard());
        assertTrue(io.github.ohyusu.longo.durable.session.ManagedProfileCapabilities.publication(fork));
        assertFalse(io.github.ohyusu.longo.durable.session.ManagedProfileCapabilities.child(fork));
        assertFalse(io.github.ohyusu.longo.durable.session.ManagedProfileCapabilities.memory(fork));
        assertFalse(io.github.ohyusu.longo.durable.session.ManagedProfileCapabilities.context(fork));
        assertFalse(PostgresManagedRuntime.requiresResultSelection(fork));
    }
    private static List<Boolean> capabilities(EffectiveProfile profile) {
        return List.of(io.github.ohyusu.longo.durable.session.ManagedProfileCapabilities.configuration(profile),
                io.github.ohyusu.longo.durable.session.ManagedProfileCapabilities.pause(profile),
                io.github.ohyusu.longo.durable.session.ManagedProfileCapabilities.reviewedExecution(profile),
                io.github.ohyusu.longo.durable.session.ManagedProfileCapabilities.publication(profile),
                io.github.ohyusu.longo.durable.session.ManagedProfileCapabilities.context(profile),
                io.github.ohyusu.longo.durable.session.ManagedProfileCapabilities.summaries(profile),
                io.github.ohyusu.longo.durable.session.ManagedProfileCapabilities.memory(profile),
                io.github.ohyusu.longo.durable.session.ManagedProfileCapabilities.child(profile));
    }
    private static EffectiveProfile controls()throws Exception {
        try(var in=PostgresResultSelectionProfileTest.class.getResourceAsStream("/profile-contract/effective-pg-session.json")){
            assertNotNull(in);return EffectiveProfile.withTurnPauseControls(EffectiveProfile.withSessionUpdates(ProfileReaderV1.readEffective(in.readAllBytes(),1048576),1),1);
        }
    }
}
