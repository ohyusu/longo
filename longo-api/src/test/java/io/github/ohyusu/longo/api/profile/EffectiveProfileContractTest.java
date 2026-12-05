package io.github.ohyusu.longo.api.profile;

import java.io.IOException;
import java.util.AbstractList;
import java.util.Collections;
import java.util.Iterator;
import io.github.ohyusu.longo.api.wire.ProfileCodec;
import java.io.InputStream;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Map;
import java.util.Properties;
import java.util.stream.Stream;
import java.util.function.UnaryOperator;
import static io.github.ohyusu.longo.api.profile.EffectiveProfile.Capability.*;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.MethodSource;
import static org.junit.jupiter.api.Assertions.*;

class EffectiveProfileContractTest {
    private static final Properties DEFINITIONS = properties("definitions.properties");
    private static final Properties GOLDEN = properties("golden.properties");
    private static final List<String> IDS = List.of("local-owner-session", "pg-session", "pg-trusted-write");

    @Test
    void completeThreeProfilesAndNondefaultConfigurationMatchIndependentValueBytes() {
        for (String id : IDS) {
            for (String mode : List.of("effective", "minimum", "maximum", "alternate-authority")) {
                String name = mode + "-" + id;
                var value = value(id, mode);
                var encoded = ProfileCodec.encode(value);
                assertArrayEquals(resource(name + ".value.json"), encoded.bytes(), name);
                assertEquals(GOLDEN.getProperty(name + ".digest"), encoded.digest(), name);
                assertEquals(Integer.parseInt(GOLDEN.getProperty(name + ".length")), encoded.byteLength(), name);
                var profile = EffectiveProfile.of(value, GOLDEN.getProperty(name + ".digest"));
                assertEquals(value, profile.value());
                assertEquals(encoded.digest(), profile.digest());
                assertEquals(id, value.id());
                assertEquals(List.of(), value.capabilities());
                assertEquals("cfa.effective-profile/1", value.schemaVersion());
                assertEquals(actions(id), value.execution().actions());
                assertEquals(guarantees(id), value.guarantees());
                assertEquals(formats(id), value.formats().materialReaders());
                assertEquals(formats(id), value.formats().materialWriters());
                var session = value.limits().session();
                assertEquals(2 * session.maxAcceptedTurns() + session.maxExtraCancelCommands()
                        + session.maxAcceptedTurns() * session.maxInteractionsPerTurn() + 2,
                        session.maxAcceptedCommands());
                assertEquals(1, session.maxActiveTurns());
                assertThrows(IllegalArgumentException.class, () -> EffectiveProfile.of(value, "sha256:" + "f"
                                    .repeat(64)));
            }
        }
    }

    @Test
    void offersKeepUnknownNamesOrderDuplicatesAndScalarBoundariesWithoutClaimingSupport() {
        List<GuaranteeRef> input =
                new ArrayList<>(List.of(GuaranteeRef.of("vendor.z", 2), maximumGuarantee(),
                        GuaranteeRef.of("vendor.z", 2)));
        ProfileOffer offer = ProfileOffer.of("  future profile  ", List.of(MEMORY), input);
        input.clear();
        assertEquals("  future profile  ", offer.id());
        assertEquals(List.of(MEMORY), offer.capabilities());
        assertEquals(List.of(GuaranteeRef.of("vendor.z", 2), maximumGuarantee(), GuaranteeRef.of("vendor.z", 2)),
                offer.guarantees());
        assertThrows(UnsupportedOperationException.class, () -> offer.guarantees().clear());
        assertEquals(Character.toString(0), ProfileOffer.of(Character.toString(0), List.of(), List.of()).id());
        String maximum = Character.toString(0x1F600).repeat(160);
        assertEquals(maximum,
                ProfileOffer.of(maximum, List.of(), Collections.nCopies(64, GuaranteeRef.of("vendor.future", 1))).id());
        assertThrows(IllegalArgumentException.class, () -> ProfileOffer.of(maximum + "x", List.of(), List.of()));
        assertThrows(IllegalArgumentException.class, () -> ProfileOffer.of("", List.of(), List.of()));
        assertEquals(List.of(MEMORY, SESSION_FORKS),
                ProfileOffer.of("future", List.of(MEMORY, SESSION_FORKS), List.of()).capabilities());
        assertThrows(UnsupportedOperationException.class, () -> offer.capabilities().clear());
        assertThrows(IllegalArgumentException.class,
                () -> ProfileOffer.of("future", List.of(MEMORY, MEMORY), List.of()));
        assertThrows(IllegalArgumentException.class,
                () -> ProfileOffer.of("future", List.of(SESSION_FORKS, MEMORY), List.of()));
        assertThrows(IllegalArgumentException.class, () -> ProfileOffer.of("future", List.of(),
                Collections.nCopies(65, GuaranteeRef.of("vendor.future", 1))));
        assertThrows(IllegalArgumentException.class, () -> GuaranteeRef.of("vendor.future", 0));
        assertThrows(IllegalArgumentException.class, () -> GuaranteeRef.of("vendor/future", 1));
    }

