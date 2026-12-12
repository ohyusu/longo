package io.github.ohyusu.longo.core.model;

import io.github.ohyusu.longo.api.model.ModelAttemptStore.UsageObservation;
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
        for (AttemptEvidence fact : copy) {
            if (!seen.add(fact.attempt().reservation().identity())) {
                throw new IllegalArgumentException("Duplicate physical attempt identity");
            }
        }
        return projectObservations(copy.stream().map(AttemptEvidence::usageObservations).toList());
    }

    /**
     * Projects usage-only rows without loading response payloads. The caller
     * must authenticate distinct attempt identities before grouping the rows.
     * @param observationsByAttempt one list per physical attempt, including empty lists
     * @return the same usage projection as for complete attempt observations
     * @hidden
     */
    public static Projection projectObservations(List<List<UsageObservation>> observationsByAttempt) {
        if (observationsByAttempt.size() > 16) {
            throw new IllegalArgumentException("Physical attempt projection bound exceeded");
        }
        var copy = List.copyOf(observationsByAttempt);
        long input = 0, output = 0;
        BigDecimal cost = BigDecimal.ZERO;
        boolean inputReported = !copy.isEmpty(), outputReported = !copy.isEmpty(), costReported = !copy.isEmpty();
        boolean overflow = false, conflicting = false, unreported = copy.isEmpty();
        int observations = 0;
        for (List<UsageObservation> values : copy) {
            if (values.size() > 4096) throw new IllegalArgumentException("Attempt usage evidence bound exceeded");
            observations = Math.addExact(observations, values.size());
            var charges = new LinkedHashMap<String, Charge>();
            for (var observation : values) {
                // Usage-only readers must enforce the same bounds as AttemptEvidence.
                Charge charge = charges.computeIfAbsent(observation.chargeId(), ignored -> new Charge());
                if (charges.size() > 256 || ++charge.versions > 16) {
                    throw new IllegalArgumentException("Attempt usage evidence bound exceeded");
                }
                charge.add(observation.usage());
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

    /**
     * Reconciles independently observed versions of a single charge for a ledger.
     * An incomplete cost is a lower bound, even if a smaller total arrives later.
     * @param versions observations of the same attempt and charge
     * @return largest known amount, with conflict and completeness distinguished
     * @hidden
     */
    public static ChargeCost chargeCost(List<ModelUsage> versions) {
        Charge charge = new Charge();
        versions.forEach(charge::add);
        boolean conflict = charge.costConflict || charge.reportedCost != null
                && charge.cost.compareTo(charge.reportedCost) > 0;
        return new ChargeCost(charge.cost, charge.reportedCost != null && !conflict, conflict);
    }

    /**
     * Amount retained for one original charge. @hidden
     * @param amount known lower bound
     * @param complete whether the charge is fully reported and consistent
     * @param conflict whether charge reports disagree
     */
    public record ChargeCost(BigDecimal amount, boolean complete, boolean conflict) {}

    private static final class Charge {
        int versions;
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
