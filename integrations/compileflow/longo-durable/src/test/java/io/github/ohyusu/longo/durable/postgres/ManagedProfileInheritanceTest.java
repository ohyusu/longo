package io.github.ohyusu.longo.durable.postgres;

import io.github.ohyusu.longo.api.profile.EffectiveProfile;
import io.github.ohyusu.longo.api.session.CommandRef;
import io.github.ohyusu.longo.api.session.SessionRef;
import io.github.ohyusu.longo.api.session.TurnRef;
import io.github.ohyusu.longo.api.wire.ProfileCodec;
import io.github.ohyusu.longo.durable.evidence.EvidenceDigests;
import io.github.ohyusu.longo.durable.material.*;
import io.github.ohyusu.longo.durable.runtime.ReleaseExecutionSubject;
import io.github.ohyusu.longo.durable.session.ManagedProfileCapabilities;
import io.github.ohyusu.longo.durable.session.SessionBindingResolver;
import io.github.ohyusu.longo.protocol.decode.ProfileReaderV1;
import java.lang.reflect.InvocationTargetException;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.*;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import static org.junit.jupiter.api.Assertions.*;

/** Finite material/authority entry tests; no PG or qualified runtime is created. */
class ManagedProfileInheritanceTest {
    private static final String DEPLOYMENT = "a".repeat(64);
    private static final byte[] QUALIFICATION = "original independent deployment approval".getBytes(StandardCharsets.UTF_8);
    private static final String QUALIFICATION_REF = "sha256:" + EvidenceDigests.sha256(QUALIFICATION);
    private static final Instant AT = Instant.parse("2026-10-28T00:00:00Z");
    private static final TurnRef TURN = TurnRef.of(SessionRef.of("scope", "session"), "turn");

    @ParameterizedTest @ValueSource(strings = {"pg-session", "pg-trusted-write"})
    void publicationOfControlProfileDoesNotAcquireQualificationMaterialAuthority(String id) throws Exception {
        var controls = controls(id);
        for (var profile : List.of(controls, EffectiveProfile.withTurnPublication(controls))) {
            var prepared = prepare(profile, List.of(raw(resource("payload.json"))));
            assertEquals(profile, prepared.profile());
            assertFalse(prepared.blocks().stream().anyMatch(b -> b.digest().equals(QUALIFICATION_REF)));
            assertThrows(IllegalArgumentException.class, () -> prepare(profile,
                    List.of(raw(resource("payload.json")), raw(QUALIFICATION))));
            assertFalse(ManagedProfileCapabilities.reviewedExecution(profile));
        }
    }

    @ParameterizedTest @ValueSource(strings = {"pg-session", "pg-trusted-write"})
    void publicationOfReviewedProfileStillRequiresExactQualificationOriginals(String id) throws Exception {
        var reviewed = EffectiveProfile.withReviewedSkills(controls(id));
        for (var profile : List.of(reviewed, EffectiveProfile.withTurnPublication(reviewed))) {
            assertThrows(IllegalArgumentException.class, () -> prepare(profile, List.of(raw(resource("payload.json")))));
            assertThrows(IllegalArgumentException.class, () -> prepare(profile, List.of(raw(resource("payload.json")),
                    raw("changed deployment approval".getBytes(StandardCharsets.UTF_8)))));
            assertThrows(IllegalArgumentException.class, () -> prepare(profile, List.of(raw(resource("payload.json")),
                    new SessionBindingResolver.Block("invented-approval/v1", QUALIFICATION))));
            var prepared = prepare(profile, List.of(raw(resource("payload.json")), raw(QUALIFICATION)));
            assertArrayEquals(QUALIFICATION, prepared.blocks().stream().filter(b -> b.digest().equals(QUALIFICATION_REF))
                    .findFirst().orElseThrow().bytes());
            assertTrue(ManagedProfileCapabilities.reviewedExecution(profile));
        }
    }

