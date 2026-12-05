package io.github.ohyusu.longo.protocol.decode;

import io.github.ohyusu.longo.api.profile.EffectiveProfile;
import io.github.ohyusu.longo.api.wire.ProfileCodec;
import io.github.ohyusu.longo.protocol.json.StrictJsonReader;
import java.nio.charset.StandardCharsets;
import java.util.List;
import org.junit.jupiter.api.Test;
import static org.junit.jupiter.api.Assertions.*;

class ProfileCapabilityContractTest {
    private static final int CAP = 1_048_576;

    @Test void explicitCapabilityFieldAndAllSessionCountersAreRequiredWithoutDefaultRepair() throws Exception {
        for (String id : List.of("local-owner-session", "pg-session", "pg-trusted-write")) {
            String good = text(wrapper(base(id)));
            for (String bad : List.of(
                    good.replace("\"capabilities\":[],", ""),
                    good.replace("\"capabilities\":[]", "\"capabilities\":null"),
                    good.replace("\"capabilities\":[]", "\"capabilities\":{}"),
                    good.replace("\"capabilities\":[]", "\"capabilities\":[1]"),
                    good.replace("\"value\":{", "\"value\":{\"profileVersion\":\"1\","))) {
                assertNotEquals(good, bad);
                rejectedBoth(bad, ProfileReadException.Reason.INVALID_PROFILE);
            }
            for (String field : List.of("maxSessionUpdates", "maxSessionPauseCauses", "maxChildSessions", "maxChildGoals")) {
                String bad = good.replace(",\"" + field + "\":\"0\"", "");
                assertNotEquals(good, bad, field);
                rejectedBoth(bad, ProfileReadException.Reason.INVALID_PROFILE);
            }
            String unknown = good.replace("\"capabilities\":[]", "\"capabilities\":[\"UNRECOGNIZED_CAPABILITY\"]");
            rejectedBoth(unknown, ProfileReadException.Reason.UNSUPPORTED_PROFILE);
        }
    }

    @Test void duplicatedOrUnorderedKnownCapabilitiesAreRejectedBeforeDigestBinding() throws Exception {
        var profile = EffectiveProfile.withTurnPauseControls(
                EffectiveProfile.withSessionUpdates(base("local-owner-session"), 2), 3);
        String good = text(wrapper(profile));
        for (String bad : List.of(
                good.replace("\"SESSION_UPDATES\",\"TURN_PAUSE\"", "\"TURN_PAUSE\",\"SESSION_UPDATES\""),
                good.replace("\"SESSION_UPDATES\"", "\"SESSION_UPDATES\",\"SESSION_UPDATES\""))) {
            assertNotEquals(good, bad);
            rejectedBoth(bad, ProfileReadException.Reason.INVALID_PROFILE);
        }
    }

    @Test void capabilityDeclarationsCannotOmitTheirRealDependenciesOrExecutionFacts() throws Exception {
        var local = base("local-owner-session");
        var pause = EffectiveProfile.withTurnPauseControls(local, 3);
        var child = EffectiveProfile.withChildSessions(local, 2, 4);
        rejectedBoth(withoutCapability(text(wrapper(pause)), "TURN_PAUSE"), ProfileReadException.Reason.INVALID_PROFILE);
        rejectedBoth(withoutCapability(text(wrapper(child)), "CHILD_SESSIONS"), ProfileReadException.Reason.INVALID_PROFILE);
        String zeroPause = text(wrapper(pause)).replace("\"maxSessionPauseCauses\":\"3\"", "\"maxSessionPauseCauses\":\"0\"");
        String zeroChildGoals = text(wrapper(child)).replace("\"maxChildGoals\":\"4\"", "\"maxChildGoals\":\"0\"");
        assertNotEquals(text(wrapper(pause)), zeroPause);
        assertNotEquals(text(wrapper(child)), zeroChildGoals);
        rejectedBoth(zeroPause, ProfileReadException.Reason.INVALID_PROFILE);
        rejectedBoth(zeroChildGoals, ProfileReadException.Reason.INVALID_PROFILE);

        var publication = EffectiveProfile.withTurnPublication(base("pg-session"));
        var context = EffectiveProfile.withManagedRetrieval(publication, EffectiveProfile.ContextLimits.standard(), List.of("retrieval"));
        rejectedBoth(withoutCapability(text(wrapper(context)), "TURN_PUBLICATION"), ProfileReadException.Reason.INVALID_PROFILE);
        rejectedBoth(withoutCapability(text(wrapper(context)), "CONTEXT"), ProfileReadException.Reason.INVALID_PROFILE);
        String declaredWithoutFacts = text(wrapper(local)).replace("\"capabilities\":[]", "\"capabilities\":[\"MEMORY\"]");
        rejectedBoth(declaredWithoutFacts, ProfileReadException.Reason.INVALID_PROFILE);
    }

