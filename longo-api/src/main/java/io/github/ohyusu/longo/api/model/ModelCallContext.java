package io.github.ohyusu.longo.api.model;

import io.github.ohyusu.longo.api.RunLimits;
import io.github.ohyusu.longo.api.identity.RunId;
import io.github.ohyusu.longo.api.identity.TurnId;
import io.github.ohyusu.longo.api.identity.ExactTextDigests;
import io.github.ohyusu.longo.api.runtime.CancellationToken;
import java.time.Instant;
import java.util.Objects;
import java.util.Optional;

/**
 * Runtime identity, deadline, cancellation and physical-attempt evidence for
 * one logical model call.
 */
public final class ModelCallContext {
    private final RunId runId;
    private final TurnId turnId;
    private final Instant deadline;
    private final CancellationToken cancellationToken;
    private final Optional<String> promptCacheScope;
    private final ModelCallOccurrence occurrence;
    private final RunLimits runLimits;
    private final boolean singlePhysicalAttempt;

    /**
     * Creates a logical model-call context without a prompt-cache scope.
     *
     * @param runId owning run identity
     * @param turnId current provider turn identity
     * @param deadline absolute runtime deadline
     * @param cancellationToken cooperative cancellation signal
     */
    public ModelCallContext(RunId runId, TurnId turnId, Instant deadline, CancellationToken cancellationToken) {
        this(runId, turnId, deadline, cancellationToken, Optional.empty());
    }

    /**
     * Creates a call with an optional stable logical-conversation cache scope.
     * The scope is routing identity only: adapters must hash it before putting it
     * on the wire and must never treat it as provider-visible user content.
     *
     * @param runId owning run identity
     * @param turnId current provider turn identity
     * @param deadline absolute runtime deadline
     * @param cancellationToken cooperative cancellation signal
     * @param promptCacheScope stable logical conversation identity when available
     */
    public ModelCallContext(RunId runId, TurnId turnId, Instant deadline, CancellationToken cancellationToken,
            Optional<String> promptCacheScope) {
        this(runId, turnId, deadline, cancellationToken, promptCacheScope,
                RunLimits.defaults(), false);
    }

    /**
     * Creates a call with the exact invocation budget.
     *
     * @param runId owning Run identity
     * @param turnId current Provider turn identity
     * @param deadline absolute runtime deadline
     * @param cancellationToken cooperative cancellation signal
     * @param promptCacheScope stable logical conversation identity when available
     * @param runLimits exact invocation budget retained for accounted dispatch
     */
    public ModelCallContext(RunId runId, TurnId turnId, Instant deadline, CancellationToken cancellationToken,
            Optional<String> promptCacheScope, RunLimits runLimits) {
        this(runId, turnId, deadline, cancellationToken, promptCacheScope, runLimits, false);
    }

    private ModelCallContext(RunId runId, TurnId turnId, Instant deadline, CancellationToken cancellationToken,
            Optional<String> promptCacheScope, RunLimits runLimits,
            boolean singlePhysicalAttempt) {
        this.runLimits = Objects.requireNonNull(runLimits, "runLimits");
        this.singlePhysicalAttempt = singlePhysicalAttempt;
        this.runId = Objects.requireNonNull(runId, "runId");
        this.turnId = Objects.requireNonNull(turnId, "turnId");
        this.deadline = Objects.requireNonNull(deadline, "deadline");
        this.cancellationToken = Objects.requireNonNull(cancellationToken, "cancellationToken");
        this.promptCacheScope = Objects
            .requireNonNull(promptCacheScope, "promptCacheScope")
            .map(value -> {
                if (value.isBlank() || value.length() > 256) {
                    throw new IllegalArgumentException("promptCacheScope must contain 1..256 characters");
                }
                return value;
            });
        this.occurrence = new ModelCallOccurrence();
    }

    /**
     * Exact Run budget used before each accounted dispatch.
     *
     * @return invocation limits retained by this context
     */
    public RunLimits runLimits() {
        return runLimits;
    }

    /**
     * Decorators must not hide additional physical retries inside an accounted attempt.
     *
     * @return whether this context represents a single reserved physical attempt
     */
    public boolean singlePhysicalAttempt() {
        return singlePhysicalAttempt;
    }

    /**
     * Distinct Provider-visible occurrence for an explicitly reserved attempt.
     *
     * @param number physical attempt number from one through sixteen
     * @param responseDeadline absolute deadline assigned to this physical attempt
     * @return new single-attempt context with a derived turn identity and fresh occurrence ledger
     */
    public ModelCallContext physicalAttempt(int number, Instant responseDeadline) {
        if (number < 1 || number > 16) {
            throw new IllegalArgumentException("Invalid attempt number");
        }
        String exact = "model-attempt-" + ExactTextDigests.sha256(turnId.value() + "\n" + number);
        return new ModelCallContext(runId, TurnId.of(exact), responseDeadline, cancellationToken, promptCacheScope,
                runLimits, true);
    }

    /**
     * Returns the Run that owns this model call.
     *
     * @return owning Run identity
     */
    public RunId runId() {
        return runId;
    }

    /**
     * Returns the Provider turn identity carried by this context.
     *
     * @return current turn identity
     */
    public TurnId turnId() {
        return turnId;
    }

    /**
     * Returns the absolute deadline carried by this context.
     *
     * @return model-call deadline
     */
    public Instant deadline() {
        return deadline;
    }

    /**
     * Returns the cooperative cancellation signal for this call.
     *
     * @return cancellation token supplied to the context
     */
    public CancellationToken cancellationToken() {
        return cancellationToken;
    }

    /**
     * {@return stable logical conversation identity for provider prefix-cache affinity}
     */
    public Optional<String> promptCacheScope() {
        return promptCacheScope;
    }

    /**
     * Shared exact-attempt ledger. Decorators that own physical retry update it;
     * uninstrumented adapters leave it unreported.
     *
     * @return occurrence facts for this logical model call
     */
    public ModelCallOccurrence occurrence() {
        return occurrence;
    }
}
