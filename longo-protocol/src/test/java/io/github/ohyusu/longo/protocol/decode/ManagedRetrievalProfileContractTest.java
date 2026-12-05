package io.github.ohyusu.longo.protocol.decode;

import io.github.ohyusu.longo.api.session.ContextWorkResponse;
import io.github.ohyusu.longo.api.wire.ContextWorkCodec;
import java.util.Collections;
import java.util.stream.IntStream;
import static org.junit.jupiter.api.Assertions.*;

import io.github.ohyusu.longo.api.profile.EffectiveProfile;
import io.github.ohyusu.longo.api.session.ContextPreparationRequest;
import io.github.ohyusu.longo.api.wire.CommandReceiptCodec;
import io.github.ohyusu.longo.api.wire.ProfileCodec;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import org.junit.jupiter.api.Test;

class ManagedRetrievalProfileContractTest {
    private static final int CAP = 1_048_576;
    private static final EffectiveProfile.ContextLimits BOUNDS = EffectiveProfile.ContextLimits.standard();
    private static final ContextPreparationRequest.Kind RETRIEVAL = ContextPreparationRequest.Kind.RETRIEVAL;
    private static final ContextPreparationRequest.Kind SUMMARY = ContextPreparationRequest.Kind.SUMMARY;

    @Test void managedRetrievalMatchesIndependentVectorsAndPreservesReviewedCapabilities() throws Exception {
        for (String id : List.of("pg-session", "pg-trusted-write")) {
            for (boolean reviewed : List.of(false, true)) {
                var base = five(id, reviewed);
                byte[] original = wrapper(base);
                var profile = EffectiveProfile.withManagedRetrieval(base, BOUNDS, List.of("z-policy", "a-policy"));
                assertArrayEquals(resource(id + (reviewed ? "-reviewed" : "") + "-v6.json"), wrapper(profile));
                assertEquals(profile, ProfileReaderV1.readEffective(wrapper(profile), CAP));
                assertTrue(profile.value().supports(EffectiveProfile.Capability.CONTEXT));
                assertArrayEquals(original, wrapper(base));
                assertEquals(base.value().retention(), profile.value().retention());
                assertEquals(base.value().controlRecovery(), profile.value().controlRecovery());
                assertEquals(base.value().limits().observation(), profile.value().limits().observation());
                assertEquals(base.value().limits().materials(), profile.value().limits().materials());
                assertEquals(base.value().limits().session().maxAcceptedCommands() + 128,
                        profile.value().limits().session().maxAcceptedCommands());
                assertTrue(profile.value().execution().actions().containsAll(base.value().execution().actions()));
                assertEquals(base.value().execution().actions().size() + 3, profile.value().execution().actions().size());
                assertEquals(((EffectiveProfile.PgExecution) base.value().execution()).qualificationRef(),
                        ((EffectiveProfile.PgExecution) profile.value().execution()).qualificationRef());
                assertTrue(profile.value().guarantees().containsAll(base.value().guarantees()));
                assertEquals(reviewed, profile.value().formats().materialWriters().contains("cfa.skill-snapshot/1"));
                assertTrue(profile.value().limits().memory().isEmpty());
                assertFalse(profile.value().execution().actions().contains(EffectiveProfile.Action.SUBMIT_CHILD));
            }
        }
    }

    @Test void onlyExplicitKindAndPolicyAreSupportedEvenWithPositiveSummaryAndModelBounds() throws Exception {
        var profile = managed();
        var capability = profile.value().contextCapabilities().orElseThrow();
        assertEquals("cfa.context-capabilities/1", capability.schemaVersion());
        assertEquals(1, capability.maxConcurrentExecutionsPerRun());
        assertEquals(List.of(new EffectiveProfile.ContextPolicy(RETRIEVAL, "a-policy"),
                new EffectiveProfile.ContextPolicy(RETRIEVAL, "z-policy")), capability.policies());
        assertTrue(capability.supports(RETRIEVAL, "a-policy"));
        assertFalse(capability.supports(RETRIEVAL, "missing-policy"));
        assertFalse(capability.supports(SUMMARY, "a-policy"));
        assertTrue(profile.value().limits().context().orElseThrow().maxSummaryCharacters() > 0);
        assertTrue(profile.value().limits().context().orElseThrow().maxModelAttemptsPerPreparation() > 0);
        assertThrows(UnsupportedOperationException.class, () -> capability.policies().clear());
        var mutable = new ArrayList<>(capability.policies());
        var copied = new EffectiveProfile.ContextCapabilities(mutable, 1);
        mutable.clear();
        assertEquals(capability, copied);
    }