    @Test
    void effectiveProfilesDoNotRepairArraysOrMixExecutionBranches() {
        var base = value("local-owner-session", "effective");
        List<EffectiveProfile.Action> reversed = new ArrayList<>(actions(base.id()));
        Collections.reverse(reversed);
        assertThrows(IllegalArgumentException.class, () -> rebuild(base,
                EffectiveProfile.LocalExecution.of("design-owner-incarnation", reversed), base.guarantees(),
                base.limits(), base.retention(), base.controlRecovery(), base.formats()));
        assertThrows(IllegalArgumentException.class, () -> rebuild(base,
                EffectiveProfile.PgExecution.of("domain", actions(base.id()), "sha256:" + "0".repeat(64)),
                base.guarantees(), base.limits(), base.retention(), base.controlRecovery(), base.formats()));
        List<GuaranteeRef> reversedGuarantees = new ArrayList<>(base.guarantees());
        Collections.reverse(reversedGuarantees);
        assertThrows(IllegalArgumentException.class, () -> rebuild(base, base.execution(), reversedGuarantees,
                base.limits(), base.retention(), base.controlRecovery(), base.formats()));
        assertThrows(IllegalArgumentException.class, () -> rebuild(base, base.execution(), base.guarantees(),
                base.limits(), EffectiveProfile.PgRetention.of(604800, 86400), base.controlRecovery(), base.formats()));
        assertThrows(IllegalArgumentException.class, () -> rebuild(base, base.execution(), base.guarantees(),
                base.limits(), base.retention(),
                EffectiveProfile.PgControlRecovery.of(8, 30, List.of(1L, 2L, 4L, 8L, 16L, 30L, 30L)), base.formats()));
    }

    @Test
    void formulaAndBoundsAreCheckedAgainstSuppliedValues() {
        for (String id : IDS) {
            var base = value(id, "effective");
            long interactions = id.equals("pg-trusted-write") ? 8 : 0;
            for (long wrong : List.of(2 * 128 + 128 + 128 * interactions + 1, 2 * 128 + 128 + 128 * interactions + 3)) {
                assertThrows(IllegalArgumentException.class, () -> withSession(base,
                        EffectiveProfile.SessionLimits.of(128, 32, 1, 262144, 16777216, wrong, 128, interactions)));
            }
            assertThrows(IllegalArgumentException.class, () -> withSession(base,
                    EffectiveProfile.SessionLimits.of(Long.MAX_VALUE, 1, 1, 1, 1, Long.MAX_VALUE, 0, interactions)));
            assertThrows(IllegalArgumentException.class, () -> withSession(base,
                    EffectiveProfile.SessionLimits.of(128, 129, 1, 262144, 16777216, 386 + 128 * interactions, 128,
                            interactions)));
            assertThrows(IllegalArgumentException.class, () -> withSession(base,
                    EffectiveProfile.SessionLimits.of(128, 32, 1, 262144, 262143, 386 + 128 * interactions, 128,
                            interactions)));
        }
    }

    @Test
    void profilesAndTheirCollectionsAreImmutableAndDefaultRenderingIsRedacted() {
        List<EffectiveProfile.Action> mutableActions = new ArrayList<>(actions(IDS.get(0)));
        var execution = EffectiveProfile.LocalExecution.of("secret-owner-incarnation", mutableActions);
        mutableActions.clear();
        assertEquals(actions(IDS.get(0)), execution.actions());
        assertThrows(UnsupportedOperationException.class, () -> execution.actions().clear());
        var value = value(IDS.get(1), "alternate-authority");
        for (List<?> values :
                List.of(value.capabilities(), value.guarantees(), value.formats().materialReaders(), value.formats().materialWriters(),
                        value.execution().actions())) {
            assertThrows(UnsupportedOperationException.class, values::clear);
        }
        for (Object object :
                List.of(value, value.execution(), value.formats(), execution,
                        EffectiveProfile.of(value, GOLDEN.getProperty("alternate-authority-pg-session.digest")))) {
            assertFalse(object.toString().contains("secret-owner-incarnation"));
            assertFalse(object.toString().contains("different-exact-authority"));
            assertFalse(object.toString().contains("sha256:" + "0".repeat(64)));
        }
        var material = ProfileCodec.encode(value);
        byte[] bytes = material.bytes();
        Arrays.fill(bytes, (byte) 0);
        assertArrayEquals(resource("alternate-authority-pg-session.value.json"), material.bytes());
    }

    @Test
    void actualIterationCannotExceedPublicCollectionCapsWhenReportedSizeIsStale() {
        List<GuaranteeRef> tooMany =
                staleSizeList(Collections.nCopies(65, GuaranteeRef.of("vendor.future", 1)));
        assertThrows(IllegalArgumentException.class, () -> ProfileOffer.of("future", List.of(), tooMany));
        List<String> tooManyFormats = staleSizeList(Collections.nCopies(65, "cfa.future/1"));
        assertThrows(IllegalArgumentException.class, () -> EffectiveProfile.Formats.of("1", List.of("1"),
                "cfa.command-intent/1", List.of("cfa.command-intent/1"), "cfa.effective-profile/1",
                List.of("cfa.effective-profile/1"), tooManyFormats, tooManyFormats));
    }

