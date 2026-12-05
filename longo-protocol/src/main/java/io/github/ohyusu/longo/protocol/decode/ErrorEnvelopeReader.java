package io.github.ohyusu.longo.protocol.decode;

import io.github.ohyusu.longo.api.error.ErrorInfo;
import io.github.ohyusu.longo.api.error.RecoveryAction;
import io.github.ohyusu.longo.api.session.CommandRef;
import io.github.ohyusu.longo.api.wire.WireScalars;
import io.github.ohyusu.longo.protocol.json.RawJsonDocument;
import io.github.ohyusu.longo.protocol.json.RawJsonValue;
import io.github.ohyusu.longo.protocol.json.StrictJsonReader;
import io.github.ohyusu.longo.protocol.json.WireDecodeException;
import java.util.ArrayList;
import java.util.List;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.function.Function;

/**
 * Strict reading of an error envelope as unverified structural statements.
 *
 * <p>This unstable first-party reader verifies syntax, version, fields and the
 * selected known-code matrix only. It does not authenticate the authority,
 * check HTTP status or request context, construct command replies, establish
 * non-admission or perform a recovery action. Existing verified receipts must
 * not be downgraded by any result or failure of this reader.</p>
 * @hidden
 */
public final class ErrorEnvelopeReader {
    private static final Set<String> NO_FIELDS = Set.of();
    private static final Set<String> ENVELOPE_FIELDS = Set.of("apiVersion", "reply", "error");
    private static final Set<String> ERROR_FIELDS = Set.of("code", "phase", "admissionKnowledge", "recovery");
    private static final Set<String> ERROR_OPTIONAL = Set.of("message", "diagnosticRef", "commandRef");
    private static final Set<String> ACTION_FIELDS = Set.of("kind");
    private static final Set<String> COMMAND_FIELDS = Set.of("scope", "commandId");

    private ErrorEnvelopeReader() {
    }

    /**
     * Reads one complete original body under an explicit byte bound.
     *
     * @param bytes complete original strict UTF-8 JSON, copied by the syntax reader
     * @param maxBytes positive bound, at most StrictJsonReader.MAX_SUPPORTED_BYTES
     * @return immutable error statements without authority or rejection proof
     * @throws ErrorReadException when syntax, structure or the selected contract fails
     * @throws IllegalArgumentException when the requested byte bound is unsupported
     */
    public static DecodedError read(byte[] bytes, int maxBytes) {
        RawJsonDocument document;
        try {
            document = StrictJsonReader.read(bytes, maxBytes);
        } catch (WireDecodeException failure) {
            throw new ErrorReadException(
                    failure.reason() == WireDecodeException.Reason.BYTE_LIMIT
                    ? ErrorReadException.Reason.BYTE_LIMIT
                    : ErrorReadException.Reason.INVALID_ENVELOPE);
        }
        return read(document);
    }

    /**
     * Reads an already strictly parsed and bounded complete body.
     *
     * <p>The framing caller chooses the transport bound before constructing the
     * document. No second parsing, source normalization or authority check is
     * performed here. No unknown diagnostic extension is currently registered.</p>
     *
     * @param document complete document produced by the bounded strict reader
     * @return immutable statements and code recognition, never a command reply
     * @throws ErrorReadException when shape or the selected code contract fails
     */
    public static DecodedError read(RawJsonDocument document) {
        Objects.requireNonNull(document, "document");
        ErrorInfo error;
        try {
            RawJsonValue.ObjectValue root = document.root();
            JsonFields.exact(root, ENVELOPE_FIELDS, NO_FIELDS);
            if (!"1".equals(JsonFields.string(JsonFields.required(root, "apiVersion")))) {
                throw new ErrorReadException(ErrorReadException.Reason.UNSUPPORTED_API_VERSION);
            }
            if (!"error".equals(JsonFields.string(JsonFields.required(root, "reply")))) {
                throw JsonFields.invalid();
            }
            error = error(JsonFields.object(JsonFields.required(root, "error")));
        } catch (CommandReadException failure) {
            throw new ErrorReadException(ErrorReadException.Reason.INVALID_ENVELOPE);
        }
        return new DecodedError(error, ErrorContractV1.validate(error));
    }