    @ParameterizedTest @ValueSource(booleans = {false, true})
    void businessOnlyProfileRequiresExactQualificationOriginalsWithOrWithoutPublication(boolean publication) throws Exception {
        var business = EffectiveProfile.withBusinessOperations(controls("pg-session"), 2);
        var profile = publication ? EffectiveProfile.withTurnPublication(business) : business;
        assertTrue(ManagedProfileCapabilities.businessOperations(profile));
        assertFalse(ManagedProfileCapabilities.reviewedExecution(profile));
        assertThrows(IllegalArgumentException.class, () -> prepare(profile, List.of(raw(resource("payload.json")))));
        assertThrows(IllegalArgumentException.class, () -> prepare(profile, List.of(raw(resource("payload.json")),
                raw("changed deployment approval".getBytes(StandardCharsets.UTF_8)))));
        assertThrows(IllegalArgumentException.class, () -> prepare(profile, List.of(raw(resource("payload.json")),
                new SessionBindingResolver.Block("invented-approval/v1", QUALIFICATION))));
        assertThrows(IllegalArgumentException.class, () -> prepare(profile, List.of(raw(resource("payload.json")),
                raw(QUALIFICATION), raw("unreferenced authority".getBytes(StandardCharsets.UTF_8)))));
        var prepared = prepare(profile, List.of(raw(resource("payload.json")), raw(QUALIFICATION)));
        assertArrayEquals(QUALIFICATION, prepared.blocks().stream().filter(b -> b.digest().equals(QUALIFICATION_REF))
                .findFirst().orElseThrow().bytes());
    }

    @ParameterizedTest @ValueSource(strings = {"pg-session", "pg-trusted-write"})
    void originalRunEntryRequiresReviewedExecutionWithOrWithoutPublication(String id) throws Exception {
        var controls = controls(id);
        var reviewed = EffectiveProfile.withReviewedSkills(controls);
        var subject = subject(release().digest());
        for (var profile : List.of(controls, EffectiveProfile.withTurnPublication(controls))) {
            var failure = assertThrows(InvocationTargetException.class, () -> requireNewOrigin(profile, subject));
            assertTrue(failure.getCause().getMessage().contains("Original Run lacks reviewed execution profile"));
        }
        for (var profile : List.of(reviewed, EffectiveProfile.withTurnPublication(reviewed))) {
            assertDoesNotThrow(() -> requireNewOrigin(profile, subject));
            var failure = assertThrows(InvocationTargetException.class,
                    () -> requireNewOrigin(profile, subject("sha256:" + "b".repeat(64))));
            assertTrue(failure.getCause().getMessage().contains("original eligibility subject"));
        }
    }

    @Test void localCapabilitiesNeverGrantPostgresCapabilitiesOrOriginalRunAuthority() throws Exception {
        var base = original("local-owner-session");
        var controls = EffectiveProfile.withTurnPauseControls(EffectiveProfile.withSessionUpdates(base, 3), 4);
        var children = EffectiveProfile.withChildSessions(controls, 2, 3);
        var memory = EffectiveProfile.withMemory(children);
        for (var profile : List.of(base, controls, children, memory)) {
            assertFalse(ManagedProfileCapabilities.pause(profile));
            assertFalse(ManagedProfileCapabilities.configuration(profile));
            assertFalse(ManagedProfileCapabilities.reviewedExecution(profile));
            assertFalse(ManagedProfileCapabilities.publication(profile));
            var failure = assertThrows(InvocationTargetException.class, () -> requireNewOrigin(profile, subject(release().digest())));
            assertTrue(failure.getCause().getMessage().contains("Original Run lacks reviewed execution profile"));
        }
    }

