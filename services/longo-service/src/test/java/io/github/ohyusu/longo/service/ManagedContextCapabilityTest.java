package io.github.ohyusu.longo.service;

import static io.github.ohyusu.longo.api.profile.EffectiveProfile.Capability.*;

import static org.junit.jupiter.api.Assertions.*;

import io.github.ohyusu.longo.api.error.ErrorInfo;
import io.github.ohyusu.longo.api.profile.EffectiveProfile;
import io.github.ohyusu.longo.api.session.ContextPreparationRequest.Kind;
import io.github.ohyusu.longo.api.wire.InternalMaterialCodec;
import io.github.ohyusu.longo.durable.postgres.PostgresDurableAgentApplication;
import io.github.ohyusu.longo.durable.session.ManagedProfileCapabilities;
import io.github.ohyusu.longo.durable.session.SessionAuthorityException;
import io.github.ohyusu.longo.durable.session.SessionContractSettings;
import io.github.ohyusu.longo.http.SessionPrincipal;
import io.github.ohyusu.longo.http.SessionEndpoint;
import io.github.ohyusu.longo.protocol.decode.ErrorEnvelopeReader;
import io.github.ohyusu.longo.protocol.decode.ProfileReaderV1;
import java.lang.reflect.Proxy;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.atomic.AtomicInteger;
import javax.sql.DataSource;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.json.JsonMapper;

class ManagedContextCapabilityTest {
    @Test void unsupportedContextCommandsRetainKnownNonAdmissionMapping() throws Exception {
        for (var operation : List.of(SessionEndpoint.Operation.PREPARE_CONTEXT,
                SessionEndpoint.Operation.CANCEL_CONTEXT_WORK)) {
            var response = unsupported(operation);
            assertEquals(422, response.status());
            var error = ErrorEnvelopeReader.read(response.body(), 16384).error();
            assertEquals("REQUIRED_GUARANTEE_UNSUPPORTED", error.code());
            assertEquals(ErrorInfo.Phase.ADMIT, error.phase());
            assertEquals(ErrorInfo.AdmissionKnowledge.NOT_ACCEPTED_THIS_ATTEMPT, error.admissionKnowledge());
        }
        assertEquals(SessionPrincipal.Permission.PREPARE_CONTEXT,
                ManagedEndpoint.permission(SessionEndpoint.Operation.PREPARE_CONTEXT));
        assertEquals(SessionPrincipal.Permission.CANCEL_CONTEXT_WORK,
                ManagedEndpoint.permission(SessionEndpoint.Operation.CANCEL_CONTEXT_WORK));
    }

    @Test void unsupportedContextObservationsDoNotClaimCommandNonAdmission() throws Exception {
        for (var operation : List.of(SessionEndpoint.Operation.CONTEXT_STATE,
                SessionEndpoint.Operation.CONTEXT_WORK)) {
            var response = unsupported(operation);
            assertEquals(422, response.status());
            var error = ErrorEnvelopeReader.read(response.body(), 16384).error();
            assertEquals("OBSERVATION_UNAVAILABLE", error.code());
            assertEquals(ErrorInfo.Phase.OBSERVE, error.phase());
            assertEquals(ErrorInfo.AdmissionKnowledge.UNDETERMINED, error.admissionKnowledge());
            assertEquals(SessionPrincipal.Permission.READ, ManagedEndpoint.permission(operation));
        }
    }

    @Test void publicationProfileDoesNotImplicitlyEnableContextCommands() throws Exception {
        var profile = publicationProfile();
        assertEquals(List.of(SESSION_UPDATES, TURN_PAUSE, TURN_PUBLICATION), profile.value().capabilities());
        assertTrue(ManagedProfileCapabilities.publication(profile));
        assertFalse(ManagedProfileCapabilities.context(profile));
        assertTrue(profile.value().contextCapabilities().isEmpty());
        for (var action : List.of(EffectiveProfile.Action.PREPARE_CONTEXT,
                EffectiveProfile.Action.CANCEL_CONTEXT_WORK, EffectiveProfile.Action.USE_CONTEXT)) {
            assertFalse(profile.value().execution().actions().contains(action));
        }
    }

