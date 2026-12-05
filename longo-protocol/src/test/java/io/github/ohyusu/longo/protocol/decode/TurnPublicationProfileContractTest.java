package io.github.ohyusu.longo.protocol.decode;

import static org.junit.jupiter.api.Assertions.*;
import io.github.ohyusu.longo.api.profile.EffectiveProfile;
import io.github.ohyusu.longo.api.profile.GuaranteeRef;
import io.github.ohyusu.longo.api.wire.ProfileCodec;
import java.nio.charset.StandardCharsets;
import java.util.List;
import org.junit.jupiter.api.Test;

class TurnPublicationProfileContractTest {
    private static final int CAP = 1_048_576;
    private static final GuaranteeRef GUARANTEE = GuaranteeRef.of("cfa.turn.publication-before-settlement", 1);

    @Test void bothPgBranchesMatchIndependentVectorsAndRetainReviewedSkillsExactly() throws Exception {
        for (String id : List.of("pg-session", "pg-trusted-write")) {
            var base = EffectiveProfile.withReviewedSkills(three(id));
            var next = EffectiveProfile.withTurnPublication(base);
            assertArrayEquals(resource("/turn-publication-contract/" + id + "-v5.json"), wrapper(next));
            assertEquals(next, ProfileReaderV1.readEffective(wrapper(next), CAP));
            assertTrue(next.value().supports(EffectiveProfile.Capability.TURN_PUBLICATION));
            assertEquals(base.value().execution(), next.value().execution());
            assertEquals(base.value().limits(), next.value().limits());
            assertEquals(base.value().retention(), next.value().retention());
            assertEquals(base.value().controlRecovery(), next.value().controlRecovery());
            assertTrue(next.value().guarantees().containsAll(base.value().guarantees()));
            assertTrue(next.value().guarantees().contains(GUARANTEE));
            assertEquals(base.value().guarantees().size() + 1, next.value().guarantees().size());
            assertEquals(base.value().formats().materialReaders().size() + 2,
                    next.value().formats().materialReaders().size());
            assertFalse(next.value().execution().actions().contains(EffectiveProfile.Action.PREPARE_CONTEXT));
            assertFalse(next.value().execution().actions().contains(EffectiveProfile.Action.SUBMIT_CHILD));
            assertTrue(next.value().limits().memory().isEmpty());
            assertTrue(next.value().limits().context().isEmpty());
        }
    }

    @Test void publicationDoesNotRequireOrInventReviewedSkillCapability() throws Exception {
        for (String id : List.of("pg-session", "pg-trusted-write")) {
            var base = three(id);
            byte[] before = wrapper(base);
            var next = EffectiveProfile.withTurnPublication(base);
            assertArrayEquals(before, wrapper(base));
            assertEquals(next, ProfileReaderV1.readEffective(wrapper(next), CAP));
            assertEquals(base.value().limits(), next.value().limits());
            assertFalse(next.value().formats().materialReaders().contains("cfa.skill-snapshot/1"));
            assertFalse(next.value().formats().materialReaders().contains("compileflow-agent.release/v2"));
            assertTrue(next.value().formats().materialReaders().contains("cfa.turn-publication/1"));
            assertTrue(next.value().formats().materialReaders().contains("cfa.turn-publication-view/1"));
        }
        var local = EffectiveProfile.withMemory(three("local-owner-session"));
        assertTrue(local.value().supports(EffectiveProfile.Capability.MEMORY));
        assertTrue(local.value().limits().memory().isPresent());
        assertFalse(local.value().guarantees().contains(GUARANTEE));
        assertEquals(local, ProfileReaderV1.readEffective(wrapper(local), CAP));
    }