    @Test void summaryOnlyDeclaresItsOwnPolicyAndSharedBudgetWithoutRetrievalOrSessionControls() throws Exception {
        for (String id : List.of("pg-session", "pg-trusted-write")) {
            var original = EffectiveProfile.withTurnPublication(base(id));
            byte[] before = wrapper(original);
            var summary = EffectiveProfile.withManagedSummaries(original,
                    EffectiveProfile.ContextLimits.standard(), List.of("summary"));
            assertEquals(List.of(EffectiveProfile.Capability.CONTEXT, EffectiveProfile.Capability.TURN_PUBLICATION),
                    summary.value().capabilities());
            assertEquals(0, summary.value().limits().session().maxSessionUpdates());
            assertEquals(0, summary.value().limits().session().maxSessionPauseCauses());
            var policies = summary.value().contextCapabilities().orElseThrow().policies();
            assertEquals(List.of(new EffectiveProfile.ContextPolicy(
                    io.github.ohyusu.longo.api.session.ContextPreparationRequest.Kind.SUMMARY, "summary")), policies);
            assertEquals(summary, ProfileReaderV1.readEffective(wrapper(summary), CAP));
            assertEquals(summary, ProfileReaderV1.readEffective(StrictJsonReader.read(wrapper(summary), CAP).root()));
            rejectedBoth(withoutCapability(text(wrapper(summary)), "TURN_PUBLICATION"),
                    ProfileReadException.Reason.INVALID_PROFILE);
            for (String bad : List.of(
                    text(wrapper(summary)).replace("cfa.context.shared-model-budget", "vendor.unproved-model-budget"),
                    text(wrapper(summary)).replace("cfa.context-summary-request/1", "vendor.summary-request/1"))) {
                assertNotEquals(text(wrapper(summary)), bad);
                rejectedBoth(bad, ProfileReadException.Reason.INVALID_PROFILE);
            }
            assertArrayEquals(before, wrapper(original));
        }
    }

    @Test void independentCompositionOrderHasOneCanonicalIdentityThroughBothEntrypoints() throws Exception {
        var original = base("pg-session");
        byte[] before = wrapper(original);
        var left = EffectiveProfile.withWorkspaceOperations(EffectiveProfile.withSessionForks(
                EffectiveProfile.withManagedMemory(EffectiveProfile.withReviewedSkills(original)),
                EffectiveProfile.ForkLimits.standard()), 2);
        var right = EffectiveProfile.withReviewedSkills(EffectiveProfile.withManagedMemory(
                EffectiveProfile.withSessionForks(EffectiveProfile.withWorkspaceOperations(original, 2),
                        EffectiveProfile.ForkLimits.standard())));
        assertEquals(List.of(EffectiveProfile.Capability.MEMORY, EffectiveProfile.Capability.REVIEWED_SKILLS,
                EffectiveProfile.Capability.SESSION_FORKS, EffectiveProfile.Capability.WORKSPACE_OPERATIONS),
                left.value().capabilities());
        assertEquals(left.value(), right.value());
        assertEquals(left.digest(), right.digest());
        assertArrayEquals(ProfileCodec.encode(left.value()).bytes(), ProfileCodec.encode(right.value()).bytes());
        assertEquals(left, ProfileReaderV1.readEffective(wrapper(right), CAP));
        assertEquals(left, ProfileReaderV1.readEffective(StrictJsonReader.read(wrapper(right), CAP).root()));
        assertArrayEquals(before, wrapper(original));
        assertEquals(List.of(), original.value().capabilities());
    }

    @Test void aNewValidDeclarationCannotBorrowTheOriginalFrozenProfileDigest() throws Exception {
        var original = base("pg-session");
        byte[] before = wrapper(original);
        var composed = EffectiveProfile.withManagedMemory(original);
        assertNotEquals(original.digest(), composed.digest());
        assertThrows(IllegalArgumentException.class, () -> EffectiveProfile.of(composed.value(), original.digest()));
        String mismatched = text(wrapper(composed)).replace(composed.digest(), original.digest());
        rejectedBoth(mismatched, ProfileReadException.Reason.DIGEST_MISMATCH);
        assertEquals(original, ProfileReaderV1.readEffective(before, CAP));
        assertArrayEquals(before, wrapper(original));
    }

    static String withoutCapability(String json, String capability) {
        String token = "\"" + capability + "\"";
        String changed = json.replace("[" + token + ",", "[")
                .replace("," + token + "]", "]")
                .replace("," + token + ",", ",")
                .replace("[" + token + "]", "[]");
        assertNotEquals(json, changed, "mutation must remove an existing capability");
        return changed;
    }

    private static void rejectedBoth(String body, ProfileReadException.Reason reason) {
        byte[] bytes = body.getBytes(StandardCharsets.UTF_8);
        assertEquals(reason, assertThrows(ProfileReadException.class, () -> ProfileReaderV1.readEffective(bytes, CAP)).reason());
        assertEquals(reason, assertThrows(ProfileReadException.class,
                () -> ProfileReaderV1.readEffective(StrictJsonReader.read(bytes, CAP).root())).reason());
    }

    private static EffectiveProfile base(String id) throws Exception {
        return ContextOperationContractTest.base(id);
    }

    private static byte[] wrapper(EffectiveProfile profile) {
        return ContextOperationContractTest.wrapper(profile);
    }

    private static String text(byte[] value) {
        return new String(value, StandardCharsets.UTF_8);
    }
}
