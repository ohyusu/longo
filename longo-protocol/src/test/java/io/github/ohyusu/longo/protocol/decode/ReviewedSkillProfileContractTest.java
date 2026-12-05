package io.github.ohyusu.longo.protocol.decode;

import io.github.ohyusu.longo.api.profile.EffectiveProfile;
import io.github.ohyusu.longo.api.wire.ProfileCodec;
import java.nio.charset.StandardCharsets;
import java.util.List;
import org.junit.jupiter.api.Test;
import static org.junit.jupiter.api.Assertions.*;

class ReviewedSkillProfileContractTest {
    private static final int CAP = 1_048_576;

    @Test void bothPgBranchesMatchIndependentVectorsWithoutLocalCapabilitiesOrNewAuthority() throws Exception {
        for (String id : List.of("pg-session", "pg-trusted-write")) {
            var base = three(id);
            var reviewed = EffectiveProfile.withReviewedSkills(base);
            assertArrayEquals(resource("/reviewed-skill-profile/" + id + "-v4.json"), wrapper(reviewed));
            assertEquals(reviewed, ProfileReaderV1.readEffective(wrapper(reviewed), CAP));
            assertEquals(base.value().execution(), reviewed.value().execution());
            assertEquals(base.value().limits(), reviewed.value().limits());
            assertFalse(reviewed.value().execution().actions().contains(EffectiveProfile.Action.SUBMIT_CHILD));
            assertTrue(reviewed.value().limits().memory().isEmpty());
            assertTrue(text(wrapper(reviewed)).contains("\"maxChildGoals\":\"0\""));
            assertEquals(base.value().formats().materialReaders().size() + 5,
                    reviewed.value().formats().materialReaders().size());
            assertTrue(reviewed.value().formats().materialReaders().contains("compileflow-agent.release/v1"));
            assertFalse(reviewed.value().formats().materialReaders().contains("compileflow-agent.release/v2"));
        }
    }

    @Test void originalProfilesAndLocalChildMemoryKeepTheirFrozenMeaning() throws Exception {
        for (String id : List.of("local-owner-session", "pg-session", "pg-trusted-write")) {
            var one = original(id);
            byte[] oneBytes = wrapper(one);
            var three = three(id);
            byte[] threeBytes = wrapper(three);
            if (id.equals("local-owner-session")) {
                var child = EffectiveProfile.withChildSessions(three, 2, 5);
                assertArrayEquals(resource("/child-profile-contract/local-v4.json"), wrapper(child));
                var memory = EffectiveProfile.withMemory(child);
                assertEquals(memory, ProfileReaderV1.readEffective(wrapper(memory), CAP));
                assertFalse(memory.value().formats().materialReaders().contains("compileflow-agent.release/v2"));
            } else EffectiveProfile.withReviewedSkills(three);
            assertArrayEquals(oneBytes, wrapper(one));
            assertArrayEquals(threeBytes, wrapper(three));
            assertFalse(one.value().formats().materialReaders().contains("compileflow-agent.release/v2"));
            assertFalse(three.value().formats().materialReaders().contains("compileflow-agent.release/v2"));
        }
    }

    @Test void declarationsCannotSilentlyUpgradeMissingFormatsGuaranteesOrFutureReaders() throws Exception {
        String good = text(wrapper(EffectiveProfile.withReviewedSkills(three("pg-session"))));
        for (String bad : List.of(
                good.replace("compileflow-agent.release/v1", "compileflow-agent.release/v2"),
                good.replace("cfa.release.revocation-ordered-adoption", "vendor.unproved-adoption"),
                good.replace("\"cfa.skill-snapshot/1\",", ""),
                ProfileCapabilityContractTest.withoutCapability(good, "REVIEWED_SKILLS"),
                good.replace("\"maxChildGoals\":\"0\"", "\"maxChildGoals\":\"1\""))) {
            assertNotEquals(good, bad);
            assertEquals(ProfileReadException.Reason.INVALID_PROFILE,
                    assertThrows(ProfileReadException.class, () -> ProfileReaderV1.readEffective(bytes(bad), CAP)).reason());
        }
        String oldPretendsNew = text(wrapper(three("pg-session")))
                .replace("\"capabilities\":[", "\"capabilities\":[\"REVIEWED_SKILLS\",");
        assertEquals(ProfileReadException.Reason.INVALID_PROFILE,
                assertThrows(ProfileReadException.class, () -> ProfileReaderV1.readEffective(bytes(oldPretendsNew), CAP)).reason());
        String incompleteKnown = good.replace("\"capabilities\":[", "\"capabilities\":[\"CONTEXT\",");
        assertEquals(ProfileReadException.Reason.INVALID_PROFILE,
                assertThrows(ProfileReadException.class, () -> ProfileReaderV1.readEffective(bytes(incompleteKnown), CAP)).reason());
        String future = good.replace("\"REVIEWED_SKILLS\"", "\"UNRECOGNIZED_CAPABILITY\"");
        assertEquals(ProfileReadException.Reason.UNSUPPORTED_PROFILE,
                assertThrows(ProfileReadException.class, () -> ProfileReaderV1.readEffective(bytes(future), CAP)).reason());
    }

    @Test void reviewedSkillsRequirePgExecutionButNotUnrelatedControlCapabilities() throws Exception {
        for (String id : List.of("pg-session", "pg-trusted-write")) {
            for (var base : List.of(original(id), EffectiveProfile.withSessionUpdates(original(id), 3), three(id))) {
                byte[] before = wrapper(base);
                var reviewed = EffectiveProfile.withReviewedSkills(base);
                assertEquals(((EffectiveProfile.PgExecution) base.value().execution()).qualificationRef(),
                        ((EffectiveProfile.PgExecution) reviewed.value().execution()).qualificationRef());
                assertEquals(base.value().execution(), reviewed.value().execution());
                assertEquals(base.value().limits(), reviewed.value().limits());
                assertTrue(reviewed.value().supports(EffectiveProfile.Capability.REVIEWED_SKILLS));
                assertEquals(base.value().supports(EffectiveProfile.Capability.TURN_PAUSE),
                        reviewed.value().supports(EffectiveProfile.Capability.TURN_PAUSE));
                assertEquals(reviewed, ProfileReaderV1.readEffective(wrapper(reviewed), CAP));
                assertArrayEquals(before, wrapper(base));
                assertThrows(IllegalArgumentException.class, () -> EffectiveProfile.withReviewedSkills(reviewed));
            }
        }
        assertThrows(IllegalArgumentException.class, () -> EffectiveProfile.withReviewedSkills(three("local-owner-session")));
    }

    private static EffectiveProfile three(String id) throws Exception {
        return EffectiveProfile.withTurnPauseControls(EffectiveProfile.withSessionUpdates(original(id), 3), 4);
    }
    private static EffectiveProfile original(String id) throws Exception {
        return ProfileReaderV1.readEffective(resource("/profile-contract/effective-" + id + ".json"), CAP);
    }
    private static byte[] resource(String path) throws Exception {
        try (var input = ReviewedSkillProfileContractTest.class.getResourceAsStream(path)) {
            assertNotNull(input, path); return input.readAllBytes();
        }
    }
    private static byte[] wrapper(EffectiveProfile profile) {
        return bytes("{\"digest\":\"" + profile.digest() + "\",\"value\":"
                + text(ProfileCodec.encode(profile.value()).bytes()) + "}");
    }
    private static byte[] bytes(String value) { return value.getBytes(StandardCharsets.UTF_8); }
    private static String text(byte[] value) { return new String(value, StandardCharsets.UTF_8); }
}