    @ParameterizedTest(name = "{0}")
    @MethodSource("workspaceForkCases")
    void forkAndWorkspaceCompositionPreservesCanonicalIdentity(
            String scenario, EffectiveProfile base, EffectiveProfile.ForkLimits forkLimits, long approvals) {
        var originalMaterial = ProfileCodec.encode(base.value());
        var forkFirst = EffectiveProfile.withWorkspaceOperations(
                EffectiveProfile.withSessionForks(base, forkLimits), approvals);
        var workspaceOnly = EffectiveProfile.withWorkspaceOperations(base, approvals);
        var workspaceFirst = EffectiveProfile.withSessionForks(workspaceOnly, forkLimits);

        assertEquals(forkFirst, workspaceFirst, scenario);
        assertEquals(forkFirst.digest(), workspaceFirst.digest(), scenario);
        assertArrayEquals(ProfileCodec.encode(forkFirst.value()).bytes(),
                ProfileCodec.encode(workspaceFirst.value()).bytes(), scenario);
        var actual = workspaceFirst.value();
        assertTrue(actual.supports(WORKSPACE_OPERATIONS));
        assertTrue(actual.supports(SESSION_FORKS));
        assertEquals(base.value().id(), actual.id());
        var originalExecution = (EffectiveProfile.PgExecution) base.value().execution();
        var actualExecution = (EffectiveProfile.PgExecution) actual.execution();
        assertEquals(originalExecution.transactionDomainRef(), actualExecution.transactionDomainRef());
        assertEquals(originalExecution.qualificationRef(), actualExecution.qualificationRef());
        assertEquals(1, Collections.frequency(actualExecution.actions(), EffectiveProfile.Action.FORK_SESSION));
        assertEquals(1, Collections.frequency(actualExecution.actions(), EffectiveProfile.Action.RESPOND));
        assertEquals(workspaceOnly.value().limits().session(), actual.limits().session());
        assertEquals(base.value().limits().session().maxAcceptedCommands()
                        + base.value().limits().session().maxAcceptedTurns() * approvals,
                actual.limits().session().maxAcceptedCommands());
        assertEquals(forkLimits, actual.limits().forks().orElseThrow());
        assertEquals(base.value().limits().memory(), actual.limits().memory());
        assertEquals(base.value().limits().context(), actual.limits().context());
        assertEquals(base.value().limits().observation(), actual.limits().observation());
        assertEquals(base.value().limits().materials(), actual.limits().materials());
        assertEquals(base.value().contextCapabilities(), actual.contextCapabilities());
        assertEquals(base.value().retention(), actual.retention());
        assertEquals(base.value().controlRecovery(), actual.controlRecovery());
        assertArrayEquals(originalMaterial.bytes(), ProfileCodec.encode(base.value()).bytes());
        assertEquals(originalMaterial.digest(), base.digest());
    }

    @Test
    void forkAndWorkspaceCompositionRetainsExistingAdmissionChecks() {
        var baseValue = value("pg-session", "alternate-authority");
        var base = EffectiveProfile.of(baseValue, ProfileCodec.encode(baseValue).digest());
        var limits = new EffectiveProfile.ForkLimits(3, 17, 13, 8192);
        var forkOnly = EffectiveProfile.withSessionForks(base, limits);
        var workspaceOnly = EffectiveProfile.withWorkspaceOperations(base, 3);
        var combined = EffectiveProfile.withWorkspaceOperations(forkOnly, 3);

        assertThrows(IllegalArgumentException.class,
                () -> EffectiveProfile.withSessionForks(combined, EffectiveProfile.ForkLimits.standard()));
        assertThrows(IllegalArgumentException.class,
                () -> EffectiveProfile.withWorkspaceOperations(combined, 3));
        assertThrows(IllegalArgumentException.class,
                () -> EffectiveProfile.withWorkspaceOperations(workspaceOnly, 3));
        for (long invalid : List.of(0L, 9L)) {
            assertThrows(IllegalArgumentException.class,
                    () -> EffectiveProfile.withWorkspaceOperations(base, invalid));
            assertThrows(IllegalArgumentException.class,
                    () -> EffectiveProfile.withWorkspaceOperations(forkOnly, invalid));
        }
        for (String id : List.of("local-owner-session", "pg-trusted-write")) {
            var original = value(id, "effective");
            var unsupported = EffectiveProfile.of(original, ProfileCodec.encode(original).digest());
            assertThrows(IllegalArgumentException.class,
                    () -> EffectiveProfile.withWorkspaceOperations(unsupported, 3));
            var withFork = EffectiveProfile.withSessionForks(unsupported, limits);
            assertThrows(IllegalArgumentException.class,
                    () -> EffectiveProfile.withWorkspaceOperations(withFork, 3));
        }
    }

    @Test
    void orthogonalCapabilitiesComposeInEveryOrderWithoutChangingTheOriginalFacts() {
        var original = value("pg-session", "alternate-authority");
        var plain = EffectiveProfile.of(original, ProfileCodec.encode(original).digest());
        var controls = EffectiveProfile.withTurnPauseControls(EffectiveProfile.withSessionUpdates(plain, 7), 3);
        var required = EffectiveProfile.withManagedChildSessions(
                EffectiveProfile.withManagedSummaries(
                        EffectiveProfile.withManagedRetrieval(EffectiveProfile.withTurnPublication(controls),
                                EffectiveProfile.ContextLimits.standard(), List.of("retrieval")),
                        List.of("summary")), 2, 5);
        List<UnaryOperator<EffectiveProfile>> additions = List.of(
                EffectiveProfile::withReviewedSkills,
                EffectiveProfile::withManagedMemory,
                p -> EffectiveProfile.withSessionForks(p, new EffectiveProfile.ForkLimits(3, 17, 13, 8192)),
                p -> EffectiveProfile.withWorkspaceOperations(p, 3));
        for (var base : List.of(plain, required)) {
            var originalBytes = ProfileCodec.encode(base.value()).bytes();
            EffectiveProfile expected = base;
            for (var addition : additions) expected = addition.apply(expected);
            for (var order : permutations(additions)) {
                var actual = base;
                for (var addition : order) actual = addition.apply(actual);
                assertEquals(expected, actual);
                assertArrayEquals(ProfileCodec.encode(expected.value()).bytes(), ProfileCodec.encode(actual.value()).bytes());
                assertEquals(base.value().limits().session().maxAcceptedCommands() + 384
                                + 3 * base.value().limits().session().maxAcceptedTurns(),
                        actual.value().limits().session().maxAcceptedCommands());
                assertEquals(((EffectiveProfile.PgExecution) base.value().execution()).qualificationRef(),
                        ((EffectiveProfile.PgExecution) actual.value().execution()).qualificationRef());
                assertArrayEquals(originalBytes, ProfileCodec.encode(base.value()).bytes());
            }
        }
    }

