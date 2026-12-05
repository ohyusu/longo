package io.github.ohyusu.longo.protocol.decode;

import io.github.ohyusu.longo.api.error.ErrorInfo;
import io.github.ohyusu.longo.api.error.ErrorInfo.AdmissionKnowledge;
import io.github.ohyusu.longo.api.error.ErrorInfo.Phase;
import io.github.ohyusu.longo.api.error.RecoveryAction;
import io.github.ohyusu.longo.api.error.RecoveryAction.Kind;
import java.util.Set;

/**
 * The explicitly selected first-version statement matrix, not authority evidence.
 */
final class ErrorContractV1 {
    private static final Rule DECODE =
            rule(Phase.DECODE, AdmissionKnowledge.NOT_ACCEPTED_THIS_ATTEMPT, Kind.CORRECT_REQUEST, Kind.LOOKUP_ORIGINAL);
    private static final Rule AUTHENTICATE =
            rule(Phase.AUTHENTICATE, AdmissionKnowledge.UNDISCLOSED, Kind.RESTORE_PERMISSION, Kind.LOOKUP_ORIGINAL);
    private static final Rule AUTHORIZE =
            rule(Phase.AUTHORIZE, AdmissionKnowledge.UNDISCLOSED, Kind.RESTORE_PERMISSION, Kind.LOOKUP_ORIGINAL);
    private static final Rule RESOLVE = rule(Phase.RESOLVE, AdmissionKnowledge.UNDISCLOSED, Kind.CORRECT_REQUEST,
            Kind.RESTORE_PERMISSION, Kind.LOOKUP_ORIGINAL);
    private static final Rule CONFLICT =
            rule(Phase.MATCH, AdmissionKnowledge.KEY_OCCUPIED_BY_OTHER_INTENT, Kind.LOOKUP_ORIGINAL);
    private static final Rule ADMIT =
            rule(Phase.ADMIT, AdmissionKnowledge.NOT_ACCEPTED_THIS_ATTEMPT, Kind.CORRECT_REQUEST, Kind.LOOKUP_ORIGINAL);
    private static final Rule MATERIAL = rule(Phase.ADMIT, AdmissionKnowledge.NOT_ACCEPTED_THIS_ATTEMPT,
            Kind.RESTORE_EXACT_MATERIAL, Kind.LOOKUP_ORIGINAL, Kind.RESEND_ORIGINAL_IF_AUTHORIZED_AND_COVERED);
    private static final Rule CAPACITY = rule(Phase.ADMIT, AdmissionKnowledge.NOT_ACCEPTED_THIS_ATTEMPT,
            Kind.LOOKUP_ORIGINAL, Kind.RESEND_ORIGINAL_IF_AUTHORIZED_AND_COVERED);
    private static final Rule INTENT_VERSION = rule(Phase.MATCH, AdmissionKnowledge.UNDETERMINED,
            Kind.RESTORE_EXACT_MATERIAL, Kind.LOOKUP_ORIGINAL, Kind.RESEND_ORIGINAL_IF_AUTHORIZED_AND_COVERED);
    private static final Rule UNCERTAIN = new Rule(Set.of(Phase.COMMIT, Phase.UNKNOWN), AdmissionKnowledge.UNDETERMINED,
            Set.of(Kind.LOOKUP_ORIGINAL, Kind.RESEND_ORIGINAL_IF_AUTHORIZED_AND_COVERED));
    private static final Rule COVERAGE =
            rule(Phase.LOOKUP, AdmissionKnowledge.COVERAGE_UNAVAILABLE, Kind.LOOKUP_ORIGINAL);
    private static final Rule OBSERVE = rule(Phase.OBSERVE, AdmissionKnowledge.UNDETERMINED, Kind.NEW_SNAPSHOT);
    private static final Rule VIEW =
            rule(Phase.OBSERVE, AdmissionKnowledge.UNDETERMINED, Kind.NEW_SNAPSHOT, Kind.RESTORE_PERMISSION);

    private ErrorContractV1() {
    }

    static ErrorEnvelopeReader.CodeSupport validate(ErrorInfo error) {
        Rule rule = switch (error.code()) {
            case "INVALID_JSON", "INVALID_REQUEST", "REQUEST_TOO_LARGE", "JSON_REQUIRED" -> DECODE;
            case "UNAUTHENTICATED" -> AUTHENTICATE;
            case "FORBIDDEN" -> AUTHORIZE;
            case "NOT_FOUND" -> RESOLVE;
            case "COMMAND_CONFLICT" -> CONFLICT;
            case "PRECONDITION_FAILED", "SESSION_NEW_WORK_CLOSED", "SESSION_SEALED", "TARGET_NOT_ACTIONABLE",
                    "TARGET_TERMINAL", "ALREADY_RELEASED", "ALREADY_NEW_WORK_CLOSED", "ALREADY_SEALED", "REQUIRED_GUARANTEE_UNSUPPORTED",
                    "INTERACTION_ALREADY_DECIDED", "INTERACTION_REVISION_CONFLICT", "INTERACTION_PREPARED_CALL_MISMATCH" -> ADMIT;
            case "MATERIAL_UNAVAILABLE" -> MATERIAL;
            // SERVICE_UNAVAILABLE is reserved for the initial lifecycle gate, before authority invocation.
            // It says nothing about an earlier attempt with the same original key.
            case "COMMAND_CAPACITY", "SERVICE_UNAVAILABLE" -> CAPACITY;
            case "INTENT_VERSION_UNAVAILABLE" -> INTENT_VERSION;
            case "ADMISSION_UNCONFIRMED", "INTERNAL_ERROR" -> UNCERTAIN;
            case "SCOPE_UNAVAILABLE", "RECEIPT_EXPIRED" -> COVERAGE;
            case "SNAPSHOT_EXPIRED", "CURSOR_EXPIRED", "CURSOR_GAP", "INVALID_CURSOR", "OBSERVATION_CAPACITY",
                    "OBSERVATION_UNAVAILABLE" -> OBSERVE;
            case "VIEW_CHANGED" -> VIEW;
            default -> null;
        };
        if (rule == null) {
            // Even recognized action kinds stay diagnostic for an unknown code.
            return ErrorEnvelopeReader.CodeSupport.UNKNOWN;
        }
        if (!rule.phases().contains(error.phase()) || rule.knowledge() != error.admissionKnowledge()) {
            throw inconsistent();
        }
        for (RecoveryAction action : error.recovery()) {
            Kind kind = action.kind();
            if (kind != Kind.MANUAL_RECONCILIATION && kind != Kind.DO_NOT_AUTOMATICALLY_RETRY
                    && !rule.actions().contains(kind)) {
                throw inconsistent();
            }
        }
        // Recognition is statement consistency only. In particular, permitting
        // conditional RESEND never checks its conditions or triggers a resend.
        return ErrorEnvelopeReader.CodeSupport.KNOWN;
    }

    private static Rule rule(Phase phase, AdmissionKnowledge knowledge, Kind... actions) {
        return new Rule(Set.of(phase), knowledge, Set.of(actions));
    }

    private static ErrorReadException inconsistent() {
        return new ErrorReadException(ErrorReadException.Reason.INCONSISTENT_ERROR);
    }

    private record Rule(Set<Phase> phases, AdmissionKnowledge knowledge, Set<Kind> actions) {}
}
