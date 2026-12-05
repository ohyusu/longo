package io.github.ohyusu.longo.api.error;

import io.github.ohyusu.longo.api.session.CommandRef;
import io.github.ohyusu.longo.api.wire.WireScalars;
import java.util.ArrayList;
import java.util.List;
import java.util.Objects;
import java.util.Optional;

/**
 * An immutable structural error statement with no authority established.
 *
 * <p>This unstable first-party value validates fields only, not the selected
 * protocol's code matrix. Its knowledge and recovery fields are statements by
 * an unverified source until a consumer independently verifies that source
 * and the operation context. Construction cannot prove non-admission.</p>
 */
public final class ErrorInfo {
    private final String code;
    private final Phase phase;
    private final AdmissionKnowledge admissionKnowledge;
    private final List<RecoveryAction> recovery;
    private final Optional<String> message;
    private final Optional<String> diagnosticRef;
    private final Optional<CommandRef> commandRef;

    private ErrorInfo(String code, Phase phase, AdmissionKnowledge admissionKnowledge, List<RecoveryAction> recovery,
            Optional<String> message, Optional<String> diagnosticRef, Optional<CommandRef> commandRef) {
        this.code = WireScalars.opaqueRef(code, "code");
        this.phase = Objects.requireNonNull(phase, "phase");
        this.admissionKnowledge = Objects.requireNonNull(admissionKnowledge, "admissionKnowledge");
        Objects.requireNonNull(recovery, "recovery");
        if (recovery.size() > 8) {
            throw new IllegalArgumentException("Recovery descriptions exceed their limit");
        }
        List<RecoveryAction> copy = new ArrayList<>();
        for (RecoveryAction action : recovery) {
            if (copy.size() == 8) {
                throw new IllegalArgumentException("Recovery descriptions exceed their limit");
            }
            copy.add(Objects.requireNonNull(action, "recovery action"));
        }
        this.recovery = List.copyOf(copy);
        this.message = Objects
            .requireNonNull(message, "message")
            .map(text -> WireScalars.unicode(text, "message", 2_048));
        this.diagnosticRef = Objects
            .requireNonNull(diagnosticRef, "diagnosticRef")
            .map(text -> WireScalars.opaqueRef(text, "diagnosticRef"));
        this.commandRef = Objects.requireNonNull(commandRef, "commandRef");
    }

    /**
     * Creates an error statement after structural checks only.
     *
     * @param code exact opaque code, including an unrecognized code
     * @param phase declared operation phase
     * @param admissionKnowledge declared knowledge, not verified by construction
     * @param recovery at most eight descriptions, preserving order and duplicates
     * @param message optional exact human-readable text, at most 2048 Unicode scalars
     * @param diagnosticRef optional opaque diagnostic reference
     * @param commandRef optional complete command reference, without existence proof
     * @return immutable error statement
     */
    public static ErrorInfo of(String code, Phase phase, AdmissionKnowledge admissionKnowledge,
            List<RecoveryAction> recovery, Optional<String> message, Optional<String> diagnosticRef,
            Optional<CommandRef> commandRef) {
        return new ErrorInfo(code, phase, admissionKnowledge, recovery, message, diagnosticRef, commandRef);
    }

    /**
     * {@return exact code without inferred fallback semantics}
     */
    public String code() {
        return code;
    }

    /**
     * {@return declared operation phase}
     */
    public Phase phase() {
        return phase;
    }

    /**
     * {@return declared knowledge, not evidence of admission or non-admission}
     */
    public AdmissionKnowledge admissionKnowledge() {
        return admissionKnowledge;
    }

    /**
     * {@return immutable descriptions in their original order, including duplicates}
     */
    public List<RecoveryAction> recovery() {
        return recovery;
    }

    /**
     * {@return optional exact human-readable message, never a machine discriminator}
     */
    public Optional<String> message() {
        return message;
    }

    /**
     * {@return optional opaque diagnostic reference}
     */
    public Optional<String> diagnosticRef() {
        return diagnosticRef;
    }

    /**
     * {@return optional complete command reference, without existence proof}
     */
    public Optional<CommandRef> commandRef() {
        return commandRef;
    }

    @Override
    public boolean equals(Object other) {
        return this == other
                || other instanceof ErrorInfo that && code.equals(that.code) && phase == that.phase
                && admissionKnowledge == that.admissionKnowledge && recovery.equals(that.recovery)
                && message.equals(that.message) && diagnosticRef.equals(that.diagnosticRef)
                && commandRef.equals(that.commandRef);
    }

    @Override
    public int hashCode() {
        return Objects.hash(code, phase, admissionKnowledge, recovery, message, diagnosticRef, commandRef);
    }

    @Override
    public String toString() {
        return "ErrorInfo[redacted]";
    }

    /**
     * Declared operation phase; an unknown wire value is not mapped to UNKNOWN.
     */
    public enum Phase {
        /**
         * Body decoding.
         */
        DECODE,
        /**
         * Identity authentication.
         */
        AUTHENTICATE,
        /**
         * Current permission checks.
         */
        AUTHORIZE,
        /**
         * Target resolution.
         */
        RESOLVE,
        /**
         * Original-key intent matching.
         */
        MATCH,
        /**
         * New command admission checks.
         */
        ADMIT,
        /**
         * Admission transaction completion.
         */
        COMMIT,
        /**
         * Original command lookup.
         */
        LOOKUP,
        /**
         * Read-only observation.
         */
        OBSERVE,
        /**
         * The source explicitly reports its phase as unknown.
         */
        UNKNOWN
    }

    /**
     * Knowledge declared by the source, independently of verified receipt facts.
     */
    public enum AdmissionKnowledge {
        /**
         * Declares this attempt was not accepted; says nothing about earlier attempts.
         */
        NOT_ACCEPTED_THIS_ATTEMPT,
        /**
         * Declares absence at a read cut; does not rule out an in-flight attempt.
         */
        NOT_ACCEPTED_AT_READ,
        /**
         * Declares the original key belongs to a different intent.
         */
        KEY_OCCUPIED_BY_OTHER_INTENT,
        /**
         * Withholds admission information.
         */
        UNDISCLOSED,
        /**
         * Admission information remains undetermined.
         */
        UNDETERMINED,
        /**
         * Required receipt coverage is unavailable.
         */
        COVERAGE_UNAVAILABLE
    }
}
