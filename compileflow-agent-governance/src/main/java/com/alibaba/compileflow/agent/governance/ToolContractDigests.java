package com.alibaba.compileflow.agent.governance;

import com.alibaba.compileflow.agent.api.tool.EffectDescriptor;
import com.alibaba.compileflow.agent.api.tool.ToolSpec;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;

/** Canonical digests for model-visible and execution-critical tool contracts. */
public final class ToolContractDigests {

    private ToolContractDigests() {
    }

    public static String schema(ToolSpec tool) {
        return CanonicalDigests.fields(Map.of(
                "dialect", tool.schemaDialect().uri(),
                "input", tool.inputJsonSchema(),
                "output", tool.outputJsonSchema().orElse("")));
    }

    public static String effect(EffectDescriptor effect) {
        return CanonicalDigests.fields(Map.ofEntries(
                Map.entry("kind", effect.kind().name()),
                Map.entry("resultPolicy", effect.resultPolicy().name()),
                Map.entry("idempotency", effect.idempotency().name()),
                Map.entry("idempotencyField", effect.idempotencyField().orElse("")),
                Map.entry("recovery", effect.recovery().name()),
                Map.entry("reconcileTool", effect.reconcileTool().orElse("")),
                Map.entry("compensationTool", effect.compensationTool().orElse("")),
                Map.entry("risk", effect.risk().name()),
                Map.entry("approvalPolicy", effect.approvalPolicy().orElse("")),
                Map.entry("concurrencyKeyField", effect.concurrencyKeyField().orElse("")),
                Map.entry("timeout", effect.timeout().toString())));
    }

    public static String contract(ToolSpec tool) {
        List<String> capabilities = new ArrayList<>(
                tool.requiredCapabilities());
        capabilities.sort(String::compareTo);
        return CanonicalDigests.fields(Map.of(
                "name", tool.name(),
                "description", tool.description(),
                "schemaDigest", schema(tool),
                "effectDigest", effect(tool.effect()),
                "capabilities", capabilities,
                "metadata", tool.metadata()));
    }
}