    @Test
    void localCapabilitiesCanBeAddedBeforeOrAfterIndependentControls() {
        var original = value("local-owner-session", "effective");
        var base = EffectiveProfile.of(original, ProfileCodec.encode(original).digest());
        List<UnaryOperator<EffectiveProfile>> additions = List.of(EffectiveProfile::withMemory,
                p -> EffectiveProfile.withContextOperations(p, EffectiveProfile.ContextLimits.standard()),
                p -> EffectiveProfile.withSessionForks(p, EffectiveProfile.ForkLimits.standard()));
        var controls = EffectiveProfile.withChildSessions(
                EffectiveProfile.withTurnPauseControls(EffectiveProfile.withSessionUpdates(base, 7), 3), 2, 5);
        for (var order : permutations(additions)) {
            var after = controls;
            var before = base;
            for (var addition : order) {
                after = addition.apply(after);
                before = addition.apply(before);
            }
            before = EffectiveProfile.withChildSessions(
                    EffectiveProfile.withTurnPauseControls(EffectiveProfile.withSessionUpdates(before, 7), 3), 2, 5);
            assertEquals(before, after);
            assertEquals(List.of(CHILD_SESSIONS, CONTEXT, MEMORY, SESSION_FORKS, SESSION_UPDATES, TURN_PAUSE),
                    after.value().capabilities());
        }
    }

    @Test
    void independentControlAndChildCapabilitiesComposeInEveryOrderWithoutChangingOriginalFacts() {
        for (String id : List.of("local-owner-session", "pg-session", "pg-trusted-write")) {
            var raw = value(id, "effective");
            var base = EffectiveProfile.of(raw, ProfileCodec.encode(raw).digest());
            byte[] original = ProfileCodec.encode(raw).bytes();
            List<UnaryOperator<EffectiveProfile>> additions = List.of(
                    p -> EffectiveProfile.withSessionUpdates(p, 7),
                    p -> EffectiveProfile.withTurnPauseControls(p, 3),
                    p -> id.equals("local-owner-session") ? EffectiveProfile.withChildSessions(p, 2, 5)
                            : EffectiveProfile.withManagedChildSessions(p, 2, 5));
            EffectiveProfile expected = null;
            for (var order : permutations(additions)) {
                var composed = base;
                for (var step : order) composed = step.apply(composed);
                if (expected == null) expected = composed;
                assertEquals(expected, composed);
                assertArrayEquals(ProfileCodec.encode(expected.value()).bytes(), ProfileCodec.encode(composed.value()).bytes());
                assertEquals(List.of(CHILD_SESSIONS, SESSION_UPDATES, TURN_PAUSE), composed.value().capabilities());
                assertEquals(raw.limits().session().maxAcceptedCommands() + 7 + 6 + 10,
                        composed.value().limits().session().maxAcceptedCommands());
                assertArrayEquals(original, ProfileCodec.encode(base.value()).bytes());
            }
        }
    }

