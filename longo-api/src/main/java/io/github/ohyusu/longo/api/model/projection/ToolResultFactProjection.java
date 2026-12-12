package io.github.ohyusu.longo.api.model.projection;

import java.util.Map;
import io.github.ohyusu.longo.api.tool.ToolResult;
import io.github.ohyusu.longo.api.message.AgentMessage;
import io.github.ohyusu.longo.api.tool.ToolResultFact;
import java.util.Objects;

/**
 * First-party provider-neutral rendering of runtime-owned Tool-result facts.
 *
 * <p>This is an internal cross-adapter bridge, not a supported application API.
 * It renders only the typed fact; Tool-owned payload and non-causal metadata
 * cannot replace it. The result is a Provider-view addition and must never be
 * written back to the source message, payload or content digest. Native
 * projections carry this header before admitted payloads. Rejected
 * payloads remain in the journal and are withheld from the model.</p>
 *
 * <p>The fact's existing field bounds keep the header below 4096 characters.
 * JSON string escapes preserve every Java UTF-16 code unit without tightening
 * the source fact's text domain. This rendering exposes the runtime's facts;
 * it does not prove that a model will follow them.</p>
 *
 * @hidden
 */
public final class ToolResultFactProjection {
    private static final char[] HEX = "0123456789abcdef".toCharArray();

    /**
     * Returns a provider-safe view of this message, preserving the original
     * Tool identity and decision without carrying rejected data or diagnostics.
     *
     * @param message source observation
     * @return original message or a runtime-owned rejection notice
     */
    public static AgentMessage forProvider(AgentMessage message) {
        ToolResultFact fact = message.toolResult().orElse(null);
        if (fact == null || fact.admission() != ToolResult.ResultAdmission.REJECTED) {
            return message;
        }
        return AgentMessage.tool(message.id(), message.inResponseTo().orElseThrow(),
                "The tool executed successfully but its output was rejected (" + fact.admissionCode()
                        + "). The payload is withheld. Do not repeat the operation.", fact, Map.of());
    }

    private ToolResultFactProjection() {
    }

    /**
     * Renders the bounded runtime facts before native payload parts.
     *
     * @param fact exact runtime-owned causal fact
     * @return deterministic versioned facts and a payload boundary label
     */
    public static String header(ToolResultFact fact) {
        Objects.requireNonNull(fact, "fact");
        StringBuilder text = new StringBuilder(384);
        text.append("[CompileFlow tool result facts v1]\n{\"toolName\":");
        string(text, fact.toolName());
        text.append(",\"outcome\":");
        string(text, fact.outcome().name());
        text.append(",\"admission\":");
        string(text, fact.admission().name());
        text.append(",\"disposition\":");
        string(text, fact.disposition().name());
        text.append(",\"errorCode\":");
        string(text, fact.errorCode());
        text.append(",\"admissionCode\":");
        string(text, fact.admissionCode());
        return text.append("}\n[Tool-owned output follows]").toString();
    }

    /**
     * Adds runtime facts to an adapter's existing exact text projection.
     *
     * @param fact exact runtime-owned causal fact
     * @param exactBody adapter-selected payload text, without parsing or normalization
     * @return facts followed by the original text as an unchanged suffix
     */
    public static String text(ToolResultFact fact, String exactBody) {
        return header(fact) + '\n' + Objects.requireNonNull(exactBody, "exactBody");
    }

    private static void string(StringBuilder target, String value) {
        target.append('"');
        for (int index = 0; index < value.length(); index++) {
            char unit = value.charAt(index);
            switch (unit) {
                case '"' -> target.append("\\\"");
                case '\\' -> target.append("\\\\");
                case '\b' -> target.append("\\b");
                case '\f' -> target.append("\\f");
                case '\n' -> target.append("\\n");
                case '\r' -> target.append("\\r");
                case '\t' -> target.append("\\t");
                default -> {
                    if (unit < 0x20 || Character.isSurrogate(unit) || unit == 0x2028 || unit == 0x2029) {
                        target.append("\\u");
                        target.append(HEX[(unit >>> 12) & 0xf]);
                        target.append(HEX[(unit >>> 8) & 0xf]);
                        target.append(HEX[(unit >>> 4) & 0xf]);
                        target.append(HEX[unit & 0xf]);
                    } else {
                        target.append(unit);
                    }
                }
            }
        }
        target.append('"');
    }
}