    @Test void capabilityNameAloneNeverGrantsPublicationOrRepairsADeclaration() throws Exception {
        String base = text(wrapper(three("pg-session")));
        invalid(base, base.replace("\"capabilities\":[\"SESSION_UPDATES\",\"TURN_PAUSE\"]", "\"capabilities\":[\"SESSION_UPDATES\",\"TURN_PAUSE\",\"TURN_PUBLICATION\"]"));
        String good = text(wrapper(EffectiveProfile.withTurnPublication(three("pg-session"))));
        for (String bad : List.of(
                good.replace("cfa.turn.publication-before-settlement", "vendor.unproven-publication"),
                good.replace("\"cfa.turn-publication-view/1\",", ""),
                good.replace("\"cfa.turn-publication/1\",", ""),
                good.replace("cfa.turn-publication-view/1", "cfa.turn-publication-view/2"),
                ProfileCapabilityContractTest.withoutCapability(good, "TURN_PUBLICATION"),
                good.replace("\"maxChildGoals\":\"0\"", "\"maxChildGoals\":\"1\""))) invalid(good, bad);
        String future = good.replace("\"capabilities\":[", "\"capabilities\":[\"CONTEXT\",");
        assertEquals(ProfileReadException.Reason.INVALID_PROFILE,
                assertThrows(ProfileReadException.class, () -> ProfileReaderV1.readEffective(bytes(future), CAP)).reason());
    }

    @Test void reviewedSkillFormatsAndGuaranteesRemainAnExactSetWithPublication() throws Exception {
        String good = text(wrapper(EffectiveProfile.withTurnPublication(
                EffectiveProfile.withReviewedSkills(three("pg-session")))));
        for (String bad : List.of(
                good.replace("\"cfa.skill-snapshot/1\",", ""),
                good.replace("\"compileflow-agent.release/v1\",", ""),
                good.replace("cfa.release.revocation-ordered-adoption", "vendor.unproven-adoption"))) invalid(good, bad);
    }

    @Test void publicationRequiresPgExecutionButNotUnrelatedControlCapabilities() throws Exception {
        for (String id : List.of("pg-session", "pg-trusted-write")) {
            for (var base : List.of(original(id), EffectiveProfile.withSessionUpdates(original(id), 3), three(id))) {
                byte[] before = wrapper(base);
                var publication = EffectiveProfile.withTurnPublication(base);
                assertTrue(publication.value().supports(EffectiveProfile.Capability.TURN_PUBLICATION));
                assertEquals(base.value().limits(), publication.value().limits());
                assertEquals(base.value().execution(), publication.value().execution());
                assertEquals(base.value().supports(EffectiveProfile.Capability.TURN_PAUSE),
                        publication.value().supports(EffectiveProfile.Capability.TURN_PAUSE));
                assertEquals(publication, ProfileReaderV1.readEffective(wrapper(publication), CAP));
                assertArrayEquals(before, wrapper(base));
                assertThrows(IllegalArgumentException.class, () -> EffectiveProfile.withTurnPublication(publication));
            }
        }
        for (var bad : List.of(three("local-owner-session"), EffectiveProfile.withMemory(three("local-owner-session")))) {
            byte[] before = wrapper(bad);
            assertThrows(IllegalArgumentException.class, () -> EffectiveProfile.withTurnPublication(bad));
            assertArrayEquals(before, wrapper(bad));
        }
    }

    private static void invalid(String good, String bad) {
        assertNotEquals(good, bad);
        assertEquals(ProfileReadException.Reason.INVALID_PROFILE,
                assertThrows(ProfileReadException.class, () -> ProfileReaderV1.readEffective(bytes(bad), CAP)).reason());
    }
    private static EffectiveProfile three(String id) throws Exception {
        return EffectiveProfile.withTurnPauseControls(EffectiveProfile.withSessionUpdates(original(id), 3), 4);
    }
    private static EffectiveProfile original(String id) throws Exception {
        return ProfileReaderV1.readEffective(resource("/profile-contract/effective-" + id + ".json"), CAP);
    }
    private static byte[] resource(String name) throws Exception {
        try (var in = TurnPublicationProfileContractTest.class.getResourceAsStream(name)) {
            assertNotNull(in, name); return in.readAllBytes();
        }
    }
    private static byte[] wrapper(EffectiveProfile value) {
        return bytes("{\"digest\":\"" + value.digest() + "\",\"value\":"
                + text(ProfileCodec.encode(value.value()).bytes()) + "}");
    }
    private static byte[] bytes(String value) { return value.getBytes(StandardCharsets.UTF_8); }
    private static String text(byte[] value) { return new String(value, StandardCharsets.UTF_8); }
}