    @Test
    void onlyCausalCapabilityDependenciesConstrainIndependentDeclarations() {
        var raw = value("pg-session", "effective");
        var pg = EffectiveProfile.of(raw, ProfileCodec.encode(raw).digest());
        var publication = EffectiveProfile.withTurnPublication(pg);
        var reviewed = EffectiveProfile.withReviewedSkills(pg);
        assertEquals(List.of(TURN_PUBLICATION), publication.value().capabilities());
        assertEquals(List.of(REVIEWED_SKILLS), reviewed.value().capabilities());
        assertEquals(raw.limits(), publication.value().limits());
        assertEquals(raw.limits(), reviewed.value().limits());
        var pauseOnly = EffectiveProfile.withTurnPauseControls(pg, 3);
        assertEquals(List.of(TURN_PAUSE), pauseOnly.value().capabilities());
        assertEquals(0, pauseOnly.value().limits().session().maxSessionUpdates());
        assertEquals(raw.limits().session().maxAcceptedCommands() + 6,
                pauseOnly.value().limits().session().maxAcceptedCommands());
        var childOnly = EffectiveProfile.withManagedChildSessions(pg, 2, 5);
        assertEquals(List.of(CHILD_SESSIONS), childOnly.value().capabilities());
        assertEquals(0, childOnly.value().limits().session().maxSessionUpdates());
        assertEquals(0, childOnly.value().limits().session().maxSessionPauseCauses());
        assertEquals(raw.limits().session().maxAcceptedCommands() + 10,
                childOnly.value().limits().session().maxAcceptedCommands());
        assertEquals(2, childOnly.value().limits().session().maxChildSessions());
        assertEquals(5, childOnly.value().limits().session().maxChildGoals());
        var controls = EffectiveProfile.withTurnPauseControls(EffectiveProfile.withSessionUpdates(pg, 7), 3);
        assertThrows(IllegalArgumentException.class, () -> EffectiveProfile.withManagedRetrieval(
                controls, EffectiveProfile.ContextLimits.standard(), List.of("retrieval")));
        assertThrows(IllegalArgumentException.class, () -> EffectiveProfile.withManagedSummaries(publication, List.of("summary")));
        var localRaw = value("local-owner-session", "effective");
        var local = EffectiveProfile.of(localRaw, ProfileCodec.encode(localRaw).digest());
        var localChildOnly = EffectiveProfile.withChildSessions(local, 2, 5);
        assertEquals(List.of(CHILD_SESSIONS), localChildOnly.value().capabilities());
        assertEquals(0, localChildOnly.value().limits().session().maxSessionUpdates());
        assertEquals(0, localChildOnly.value().limits().session().maxSessionPauseCauses());
        assertEquals(localRaw.limits().session().maxAcceptedCommands() + 10,
                localChildOnly.value().limits().session().maxAcceptedCommands());
        assertEquals(2, localChildOnly.value().limits().session().maxChildSessions());
        assertEquals(5, localChildOnly.value().limits().session().maxChildGoals());
        assertThrows(IllegalArgumentException.class, () -> EffectiveProfile.withReviewedSkills(local));
        assertThrows(IllegalArgumentException.class, () -> EffectiveProfile.withTurnPublication(local));
    }

    @Test
    void summaryOnlyPoliciesRetainExactBoundsWithoutGrantingRetrievalOrSessionUpdates() {
        var raw = value("pg-session", "effective");
        var base = EffectiveProfile.withTurnPublication(EffectiveProfile.of(raw, ProfileCodec.encode(raw).digest()));
        var bounds = new EffectiveProfile.ContextLimits(3, 2, 4096, 1024, 50, 100, 500, 5, 6, 2);
        var summary = EffectiveProfile.withManagedSummaries(base, bounds, List.of("z", "a")).value();
        assertEquals(List.of(CONTEXT, TURN_PUBLICATION), summary.capabilities());
        assertEquals(bounds, summary.limits().context().orElseThrow());
        assertEquals(0, summary.limits().session().maxSessionUpdates());
        assertEquals(0, summary.limits().session().maxSessionPauseCauses());
        assertEquals(base.value().limits().session().maxAcceptedCommands() + 6,
                summary.limits().session().maxAcceptedCommands());
        assertEquals(List.of(
                new EffectiveProfile.ContextPolicy(io.github.ohyusu.longo.api.session.ContextPreparationRequest.Kind.SUMMARY, "a"),
                new EffectiveProfile.ContextPolicy(io.github.ohyusu.longo.api.session.ContextPreparationRequest.Kind.SUMMARY, "z")),
                summary.contextCapabilities().orElseThrow().policies());
        var retrieval = EffectiveProfile.withManagedRetrieval(base, bounds, List.of("r")).value();
        assertEquals(Stream.concat(retrieval.formats().materialWriters().stream(),
                        Stream.of("cfa.context-summary-request/1")).sorted().toList(),
                summary.formats().materialWriters());
        assertEquals(summary.formats().materialWriters(), summary.formats().materialReaders());
        assertEquals(Stream.concat(retrieval.guarantees().stream(),
                        Stream.of(GuaranteeRef.of("cfa.context.shared-model-budget", 1)))
                        .sorted(java.util.Comparator.comparing(GuaranteeRef::id).thenComparingLong(GuaranteeRef::version)).toList(),
                summary.guarantees());
        assertEquals(retrieval.execution(), summary.execution());
        assertEquals(retrieval.limits(), summary.limits());
        assertEquals(List.of(TURN_PUBLICATION), base.value().capabilities());
        assertTrue(base.value().limits().context().isEmpty());
    }

    @Test
    void managedContextKindsComposeInEitherOrderWithOneSharedReserve() {
        for (String id : List.of("pg-session", "pg-trusted-write")) {
            var raw = value(id, "effective");
            var base = EffectiveProfile.withTurnPublication(EffectiveProfile.withSessionForks(
                    EffectiveProfile.withManagedMemory(EffectiveProfile.of(raw, ProfileCodec.encode(raw).digest())),
                    EffectiveProfile.ForkLimits.standard()));
            byte[] original = ProfileCodec.encode(base.value()).bytes();
            var bounds = EffectiveProfile.ContextLimits.standard();
            var retrievalFirst = EffectiveProfile.withManagedSummaries(
                    EffectiveProfile.withManagedRetrieval(base, bounds, List.of("r-z", "r-a")),
                    bounds, List.of("s-z", "s-a"));
            var summaryFirst = EffectiveProfile.withManagedRetrieval(
                    EffectiveProfile.withManagedSummaries(base, bounds, List.of("s-a", "s-z")),
                    bounds, List.of("r-a", "r-z"));
            assertEquals(retrievalFirst, summaryFirst);
            assertArrayEquals(ProfileCodec.encode(retrievalFirst.value()).bytes(), ProfileCodec.encode(summaryFirst.value()).bytes());
            assertEquals(retrievalFirst, EffectiveProfile.withManagedSummaries(
                    EffectiveProfile.withManagedRetrieval(base, bounds, List.of("r-a", "r-z")), List.of("s-a", "s-z")));
            assertEquals(List.of(CONTEXT, MEMORY, SESSION_FORKS, TURN_PUBLICATION), summaryFirst.value().capabilities());
            assertEquals(4, summaryFirst.value().contextCapabilities().orElseThrow().policies().size());
            assertEquals(base.value().limits().session().maxAcceptedCommands() + 2 * bounds.maxPreparations(),
                    summaryFirst.value().limits().session().maxAcceptedCommands());
            assertEquals(base.value().limits().memory(), summaryFirst.value().limits().memory());
            assertEquals(base.value().limits().forks(), summaryFirst.value().limits().forks());
            assertArrayEquals(original, ProfileCodec.encode(base.value()).bytes());
        }
    }

