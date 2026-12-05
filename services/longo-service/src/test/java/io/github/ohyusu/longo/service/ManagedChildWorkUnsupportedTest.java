package io.github.ohyusu.longo.service;

import io.github.ohyusu.longo.api.error.ErrorInfo;
import io.github.ohyusu.longo.durable.session.SessionAuthorityException;
import io.github.ohyusu.longo.http.SessionPrincipal;
import io.github.ohyusu.longo.http.SessionEndpoint;
import io.github.ohyusu.longo.protocol.decode.ErrorEnvelopeReader;
import org.junit.jupiter.api.Test;
import static org.junit.jupiter.api.Assertions.*;

class ManagedChildWorkUnsupportedTest {
    @Test void unsupportedChildCommandsKeepAuthorityNonAdmissionMapping() throws Exception {
        for (var operation : new SessionEndpoint.Operation[] {
                SessionEndpoint.Operation.SUBMIT_CHILD, SessionEndpoint.Operation.SETTLE_CHILD_WORK}) {
            var response = mapped(SessionAuthorityException.Reason.UNSUPPORTED, operation);
            assertEquals(422, response.status());
            var declaration = ErrorEnvelopeReader.read(response.body(), 16384);
            assertEquals(ErrorEnvelopeReader.CodeSupport.KNOWN, declaration.codeSupport());
            assertEquals("REQUIRED_GUARANTEE_UNSUPPORTED", declaration.error().code());
            assertEquals(ErrorInfo.Phase.ADMIT, declaration.error().phase());
            assertEquals(ErrorInfo.AdmissionKnowledge.NOT_ACCEPTED_THIS_ATTEMPT, declaration.error().admissionKnowledge());

            var denied = mapped(SessionAuthorityException.Reason.UNAUTHORIZED, operation);
            assertEquals(403, denied.status());
            var denial = ErrorEnvelopeReader.read(denied.body(), 16384).error();
            assertEquals("FORBIDDEN", denial.code());
            assertEquals(ErrorInfo.Phase.AUTHORIZE, denial.phase());
            assertEquals(ErrorInfo.AdmissionKnowledge.UNDISCLOSED, denial.admissionKnowledge());
        }
        assertEquals(SessionPrincipal.Permission.SUBMIT_CHILD, ManagedEndpoint.permission(SessionEndpoint.Operation.SUBMIT_CHILD));
        assertEquals(SessionPrincipal.Permission.SETTLE_CHILD_WORK, ManagedEndpoint.permission(SessionEndpoint.Operation.SETTLE_CHILD_WORK));
    }

    @Test void unsupportedChildObservationDoesNotClaimCommandNonAdmission() throws Exception {
        var response = mapped(SessionAuthorityException.Reason.UNSUPPORTED, SessionEndpoint.Operation.CHILD_WORK);
        assertEquals(422, response.status());
        var declaration = ErrorEnvelopeReader.read(response.body(), 16384);
        assertEquals(ErrorEnvelopeReader.CodeSupport.KNOWN, declaration.codeSupport());
        assertEquals("OBSERVATION_UNAVAILABLE", declaration.error().code());
        assertEquals(ErrorInfo.Phase.OBSERVE, declaration.error().phase());
        assertEquals(ErrorInfo.AdmissionKnowledge.UNDETERMINED, declaration.error().admissionKnowledge());
        assertEquals(SessionPrincipal.Permission.READ, ManagedEndpoint.permission(SessionEndpoint.Operation.CHILD_WORK));

        var unavailable = mapped(SessionAuthorityException.Reason.STORE_UNAVAILABLE, SessionEndpoint.Operation.CHILD_WORK);
        assertEquals(503, unavailable.status());
        var unknown = ErrorEnvelopeReader.read(unavailable.body(), 16384).error();
        assertEquals("INTERNAL_ERROR", unknown.code());
        assertEquals(ErrorInfo.Phase.UNKNOWN, unknown.phase());
        assertEquals(ErrorInfo.AdmissionKnowledge.UNDETERMINED, unknown.admissionKnowledge());
    }

    // Authority capability/authorization failures are mapped here; routes are no longer unconditional stubs.
    // Actual authority decisions and successful HTTP dispatch are covered by the independent PG consumers.
    private static SessionEndpoint.Response mapped(SessionAuthorityException.Reason reason,
            SessionEndpoint.Operation operation) throws Exception {
        var mapping = ManagedEndpoint.class.getDeclaredMethod("authorityFailure",
                SessionAuthorityException.Reason.class, SessionEndpoint.Operation.class);
        mapping.setAccessible(true);
        return (SessionEndpoint.Response) mapping.invoke(null, reason, operation);
    }
}
