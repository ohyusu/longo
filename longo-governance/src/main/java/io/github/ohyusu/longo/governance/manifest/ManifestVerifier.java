package io.github.ohyusu.longo.governance.manifest;

import io.github.ohyusu.longo.api.Agent;
import java.util.ArrayList;
import java.util.List;
import java.util.Objects;

/**
 * Fail-closed comparison of executable bindings and admitted contracts.
 */
public final class ManifestVerifier {
    private ManifestVerifier() {
    }

    /**
     * Compares an executable definition with its exact admitted contract.
     *
     * @param manifest authoritative admitted application universe
     * @param agent executable definition to verify
     * @return complete verification report
     */
    public static ManifestVerification verify(ApplicationManifest manifest, Agent agent) {
        Objects.requireNonNull(manifest, "manifest");
        Objects.requireNonNull(agent, "agent");
        List<ManifestProblem> problems = new ArrayList<>();
        ManifestAgent admitted = manifest.findAgent(agent.id(), agent.version()).orElse(null);
        if (admitted == null) {
            problems.add(
                    new ManifestProblem("manifest.agent-not-admitted",
                            "Agent " + agent.id() + "@" + agent.version() + " is not admitted"));
            return new ManifestVerification(problems);
        }
        ManifestAgent actual = ManifestAgent.from(agent);
        if (!actual.instructionsDigest().equals(admitted.instructionsDigest())) {
            problems.add(
                    new ManifestProblem("manifest.instructions-mismatch",
                            "Agent instructions differ from the admitted manifest"));
        }
        if (!actual.modelId().equals(admitted.modelId())) {
            problems.add(
                    new ManifestProblem("manifest.model-mismatch", "Bound model differs from the admitted manifest"));
        }
        if (!actual.contractDigest().equals(admitted.contractDigest())) {
            problems.add(
                    new ManifestProblem("manifest.contract-mismatch",
                            "Agent or tool contract differs from the admitted manifest"));
        }
        return new ManifestVerification(problems);
    }
}