    @Test
    void managedContextKindsRejectRepeatedKindsConflictingBoundsAndMissingPublication() {
        var raw = value("pg-session", "effective");
        var pg = EffectiveProfile.of(raw, ProfileCodec.encode(raw).digest());
        var base = EffectiveProfile.withTurnPublication(pg);
        var bounds = EffectiveProfile.ContextLimits.standard();
        var different = new EffectiveProfile.ContextLimits(3, 2, 4096, 1024, 50, 100, 500, 5, 6, 2);
        var summary = EffectiveProfile.withManagedSummaries(base, bounds, List.of("summary"));
        var retrieval = EffectiveProfile.withManagedRetrieval(base, bounds, List.of("retrieval"));
        assertThrows(IllegalArgumentException.class, () -> EffectiveProfile.withManagedSummaries(pg, bounds, List.of("summary")));
        assertThrows(IllegalArgumentException.class, () -> EffectiveProfile.withManagedRetrieval(pg, bounds, List.of("retrieval")));
        assertThrows(IllegalArgumentException.class, () -> EffectiveProfile.withManagedSummaries(base, List.of("summary")));
        assertThrows(IllegalArgumentException.class, () -> EffectiveProfile.withManagedSummaries(summary, bounds, List.of("other")));
        assertThrows(IllegalArgumentException.class, () -> EffectiveProfile.withManagedSummaries(summary, List.of("other")));
        assertThrows(IllegalArgumentException.class, () -> EffectiveProfile.withManagedRetrieval(retrieval, bounds, List.of("other")));
        assertThrows(IllegalArgumentException.class, () -> EffectiveProfile.withManagedSummaries(retrieval, different, List.of("summary")));
        assertThrows(IllegalArgumentException.class, () -> EffectiveProfile.withManagedRetrieval(summary, different, List.of("retrieval")));
        assertThrows(IllegalArgumentException.class, () -> EffectiveProfile.withManagedSummaries(base, bounds, List.of()));
        assertThrows(IllegalArgumentException.class, () -> EffectiveProfile.withManagedSummaries(base, bounds, List.of("duplicate", "duplicate")));
        var eight = java.util.stream.IntStream.range(0, 8).mapToObj(i -> "policy-" + i).toList();
        var full = EffectiveProfile.withManagedSummaries(
                EffectiveProfile.withManagedRetrieval(base, bounds, eight), bounds, eight);
        assertEquals(16, full.value().contextCapabilities().orElseThrow().policies().size());
        var nine = java.util.stream.IntStream.range(0, 9).mapToObj(i -> "policy-" + i).toList();
        assertThrows(IllegalArgumentException.class, () -> EffectiveProfile.withManagedSummaries(
                EffectiveProfile.withManagedRetrieval(base, bounds, eight), bounds, nine));
    }

    @Test
    void capabilityDeclarationCannotDisagreeWithItsFrozenViewsOrBounds() {
        var raw = value("pg-session", "effective");
        var base = EffectiveProfile.of(raw, ProfileCodec.encode(raw).digest());
        var memory = EffectiveProfile.withManagedMemory(base).value();
        assertThrows(IllegalArgumentException.class, () -> withCapabilities(memory, List.of()));
        assertThrows(IllegalArgumentException.class, () -> withCapabilities(raw, List.of(MEMORY)));
        assertThrows(IllegalArgumentException.class, () -> withCapabilities(raw, List.of(TURN_PAUSE)));
        assertThrows(IllegalArgumentException.class, () -> withCapabilities(raw, List.of(CHILD_SESSIONS)));
        assertThrows(IllegalArgumentException.class, () -> withCapabilities(memory, List.of(MEMORY, MEMORY)));
        var fork = EffectiveProfile.withSessionForks(EffectiveProfile.withManagedMemory(base),
                EffectiveProfile.ForkLimits.standard()).value();
        assertThrows(IllegalArgumentException.class, () -> withCapabilities(fork, List.of(SESSION_FORKS, MEMORY)));
        var offered = new ArrayList<>(List.of(MEMORY));
        var copied = withCapabilities(memory, offered);
        offered.clear();
        assertEquals(List.of(MEMORY), copied.capabilities());
        assertThrows(UnsupportedOperationException.class, () -> copied.capabilities().clear());
        assertThrows(IllegalArgumentException.class,
                () -> EffectiveProfile.withManagedMemory(EffectiveProfile.withManagedMemory(base)));
    }

