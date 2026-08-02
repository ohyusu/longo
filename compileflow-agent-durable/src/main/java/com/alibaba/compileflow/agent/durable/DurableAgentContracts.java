package com.alibaba.compileflow.agent.durable;

import com.alibaba.compileflow.agent.api.tool.EffectDescriptor;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.HexFormat;

/** Canonical contract framing shared by Durable Agent boundaries. */
final class DurableAgentContracts {

    private DurableAgentContracts() {
    }

    static String digest(String value) {
        try {
            return HexFormat.of().formatHex(
                    MessageDigest.getInstance("SHA-256")
                            .digest(value.getBytes(StandardCharsets.UTF_8)));
        } catch (NoSuchAlgorithmException impossible) {
            throw new IllegalStateException(
                    "SHA-256 is required by Java", impossible);
        }
    }

    static void append(
            StringBuilder output, String name, String value) {
        output.append(name.length())
                .append(':')
                .append(name)
                .append('=')
                .append(value.length())
                .append(':')
                .append(value)
                .append('\n');
    }

    static void appendEffect(
            StringBuilder output,
            String prefix,
            EffectDescriptor effect) {
        append(output, prefix + ".kind", effect.kind().name());
        append(output, prefix + ".resultPolicy", effect.resultPolicy().name());
        append(output, prefix + ".idempotency", effect.idempotency().name());
        append(
                output,
                prefix + ".idempotencyField",
                effect.idempotencyField().orElse(""));
        append(output, prefix + ".recovery", effect.recovery().name());
        append(
                output,
                prefix + ".reconcileTool",
                effect.reconcileTool().orElse(""));
        append(
                output,
                prefix + ".compensationTool",
                effect.compensationTool().orElse(""));
        append(output, prefix + ".risk", effect.risk().name());
        append(
                output,
                prefix + ".approvalPolicy",
                effect.approvalPolicy().orElse(""));
        append(
                output,
                prefix + ".concurrencyKeyField",
                effect.concurrencyKeyField().orElse(""));
        append(output, prefix + ".timeout", effect.timeout().toString());
    }
}
