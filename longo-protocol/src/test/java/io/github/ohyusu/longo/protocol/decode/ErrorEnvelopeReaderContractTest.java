package io.github.ohyusu.longo.protocol.decode;

import java.io.IOException;
import java.security.NoSuchAlgorithmException;
import org.junit.jupiter.params.provider.ValueSource;
import io.github.ohyusu.longo.api.error.ErrorInfo;
import io.github.ohyusu.longo.api.error.RecoveryAction;
import io.github.ohyusu.longo.protocol.json.RawJsonValue;
import io.github.ohyusu.longo.protocol.json.StrictJsonReader;
import io.github.ohyusu.longo.protocol.json.WireDecodeException;
import java.io.BufferedReader;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.HexFormat;
import java.util.List;
import java.util.Optional;
import java.util.stream.Stream;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.function.Executable;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.MethodSource;
import static org.junit.jupiter.api.Assertions.*;

class ErrorEnvelopeReaderContractTest {
    private static final int CAP = 1024 * 1024;

    @ParameterizedTest(name = "{0}")
    @MethodSource("fixtures")
    void knownMatrixAndUnknownDiagnosticFieldsAreReadWithoutAuthorityInference(Fixture fixture) {
        byte[] raw = resource(fixture.file());
        assertEquals(fixture.length(), raw.length);
        assertEquals(fixture.digest(), sha(raw));
        if (!fixture.reason().equals("PASS")) {
            var expected = ErrorReadException.Reason.valueOf(fixture.reason());
            rejected(expected, () -> ErrorEnvelopeReader.read(raw, CAP));
            try {
                var document = StrictJsonReader.read(raw, CAP);
                rejected(expected, () -> ErrorEnvelopeReader.read(document));
            } catch (WireDecodeException syntaxRejected) {
                assertEquals(ErrorReadException.Reason.INVALID_ENVELOPE, expected);
            }
            return;
        }
        var document = StrictJsonReader.read(raw, CAP);
        var input = (RawJsonValue.ObjectValue) document.root().members().get("error");
        for (var decoded : List.of(ErrorEnvelopeReader.read(raw, CAP), ErrorEnvelopeReader.read(document))) {
            assertEquals(fixture.support(), decoded.codeSupport().name());
            ErrorInfo actual = decoded.error();
            assertEquals(string(input.members().get("code")), actual.code());
            assertEquals(string(input.members().get("phase")), actual.phase().name());
            assertEquals(string(input.members().get("admissionKnowledge")), actual.admissionKnowledge().name());
            List<RawJsonValue> actions = ((RawJsonValue.ArrayValue) input.members().get("recovery")).elements();
            assertEquals(actions.size(), actual.recovery().size());
            for (int i = 0; i < actions.size(); i++) {
                assertEquals(string(((RawJsonValue.ObjectValue) actions.get(i)).members().get("kind")),
                        actual.recovery().get(i).kind().name());
            }
            assertEquals(optional(input, "message"), actual.message());
            assertEquals(optional(input, "diagnosticRef"), actual.diagnosticRef());
            assertEquals(input.members().containsKey("commandRef"), actual.commandRef().isPresent());
            if (actual.commandRef().isPresent()) {
                var expected = (RawJsonValue.ObjectValue) input.members().get("commandRef");
                assertEquals(string(expected.members().get("scope")), actual.commandRef().orElseThrow().scope());
                assertEquals(string(expected.members().get("commandId")), actual
                    .commandRef()
                    .orElseThrow()
                    .commandId());
            }
            assertFalse(decoded.toString().contains("diagnostic-secret"));
            assertFalse(decoded.toString().contains("command-secret"));
            assertThrows(UnsupportedOperationException.class, () -> actual.recovery().clear());
        }
    }

    @Test
    void framingCapIsExactAndDoesNotMintAnAdmissionStatementForMalformedBody() {
        byte[] raw = resource("known-ADMISSION_UNCONFIRMED-COMMIT.json");
        assertEquals(ErrorInfo.AdmissionKnowledge.UNDETERMINED,
                ErrorEnvelopeReader.read(raw, raw.length).error().admissionKnowledge());
        rejected(ErrorReadException.Reason.BYTE_LIMIT, () -> ErrorEnvelopeReader.read(raw, raw.length - 1));
        rejected(ErrorReadException.Reason.INVALID_ENVELOPE, () -> ErrorEnvelopeReader.read(new byte[] {(byte) 0xC0,
                (byte) 0xAF}, CAP));
        assertThrows(IllegalArgumentException.class, () -> ErrorEnvelopeReader.read(raw, 0));
    }

