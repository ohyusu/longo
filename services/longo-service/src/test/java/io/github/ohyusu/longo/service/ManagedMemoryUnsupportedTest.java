package io.github.ohyusu.longo.service;

import io.github.ohyusu.longo.api.error.ErrorInfo;
import io.github.ohyusu.longo.durable.session.SessionAuthorityException;
import io.github.ohyusu.longo.http.SessionPrincipal;
import io.github.ohyusu.longo.http.SessionEndpoint;
import io.github.ohyusu.longo.protocol.decode.ErrorEnvelopeReader;
import org.junit.jupiter.api.Test;
import static org.junit.jupiter.api.Assertions.*;

class ManagedMemoryUnsupportedTest {
    @Test void unsupportedMemoryCommandsKeepKnownNonAdmissionMapping() throws Exception {
        for (var operation : new SessionEndpoint.Operation[] {
                SessionEndpoint.Operation.CONTRIBUTE_MEMORY, SessionEndpoint.Operation.REVOKE_MEMORY_SOURCE}) {
            var response = unsupported(operation);
            assertEquals(422, response.status());
            var error = ErrorEnvelopeReader.read(response.body(), 16384).error();
            assertEquals("REQUIRED_GUARANTEE_UNSUPPORTED", error.code());
            assertEquals(ErrorInfo.Phase.ADMIT, error.phase());
            assertEquals(ErrorInfo.AdmissionKnowledge.NOT_ACCEPTED_THIS_ATTEMPT, error.admissionKnowledge());
        }
        assertEquals(SessionPrincipal.Permission.CONTRIBUTE_MEMORY, ManagedEndpoint.permission(SessionEndpoint.Operation.CONTRIBUTE_MEMORY));
        assertEquals(SessionPrincipal.Permission.REVOKE_MEMORY_SOURCE, ManagedEndpoint.permission(SessionEndpoint.Operation.REVOKE_MEMORY_SOURCE));
    }

    @Test void unsupportedMemoryObservationDoesNotBorrowCommandNonAdmission() throws Exception {
        var response = unsupported(SessionEndpoint.Operation.MEMORY);
        assertEquals(422, response.status());
        var error = ErrorEnvelopeReader.read(response.body(), 16384).error();
        assertEquals("OBSERVATION_UNAVAILABLE", error.code());
        assertEquals(ErrorInfo.Phase.OBSERVE, error.phase());
        assertEquals(ErrorInfo.AdmissionKnowledge.UNDETERMINED, error.admissionKnowledge());
    }

    @Test void memoryRefusalsKeepIndependentAuthorityClassificationAndExistingWireCodes() throws Exception {
        for (var reason : java.util.List.of(SessionAuthorityException.Reason.MEMORY_REVISION_CONFLICT,
                SessionAuthorityException.Reason.MEMORY_SOURCE_INVALIDATED, SessionAuthorityException.Reason.MEMORY_SCOPE_CLOSED)) {
            var response = mapped(reason, SessionEndpoint.Operation.CONTRIBUTE_MEMORY);
            assertEquals(409, response.status());
            assertEquals("PRECONDITION_FAILED", ErrorEnvelopeReader.read(response.body(), 16384).error().code());
        }
        var missing = mapped(SessionAuthorityException.Reason.MEMORY_PROVENANCE_UNAVAILABLE, SessionEndpoint.Operation.CONTRIBUTE_MEMORY);
        assertEquals(422, missing.status());
        assertEquals("MATERIAL_UNAVAILABLE", ErrorEnvelopeReader.read(missing.body(), 16384).error().code());
        for (var reason : java.util.List.of(SessionAuthorityException.Reason.INTEGRITY_FAILURE, SessionAuthorityException.Reason.STORE_UNAVAILABLE)) {
            var unknown = mapped(reason, SessionEndpoint.Operation.CONTRIBUTE_MEMORY);
            assertEquals(503, unknown.status());
            assertEquals(ErrorInfo.AdmissionKnowledge.UNDETERMINED, ErrorEnvelopeReader.read(unknown.body(), 16384).error().admissionKnowledge());
        }
    }
    // Capability refusal is an authority decision; successful routing requires the combined PG consumer.
    private static SessionEndpoint.Response unsupported(SessionEndpoint.Operation operation) throws Exception {
        return mapped(SessionAuthorityException.Reason.UNSUPPORTED, operation);
    }
    private static SessionEndpoint.Response mapped(SessionAuthorityException.Reason reason, SessionEndpoint.Operation operation) throws Exception {
        var mapping = ManagedEndpoint.class.getDeclaredMethod("authorityFailure",
                SessionAuthorityException.Reason.class, SessionEndpoint.Operation.class);
        mapping.setAccessible(true);
        return (SessionEndpoint.Response) mapping.invoke(null, reason, operation);
    }
}
