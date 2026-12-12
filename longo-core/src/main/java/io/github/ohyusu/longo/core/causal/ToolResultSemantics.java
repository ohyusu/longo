package io.github.ohyusu.longo.core.causal;

import io.github.ohyusu.longo.api.identity.MessageId;
import io.github.ohyusu.longo.api.message.AgentMessage;
import io.github.ohyusu.longo.api.message.MessageRole;
import io.github.ohyusu.longo.api.runtime.AgentResult;
import io.github.ohyusu.longo.api.runtime.RunTermination;
import io.github.ohyusu.longo.api.tool.ToolCall;
import io.github.ohyusu.longo.api.tool.ToolResult;
import io.github.ohyusu.longo.api.tool.ToolResultPayload;
import io.github.ohyusu.longo.api.validation.ApiValues;
import java.util.Map;
import java.util.Objects;

/**
 * Pure Tool-result classification shared by the first-party interpreters.
 *
 * <p>Classification never rewrites the observed result. In particular, a
 * diagnostic summary is not a replacement for the exact Tool payload committed
 * to history. Hosts retain responsibility for UNKNOWN recovery, cancellation,
 * causal commits and the completion control boundary.</p>
 */
public final class ToolResultSemantics {
    private static final int MAX_REASON = 2_048;
    private static final String ADMISSION_EXPLANATION_KEY = "runtime.result-admission.explanation";

    private ToolResultSemantics() {
    }

    /**
     * Classifies an already output-validated result without performing I/O.
     *
     * @param result exact observation, including result-admission facts
     * @param completesRun whether the exact Tool declares a completion boundary
     * @return continuation, classified stop, or an admitted text completion
     */
    public static Decision classify(ToolResult result, boolean completesRun) {
        Objects.requireNonNull(result, "result");
        if (result.disposition() == ToolResult.Disposition.STOP) {
            RunTermination termination = result.outcome() == ToolResult.Outcome.UNKNOWN
                    ? RunTermination.TOOL_OUTCOME_UNKNOWN
                    : RunTermination.TOOL_FAILURE;
            String code = result.admission() == ToolResult.ResultAdmission.REJECTED
                    ? result.admissionCode()
                    : result.outcome() == ToolResult.Outcome.SUCCEEDED ? "TOOL_STOPPED" : result.errorCode();
            return new Stop(termination, code, diagnosticSummary(result));
        }
        if (!completesRun || result.outcome() != ToolResult.Outcome.SUCCEEDED) {
            return Continue.INSTANCE;
        }
        long characters = 0;
        for (ToolResultPayload.Part part : result.payload().parts()) {
            if (!(part instanceof ToolResultPayload.Text text)) {
                return new Stop(RunTermination.TOOL_FAILURE, "TOOL_COMPLETION_NON_TEXT",
                        "A completion Tool must return a text-only final answer");
            }
            characters += text.value().length();
        }
        if (characters > AgentResult.MAX_TEXT_CHARACTERS) {
            return new Stop(RunTermination.TOOL_FAILURE, "TOOL_COMPLETION_TOO_LARGE",
                    "The completion Tool answer exceeds the final text limit");
        }
        return new Complete(result.requireTextOnly());
    }

    /**
     * Projects a bounded, non-blank diagnostic while preserving the original
     * payload at the observation boundary. Resource descriptors are never read.
     *
     * @param result exact Tool observation
     * @return bounded terminal or UNKNOWN diagnostic
     */
    public static String diagnosticSummary(ToolResult result) {
        Objects.requireNonNull(result, "result");
        if (result.admission() == ToolResult.ResultAdmission.REJECTED) {
            String explanation = result.metadata().get(ADMISSION_EXPLANATION_KEY);
            return explanation != null && !explanation.isBlank() && explanation.length() <= MAX_REASON
                    ? explanation : "Tool execution succeeded but result admission rejected its output";
        }
        StringBuilder summary = new StringBuilder();
        for (ToolResultPayload.Part part : result.payload().parts()) {
            if (part instanceof ToolResultPayload.Text text) {
                int remaining = MAX_REASON - summary.length();
                summary.append(text.value(), 0, Math.min(remaining, text.value().length()));
                if (summary.length() == MAX_REASON) {
                    break;
                }
            }
        }
        if (!summary.isEmpty() && Character.isHighSurrogate(summary.charAt(summary.length() - 1))) {
            summary.setLength(summary.length() - 1);
        }
        String text = summary.toString();
        if (!text.isBlank()) {
            return text;
        }
        return result.outcome() == ToolResult.Outcome.UNKNOWN
                ? "Tool outcome is unknown"
                : "Tool requested that automatic continuation stop";
    }

    /**
     * Constructs the Runtime-owned final message for an admitted completion.
     * This explicit Tool boundary does not invoke the model finalization gate.
     *
     * @param id Host-selected message identity, stable when replayed
     * @param call exact completing call
     * @param completion admitted text-only completion
     * @return final assistant message with causal completion metadata
     */
    public static AgentMessage completionMessage(MessageId id, ToolCall call, Complete completion) {
        Objects.requireNonNull(call, "call");
        Objects.requireNonNull(completion, "completion");
        return AgentMessage
            .builder(id, MessageRole.ASSISTANT)
            .text(completion.text())
            .metadata(Map.of("runtime.output.kind", "tool-completion", "runtime.completion.tool", call.toolName(),
                    "runtime.completion.tool-call", call.id().value()))
            .build();
    }

    /**
     * A closed result decision, independent of scheduling and persistence.
     */
    public sealed interface Decision permits Continue, Stop, Complete {
    }

    /**
     * Ordinary automatic continuation.
     */
    public enum Continue implements Decision {
        /**
         * The stateless continuation decision.
         */
        INSTANCE
    }

    /**
     * A business stop whose diagnostic can cross both terminal protocols.
     *
     * @param termination non-success Tool classification
     * @param reasonCode stable bounded code
     * @param reason bounded non-blank diagnostic
     */
    public record Stop(RunTermination termination, String reasonCode, String reason) implements Decision {
        /**
         * Validates the closed Tool-stop contract.
         *
         * @param termination non-success Tool classification
         * @param reasonCode stable bounded code
         * @param reason bounded non-blank diagnostic
         */
        public Stop {
            if (termination != RunTermination.TOOL_FAILURE && termination != RunTermination.TOOL_OUTCOME_UNKNOWN) {
                throw new IllegalArgumentException("Tool stop requires a Tool failure classification");
            }
            reasonCode = ApiValues.requireText(reasonCode, "reasonCode", 128);
            reason = ApiValues.requireText(reason, "reason", MAX_REASON);
        }
    }

    /**
     * An admitted completion at an explicit Tool boundary.
     *
     * @param text lossless text-only final answer, possibly empty
     */
    public record Complete(String text) implements Decision {
        /**
         * Validates the existing final-answer carrier limit.
         *
         * @param text lossless text-only final answer, possibly empty
         */
        public Complete {
            text = ApiValues.requireContent(text, "text", AgentResult.MAX_TEXT_CHARACTERS);
        }
    }
}