    @Test void emptyDuplicateUnsortedUnsupportedAndUnboundedDeclarationsAreRejected() throws Exception {
        var base = five("pg-session", false);
        for (var policies : List.of(List.<String>of(), List.of("same", "same"),
                List.of(""), Collections.nCopies(65, "policy"))) {
            assertThrows(IllegalArgumentException.class,
                    () -> EffectiveProfile.withManagedRetrieval(base, BOUNDS, policies));
        }
        var sixteen = IntStream.range(0, 16).mapToObj(i -> String.format(java.util.Locale.ROOT, "policy-%02d", i)).toList();
        var atLimit = EffectiveProfile.withManagedRetrieval(base, BOUNDS, sixteen);
        assertEquals(16, atLimit.value().contextCapabilities().orElseThrow().policies().size());
        assertEquals(atLimit, ProfileReaderV1.readEffective(wrapper(atLimit), CAP));
        var seventeen = IntStream.range(0, 17).mapToObj(i -> String.format(java.util.Locale.ROOT, "policy-%02d", i)).toList();
        assertThrows(IllegalArgumentException.class, () -> EffectiveProfile.withManagedRetrieval(base, BOUNDS, seventeen));
        assertThrows(IllegalArgumentException.class, () -> new EffectiveProfile.ContextCapabilities(
                seventeen.stream().map(id -> new EffectiveProfile.ContextPolicy(RETRIEVAL, id)).toList(), 1));
        String tooMany = text(wrapper(atLimit)).replace("{\"kind\":\"RETRIEVAL\",\"policyId\":\"policy-15\"}]",
                "{\"kind\":\"RETRIEVAL\",\"policyId\":\"policy-15\"},{\"kind\":\"RETRIEVAL\",\"policyId\":\"policy-16\"}]");
        assertNotEquals(text(wrapper(atLimit)), tooMany);
        assertEquals(ProfileReadException.Reason.INVALID_PROFILE,
                assertThrows(ProfileReadException.class, () -> ProfileReaderV1.readEffective(bytes(tooMany), CAP)).reason());
        assertThrows(IllegalArgumentException.class, () -> new EffectiveProfile.ContextCapabilities(List.of(
                new EffectiveProfile.ContextPolicy(RETRIEVAL, "z"), new EffectiveProfile.ContextPolicy(RETRIEVAL, "a")), 1));
        var summaryOnly=new EffectiveProfile.ContextCapabilities(List.of(new EffectiveProfile.ContextPolicy(SUMMARY,"a")),1);
        var original=managed().value();
        assertThrows(IllegalArgumentException.class,()->EffectiveProfile.Value.of(original.id(),original.capabilities(),original.execution(),original.guarantees(),original.limits(),original.retention(),original.controlRecovery(),original.formats(),Optional.of(summaryOnly)));
        for (long concurrency : List.of(0L, 2L, Long.MAX_VALUE)) {
            assertThrows(IllegalArgumentException.class, () -> new EffectiveProfile.ContextCapabilities(
                    List.of(new EffectiveProfile.ContextPolicy(RETRIEVAL, "a")), concurrency));
        }
    }

