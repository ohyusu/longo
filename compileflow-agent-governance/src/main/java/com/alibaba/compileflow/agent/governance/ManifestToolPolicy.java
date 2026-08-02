package com.alibaba.compileflow.agent.governance;

import com.alibaba.compileflow.agent.api.policy.PolicyDecision;
import com.alibaba.compileflow.agent.api.policy.PolicyOutcome;
import com.alibaba.compileflow.agent.api.policy.ToolExecutionPolicy;
import com.alibaba.compileflow.agent.api.policy.ToolPolicyContext;
import com.alibaba.compileflow.agent.api.tool.RiskLevel;

import java.util.HashSet;
import java.util.Objects;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionStage;

/** Manifest and least-capability enforcement composed before host policy. */
public final class ManifestToolPolicy implements ToolExecutionPolicy {

    private final ApplicationManifest manifest;
    private final ToolExecutionPolicy delegate;

    public ManifestToolPolicy(
            ApplicationManifest manifest,
            ToolExecutionPolicy delegate) {
        this.manifest = Objects.requireNonNull(manifest, "manifest");
        this.delegate = Objects.requireNonNull(delegate, "delegate");
    }

    @Override
    public CompletionStage<PolicyDecision> evaluate(
            ToolPolicyContext context) {
        ManifestAgent agent = manifest.findAgent(
                context.agentId(), context.agentVersion()).orElse(null);
        if (agent == null) {
            return completed(PolicyDecision.deny(
                    "manifest.agent-not-admitted",
                    "The agent is not admitted by this application manifest"));
        }
        ManifestTool admitted = agent.findTool(context.tool().name()).orElse(null);
        if (admitted == null) {
            return completed(PolicyDecision.deny(
                    "manifest.tool-not-admitted",
                    "The tool is not admitted by this application manifest"));
        }
        String actual = ToolContractDigests.contract(context.tool());
        if (!actual.equals(admitted.contractDigest())) {
            return completed(PolicyDecision.deny(
                    "manifest.tool-contract-mismatch",
                    "The executable tool contract differs from the manifest"));
        }
        Set<String> missing = new HashSet<>(
                context.tool().requiredCapabilities());
        missing.removeAll(context.grantedCapabilities());
        if (!missing.isEmpty()) {
            return completed(PolicyDecision.deny(
                    "capability.missing",
                    "Missing capabilities: " + String.join(",", missing)));
        }

        PolicyDecision manifestDecision =
                context.tool().effect().risk() == RiskLevel.CRITICAL
                        ? PolicyDecision.requireApproval(
                        "risk.critical",
                        "Critical-risk tools require concrete approval",
                        context.tool().effect().approvalPolicy()
                                .orElse("critical-risk"))
                        : PolicyDecision.allow(
                        "manifest.admitted",
                        "Tool contract and capabilities are admitted");
        return delegate.evaluate(context).thenApply(
                host -> combine(manifestDecision, host));
    }

    private static PolicyDecision combine(
            PolicyDecision manifest, PolicyDecision host) {
        if (host.outcome() == PolicyOutcome.DENY) {
            return host;
        }
        if (manifest.outcome() == PolicyOutcome.REQUIRE_APPROVAL) {
            return manifest;
        }
        return host;
    }

    private static CompletionStage<PolicyDecision> completed(
            PolicyDecision decision) {
        return CompletableFuture.completedFuture(decision);
    }
}
