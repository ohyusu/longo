package io.github.ohyusu.longo.core.model;

import io.github.ohyusu.longo.api.model.ModelAttemptStore.AttemptEvidence;
import io.github.ohyusu.longo.api.model.ModelAttemptStore.Identity;
import io.github.ohyusu.longo.api.model.ModelUsage;
import java.math.BigDecimal;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Objects;

/**
 * Pure usage projection of original physical-attempt observations. This helper
 * neither reads a store nor owns reservations, billing decisions or a ledger.
 * Numeric values are conservative known amounts: versions of one charge use
 * their maximum, and only distinct charges and attempts are additive. @hidden
 */
public final class ModelAttemptUsage {
    private ModelAttemptUsage() {}

    /**
     * Projects one original attempt without adding its response usage a second time.
     *
     * @param fact retained evidence for one original physical attempt
     * @return known usage amounts and explicit completeness or conflict indicators
     */
    public static Projection project(AttemptEvidence fact) {
        return project(List.of(Objects.requireNonNull(fact, "fact")));
    }

    /**
     * Projects a complete bounded physical-attempt observation. Missing evidence,
     * conflicting versions and arithmetic overflow remain explicit; no condition
     * creates a verified zero. The caller retains original facts separately.
     *
     * @param facts at most sixteen distinct original physical attempts
     * @return nonthrowing numeric aggregation for valid bounded facts
     * @throws IllegalArgumentException if an attempt is duplicated or the attempt bound is exceeded
     */
    public static Projection project(List<AttemptEvidence> facts) {
        Objects.requireNonNull(facts, "facts");
        if (facts.size() > 16) throw new IllegalArgumentException("Physical attempt projection bound exceeded");
        List<AttemptEvidence> copy = List.copyOf(facts);
        var seen = new HashSet<Identity>();
        long input = 0, output = 0;
        BigDecimal cost = BigDecimal.ZERO;
        boolean inputReported = !copy.isEmpty(), outputReported = !copy.isEmpty(), costReported = !copy.isEmpty();
        boolean overflow = false, conflicting = false, unreported = copy.isEmpty();
        int observations = 0;
        for (AttemptEvidence fact : copy) {
            if (!seen.add(fact.attempt().reservation().identity())) {
                throw new IllegalArgumentException("Duplicate physical attempt identity");
            }
            observations = Math.addExact(observations, fact.usageObservations().size());
            var charges = new LinkedHashMap<String, Charge>();
            for (var observation : fact.usageObservations()) {
                charges.computeIfAbsent(observation.chargeId(), ignored -> new Charge()).add(observation.usage());
            }
            if (charges.isEmpty()) {
                inputReported = outputReported = costReported = false;
                unreported = true;
            }
            for (Charge charge : charges.values()) {
                boolean inputConflict = charge.inputConflict || charge.reportedInput != null && charge.input > charge.reportedInput;
                boolean outputConflict = charge.outputConflict || charge.reportedOutput != null && charge.output > charge.reportedOutput;
                boolean costConflict = charge.costConflict || charge.reportedCost != null && charge.cost.compareTo(charge.reportedCost) > 0;
                inputReported &= charge.reportedInput != null && !inputConflict;
                outputReported &= charge.reportedOutput != null && !outputConflict;
                costReported &= charge.reportedCost != null && !costConflict;
                conflicting |= inputConflict || outputConflict || costConflict;
                unreported |= charge.reportedInput == null || charge.reportedOutput == null || charge.reportedCost == null;
                if (charge.input > Long.MAX_VALUE - input) {
                    input = Long.MAX_VALUE;
                    inputReported = false;
                    overflow = true;
                } else input += charge.input;
                if (charge.output > Long.MAX_VALUE - output) {
                    output = Long.MAX_VALUE;
                    outputReported = false;
                    overflow = true;
                } else output += charge.output;
                cost = cost.add(charge.cost);
            }
        }
        return new Projection(new ModelUsage(input, output, cost, inputReported, outputReported, costReported),
                overflow, conflicting, unreported, copy.size(), observations);
    }

    /**
     * Immutable projection, not a charge or reservation authority.
     *
     * @param usage known amounts with per-field completeness preserved
     * @param overflow whether a token sum cannot fit in a long; its numeric field is then saturated
     * @param conflicting whether versions disagree about any one charge's reported field
     * @param unreported whether any charge field or an entire attempt has no complete report
     * @param attempts exact number of distinct physical attempts supplied
     * @param observations exact number of retained usage versions supplied
     */
    public record Projection(ModelUsage usage, boolean overflow, boolean conflicting, boolean unreported,
            int attempts, int observations) {}

    private static final class Charge {
        long input, output;
        BigDecimal cost = BigDecimal.ZERO;
        Long reportedInput, reportedOutput;
        BigDecimal reportedCost;
        boolean inputConflict, outputConflict, costConflict;

        void add(ModelUsage value) {
            input = Math.max(input, value.inputTokens());
            output = Math.max(output, value.outputTokens());
            cost = cost.max(value.cost());
            if (value.inputTokensReported()) {
                if (reportedInput == null) reportedInput = value.inputTokens();
                else inputConflict |= reportedInput != value.inputTokens();
            }
            if (value.outputTokensReported()) {
                if (reportedOutput == null) reportedOutput = value.outputTokens();
                else outputConflict |= reportedOutput != value.outputTokens();
            }
            if (value.costReported()) {
                if (reportedCost == null) reportedCost = value.cost();
                else costConflict |= reportedCost.compareTo(value.cost()) != 0;
            }
        }
    }
}
