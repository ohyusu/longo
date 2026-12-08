package io.github.ohyusu.longo.api.model;

import io.github.ohyusu.longo.api.validation.ApiValues;
import java.util.HashMap;
import java.math.BigDecimal;
import java.time.Instant;
import java.time.Duration;
import java.util.List;
import java.util.Objects;
import java.util.Optional;

/**
 * Pre-dispatch cost reservations and immutable response-window decisions.
 * This store never schedules work or grants a CompileFlow Effect lease.
 * Implementations serialize admission per Run, and retain unknown reservations.
 */
public interface ModelAttemptStore {
    /**
     * Response-window decision retained for one reserved physical attempt.
     */
    enum Outcome {
        /**
         * The reservation has no accepted response-window decision yet.
         */
        OPEN,
        /**
         * One response was accepted as the executable response-window winner.
         */
        KNOWN_RESPONSE,
        /**
         * The generation-only response window closed without an accepted response.
         */
        NO_USABLE_RESPONSE,
        /**
         * A known failure and its retry decision were retained.
         */
        KNOWN_FAILURE,
        /**
         * The Provider outcome is unknown and the reservation remains accounted for.
         */
        UNKNOWN
    }

    /**
     * Exact identity of one physical attempt.
     *
     * @param runId owning Run identity
     * @param callId logical model-call identity within the Run
     * @param number physical attempt number from one through sixteen
     */
    record Identity(String runId, String callId, int number) {
        /**
         * Validates the bounded identities and physical attempt number.
         *
         * @param runId owning Run identity
         * @param callId logical model-call identity within the Run
         * @param number physical attempt number from one through sixteen
         */
        public Identity {
            runId = text(runId);
            callId = text(callId);
            if (number < 1 || number > 16) {
                throw new IllegalArgumentException("Invalid attempt number");
            }
        }
    }

    /**
     * Immutable inputs to pre-dispatch attempt admission.
     *
     * @param identity exact physical-attempt identity
     * @param bindingDigest lowercase SHA-256 binding for the reserved logical call
     * @param policy Provider accounting and retry policy
     * @param cost cost reserved before dispatch
     * @param runCostLimit non-negative Run cost limit in the same billing unit as the reservation
     * @param responseDeadline absolute deadline for the response window
     */
    record Reservation(Identity identity, String bindingDigest, ModelAttemptPolicy policy, ModelAttemptCost cost,
            BigDecimal runCostLimit, Instant responseDeadline) {
        /**
         * Validates the binding, limits and any strict upper-bound requirement.
         *
         * @param identity exact physical-attempt identity
         * @param bindingDigest lowercase SHA-256 binding for the reserved logical call
         * @param policy Provider accounting and retry policy
         * @param cost cost reserved before dispatch
         * @param runCostLimit non-negative Run cost limit in the same billing unit as the reservation
         * @param responseDeadline absolute deadline for the response window
         */
        public Reservation {
            identity = Objects.requireNonNull(identity, "identity");
            if (bindingDigest == null || !bindingDigest.matches("[0-9a-f]{64}")) {
                throw new IllegalArgumentException("Binding must be SHA-256");
            }
            policy = Objects.requireNonNull(policy, "policy");
            cost = Objects.requireNonNull(cost, "cost");
            runCostLimit = Objects.requireNonNull(runCostLimit, "runCostLimit").stripTrailingZeros();
            responseDeadline = Objects.requireNonNull(responseDeadline, "responseDeadline");
            if (identity.number() > policy.maxAttempts() || runCostLimit.signum() < 0) {
                throw new IllegalArgumentException("Invalid reservation limits");
            }
            if (policy.costMode() == ModelAttemptPolicy.CostMode.STRICT && !cost.trustedUpperBound()) {
                throw new IllegalArgumentException("Strict accounting requires a trusted Provider upper bound");
            }
        }

        /**
         * Checks a reported charge against this attempt's trusted upper bound.
         *
         * @param usage usage of this physical attempt
         * @return whether the reported cost exceeds the reservation under strict accounting
         */
        public boolean exceedsStrictCostBound(ModelUsage usage) {
            return policy.costMode() == ModelAttemptPolicy.CostMode.STRICT && usage.costReported()
                    && usage.cost().compareTo(cost.amount()) > 0;
        }
    }

