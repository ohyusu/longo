package io.github.ohyusu.longo.protocol.decode;

import io.github.ohyusu.longo.api.profile.*;
import io.github.ohyusu.longo.api.wire.ProfileCodec;
import java.nio.charset.StandardCharsets;
import java.util.List;
import org.junit.jupiter.api.Test;
import static org.junit.jupiter.api.Assertions.*;

class ChildProfileContractTest {
    private static final int CAP = 1_048_576;

    @Test void childCapabilityMatchesIndependentVectorAndPreservesOriginalProfiles() throws Exception {
        var one = original("local-owner-session");
        byte[] oneBytes = ProfileCodec.encode(one.value()).bytes();
        var two = EffectiveProfile.withSessionUpdates(one, 3);
        byte[] twoBytes = ProfileCodec.encode(two.value()).bytes();
        var three = EffectiveProfile.withTurnPauseControls(two, 4);
        byte[] threeBytes = ProfileCodec.encode(three.value()).bytes();
        var four = EffectiveProfile.withChildSessions(three, 2, 5);
        byte[] vector = resource("/child-profile-contract/local-v4.json");
        assertEquals(four, ProfileReaderV1.readEffective(vector, CAP));
        assertArrayEquals(vector, wrapper(four));
        assertArrayEquals(oneBytes, ProfileCodec.encode(one.value()).bytes());
        assertArrayEquals(twoBytes, ProfileCodec.encode(two.value()).bytes());
        assertArrayEquals(threeBytes, ProfileCodec.encode(three.value()).bytes());
        assertEquals(9, four.value().execution().actions().size());
        assertEquals(three.value().limits().session().maxAcceptedCommands() + 10,
                four.value().limits().session().maxAcceptedCommands());
        assertEquals(3, four.value().limits().session().maxSessionUpdates());
        assertEquals(4, four.value().limits().session().maxSessionPauseCauses());
        for (var old : List.of(one, two, three)) {
            assertEquals(0, old.value().limits().session().maxChildGoals());
            assertEquals(0, old.value().limits().session().maxChildSessions());
            assertFalse(old.value().execution().actions().contains(EffectiveProfile.Action.SUBMIT_CHILD));
            String encoded = new String(ProfileCodec.encode(old.value()).bytes(), StandardCharsets.UTF_8);
            assertTrue(encoded.contains("\"maxChildSessions\":\"0\""));
            assertTrue(encoded.contains("\"maxChildGoals\":\"0\""));
        }
    }

    @Test void independentLifetimeBoundsNeedNoParentControlsAndKeepSettlementReserve() throws Exception {
        var base = original("local-owner-session");
        byte[] originalBytes = wrapper(base);
        for (long sessions : List.of(1L, 64L)) for (long goals : List.of(1L, 1024L)) {
            var profile = EffectiveProfile.withChildSessions(base, sessions, goals);
            var limits = profile.value().limits().session();
            assertEquals(sessions, limits.maxChildSessions());
            assertEquals(goals, limits.maxChildGoals());
            assertEquals(0, limits.maxSessionUpdates());
            assertEquals(0, limits.maxSessionPauseCauses());
            assertEquals(List.of(EffectiveProfile.Capability.CHILD_SESSIONS), profile.value().capabilities());
            assertFalse(profile.value().execution().actions().contains(EffectiveProfile.Action.UPDATE_SESSION));
            assertFalse(profile.value().execution().actions().contains(EffectiveProfile.Action.PAUSE_TURN));
            assertEquals(base.value().limits().session().maxAcceptedCommands() + goals * 2, limits.maxAcceptedCommands());
            assertEquals(profile, ProfileReaderV1.readEffective(wrapper(profile), CAP));
            assertEquals(profile, ProfileReaderV1.readEffective(
                    io.github.ohyusu.longo.protocol.json.StrictJsonReader.read(wrapper(profile), CAP).root()));
            assertArrayEquals(originalBytes, wrapper(base));
        }
        for (long invalid : List.of(-1L, 0L, 65L, Long.MAX_VALUE))
            assertThrows(IllegalArgumentException.class, () -> EffectiveProfile.withChildSessions(base, invalid, 1));
        for (long invalid : List.of(-1L, 0L, 1025L, Long.MAX_VALUE))
            assertThrows(IllegalArgumentException.class, () -> EffectiveProfile.withChildSessions(base, 1, invalid));
        for (var invalid : List.of(three("pg-session"), three("pg-trusted-write"),
                EffectiveProfile.withChildSessions(base, 1, 1)))
            assertThrows(IllegalArgumentException.class, () -> EffectiveProfile.withChildSessions(invalid, 1, 1));
    }

    @Test void childLimitsParticipateInIdentityAndRequireTheDeclaredCapability() throws Exception {
        var base = three("local-owner-session");
        var one = EffectiveProfile.withChildSessions(base, 1, 4);
        var two = EffectiveProfile.withChildSessions(base, 2, 4);
        var moreGoals = EffectiveProfile.withChildSessions(base, 1, 5);
        assertNotEquals(one.value().limits().session(), two.value().limits().session());
        assertNotEquals(one.value().limits().session(), moreGoals.value().limits().session());
        assertNotEquals(one.digest(), two.digest());
        assertNotEquals(one.digest(), moreGoals.digest());
        assertThrows(IllegalArgumentException.class, () -> EffectiveProfile.Value.of(base.value().id(), base.value().capabilities(),
                base.value().execution(), base.value().guarantees(), one.value().limits(), base.value().retention(),
                base.value().controlRecovery(), base.value().formats()));
    }

