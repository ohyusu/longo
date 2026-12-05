package io.github.ohyusu.longo.api.tool;

import io.github.ohyusu.longo.api.validation.ApiValues;
import java.util.Objects;

/**
 * Runtime-owned causal facts attached to a committed Tool-result message.
 * Application and Provider metadata remain separate and must not override
 * these facts.
 *
 * @param toolName exact invoked Tool name
 * @param outcome authoritative execution outcome
 * @param admission runtime result-admission decision
 * @param disposition authoritative loop disposition
 * @param errorCode stable error code, empty only for success
 * @param admissionCode stable admission rejection code, otherwise empty
 */
public record ToolResultFact(String toolName, ToolResult.Outcome outcome, ToolResult.ResultAdmission admission,
        ToolResult.Disposition disposition, String errorCode, String admissionCode) {
    /**
     * Validates the same outcome laws as {@link ToolResult}.
     *
     * @param toolName exact invoked Tool name
     * @param outcome authoritative execution outcome
     * @param admission runtime result-admission decision
     * @param disposition authoritative loop disposition
     * @param errorCode stable error code, empty only for success
     * @param admissionCode stable admission rejection code, otherwise empty
     */
    public ToolResultFact {
        toolName = ApiValues.requireText(toolName, "toolName", 256);
        outcome = Objects.requireNonNull(outcome, "outcome");
        admission = Objects.requireNonNull(admission, "admission");
        disposition = Objects.requireNonNull(disposition, "disposition");
        errorCode = ApiValues.requireContent(errorCode, "errorCode", 128);
        admissionCode = ApiValues.requireContent(admissionCode, "admissionCode", 128);
        if (outcome == ToolResult.Outcome.SUCCEEDED && !errorCode.isEmpty()) {
            throw new IllegalArgumentException("Successful Tool-result facts cannot contain an errorCode");
        }
        if (outcome != ToolResult.Outcome.SUCCEEDED && errorCode.isBlank()) {
            throw new IllegalArgumentException("Failed Tool-result facts require a stable errorCode");
        }
        if (outcome != ToolResult.Outcome.SUCCEEDED && admission != ToolResult.ResultAdmission.NOT_APPLICABLE) {
            throw new IllegalArgumentException("Only successful Tool-result facts have result admission");
        }
        if (admission == ToolResult.ResultAdmission.REJECTED && admissionCode.isBlank()) {
            throw new IllegalArgumentException("Rejected Tool-result facts require an admissionCode");
        }
        if (admission != ToolResult.ResultAdmission.REJECTED && !admissionCode.isEmpty()) {
            throw new IllegalArgumentException("Only rejected Tool-result facts may contain an admissionCode");
        }
        if (admission == ToolResult.ResultAdmission.REJECTED && disposition != ToolResult.Disposition.STOP) {
            throw new IllegalArgumentException("Rejected Tool-result facts must stop automatic continuation");
        }
        if (outcome == ToolResult.Outcome.UNKNOWN && disposition != ToolResult.Disposition.STOP) {
            throw new IllegalArgumentException("Unknown Tool-result facts must stop automatic continuation");
        }
    }

    /**
     * Creates a fact without a result-admission decision.
     *
     * @param toolName exact invoked Tool name
     * @param outcome authoritative execution outcome
     * @param disposition authoritative loop disposition
     * @param errorCode stable execution error code
     */
    public ToolResultFact(String toolName, ToolResult.Outcome outcome, ToolResult.Disposition disposition,
            String errorCode) {
        this(toolName, outcome, ToolResult.ResultAdmission.NOT_APPLICABLE, disposition, errorCode, "");
    }

    /**
     * Creates the precise message fact for one Tool handler result.
     *
     * @param toolName exact invoked Tool name
     * @param result committed handler result
     * @return immutable causal fact for the committed Tool-result message
     */
    public static ToolResultFact from(String toolName, ToolResult result) {
        Objects.requireNonNull(result, "result");
        return new ToolResultFact(toolName, result.outcome(), result.admission(), result.disposition(),
                result.errorCode(), result.admissionCode());
    }
}