    @Test
    void restrictingSessionLimitsRetainsTheCompleteDeclarationAndRecomputesAllReserves() {
        var raw = value("pg-session", "effective");
        var base = EffectiveProfile.of(raw, ProfileCodec.encode(raw).digest());
        var profile = EffectiveProfile.withWorkspaceOperations(EffectiveProfile.withSessionForks(
                EffectiveProfile.withManagedMemory(EffectiveProfile.withManagedRetrieval(
                        EffectiveProfile.withTurnPublication(EffectiveProfile.withTurnPauseControls(
                                EffectiveProfile.withSessionUpdates(base, 7), 3)),
                        EffectiveProfile.ContextLimits.standard(), List.of("retrieval"))),
                EffectiveProfile.ForkLimits.standard()), 3);
        var reduced = EffectiveProfile.restrictSessionLimits(profile, 9, 2, 1024).value();
        var original = profile.value();
        assertEquals(original.capabilities(), reduced.capabilities());
        assertEquals(original.execution(), reduced.execution());
        assertEquals(original.guarantees(), reduced.guarantees());
        assertEquals(original.formats(), reduced.formats());
        assertEquals(original.contextCapabilities(), reduced.contextCapabilities());
        assertEquals(original.limits().memory(), reduced.limits().memory());
        assertEquals(original.limits().context(), reduced.limits().context());
        assertEquals(original.limits().forks(), reduced.limits().forks());
        assertEquals(9, reduced.limits().session().maxAcceptedTurns());
        assertEquals(2, reduced.limits().session().maxQueuedTurns());
        assertEquals(2 * 9 + 8 * 9 + 3 * 9 + 2 + 7 + 2 * 3 + 384 + 2 * 64,
                reduced.limits().session().maxAcceptedCommands());
        assertThrows(IllegalArgumentException.class, () -> EffectiveProfile.restrictSessionLimits(profile, 129, 1, 1));
        assertEquals(128, original.limits().session().maxAcceptedTurns());
    }

    private static EffectiveProfile.Value withCapabilities(EffectiveProfile.Value base,
            List<EffectiveProfile.Capability> capabilities) {
        return EffectiveProfile.Value.of(base.id(), capabilities, base.execution(), base.guarantees(), base.limits(),
                base.retention(), base.controlRecovery(), base.formats(), base.contextCapabilities());
    }

    private static List<List<UnaryOperator<EffectiveProfile>>> permutations(List<UnaryOperator<EffectiveProfile>> values) {
        if (values.isEmpty()) return List.of(List.of());
        var result = new ArrayList<List<UnaryOperator<EffectiveProfile>>>();
        for (int index = 0; index < values.size(); index++) {
            var remaining = new ArrayList<>(values);
            var first = remaining.remove(index);
            for (var tail : permutations(remaining)) {
                var order = new ArrayList<UnaryOperator<EffectiveProfile>>();
                order.add(first);
                order.addAll(tail);
                result.add(List.copyOf(order));
            }
        }
        return List.copyOf(result);
    }

    private static Stream<Arguments> workspaceForkCases() {
        var original = value("pg-session", "alternate-authority");
        var plain = EffectiveProfile.of(original, ProfileCodec.encode(original).digest());
        var updates = EffectiveProfile.withSessionUpdates(plain, 7);
        var pauses = EffectiveProfile.withTurnPauseControls(updates, 3);
        var reviewed = EffectiveProfile.withReviewedSkills(pauses);
        var publication = EffectiveProfile.withTurnPublication(pauses);
        var reviewedPublication = EffectiveProfile.withTurnPublication(reviewed);
        var contextLimits = new EffectiveProfile.ContextLimits(7, 2, 8192, 4096, 9, 128, 256, 5, 3, 2);
        var retrieval = EffectiveProfile.withManagedRetrieval(
                publication, contextLimits, List.of("retrieval-policy"));
        var summaries = EffectiveProfile.withManagedSummaries(retrieval, List.of("summary-policy"));
        var reviewedContext = EffectiveProfile.withManagedSummaries(
                EffectiveProfile.withManagedRetrieval(
                        reviewedPublication, contextLimits, List.of("reviewed-retrieval")),
                List.of("reviewed-summary"));
        var bases = List.of(
                Map.entry("plain", plain),
                Map.entry("updates", updates),
                Map.entry("pause", pauses),
                Map.entry("reviewed-skills", reviewed),
                Map.entry("publication", publication),
                Map.entry("reviewed-publication", reviewedPublication),
                Map.entry("retrieval", retrieval),
                Map.entry("summary", summaries),
                Map.entry("memory-only", EffectiveProfile.withManagedMemory(plain)),
                Map.entry("memory-publication", EffectiveProfile.withManagedMemory(publication)),
                Map.entry("memory-context", EffectiveProfile.withManagedMemory(summaries)),
                Map.entry("child-publication", EffectiveProfile.withManagedChildSessions(publication, 2, 5)),
                Map.entry("child-memory-context-skills", EffectiveProfile.withManagedChildSessions(
                        EffectiveProfile.withManagedMemory(reviewedContext), 3, 11)));
        return bases.stream().flatMap(entry -> Stream.of(
                Arguments.of(entry.getKey() + "-minimum", entry.getValue(),
                        new EffectiveProfile.ForkLimits(1, 1, 1, 1), 1L),
                Arguments.of(entry.getKey() + "-bounded", entry.getValue(),
                        new EffectiveProfile.ForkLimits(3, 17, 13, 8192), 3L),
                Arguments.of(entry.getKey() + "-maximum", entry.getValue(),
                        EffectiveProfile.ForkLimits.standard(), 8L)));
    }