    /**
     * The original known-failure code and frozen retry permission; an absent time forbids retry.
     *
     * @param errorCode original known-failure code
     * @param observedAt time at which the failure decision was observed
     * @param retryNotBefore earliest permitted retry time, or empty when retry is forbidden
     * @param providerResponseId Provider response identity when one was observed
     * @param usage observed usage with its reported flags preserved
     */
    record FailureDecision(String errorCode, Instant observedAt, Optional<Instant> retryNotBefore,
            Optional<String> providerResponseId, ModelUsage usage) {
        /**
         * Creates a failure decision without a response identity or reported usage.
         *
         * @param errorCode original known-failure code
         * @param observedAt time at which the failure decision was observed
         * @param retryNotBefore earliest permitted retry time, or empty when retry is forbidden
         */
        public FailureDecision(String errorCode, Instant observedAt, Optional<Instant> retryNotBefore) {
            this(errorCode, observedAt, retryNotBefore, Optional.empty(), ModelUsage.unreported());
        }

        /**
         * Validates the frozen failure decision and its independently reported evidence.
         *
         * @param errorCode original known-failure code
         * @param observedAt time at which the failure decision was observed
         * @param retryNotBefore earliest permitted retry time, or empty when retry is forbidden
         * @param providerResponseId Provider response identity when one was observed
         * @param usage observed usage with its reported flags preserved
         */
        public FailureDecision {
            errorCode = text(errorCode);
            observedAt = Objects.requireNonNull(observedAt, "observedAt");
            retryNotBefore = Objects.requireNonNull(retryNotBefore, "retryNotBefore");
            providerResponseId = Objects
                .requireNonNull(providerResponseId, "providerResponseId")
                .map(value -> ApiValues.requireText(value,
                        "providerResponseId", 512));
            usage = Objects.requireNonNull(usage, "usage");
        }
    }

    /**
     * Immutable reservation and the response-window decision currently retained for it.
     *
     * @param reservation original pre-dispatch reservation
     * @param outcome current response-window decision
     * @param response accepted response, present exactly for a known response
     * @param decisionCost cost retained for subsequent admission accounting
     * @param acceptedAt store-clock acceptance time, present exactly with the response
     * @param failure frozen failure decision, present exactly for a known failure
     */
    record Attempt(Reservation reservation, Outcome outcome, Optional<ModelResponse> response, BigDecimal decisionCost,
            Optional<Instant> acceptedAt, Optional<FailureDecision> failure) {
        /**
         * Validates the presence of response, acceptance-time and failure evidence.
         *
         * @param reservation original pre-dispatch reservation
         * @param outcome current response-window decision
         * @param response accepted response, present exactly for a known response
         * @param decisionCost cost retained for subsequent admission accounting
         * @param acceptedAt store-clock acceptance time, present exactly with the response
         * @param failure frozen failure decision, present exactly for a known failure
         */
        public Attempt {
            reservation = Objects.requireNonNull(reservation, "reservation");
            outcome = Objects.requireNonNull(outcome, "outcome");
            response = Objects.requireNonNull(response, "response");
            decisionCost = Objects.requireNonNull(decisionCost, "decisionCost");
            acceptedAt = Objects.requireNonNull(acceptedAt, "acceptedAt");
            failure = Objects.requireNonNull(failure, "failure");
            if ((outcome == Outcome.KNOWN_FAILURE) != failure.isPresent()) {
                throw new IllegalArgumentException("Exactly a known failure carries its decision");
            }
            if (response.isPresent() != acceptedAt.isPresent()) {
                throw new IllegalArgumentException("Response acceptance time is required exactly once");
            }
            if ((outcome == Outcome.KNOWN_RESPONSE) != response.isPresent()) {
                throw new IllegalArgumentException("Exactly a known response carries a response");
            }
        }

        /**
         * Returns the accounting error for a known failure while preserving the Provider's original decision.
         *
         * @return error code exposed when this failure is terminal
         * @throws IllegalStateException when this attempt has no known failure
         */
        public String accountedFailureCode() {
            FailureDecision decision = failure.orElseThrow(() -> new IllegalStateException("Expected a known failure"));
            return reservation.exceedsStrictCostBound(decision.usage()) ? "MODEL_COST_BOUND_VIOLATED" : decision.errorCode();
        }
    }

    /**
     * One distinct retained usage value for a stable charge within an exact attempt.
     * Multiple values for the same charge are observations, not additive charges;
     * refinements and conflicts remain visible. No value proves zero unobserved usage.
     *
     * @param chargeId original charge identity, at most 512 characters
     * @param usage original reported fields and known amounts
     */
    record UsageObservation(String chargeId, ModelUsage usage) {
        /**
         * Validates the original charge identity and immutable usage.
         * @param chargeId original bounded charge identity
         * @param usage original independently reported fields
         */
        public UsageObservation {
            if (chargeId == null || chargeId.isBlank() || chargeId.length() > 512) {
                throw new IllegalArgumentException("Invalid charge identity");
            }
            usage = Objects.requireNonNull(usage, "usage");
        }
    }