    @Test void requiredFieldsCountsCapabilityAndFormulaCannotBeSilentlyRepaired() throws Exception {
        String good = text(wrapper(EffectiveProfile.withChildSessions(three("local-owner-session"), 2, 5)));
        for (String bad : List.of(
                good.replace("\"maxChildSessions\":\"2\",", ""),
                good.replace("\"maxChildGoals\":\"5\",", ""),
                good.replace("\"maxChildSessions\":\"2\"", "\"maxChildSessions\":2"),
                good.replace("\"maxChildSessions\":\"2\"", "\"maxChildSessions\":\"0\""),
                good.replace("\"maxChildGoals\":\"5\"", "\"maxChildGoals\":\"0\""),
                good.replace("\"SUBMIT_CHILD\"", "\"UNKNOWN_CHILD_ACTION\""),
                good.replace("cfa.child.required-work-barrier", "vendor.child.required-work-barrier"),
                good.replace("cfa.child-work/1", "cfa.child-work/2"),
                good.replace("\"maxAcceptedCommands\":\"407\"", "\"maxAcceptedCommands\":\"406\""))) {
            assertNotEquals(good, bad, "mutation must exercise the intended field");
            var failure = assertThrows(ProfileReadException.class, () -> ProfileReaderV1.readEffective(bytes(bad), CAP));
            assertEquals(ProfileReadException.Reason.INVALID_PROFILE, failure.reason());
        }
    }

    @Test void childAndContextDeclarationsRequireActualFactsAndUnknownCapabilitiesAreUnsupported() throws Exception {
        for (String id : List.of("pg-session", "pg-trusted-write")) {
            String original = text(wrapper(three(id)));
            String bad = original.replace("\"capabilities\":[", "\"capabilities\":[\"CHILD_SESSIONS\",");
            assertNotEquals(original, bad);
            assertEquals(ProfileReadException.Reason.INVALID_PROFILE,
                    assertThrows(ProfileReadException.class, () -> ProfileReaderV1.readEffective(bytes(bad), CAP)).reason());
        }
        String good = text(resource("/child-profile-contract/local-v4.json"));
        String incompleteKnown = good.replace("\"CHILD_SESSIONS\"", "\"CHILD_SESSIONS\",\"CONTEXT\"");
        assertEquals(ProfileReadException.Reason.INVALID_PROFILE,
                assertThrows(ProfileReadException.class, () -> ProfileReaderV1.readEffective(bytes(incompleteKnown), CAP)).reason());
        String unknown = good.replace("\"CHILD_SESSIONS\"", "\"UNRECOGNIZED_CAPABILITY\"");
        assertEquals(ProfileReadException.Reason.UNSUPPORTED_PROFILE,
                assertThrows(ProfileReadException.class, () -> ProfileReaderV1.readEffective(bytes(unknown), CAP)).reason());
    }

    @Test void capabilityOfferIsAdvertisementOnlyAndUnknownCapabilityIsRejected() {
        byte[] offer = bytes("{\"guarantees\":[{\"id\":\"vendor.unverified\",\"version\":\"1\"}],\"id\":\"future-owner\",\"capabilities\":[\"CHILD_SESSIONS\"]}");
        var decoded = ProfileReaderV1.readOffer(offer, CAP);
        assertEquals(List.of(EffectiveProfile.Capability.CHILD_SESSIONS), decoded.capabilities());
        assertEquals("future-owner", decoded.id());
        assertEquals(List.of(GuaranteeRef.of("vendor.unverified", 1)), decoded.guarantees());
        assertEquals(List.of(EffectiveProfile.Capability.SESSION_FORKS), ProfileReaderV1.readOffer(
                bytes(text(offer).replace("\"CHILD_SESSIONS\"", "\"SESSION_FORKS\"")), CAP).capabilities());
        assertEquals(ProfileReadException.Reason.UNSUPPORTED_PROFILE,
                assertThrows(ProfileReadException.class, () -> ProfileReaderV1.readOffer(
                        bytes(text(offer).replace("\"CHILD_SESSIONS\"", "\"UNRECOGNIZED_CAPABILITY\"")), CAP)).reason());
    }

    @Test void changedChildAllowanceWithStaleDigestFailsBindingAfterStructuralValidation() throws Exception {
        String value = text(resource("/child-profile-contract/local-v4.json")).replace("\"maxChildSessions\":\"2\"", "\"maxChildSessions\":\"3\"");
        assertEquals(ProfileReadException.Reason.DIGEST_MISMATCH,
                assertThrows(ProfileReadException.class, () -> ProfileReaderV1.readEffective(bytes(value), CAP)).reason());
    }

    private static EffectiveProfile three(String id) throws Exception {
        return EffectiveProfile.withTurnPauseControls(EffectiveProfile.withSessionUpdates(original(id), 3), 4);
    }
    private static EffectiveProfile original(String id) throws Exception {
        return ProfileReaderV1.readEffective(resource("/profile-contract/effective-" + id + ".json"), CAP);
    }
    private static byte[] resource(String path) throws Exception {
        try (var input = ChildProfileContractTest.class.getResourceAsStream(path)) {
            assertNotNull(input); return input.readAllBytes();
        }
    }
    private static byte[] wrapper(EffectiveProfile profile) {
        return bytes("{\"digest\":\"" + profile.digest() + "\",\"value\":" + text(ProfileCodec.encode(profile.value()).bytes()) + "}");
    }
    private static byte[] bytes(String value) { return value.getBytes(StandardCharsets.UTF_8); }
    private static String text(byte[] value) { return new String(value, StandardCharsets.UTF_8); }
}
