package io.github.ohyusu.longo.api.tool;

import io.github.ohyusu.longo.api.validation.ApiValues;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.LinkedHashMap;

/**
 * Result returned by a tool handler. A successful result may retain separate
 * human-readable content and canonical JSON; the runner validates JSON syntax
 * and any declared Tool output schema before transcript commit.
 */
public final class ToolResult {
    /** Internal metadata key carrying the bounded result-admission explanation. */
    private static final String ADMISSION_EXPLANATION_KEY = "runtime.result-admission.explanation";
    private final Outcome outcome;
    private final ResultAdmission admission;
    private final Disposition disposition;
    private final ToolResultPayload payload;
    private final String errorCode;
    private final String admissionCode;
    private final Map<String, String> metadata;

    /**
     * Validates that outcome, disposition, error and structured-output facts
     * agree.
     *
     * @param outcome authoritative fact about this handler attempt
     * @param admission runtime decision about consumption of a successful result
     * @param disposition whether the Agent loop may continue after observation
     * @param payload bounded Tool-owned result payload
     * @param errorCode stable code; empty only for success
     * @param admissionCode stable result-admission rejection code, otherwise empty
     * @param metadata bounded non-secret result facts
     */
    private ToolResult(Outcome outcome, ResultAdmission admission, Disposition disposition, ToolResultPayload payload,
            String errorCode, String admissionCode, Map<String, String> metadata) {
        Objects.requireNonNull(outcome, "outcome");
        Objects.requireNonNull(admission, "admission");
        Objects.requireNonNull(disposition, "disposition");
        Objects.requireNonNull(payload, "payload");
        errorCode = ApiValues.requireContent(errorCode, "errorCode", 128);
        admissionCode = ApiValues.requireContent(admissionCode, "admissionCode", 128);
        metadata = ApiValues.immutableStringMap(metadata, "metadata");
        if (outcome == Outcome.SUCCEEDED && !errorCode.isEmpty()) {
            throw new IllegalArgumentException("Successful tool results cannot contain an errorCode");
        }
        if (outcome != Outcome.SUCCEEDED && errorCode.isBlank()) {
            throw new IllegalArgumentException("Failed tool results require a stable errorCode");
        }
        if (outcome != Outcome.SUCCEEDED && payload.structuredJson().isPresent()) {
            throw new IllegalArgumentException("Only successful tool results may contain structured JSON");
        }
        if (outcome != Outcome.SUCCEEDED && admission != ResultAdmission.NOT_APPLICABLE) {
            throw new IllegalArgumentException("Only successful Tool results have a result-admission decision");
        }
        if (admission == ResultAdmission.REJECTED && admissionCode.isBlank()) {
            throw new IllegalArgumentException("Rejected Tool results require an admissionCode");
        }
        if (admission != ResultAdmission.REJECTED && !admissionCode.isEmpty()) {
            throw new IllegalArgumentException("Only rejected Tool results may contain an admissionCode");
        }
        if (admission == ResultAdmission.REJECTED && disposition != Disposition.STOP) {
            throw new IllegalArgumentException("Rejected Tool results must stop automatic continuation");
        }
        if (outcome == Outcome.UNKNOWN && disposition != Disposition.STOP) {
            throw new IllegalArgumentException("Unknown Tool outcomes must stop automatic continuation");
        }
        this.outcome = outcome;
        this.admission = admission;
        this.disposition = disposition;
        this.payload = payload;
        this.errorCode = errorCode;
        this.admissionCode = admissionCode;
        this.metadata = metadata;
    }

    /**
     * Creates an unstructured result.
     *
     * @param outcome authoritative fact about this handler attempt
     * @param disposition whether the Agent loop may continue after observation
     * @param content bounded human-readable result or failure detail
     * @param errorCode stable code; empty only for success
     * @param metadata bounded non-secret result facts
     */
    public ToolResult(Outcome outcome, Disposition disposition, String content, String errorCode,
            Map<String, String> metadata) {
        this(outcome, ResultAdmission.NOT_APPLICABLE, disposition, ToolResultPayload.text(content), errorCode, "",
                metadata);
    }

    /**
     * Creates a result with optional structured JSON before runtime result admission.
     *
     * @param outcome authoritative fact about this handler attempt
     * @param disposition whether the Agent loop may continue
     * @param content bounded result content
     * @param errorCode execution failure code, empty for success
     * @param metadata bounded result facts
     * @param structuredJson optional structured representation
     */
    public ToolResult(Outcome outcome, Disposition disposition, String content, String errorCode,
            Map<String, String> metadata, Optional<String> structuredJson) {
        this(outcome, ResultAdmission.NOT_APPLICABLE, disposition,
                structuredJson
                    .map(value -> ToolResultPayload.structured(content, value))
                    .orElseGet(() -> ToolResultPayload.text(content)), errorCode, "", metadata);
    }