    @Test
    void unknownCodeRetainsActionsOnlyAsDiagnosticsAndKnownConflictsCannotBeDowngraded() {
        var unknown = ErrorEnvelopeReader.read(resource("unknown-code-all-actions.json"), CAP);
        assertEquals(ErrorEnvelopeReader.CodeSupport.UNKNOWN, unknown.codeSupport());
        assertEquals(List.of(RecoveryAction.Kind.LOOKUP_ORIGINAL,
                        RecoveryAction.Kind.RESEND_ORIGINAL_IF_AUTHORIZED_AND_COVERED,
                        RecoveryAction.Kind.RESTORE_PERMISSION, RecoveryAction.Kind.RESTORE_EXACT_MATERIAL,
                        RecoveryAction.Kind.NEW_SNAPSHOT, RecoveryAction.Kind.CORRECT_REQUEST,
                        RecoveryAction.Kind.MANUAL_RECONCILIATION, RecoveryAction.Kind.DO_NOT_AUTOMATICALLY_RETRY),
                unknown.error().recovery().stream().map(RecoveryAction::kind).toList());
        var conflict = ErrorEnvelopeReader.read(resource("known-COMMAND_CONFLICT-MATCH.json"), CAP);
        assertEquals(ErrorEnvelopeReader.CodeSupport.KNOWN, conflict.codeSupport());
        assertEquals(ErrorInfo.AdmissionKnowledge.KEY_OCCUPIED_BY_OTHER_INTENT, conflict.error().admissionKnowledge());
        assertTrue(conflict.error().recovery().isEmpty());
        rejected(ErrorReadException.Reason.INCONSISTENT_ERROR, () -> ErrorEnvelopeReader.read(resource(
                        "wrong-knowledge-COMMAND_CONFLICT.json"), CAP));
    }

    @ParameterizedTest
    @ValueSource(strings = {"INTERACTION_ALREADY_DECIDED",
            "INTERACTION_REVISION_CONFLICT", "INTERACTION_PREPARED_CALL_MISMATCH"})
    void interactionRejectionsRetainTheirExactAdmissionMeaning(String code) {
        String envelope = """
                {"apiVersion":"1","reply":"error","error":{
                  "code":"%s","phase":"ADMIT","admissionKnowledge":"NOT_ACCEPTED_THIS_ATTEMPT","recovery":[]}}
                """
            .formatted(code);
        var decoded = ErrorEnvelopeReader.read(envelope.getBytes(StandardCharsets.UTF_8), CAP);
        assertEquals(ErrorEnvelopeReader.CodeSupport.KNOWN, decoded.codeSupport());
        assertEquals(code, decoded.error().code());
        assertEquals(ErrorInfo.AdmissionKnowledge.NOT_ACCEPTED_THIS_ATTEMPT, decoded.error().admissionKnowledge());
        rejected(ErrorReadException.Reason.INCONSISTENT_ERROR, () -> ErrorEnvelopeReader.read(envelope
                    .replace("\"ADMIT\"", "\"OBSERVE\"")
                    .getBytes(StandardCharsets.UTF_8), CAP));
        rejected(ErrorReadException.Reason.INCONSISTENT_ERROR, () -> ErrorEnvelopeReader.read(envelope
                    .replace("NOT_ACCEPTED_THIS_ATTEMPT", "UNDETERMINED")
                    .getBytes(StandardCharsets.UTF_8), CAP));
    }

