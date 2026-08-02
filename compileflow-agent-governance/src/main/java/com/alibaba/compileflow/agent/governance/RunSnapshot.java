package com.alibaba.compileflow.agent.governance;

import com.alibaba.compileflow.agent.api.Agent;
import com.alibaba.compileflow.agent.api.identity.AgentId;
import com.alibaba.compileflow.agent.api.identity.RunId;
import com.alibaba.compileflow.agent.api.internal.AgentApiValues;
import com.alibaba.compileflow.agent.api.Tool;

import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;

/** Exact semantic choices and grants frozen for one governed run. */
public record RunSnapshot(
        RunId runId,
        String manifestDigest,
        AgentId agentId,
        String agentVersion,
        String agentContractDigest,
        String modelId,
        Set<String> grantedCapabilities,
        List<String> enabledComponentDigests,
        Map<String, Object> budgets,
        Instant createdAt,
        String digest) {

    public RunSnapshot {
        runId = Objects.requireNonNull(runId, "runId");
        CanonicalDigests.requireSha256(manifestDigest, "manifestDigest");
        agentId = Objects.requireNonNull(agentId, "agentId");
        agentVersion = AgentApiValues.requireText(
                agentVersion, "agentVersion", 128);
        CanonicalDigests.requireSha256(
                agentContractDigest, "agentContractDigest");
        modelId = AgentApiValues.requireText(modelId, "modelId", 256);
        grantedCapabilities = Set.copyOf(grantedCapabilities);
        enabledComponentDigests = List.copyOf(enabledComponentDigests);
        budgets = Map.copyOf(budgets);
        createdAt = Objects.requireNonNull(createdAt, "createdAt");
        CanonicalDigests.requireSha256(digest, "digest");
        String expected = computeDigest(
                runId, manifestDigest, agentId, agentVersion,
                agentContractDigest, modelId, grantedCapabilities,
                enabledComponentDigests, budgets);
        if (!expected.equals(digest)) {
            throw new IllegalArgumentException(
                    "digest does not match RunSnapshot content");
        }
    }

    public static RunSnapshot capture(
            RunId runId,
            ApplicationManifest manifest,
            Agent agent,
            Set<String> grants,
            Instant createdAt) {
        return capture(
                runId,
                manifest,
                agent,
                grants,
                List.of(),
                createdAt);
    }

    public static RunSnapshot capture(
            RunId runId,
            ApplicationManifest manifest,
            Agent agent,
            Set<String> grants,
            List<String> enabledComponentDigests,
            Instant createdAt) {
        ManifestAgent manifestAgent = manifest.findAgent(
                agent.id(), agent.version())
                .orElseThrow(() -> new IllegalArgumentException(
                        "Definition is not admitted by manifest"));
        Map<String, Object> budgets = Map.ofEntries(
                Map.entry("maxProviderTurns", agent.budget().maxProviderTurns()),
                Map.entry("maxToolCalls", agent.budget().maxToolCalls()),
                Map.entry("maxExternalWrites", agent.budget().maxExternalWrites()),
                Map.entry("maxApprovalRequests", agent.budget().maxApprovalRequests()),
                Map.entry("maxInputTokens", agent.budget().maxInputTokens()),
                Map.entry("maxOutputTokens", agent.budget().maxOutputTokens()),
                Map.entry("maxOutputCharacters", agent.budget().maxOutputCharacters()),
                Map.entry("maxDuration", agent.budget().maxDuration().toString()),
                Map.entry("maxCost", agent.budget().maxCost().toPlainString()),
                Map.entry("maxEvents", agent.budget().maxEvents()),
                Map.entry("maxInputMessages", agent.budget().maxInputMessages()),
                Map.entry("maxInputCharacters", agent.budget().maxInputCharacters()),
                Map.entry("usageBudgetPolicy",
                        agent.budget().usageBudgetPolicy().name()));
        return new RunSnapshot(
                runId,
                manifest.digest(),
                agent.id(),
                agent.version(),
                manifestAgent.contractDigest(),
                agent.modelId(),
                grants,
                enabledComponentDigests,
                budgets,
                createdAt,
                computeDigest(
                        runId,
                        manifest.digest(),
                        agent.id(),
                        agent.version(),
                        manifestAgent.contractDigest(),
                        agent.modelId(),
                        grants,
                        enabledComponentDigests,
                        budgets));
    }

    private static String computeDigest(
            RunId runId,
            String manifestDigest,
            AgentId agentId,
            String agentVersion,
            String agentContractDigest,
            String modelId,
            Set<String> grants,
            List<String> enabledComponentDigests,
            Map<String, Object> budgets) {
        List<String> sortedGrants = new ArrayList<>(grants);
        sortedGrants.sort(String::compareTo);
        List<String> sortedComponents = new ArrayList<>(
                enabledComponentDigests);
        sortedComponents.sort(String::compareTo);
        return CanonicalDigests.fields(Map.of(
                "runId", runId.value(),
                "manifestDigest", manifestDigest,
                "agentId", agentId.value(),
                "agentVersion", agentVersion,
                "agentContractDigest", agentContractDigest,
                "modelId", modelId,
                "grants", sortedGrants,
                "enabledComponents", sortedComponents,
                "budgets", budgets));
    }
}