    /**
     * Creates an exact Tool result from a narrow payload.
     *
     * @param outcome authoritative handler-attempt fact
     * @param disposition automatic-continuation decision
     * @param payload exact Tool-owned payload
     * @param errorCode stable failure code, empty for success
     * @param metadata bounded non-secret result facts
     * @return immutable Tool result
     */
    public static ToolResult of(Outcome outcome, Disposition disposition, ToolResultPayload payload, String errorCode,
            Map<String, String> metadata) {
        return new ToolResult(outcome, ResultAdmission.NOT_APPLICABLE, disposition, payload, errorCode, "", metadata);
    }

    /**
     * Reconstructs exact result and admission facts from a trusted versioned codec.
     *
     * @param outcome authoritative handler-attempt fact
     * @param admission runtime result-admission fact
     * @param disposition automatic-continuation fact
     * @param payload exact Tool-owned payload
     * @param errorCode execution error code
     * @param admissionCode result-admission error code
     * @param metadata bounded non-causal metadata
     * @return validated exact result
     */
    public static ToolResult restore(Outcome outcome, ResultAdmission admission, Disposition disposition,
            ToolResultPayload payload, String errorCode, String admissionCode, Map<String, String> metadata) {
        return new ToolResult(outcome, admission, disposition, payload, errorCode, admissionCode, metadata);
    }

    /**
     * Creates a successful text result.
     *
     * @param content human-readable result
     * @return successful result without structured JSON
     */
    public static ToolResult success(String content) {
        return new ToolResult(Outcome.SUCCEEDED, Disposition.CONTINUE, content, "", Map.of());
    }

    /**
     * Creates a successful result with human-readable and canonical JSON forms.
     *
     * @param content human-readable result
     * @param structuredJson canonical JSON result
     * @return successful structured result
     */
    public static ToolResult successStructured(String content, String structuredJson) {
        return new ToolResult(Outcome.SUCCEEDED, Disposition.CONTINUE, content, "", Map.of(),
                Optional.of(structuredJson));
    }

    /**
     * Records that a successful handler result passed its declared output schema.
     *
     * @param result authoritative successful handler result
     * @return result with an accepted admission decision
     */
    public static ToolResult accepted(ToolResult result) {
        Objects.requireNonNull(result, "result");
        if (result.outcome != Outcome.SUCCEEDED) {
            throw new IllegalArgumentException("Only successful Tool results can be admitted");
        }
        return new ToolResult(result.outcome, ResultAdmission.ACCEPTED, result.disposition, result.payload,
                result.errorCode, "", result.metadata);
    }

    /**
     * Rejects model consumption of a successful handler result without rewriting its execution outcome.
     *
     * @param result authoritative successful handler result
     * @param admissionCode stable result-admission failure code
     * @param explanation bounded rejection explanation
     * @return successful execution fact with rejected admission and stopped continuation
     */
    public static ToolResult rejected(ToolResult result, String admissionCode, String explanation) {
        Objects.requireNonNull(result, "result");
        if (result.outcome != Outcome.SUCCEEDED) {
            throw new IllegalArgumentException("Only successful Tool results can be rejected by result admission");
        }
        String exactExplanation = ApiValues.requireNonBlankContent(explanation, "explanation", 2_048);
        Map<String, String> metadata = new LinkedHashMap<>(result.metadata);
        // The explanation is optional diagnostics. Never evict or overwrite a
        // handler fact, or turn a successful effect into a failed one for lack of space.
        if (!metadata.containsKey(ADMISSION_EXPLANATION_KEY)) {
            metadata.put(ADMISSION_EXPLANATION_KEY, exactExplanation);
            try {
                ApiValues.immutableStringMap(metadata, "metadata");
            } catch (IllegalArgumentException full) {
                metadata = result.metadata;
            }
        }
        return new ToolResult(Outcome.SUCCEEDED, ResultAdmission.REJECTED, Disposition.STOP,
                result.payload, "", admissionCode, metadata);
    }

    /**
     * Creates a successful result whose canonical JSON is also its content.
     *
     * @param structuredJson canonical JSON result
     * @return successful structured result
     */
    public static ToolResult successJson(String structuredJson) {
        return successStructured(structuredJson, structuredJson);
    }