    @Test
    void serviceUnavailableIsOnlyAnInitialAdmissionStatement() {
        String envelope =
                """
                {"apiVersion":"1","reply":"error","error":{
                  "code":"SERVICE_UNAVAILABLE","phase":"ADMIT","admissionKnowledge":"NOT_ACCEPTED_THIS_ATTEMPT",
                  "recovery":[{"kind":"LOOKUP_ORIGINAL"},{"kind":"RESEND_ORIGINAL_IF_AUTHORIZED_AND_COVERED"}]}}
                """;
        var decoded = ErrorEnvelopeReader.read(envelope.getBytes(StandardCharsets.UTF_8), CAP);
        assertEquals(ErrorEnvelopeReader.CodeSupport.KNOWN, decoded.codeSupport());
        assertEquals(ErrorInfo.Phase.ADMIT, decoded.error().phase());
        assertEquals(ErrorInfo.AdmissionKnowledge.NOT_ACCEPTED_THIS_ATTEMPT, decoded.error().admissionKnowledge());
        assertEquals(List.of(RecoveryAction.Kind.LOOKUP_ORIGINAL,
                        RecoveryAction.Kind.RESEND_ORIGINAL_IF_AUTHORIZED_AND_COVERED),
                decoded.error().recovery().stream().map(RecoveryAction::kind).toList());
        for (String phase : List.of("COMMIT", "UNKNOWN", "OBSERVE")) {
            String wrongPhase = envelope.replace("\"ADMIT\"", "\"" + phase + "\"");
            rejected(ErrorReadException.Reason.INCONSISTENT_ERROR, () -> ErrorEnvelopeReader.read(wrongPhase.getBytes(
                            StandardCharsets.UTF_8), CAP));
            rejected(ErrorReadException.Reason.INCONSISTENT_ERROR, () -> ErrorEnvelopeReader.read(wrongPhase
                        .replace("NOT_ACCEPTED_THIS_ATTEMPT", "UNDETERMINED")
                        .getBytes(StandardCharsets.UTF_8), CAP));
        }
        rejected(ErrorReadException.Reason.INCONSISTENT_ERROR, () -> ErrorEnvelopeReader.read(envelope
                    .replace("NOT_ACCEPTED_THIS_ATTEMPT", "UNDETERMINED")
                    .getBytes(StandardCharsets.UTF_8), CAP));
        rejected(ErrorReadException.Reason.INCONSISTENT_ERROR, () -> ErrorEnvelopeReader.read(envelope
                    .replace("LOOKUP_ORIGINAL", "CORRECT_REQUEST")
                    .getBytes(StandardCharsets.UTF_8), CAP));
    }

    private static Optional<String> optional(RawJsonValue.ObjectValue object, String field) {
        return object.member(field).map(ErrorEnvelopeReaderContractTest::string);
    }

    private static String string(RawJsonValue value) {
        return ((RawJsonValue.StringValue) value).value();
    }

    private static void rejected(ErrorReadException.Reason expected, Executable action) {
        var failure = assertThrows(ErrorReadException.class, action);
        assertEquals(expected, failure.reason());
        assertNull(failure.getCause());
        assertEquals(0, failure.getSuppressed().length);
        assertFalse(failure.toString().contains("secret"));
    }

    private static String sha(byte[] bytes) {
        try {
            return "sha256:" + HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(bytes));
        } catch (NoSuchAlgorithmException impossible) {
            throw new AssertionError(impossible);
        }
    }

    private static byte[] resource(String name) {
        try (InputStream input = ErrorEnvelopeReaderContractTest.class.getResourceAsStream("/error-contract/" + name)) {
            assertNotNull(input, name);
            return input.readAllBytes();
        } catch (IOException failure) {
            throw new AssertionError(failure);
        }
    }

    static Stream<Fixture> fixtures() {
        try (InputStream input = ErrorEnvelopeReaderContractTest.class.getResourceAsStream("/error-contract/index.tsv")) {
            assertNotNull(input);
            var reader = new BufferedReader(new InputStreamReader(input, StandardCharsets.UTF_8));
            List<Fixture> result = reader.lines().map(line -> {
                String[] row = line.split("\t", -1);
                assertEquals(6, row.length);
                return new Fixture(row[0], row[1], row[2], row[3], row[4], Integer.parseInt(row[5]));
            }).toList();
            assertEquals(229, result.size());
            return result.stream();
        } catch (IOException failure) {
            throw new AssertionError(failure);
        }
    }

    record Fixture(String id, String reason, String support, String file, String digest, int length) {
        @Override
        public String toString() {
            return id;
        }
    }
}