    @ParameterizedTest @ValueSource(strings = {"pg-session", "pg-trusted-write"})
    void publicationInheritsPauseAndConfigurationButNotNewActions(String id) throws Exception {
        var base = original(id);
        assertFalse(ManagedProfileCapabilities.pause(base));
        assertFalse(ManagedProfileCapabilities.configuration(base));
        for (var parent : List.of(controls(id), EffectiveProfile.withReviewedSkills(controls(id)))) {
            var published = EffectiveProfile.withTurnPublication(parent);
            assertTrue(ManagedProfileCapabilities.pause(published));
            assertTrue(ManagedProfileCapabilities.configuration(published));
            assertTrue(ManagedProfileCapabilities.publication(published));
            assertFalse(ManagedProfileCapabilities.publication(parent));
            assertEquals(parent.value().execution().actions(), published.value().execution().actions());
            assertFalse(published.value().execution().actions().contains(EffectiveProfile.Action.PREPARE_CONTEXT));
        }
    }

    private static SessionBindingResolver.Prepared prepare(EffectiveProfile profile,
            List<SessionBindingResolver.Block> blocks) throws Exception {
        var release = release();
        var registration = ExecutionRegistration.read(resource("registration.json"));
        return SessionBindingResolver.Prepared.closed(release, registration, DEPLOYMENT, profile,
                registration.resourceBindings(), registration.modelBindings(), registration.resolvedDefaults(), blocks);
    }
    private static void requireNewOrigin(EffectiveProfile profile, ReleaseExecutionSubject subject) throws Exception {
        var invocation = new ManagedExecutionHost.OriginalInvocation(TURN, CommandRef.of("scope", "submit"),
                "run", DEPLOYMENT, release().digest(), profile, AT, AT, AT, 0, 0);
        var registration = ExecutionRegistration.read(resource("registration.json"));
        var binding = new SessionBinding(TURN.sessionRef(), release().digest(), registration.resourceBindings(),
                registration.modelBindings(), profile.digest(), registration.resolvedDefaults(), AT);
        var origin = new PostgresManagedRuntime.Origin(invocation, null, "sha256:" + "a".repeat(64), binding, registration,
                ExecutionRequirement.create(release(), registration, DEPLOYMENT), Optional.empty());
        var method = PostgresManagedRuntime.class.getDeclaredMethod("requireNewEligibilityOrigin",
                PostgresManagedRuntime.Origin.class, ReleaseExecutionSubject.class);
        method.setAccessible(true);
        method.invoke(null, origin, subject);
    }
    private static ReleaseExecutionSubject subject(String release) {
        return new ReleaseExecutionSubject(release, QUALIFICATION_REF, QUALIFICATION_REF, QUALIFICATION_REF,
                QUALIFICATION_REF, AT, AT.plusSeconds(60));
    }
    private static ReleaseManifest release() throws Exception { return ReleaseManifest.read(resource("release.json")); }
    private static SessionBindingResolver.Block raw(byte[] bytes) { return new SessionBindingResolver.Block("opaque-bytes/v1", bytes); }
    private static EffectiveProfile controls(String id) throws Exception {
        var base = original(id); var value = base.value(); var execution = (EffectiveProfile.PgExecution) value.execution();
        var rebound = EffectiveProfile.Value.of(value.id(), value.capabilities(),
                EffectiveProfile.PgExecution.of(execution.transactionDomainRef(), execution.actions(), QUALIFICATION_REF),
                value.guarantees(), value.limits(), value.retention(), value.controlRecovery(), value.formats());
        return EffectiveProfile.withTurnPauseControls(EffectiveProfile.withSessionUpdates(
                EffectiveProfile.of(rebound, ProfileCodec.encode(rebound).digest()), 3), 4);
    }
    private static EffectiveProfile original(String id) throws Exception {
        try (var in = ManagedProfileInheritanceTest.class.getResourceAsStream("/profile-contract/effective-" + id + ".json")) {
            assertNotNull(in); return ProfileReaderV1.readEffective(in.readAllBytes(), 65536);
        }
    }
    private static byte[] resource(String name) throws Exception {
        try (var in = ManagedProfileInheritanceTest.class.getResourceAsStream("/managed-profile-inheritance/" + name)) {
            assertNotNull(in, name); return in.readAllBytes();
        }
    }
}