    /**
     * Creates known failure feedback that is committed to the transcript.
     * The Agent loop continues so the model can correct its next action; this
     * result never asks the runtime to repeat the same invocation implicitly.
     *
     * @param code stable failure code
     * @param content human-readable failure detail
     * @return known failure feedback
     */
    public static ToolResult failure(String code, String content) {
        return new ToolResult(Outcome.KNOWN_FAILURE, Disposition.CONTINUE, content, code, Map.of());
    }

    /**
     * Creates a known terminal failure.
     *
     * @param code stable failure code
     * @param content human-readable failure detail
     * @return terminal failure result
     */
    public static ToolResult terminalFailure(String code, String content) {
        return new ToolResult(Outcome.KNOWN_FAILURE, Disposition.STOP, content, code, Map.of());
    }

    /**
     * Creates an outcome whose external effect cannot be proven.
     *
     * @param code stable failure code
     * @param content human-readable uncertainty detail
     * @return unknown-outcome result
     */
    public static ToolResult unknown(String code, String content) {
        return new ToolResult(Outcome.UNKNOWN, Disposition.STOP, content, code, Map.of());
    }

    /**
     * {@return authoritative handler-attempt outcome}
     */
    public Outcome outcome() {
        return outcome;
    }

    /**
     * {@return runtime result-admission decision}
     */
    public ResultAdmission admission() {
        return admission;
    }

    /**
     * {@return automatic-continuation disposition}
     */
    public Disposition disposition() {
        return disposition;
    }

    /**
     * {@return narrow Tool-owned payload}
     */
    public ToolResultPayload payload() {
        return payload;
    }

    /**
     * {@return exact text only when no resource content would be lost}
     * @throws IllegalStateException for a resource-bearing payload
     */
    public String requireTextOnly() {
        return payload.requireTextOnly();
    }

    /**
     * {@return stable failure code, empty for success}
     */
    public String errorCode() {
        return errorCode;
    }

    /**
     * {@return stable result-admission code, empty unless rejected}
     */
    public String admissionCode() {
        return admissionCode;
    }

    /**
     * {@return immutable bounded result metadata}
     */
    public Map<String, String> metadata() {
        return metadata;
    }

    /**
     * {@return optional exact structured JSON beside presentation content}
     */
    public Optional<String> structuredJson() {
        return payload.structuredJson();
    }

    @Override
    public boolean equals(Object other) {
        return this == other
                || other instanceof ToolResult that && outcome == that.outcome && admission == that.admission
                && disposition == that.disposition && payload.equals(that.payload) && errorCode.equals(that.errorCode)
                && admissionCode.equals(that.admissionCode) && metadata.equals(that.metadata);
    }

    @Override
    public int hashCode() {
        return Objects.hash(outcome, admission, disposition, payload, errorCode, admissionCode, metadata);
    }

    @Override
    public String toString() {
        return "ToolResult[outcome=" + outcome + ", admission=" + admission + ", disposition=" + disposition
                + ", payloadParts=" + payload.parts().size() + ", errorCode=" + errorCode + ", admissionCode="
                + admissionCode + ", metadataEntries=" + metadata.size() + ", structured="
                + payload.structuredJson().isPresent() + ']';
    }

    /**
     * Authoritative business fact produced by exactly one handler attempt.
     *
     * <p>The fact is scoped to the concrete Tool's documented completion boundary. It does not by
     * itself assert OS isolation, exclude concurrent external actors, or strengthen the
     * tool-specific evidence returned in content/metadata.</p>
     */
    public enum Outcome {
        /**
         * The attempt reached its documented success boundary with a known outcome.
         */
        SUCCEEDED,
        /**
         * The attempt is known not to have reached its documented success boundary.
         */
        KNOWN_FAILURE,
        /**
         * The outcome at the documented effect boundary cannot currently be proven.
         */
        UNKNOWN
    }

    /**
     * Runtime decision about whether a successful handler result may be consumed by the Agent.
     */
    public enum ResultAdmission {
        /**
         * No declared result schema required a decision.
         */
        NOT_APPLICABLE,
        /**
         * The result satisfied its declared output contract.
         */
        ACCEPTED,
        /**
         * Execution succeeded, but the returned representation violated its output contract.
         */
        REJECTED
    }

    /**
     * Agent-loop action after the result is committed as an observation.
     */
    public enum Disposition {
        /**
         * The model may observe the result and choose its next action.
         */
        CONTINUE,
        /**
         * Automatic model continuation must stop at this result.
         */
        STOP
    }
}
