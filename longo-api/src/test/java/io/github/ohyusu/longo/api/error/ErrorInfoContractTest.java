package io.github.ohyusu.longo.api.error;

import java.util.Collections;
import io.github.ohyusu.longo.api.session.CommandRef;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import org.junit.jupiter.api.Test;
import static org.junit.jupiter.api.Assertions.*;

class ErrorInfoContractTest {
    @Test
    void unknownCodeAndExplicitFactsRemainUnchangedWithoutInventedRecovery() {
        var action = RecoveryAction.of(RecoveryAction.Kind.LOOKUP_ORIGINAL);
        List<RecoveryAction> input =
                new ArrayList<>(List.of(action, RecoveryAction.of(RecoveryAction.Kind.DO_NOT_AUTOMATICALLY_RETRY),
                        action));
        var error = ErrorInfo.of("FUTURE_DIAGNOSTIC", ErrorInfo.Phase.UNKNOWN, ErrorInfo.AdmissionKnowledge.UNDETERMINED,
                input, Optional.of(" \0\n exact "), Optional.of("diagnostic-secret"),
                Optional.of(CommandRef.of("scope-secret", "command-secret")));
        input.clear();
        assertEquals("FUTURE_DIAGNOSTIC", error.code());
        assertEquals(ErrorInfo.Phase.UNKNOWN, error.phase());
        assertEquals(ErrorInfo.AdmissionKnowledge.UNDETERMINED, error.admissionKnowledge());
        assertEquals(List.of(RecoveryAction.Kind.LOOKUP_ORIGINAL, RecoveryAction.Kind.DO_NOT_AUTOMATICALLY_RETRY,
                        RecoveryAction.Kind.LOOKUP_ORIGINAL),
                error.recovery().stream().map(RecoveryAction::kind).toList());
        assertEquals(Optional.of(" \0\n exact "), error.message());
        assertEquals(Optional.of("diagnostic-secret"), error.diagnosticRef());
        assertEquals("scope-secret", error.commandRef().orElseThrow().scope());
        assertEquals("command-secret", error.commandRef().orElseThrow().commandId());
        assertThrows(UnsupportedOperationException.class, () -> error.recovery().clear());
        assertTrue(ErrorInfo
            .of("ADMISSION_UNCONFIRMED", ErrorInfo.Phase.COMMIT, ErrorInfo.AdmissionKnowledge.UNDETERMINED, List.of(),
                    Optional.empty(), Optional.empty(), Optional.empty())
            .recovery()
            .isEmpty());
    }

    @Test
    void messageAbsenceEmptyValueAndUnicodeScalarCapacityStayDistinct() {
        var absent = error(Optional.empty(), List.of());
        var empty = error(Optional.of(""), List.of());
        assertTrue(absent.message().isEmpty());
        assertEquals(Optional.of(""), empty.message());
        String maximum = Character.toString(0x1F600).repeat(2048);
        assertEquals(Optional.of(maximum), error(Optional.of(maximum), List.of()).message());
        assertThrows(IllegalArgumentException.class, () -> error(Optional.of(maximum + "x"), List.of()));
        assertThrows(IllegalArgumentException.class, () -> error(Optional.of(Character.toString(0xD800)), List.of()));
        assertEquals(8,
                error(Optional.empty(),
                        Collections.nCopies(8, RecoveryAction.of(RecoveryAction.Kind.MANUAL_RECONCILIATION)))
                    .recovery()
                    .size());
        assertThrows(IllegalArgumentException.class, () -> error(Optional.empty(),
                Collections.nCopies(9, RecoveryAction.of(RecoveryAction.Kind.MANUAL_RECONCILIATION))));
    }

    @Test
    void opaqueIdentityValidationNeverTrimsCallerInputAndRenderingDoesNotDiscloseIt() {
        for (String bad : List.of("", " x ", "a/b", "x".repeat(257))) {
            assertThrows(IllegalArgumentException.class, () -> CommandRef.of(bad, "command"));
            assertThrows(IllegalArgumentException.class, () -> CommandRef.of("scope", bad));
            assertThrows(IllegalArgumentException.class, () -> ErrorInfo.of(bad, ErrorInfo.Phase.UNKNOWN,
                    ErrorInfo.AdmissionKnowledge.UNDETERMINED, List.of(), Optional.empty(), Optional.empty(),
                    Optional.empty()));
        }
        var command = CommandRef.of("scope-secret", "command-secret");
        var value = ErrorInfo.of("FUTURE_DIAGNOSTIC", ErrorInfo.Phase.UNKNOWN, ErrorInfo.AdmissionKnowledge.UNDETERMINED,
                List.of(), Optional.of("message-secret"), Optional.of("diagnostic-secret"), Optional.of(command));
        for (Object object : List.of(command, value)) {
            for (String secret : List.of("scope-secret", "command-secret", "message-secret", "diagnostic-secret")) {
                assertFalse(object.toString().contains(secret));
            }
        }
    }

    private static ErrorInfo error(Optional<String> message, List<RecoveryAction> actions) {
        return ErrorInfo.of("FUTURE_DIAGNOSTIC", ErrorInfo.Phase.UNKNOWN, ErrorInfo.AdmissionKnowledge.UNDETERMINED,
                actions, message, Optional.empty(), Optional.empty());
    }
}