    /**
     * Immutable atomic observation of one reservation, its current decision, and
     * every retained usage value. An empty usage list is unavailable evidence,
     * never a zero-cost assertion. A reservation does not prove Provider entry.
     *
     * @param attempt original reserved attempt and current immutable decision
     * @param usageObservations all retained usage observations, without aggregation
     */
    record AttemptEvidence(Attempt attempt, List<UsageObservation> usageObservations) {
        /**
         * Copies the complete bounded observation set; excess capacity is rejected, never truncated.
         * @param attempt original reserved attempt and retained decision
         * @param usageObservations complete retained usage observation set
         */
        public AttemptEvidence {
            attempt = Objects.requireNonNull(attempt, "attempt");
            Objects.requireNonNull(usageObservations, "usageObservations");
            if (usageObservations.size() > 256 * 16) throw new IllegalArgumentException("Attempt usage evidence bound exceeded");
            usageObservations = List.copyOf(usageObservations);
            var perCharge = new HashMap<String, Integer>();
            for (UsageObservation observation : usageObservations) {
                if (perCharge.merge(observation.chargeId(), 1, Integer::sum) > 16 || perCharge.size() > 256) {
                    throw new IllegalArgumentException("Attempt usage evidence bound exceeded");
                }
            }
        }
    }

    /**
     * Derived billing observations for a Run, separate from its frozen decisions.
     *
     * @param observedCost aggregate observed charge cost in the host-normalized billing unit
     * @param decisionCost aggregate cost retained for admission decisions
     * @param unknownCost attempt identities whose charge cost is not fully known
     * @param conflictingCharges whether observations disagree about the same charge
     * @param overage whether observed cost exceeds the Run cost limit
     */
    record UsageView(BigDecimal observedCost, BigDecimal decisionCost, List<Identity> unknownCost,
            boolean conflictingCharges, boolean overage) {
        /**
         * Retains the supplied totals and an immutable copy of unknown-cost identities.
         *
         * @param observedCost aggregate observed charge cost in the host-normalized billing unit
         * @param decisionCost aggregate cost retained for admission decisions
         * @param unknownCost attempt identities whose charge cost is not fully known
         * @param conflictingCharges whether observations disagree about the same charge
         * @param overage whether observed cost exceeds the Run cost limit
         */
        public UsageView {
            observedCost = Objects.requireNonNull(observedCost, "observedCost");
            decisionCost = Objects.requireNonNull(decisionCost, "decisionCost");
            unknownCost = List.copyOf(unknownCost);
        }

        /**
         * Reports whether this view has complete, non-conflicting charge evidence.
         *
         * @return true when no attempt has unknown cost and no charge observations conflict
         */
        public boolean billingSettled() {
            return unknownCost.isEmpty() && !conflictingCharges;
        }
    }

    /**
     * Inserts once before dispatch. False means this identity was already reserved and must not dispatch again.
     *
     * @param reservation immutable inputs to admission for the exact attempt
     * @return true when a new reservation was inserted; false for an existing reservation
     */
    boolean reserve(Reservation reservation);

    /**
     * Looks up the retained state of an exact attempt.
     *
     * @param identity physical-attempt identity to look up
     * @return the retained attempt, or empty if it has not been reserved
     */
    Optional<Attempt> find(Identity identity);

    /**
     * Reads one complete logical call under the original store's observation lock/transaction.
     * The list is ordered by contiguous original attempt number and contains all retained
     * usage observations for those attempts. This operation never reserves, closes a
     * response window, dispatches or changes billing decisions. Empty means no reservation
     * was present at this read; it is not independent proof that no Provider ran.
     *
     * @param runId exact original Run identity
     * @param callId exact original logical-call identity
     * @return immutable current observation of at most sixteen original attempts
     * @throws UnsupportedOperationException when complete atomic observation is not implemented
     */
    default List<AttemptEvidence> observeCall(String runId, String callId) {
        throw new UnsupportedOperationException("Atomic model-attempt observation is unsupported");
    }

    /**
     * Returns the single response-window winner. Late responses retain usage, never become executable text.
     *
     * @param identity identity of the reserved physical attempt
     * @param response Provider response and its independently reported usage
     * @return retained attempt after processing the response evidence
     */
    Attempt respond(Identity identity, ModelResponse response);

    /**
     * Only a generation-only contract can close a window; the store's own clock checks the fixed deadline.
     *
     * @param identity identity of the reserved physical attempt
     * @return retained attempt after checking whether its response window can close
     */
    Attempt closeWindow(Identity identity);