    @Test void retrievalProfileSupportsOnlyItsExplicitKindAndPolicy() throws Exception {
        var profile = retrievalProfile();
        assertTrue(ManagedProfileCapabilities.context(profile));
        for (var action : List.of(EffectiveProfile.Action.PREPARE_CONTEXT,
                EffectiveProfile.Action.CANCEL_CONTEXT_WORK, EffectiveProfile.Action.USE_CONTEXT)) {
            assertTrue(profile.value().execution().actions().contains(action));
        }
        var capabilities = profile.value().contextCapabilities().orElseThrow();
        assertTrue(capabilities.supports(Kind.RETRIEVAL, "lookup"));
        assertFalse(capabilities.supports(Kind.RETRIEVAL, "undeclared-policy"));
        assertFalse(capabilities.supports(Kind.SUMMARY, "lookup"));
        assertEquals(1, capabilities.maxConcurrentExecutionsPerRun());
    }

    @Test void declaredContextWithoutBoundControllerIsRejectedBeforeDatabaseAccess() throws Exception {
        var calls = new AtomicInteger();
        DataSource database = (DataSource) Proxy.newProxyInstance(getClass().getClassLoader(),
                new Class<?>[]{DataSource.class}, (proxy, method, arguments) -> {
                    calls.incrementAndGet();
                    throw new AssertionError("Missing controller must be rejected before DataSource access");
                });
        var settings = new SessionContractSettings(retrievalProfile(), "sha256:" + "a".repeat(64),
                "context-test", 1, 1, 1, release -> Optional.empty(), (actor, owner, action) -> false);
        var failure = assertThrows(IllegalArgumentException.class, () -> new PostgresDurableAgentApplication(
                database, "context-test", new byte[32], binding -> Optional.empty(), "b".repeat(64),
                PostgresDurableAgentApplication.Settings.defaults(), configuration -> {}, settings));
        assertEquals("Managed Context requires its explicitly bound controller runtime", failure.getMessage());
        assertEquals(0, calls.get());
    }

    // This verifies HTTP projection of an actual authority rejection, not unconditional route rejection.
    // Successful authority dispatch/receipt is covered by the native PG and independent HTTP scenarios.
    private static SessionEndpoint.Response unsupported(SessionEndpoint.Operation operation)
            throws Exception {
        var mapping = ManagedEndpoint.class.getDeclaredMethod("authorityFailure",
                SessionAuthorityException.Reason.class, SessionEndpoint.Operation.class);
        mapping.setAccessible(true);
        return (SessionEndpoint.Response) mapping.invoke(null, SessionAuthorityException.Reason.UNSUPPORTED,
                operation);
    }

    private static EffectiveProfile retrievalProfile() throws Exception {
        return EffectiveProfile.withManagedRetrieval(publicationProfile(), EffectiveProfile.ContextLimits.standard(),
                List.of("lookup"));
    }

    @SuppressWarnings("unchecked")
    private static EffectiveProfile publicationProfile() throws Exception {
        try (var input = ManagedContextCapabilityTest.class.getResourceAsStream("/managed-read/read-profile.value.json")) {
            assertNotNull(input);
            Map<String, Object> value = JsonMapper.builder().build().readValue(input.readAllBytes(), Map.class);
            var canonical = InternalMaterialCodec.encode(value, 65536);
            var base = ProfileReaderV1.readEffective(InternalMaterialCodec.encode(
                    Map.of("value", value, "digest", canonical.digest()), 65536).bytes(), 65536);
            return EffectiveProfile.withTurnPublication(EffectiveProfile.withTurnPauseControls(
                    EffectiveProfile.withSessionUpdates(base, 4), 2));
        }
    }
}