    private static ErrorInfo error(RawJsonValue.ObjectValue value) {
        JsonFields.exact(value, ERROR_FIELDS, ERROR_OPTIONAL);
        String code = opaque(JsonFields.required(value, "code"), "code");
        ErrorInfo.Phase phase = enumValue(JsonFields.required(value, "phase"), ErrorInfo.Phase::valueOf);
        ErrorInfo.AdmissionKnowledge knowledge =
                enumValue(JsonFields.required(value, "admissionKnowledge"), ErrorInfo.AdmissionKnowledge::valueOf);
        RawJsonValue.ArrayValue actions = JsonFields.array(JsonFields.required(value, "recovery"));
        if (actions.elements().size() > 8) {
            throw JsonFields.invalid();
        }
        List<RecoveryAction> recovery = new ArrayList<>(actions.elements().size());
        for (RawJsonValue raw : actions.elements()) {
            RawJsonValue.ObjectValue action = JsonFields.object(raw);
            JsonFields.exact(action, ACTION_FIELDS, NO_FIELDS);
            recovery.add(RecoveryAction.of(enumValue(JsonFields.required(action, "kind"), RecoveryAction.Kind::valueOf)));
        }
        Optional<String> message = JsonFields
            .optional(value, "message")
            .map(raw -> JsonFields.scalar(raw, text -> WireScalars.unicode(text, "message", 2_048)));
        Optional<String> diagnosticRef =
                JsonFields
            .optional(value, "diagnosticRef")
            .map(raw -> opaque(raw, "diagnosticRef"));
        Optional<CommandRef> commandRef =
                JsonFields
            .optional(value, "commandRef")
            .map(raw -> command(JsonFields.object(raw)));
        return ErrorInfo.of(code, phase, knowledge, recovery, message, diagnosticRef, commandRef);
    }

    private static CommandRef command(RawJsonValue.ObjectValue value) {
        JsonFields.exact(value, COMMAND_FIELDS, NO_FIELDS);
        return CommandRef.of(opaque(JsonFields.required(value, "scope"), "scope"),
                opaque(JsonFields.required(value, "commandId"), "commandId"));
    }

    private static String opaque(RawJsonValue value, String label) {
        return JsonFields.scalar(value, text -> WireScalars.opaqueRef(text, label));
    }

    private static <T> T enumValue(RawJsonValue raw, Function<String, T> lookup) {
        String name = JsonFields.string(raw);
        try {
            return lookup.apply(name);
        } catch (IllegalArgumentException failure) {
            throw new ErrorReadException(ErrorReadException.Reason.UNSUPPORTED_REQUIRED_SEMANTICS);
        }
    }

    /**
     * Recognition under this reader's matrix, never recognition of an authority.
     * @hidden
     */
    public enum CodeSupport {
        /**
         * The code's declared combination was checked against this version's matrix.
         */
        KNOWN,
        /**
         * The exact code is retained; all its statements and actions are diagnostic.
         */
        UNKNOWN
    }

    /**
     * Unverified statements from a successful strict read, without original bytes.
     * @hidden
     */
    public static final class DecodedError {
        private final ErrorInfo error;
        private final CodeSupport codeSupport;

        private DecodedError(ErrorInfo error, CodeSupport codeSupport) {
            this.error = error;
            this.codeSupport = codeSupport;
        }

        /**
         * Returns the unverified error statements retained by the successful strict read.
         *
         * @return immutable error statements without rejection or authority proof
         */
        public ErrorInfo error() {
            return error;
        }

        /**
         * Returns whether the declared code combination was checked by this reader's matrix.
         *
         * @return selected-matrix recognition, not authority or rejection evidence
         */
        public CodeSupport codeSupport() {
            return codeSupport;
        }

        @Override
        public String toString() {
            return "DecodedError[redacted]";
        }
    }
}