    @Test void strictReaderRejectsMissingUnknownOrContradictoryCapabilitiesBeforeDigestCheck() throws Exception {
        String good = text(wrapper(managed()));
        String declaration = "\"contextCapabilities\":{\"maxConcurrentExecutionsPerRun\":\"1\",\"policies\":[{\"kind\":\"RETRIEVAL\",\"policyId\":\"a-policy\"},{\"kind\":\"RETRIEVAL\",\"policyId\":\"z-policy\"}],\"schemaVersion\":\"cfa.context-capabilities/1\"},";
        assertTrue(good.contains(declaration));
        for (String bad : List.of(
                good.replace(declaration, ""),
                good.replace(declaration, "\"contextCapabilities\":null,"),
                good.replace("\"maxConcurrentExecutionsPerRun\":\"1\",", ""),
                good.replace("\"maxConcurrentExecutionsPerRun\":\"1\"", "\"maxConcurrentExecutionsPerRun\":\"2\""),
                good.replace("\"contextCapabilities\":{", "\"contextCapabilities\":{\"unknown\":true,"),
                good.replace("\"kind\":\"RETRIEVAL\"", "\"kind\":\"SUMMARY\""),
                good.replace("\"kind\":\"RETRIEVAL\"", "\"kind\":\"FUTURE\""),
                good.replace("\"policyId\":\"z-policy\"", "\"policyId\":\"a-policy\""),
                good.replace("\"policyId\":\"a-policy\"", "\"policyId\":\"zz-policy\""),
                good.replace("\"policyId\":\"a-policy\"", "\"policyId\":\"\""),
                good.replace("\"policyId\":\"a-policy\"", "\"policyId\":\"a-policy\",\"future\":true"),
                good.replace("cfa.context-capabilities/1", "cfa.context-capabilities/2"),
                ProfileCapabilityContractTest.withoutCapability(good, "CONTEXT"),
                good.replace("\"PREPARE_CONTEXT\",", ""),
                good.replace("cfa.context.current-source-fence", "vendor.unproven-source-fence"),
                good.replace("\"maxPreparations\":\"64\"", "\"maxPreparations\":\"63\""),
                good.replace("\"cfa.context-work/2\",", ""))) {
            assertNotEquals(good, bad);
            assertEquals(ProfileReadException.Reason.INVALID_PROFILE,
                    assertThrows(ProfileReadException.class, () -> ProfileReaderV1.readEffective(bytes(bad), CAP)).reason());
        }
        var local = ContextOperationContractTest.profile();
        String localWithCapabilities = text(wrapper(local)).replace("\"value\":{", "\"value\":{" + declaration);
        assertEquals(ProfileReadException.Reason.INVALID_PROFILE,
                assertThrows(ProfileReadException.class, () -> ProfileReaderV1.readEffective(bytes(localWithCapabilities), CAP)).reason());
    }

    @Test void receiptsKeepExactManagedProfileAndRejectInventedSummaryKind() throws Exception {
        var profile = managed();
        var receipt = ContextOperationContractTest.receipt(RETRIEVAL, profile);
        assertEquals(receipt, CommandReceiptReader.read(CommandReceiptCodec.encode(receipt).bytes()));
        assertThrows(IllegalArgumentException.class, () -> ContextOperationContractTest.receipt(SUMMARY, profile));
        var summary = ContextOperationContractTest.receipt(SUMMARY, ContextOperationContractTest.profile());
        String invalid = text(CommandReceiptCodec.encode(summary).bytes()).replace(
                text(ContextOperationContractTest.wrapper(ContextOperationContractTest.profile())), text(wrapper(profile)));
        assertNotEquals(text(CommandReceiptCodec.encode(summary).bytes()), invalid);
        assertThrows(ReceiptReadException.class, () -> CommandReceiptReader.read(bytes(invalid)));
    }

    @Test void observationChecksOriginalPolicyDeclarationAndDoesNotRepairAnUnknownPolicy() throws Exception {
        var receipt = ContextOperationContractTest.receipt(RETRIEVAL, managed());
        var request = new ContextPreparationRequest.Retrieval(ContextOperationContractTest.ORIGIN, 0, 7,
                "a-policy", Optional.of(ContextOperationContractTest.DEADLINE), "query", 2);
        var response = new ContextWorkResponse(
                ContextOperationContractTest.cut(), receipt, request, 4, ContextOperationContractTest.DEADLINE,
                ContextWorkResponse.Execution.QUEUED,
                Optional.empty(), Optional.empty(), List.of(), Optional.empty(), List.of(), Optional.empty());
        var encoded = ContextWorkCodec.encode(response).bytes();
        assertEquals(response, ContextWorkReader.read(encoded));
        String original = text(encoded);
        // Restrict mutation to the original request, leaving the embedded profile and digest intact.
        String marker = "\"query\":\"query\"";
        assertTrue(original.contains(marker));
        String changed = original.replace("\"policyId\":\"a-policy\",\"query\":\"query\"",
                "\"policyId\":\"missing-policy\",\"query\":\"query\"");
        assertNotEquals(original, changed);
        assertThrows(IllegalArgumentException.class, () -> ContextWorkReader.read(bytes(changed)));
    }