    private static <T> List<T> staleSizeList(List<T> actual) {
        return new AbstractList<>() {
            @Override
            public int size() {
                return 64;
            }

            @Override
            public T get(int index) {
                return actual.get(index);
            }

            @Override
            public Iterator<T> iterator() {
                return actual.iterator();
            }

            @Override
            public Object[] toArray() {
                return actual.toArray();
            }
        };
    }

    private static GuaranteeRef maximumGuarantee() {
        return GuaranteeRef.of("vendor.a", Long.MAX_VALUE);
    }

    private static EffectiveProfile.Value value(String id, String mode) {
        boolean local = id.equals("local-owner-session"), strong = id.equals("pg-trusted-write");
        long t = mode.equals("minimum") ? 1 : mode.equals("maximum") ? (local ? 1024 : 65536) : 128;
        long q = mode.equals("minimum") ? 1 : mode.equals("maximum") ? 1024 : 32;
        long b = mode.equals("minimum") ? 1 : 262144;
        long r = mode.equals("minimum") ? 1 : mode.equals("maximum") ? 268435456 : 16777216;
        long e = mode.equals("minimum") ? 0 : mode.equals("maximum") ? 8 * t : 128;
        long i = strong ? 8 : 0;
        var session = EffectiveProfile.SessionLimits.of(t, q, 1, b, r, 2 * t + e + t * i + 2, e, i);
        var observation = EffectiveProfile.ObservationLimits.of(mode.equals("minimum") ? 1 : 100, 4194304,
                mode.equals("minimum") ? 30 : 300, mode.equals("minimum") ? 30 : 900, mode.equals("minimum") ? 1 : 32);
        EffectiveProfile.Execution execution = local
                ? EffectiveProfile.LocalExecution.of(mode.equals("alternate-authority")
                        ? "different-exact-authority"
                        : "design-owner-incarnation", actions(id))
                : EffectiveProfile.PgExecution.of(mode.equals("alternate-authority")
                        ? "different-exact-authority"
                        : "design-pg-domain", actions(id),
                        "sha256:" + (mode.equals("alternate-authority") ? "0" : strong ? "2" : "1").repeat(64));
        return EffectiveProfile.Value.of(id, List.of(), execution, guarantees(id),
                EffectiveProfile.Limits.of(session, observation, EffectiveProfile.MaterialLimits.of(16777216)),
                local ? EffectiveProfile.LocalRetention.of() : EffectiveProfile.PgRetention.of(604800, 86400),
                local
                ? EffectiveProfile.LocalControlRecovery.of()
                : EffectiveProfile.PgControlRecovery.of(8, 30, List.of(1L, 2L, 4L, 8L, 16L, 30L, 30L)),
                EffectiveProfile.Formats.of("1", List.of("1"), "cfa.command-intent/1", List.of("cfa.command-intent/1"),
                        "cfa.effective-profile/1", List.of("cfa.effective-profile/1"), formats(id), formats(id)));
    }

    private static EffectiveProfile.Value rebuild(EffectiveProfile.Value base, EffectiveProfile.Execution execution,
            List<GuaranteeRef> guarantees, EffectiveProfile.Limits limits, EffectiveProfile.Retention retention,
            EffectiveProfile.ControlRecovery recovery, EffectiveProfile.Formats formats) {
        return EffectiveProfile.Value.of(base.id(), base.capabilities(), execution, guarantees, limits, retention,
                recovery, formats);
    }

    private static EffectiveProfile.Value withSession(EffectiveProfile.Value base,
            EffectiveProfile.SessionLimits session) {
        return rebuild(base, base.execution(), base.guarantees(),
                EffectiveProfile.Limits.of(session, base.limits().observation(), base.limits().materials()),
                base.retention(), base.controlRecovery(), base.formats());
    }

    private static List<EffectiveProfile.Action> actions(String id) {
        return Arrays
            .stream(DEFINITIONS.getProperty(id + ".actions").split(","))
            .map(EffectiveProfile.Action::valueOf)
            .toList();
    }

    private static List<GuaranteeRef> guarantees(String id) {
        return Arrays
            .stream(DEFINITIONS.getProperty(id + ".guarantees").split(","))
            .map(value -> {
                String[] fields = value.split(":");
                return GuaranteeRef.of(fields[0], Long.parseLong(fields[1]));
            })
            .toList();
    }

    private static List<String> formats(String id) {
        return List.of(DEFINITIONS.getProperty(id + ".formats").split(","));
    }

    private static byte[] resource(String name) {
        try (InputStream input = EffectiveProfileContractTest.class.getResourceAsStream("/profile-contract/" + name)) {
            assertNotNull(input, name);
            return input.readAllBytes();
        } catch (IOException failure) {
            throw new AssertionError(failure);
        }
    }

    private static Properties properties(String name) {
        try (InputStream input = EffectiveProfileContractTest.class.getResourceAsStream("/profile-contract/" + name)) {
            assertNotNull(input, name);
            Properties p = new Properties();
            p.load(input);
            return p;
        } catch (IOException failure) {
            throw new AssertionError(failure);
        }
    }
}