    /**
     * Freezes failure code and retry eligibility against the reserved policy, using the Store clock.
     *
     * @param identity identity of the reserved physical attempt
     * @param knownFailureCode original failure code, or empty for an unknown outcome
     * @param retryAfter non-negative retry delay hint, not independent retry authorization
     * @return retained attempt after processing the failure evidence
     */
    default Attempt fail(Identity identity, Optional<String> knownFailureCode, Duration retryAfter) {
        return fail(identity, knownFailureCode, retryAfter, Optional.empty(), ModelUsage.unreported());
    }

    /**
     * Atomically retains failure usage and the original decision; late evidence never rewrites a decision.
     *
     * @param identity identity of the reserved physical attempt
     * @param knownFailureCode original failure code, or empty for an unknown outcome
     * @param retryAfter non-negative retry delay hint, not independent retry authorization
     * @param providerResponseId Provider response identity when one was observed
     * @param usage independently observed usage with its reported flags preserved
     * @return retained attempt after processing the failure evidence
     */
    Attempt fail(Identity identity, Optional<String> knownFailureCode, Duration retryAfter,
            Optional<String> providerResponseId, ModelUsage usage);

    /**
     * Settles a reservation whose owner proved it stopped before entering the Provider.
     * While open, the attempt becomes a terminal known failure with zero usage and no retry.
     * An earlier window decision remains authoritative. Only the original dispatch owner may call this method.
     *
     * @param identity original reservation for the undispatched attempt
     * @return the retained attempt after recording the zero-usage evidence
     */
    default Attempt cancelBeforeDispatch(Identity identity) {
        // Older stores already forbid any retry beyond the maximum lifetime of a Run.
        Duration outsideRunLifetime = maximumRetryDelay().plusSeconds(1);
        return fail(identity, Optional.of("MODEL_ATTEMPT_CANCELLED"), outsideRunLifetime, Optional.empty(),
                ModelUsage.zero());
    }

    private static Duration maximumRetryDelay() {
        return Duration.ofDays(7);
    }

    /**
     * Shared deterministic policy decision; hints longer than the maximum Run duration cannot permit this Run to retry.
     *
     * @param reservation original reservation supplying the attempt number and policy
     * @param knownFailureCode original failure code, or empty for an unknown outcome
     * @param retryAfter non-negative retry delay hint
     * @param now observation time used to derive the earliest permitted retry
     * @return frozen known-failure decision, or empty for an unknown outcome
     */
    static Optional<FailureDecision> failureDecision(Reservation reservation, Optional<String> knownFailureCode,
            Duration retryAfter, Instant now) {
        return failureDecision(reservation, knownFailureCode, retryAfter, now, Optional.empty(), ModelUsage.unreported());
    }

    /**
     * Derives the known-failure decision while retaining available response and usage evidence.
     *
     * @param reservation original reservation supplying the attempt number and policy
     * @param knownFailureCode original failure code, or empty for an unknown outcome
     * @param retryAfter non-negative retry delay hint
     * @param now observation time used to derive the earliest permitted retry
     * @param providerResponseId Provider response identity when one was observed
     * @param usage independently observed usage with its reported flags preserved
     * @return frozen known-failure decision, or empty for an unknown outcome
     */
    static Optional<FailureDecision> failureDecision(Reservation reservation, Optional<String> knownFailureCode,
            Duration retryAfter, Instant now, Optional<String> providerResponseId, ModelUsage usage) {
        Objects.requireNonNull(knownFailureCode, "knownFailureCode");
        Objects.requireNonNull(retryAfter, "retryAfter");
        if (retryAfter.isNegative()) {
            throw new IllegalArgumentException("Negative retry delay");
        }
        boolean exceededBound = reservation.exceedsStrictCostBound(usage);
        return knownFailureCode.map(code -> new FailureDecision(code, now,
                !exceededBound && reservation.identity().number() < reservation.policy().maxAttempts()
                && reservation.policy().retryableFailureCodes().contains(code)
                && retryAfter.compareTo(maximumRetryDelay()) <= 0
                ? Optional.of(now.plus(retryAfter))
                : Optional.empty(), providerResponseId, usage));
    }

    /**
     * Charge identity is stable within the exact attempt; duplicates cannot double-charge or overwrite.
     *
     * @param identity identity of the reserved physical attempt
     * @param chargeId stable charge identity within that attempt
     * @param usage observed usage with its independently reported fields preserved
     */
    void recordUsage(Identity identity, String chargeId, ModelUsage usage);

    /**
     * Derived billing observations do not change reservations or completion snapshots.
     *
     * @param runId Run whose billing evidence is requested
     * @return current aggregate billing observations for the Run
     */
    UsageView usage(String runId);

    private static String text(String value) {
        if (value == null || value.isBlank() || value.length() > 160) {
            throw new IllegalArgumentException("Identity must be non-blank and bounded");
        }
        return value;
    }
}