    @Test void localContextCapabilitiesAndManagedDeclarationsRetainExactFacts() throws Exception {
        var localOne = ContextOperationContractTest.base("local-owner-session");
        var localTwo = EffectiveProfile.withSessionUpdates(localOne, 3);
        var localThree = EffectiveProfile.withTurnPauseControls(localTwo, 4);
        var localFour = EffectiveProfile.withChildSessions(localThree, 2, 5);
        int version = 0;
        for (var original : List.of(localOne, localTwo, localThree, localFour)) {
            version++;
            for (boolean memory : List.of(false, true)) {
                var local = EffectiveProfile.withContextOperations(memory ? EffectiveProfile.withMemory(original) : original, BOUNDS);
                assertTrue(local.value().contextCapabilities().isEmpty());
                assertArrayEquals(resource("local-v" + version + (memory ? "-memory" : "") + "-context.json"), wrapper(local));
                assertEquals(local, ProfileReaderV1.readEffective(wrapper(local), CAP));
                var v = local.value();
                assertEquals(v, EffectiveProfile.Value.of(v.id(), v.capabilities(), v.execution(), v.guarantees(),
                        v.limits(), v.retention(), v.controlRecovery(), v.formats()));
            }
        }
        var managed = managed().value();
        assertThrows(IllegalArgumentException.class, () -> EffectiveProfile.Value.of(managed.id(), managed.capabilities(),
                managed.execution(), managed.guarantees(), managed.limits(), managed.retention(), managed.controlRecovery(), managed.formats()));
        assertEquals(managed, EffectiveProfile.Value.of(managed.id(), managed.capabilities(), managed.execution(),
                managed.guarantees(), managed.limits(), managed.retention(), managed.controlRecovery(), managed.formats(), managed.contextCapabilities()));
    }

    @Test void helperRequiresAnExplicitPgPublicationBase() throws Exception {
        var one = ContextOperationContractTest.base("pg-session");
        var three = EffectiveProfile.withTurnPauseControls(EffectiveProfile.withSessionUpdates(one, 3), 4);
        for (var bad : List.of(one, three, EffectiveProfile.withReviewedSkills(three),
                ContextOperationContractTest.profile(), managed())) {
            byte[] before = wrapper(bad);
            assertThrows(IllegalArgumentException.class,
                    () -> EffectiveProfile.withManagedRetrieval(bad, BOUNDS, List.of("policy")));
            assertArrayEquals(before, wrapper(bad));
        }
    }

    private static EffectiveProfile managed() throws Exception {
        return EffectiveProfile.withManagedRetrieval(five("pg-session", false), BOUNDS, List.of("z-policy", "a-policy"));
    }
    private static EffectiveProfile five(String id, boolean reviewed) throws Exception {
        var three = EffectiveProfile.withTurnPauseControls(EffectiveProfile.withSessionUpdates(ContextOperationContractTest.base(id), 3), 4);
        return EffectiveProfile.withTurnPublication(reviewed ? EffectiveProfile.withReviewedSkills(three) : three);
    }
    private static byte[] resource(String name) throws Exception {
        try (var in = ManagedRetrievalProfileContractTest.class.getResourceAsStream("/managed-retrieval-profile/" + name)) {
            assertNotNull(in, name); return in.readAllBytes();
        }
    }
    private static byte[] wrapper(EffectiveProfile profile) { return ContextOperationContractTest.wrapper(profile); }
    private static byte[] bytes(String value) { return value.getBytes(StandardCharsets.UTF_8); }
    private static String text(byte[] value) { return new String(value, StandardCharsets.UTF_8); }
}
