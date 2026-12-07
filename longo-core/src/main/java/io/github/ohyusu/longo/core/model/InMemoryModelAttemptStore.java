package io.github.ohyusu.longo.core.model;

import java.time.Duration;
import java.time.Instant;
import java.util.Comparator;
import java.util.List;
import io.github.ohyusu.longo.api.model.ModelAttemptStore;
import io.github.ohyusu.longo.api.model.ModelResponse;
import io.github.ohyusu.longo.api.model.ModelUsage;
import java.math.BigDecimal;
import java.time.Clock;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;

/**
 * Process-local reference for the same accounting contract used by Durable storage.
 */
public final class InMemoryModelAttemptStore implements ModelAttemptStore {
    private final Clock clock;
    private final Map<Identity, Attempt> attempts = new LinkedHashMap<>();
    private final Map<Identity, Map<String, List<ModelUsage>>> charges = new LinkedHashMap<>();

    /**
     * Creates an empty process-local attempt and usage store.
     *
     * @param clock clock used for admission, response acceptance and retry decisions
     */
    public InMemoryModelAttemptStore(Clock clock) {
        this.clock = Objects.requireNonNull(clock, "clock");
    }

    @Override
    public synchronized boolean reserve(Reservation reservation) {
        Identity id = reservation.identity();
        Attempt previous = attempts.get(id);
        if (previous != null) {
            if (!sameRequest(previous.reservation(), reservation)) {
                throw new IllegalStateException("Attempt binding conflict");
            }
            return false;
        }
        for (Attempt value : attempts.values()) {
            Reservation other = value.reservation();
            if (other.identity().runId().equals(id.runId()) && !other
                .runCostLimit()
                .equals(reservation.runCostLimit())) {
                throw new IllegalStateException("Run budget identity changed");
            }
            if (other.identity().runId().equals(id.runId()) && other.identity().callId().equals(id.callId())
                    && (!other.bindingDigest().equals(reservation.bindingDigest())
                    || !other.policy().equals(reservation.policy()))) {
                throw new IllegalStateException("Logical call binding changed");
            }
        }
        if (id.number() > 1) {
            Attempt prior = required(new Identity(id.runId(), id.callId(), id.number() - 1));
            if (prior.outcome() == Outcome.KNOWN_FAILURE
                    && prior
                        .failure()
                        .orElseThrow()
                        .retryNotBefore()
                        .filter(time -> !clock.instant().isBefore(time))
                        .isEmpty()) {
                throw new IllegalStateException("Known failure does not yet permit retry");
            }
            if (prior.outcome() != Outcome.NO_USABLE_RESPONSE && prior.outcome() != Outcome.KNOWN_FAILURE) {
                throw new IllegalStateException("Previous attempt does not permit retry");
            }
        }
        if (!clock.instant().isBefore(reservation.responseDeadline())) {
            throw new IllegalStateException("Attempt deadline already passed");
        }
        if (usage(id.runId()).decisionCost().add(reservation.cost().amount()).compareTo(reservation.runCostLimit()) > 0) {
            throw new ModelAttemptBudgetException("Model attempt reservation exceeds the Run cost budget");
        }
        if (attempts.size() >= 65536) {
            throw new ModelAttemptBudgetException("Local attempt retention bound exhausted");
        }
        attempts.put(id,
                new Attempt(reservation, Outcome.OPEN, Optional.empty(), reservation.cost().amount(), Optional.empty(),
                        Optional.empty()));
        return true;
    }

    @Override
    public synchronized Optional<Attempt> find(Identity identity) {
        return Optional.ofNullable(attempts.get(identity));
    }

    @Override
    public synchronized List<AttemptEvidence> observeCall(String runId, String callId) {
        Identity selected = new Identity(runId, callId, 1);
        var result = new ArrayList<AttemptEvidence>();
        attempts.values().stream()
            .filter(attempt -> attempt.reservation().identity().runId().equals(selected.runId())
                    && attempt.reservation().identity().callId().equals(selected.callId()))
            .sorted(Comparator.comparingInt(attempt -> attempt.reservation().identity().number()))
            .forEach(attempt -> {
                var observations = new ArrayList<UsageObservation>();
                charges.getOrDefault(attempt.reservation().identity(), Map.of()).forEach((charge, versions) -> {
                    for (ModelUsage usage : versions) observations.add(new UsageObservation(charge, usage));
                });
                result.add(new AttemptEvidence(attempt, observations));
            });
        if (result.size() > 16) throw new IllegalStateException("Logical-call attempt evidence bound exceeded");
        return List.copyOf(result);
    }

    @Override
    public synchronized Attempt respond(Identity identity, ModelResponse response) {
        Attempt current = required(identity);
        recordUsage(identity, response.providerResponseId().orElse("response"), response.usage());
        if (current.outcome() == Outcome.OPEN) {
            BigDecimal charged = response.usage().costReported() ? response.usage().cost() : current.decisionCost();
            Attempt next = new Attempt(current.reservation(), Outcome.KNOWN_RESPONSE, Optional.of(response), charged,
                    Optional.of(clock.instant()), Optional.empty());
            attempts.put(identity, next);
            return next;
        }
        return current;
    }

    @Override
    public synchronized Attempt closeWindow(Identity identity) {
        Attempt current = required(identity);
        if (!current.reservation().policy().generationOnly()) {
            throw new IllegalStateException("Only GENERATION_ONLY may close a response window");
        }
        if (current.outcome() != Outcome.OPEN) {
            return current;
        }
        if (clock.instant().isBefore(current.reservation().responseDeadline())) {
            return current;
        }
        return replace(current, Outcome.NO_USABLE_RESPONSE);
    }

    @Override
    public synchronized Attempt fail(Identity identity, Optional<String> knownFailureCode, Duration retryAfter,
            Optional<String> providerResponseId, ModelUsage usage) {
        return settleFailure(identity, knownFailureCode, retryAfter, providerResponseId, usage, false);
    }

    @Override
    public synchronized Attempt cancelBeforeDispatch(Identity identity) {
        return settleFailure(identity, Optional.of("MODEL_ATTEMPT_CANCELLED"), Duration.ZERO, Optional.empty(),
                ModelUsage.zero(), true);
    }

    private Attempt settleFailure(Identity identity, Optional<String> knownFailureCode, Duration retryAfter,
            Optional<String> providerResponseId, ModelUsage usage, boolean stoppedBeforeDispatch) {
        Attempt current = required(identity);
        if (providerResponseId.isPresent() || !usage.equals(ModelUsage.unreported())) {
            recordUsage(identity, providerResponseId.orElse("response"), usage);
        }
        if (current.outcome() != Outcome.OPEN) {
            return current;
        }
        Instant observedAt = clock.instant();
        var decision = stoppedBeforeDispatch
                ? Optional.of(new FailureDecision(knownFailureCode.orElseThrow(), observedAt, Optional.empty(),
                        providerResponseId, usage))
                : ModelAttemptStore.failureDecision(current.reservation(), knownFailureCode, retryAfter,
                        observedAt, providerResponseId, usage);
        BigDecimal charged = decision.isPresent() && usage.costReported() ? usage.cost() : current.decisionCost();
        Attempt next = new Attempt(current.reservation(), decision.isPresent() ? Outcome.KNOWN_FAILURE : Outcome.UNKNOWN,
                Optional.empty(), charged, Optional.empty(), decision);
        attempts.put(identity, next);
        return next;
    }

    @Override
    public synchronized void recordUsage(Identity identity, String chargeId, ModelUsage usage) {
        required(identity);
        if (chargeId == null || chargeId.isBlank() || chargeId.length() > 512) {
            throw new IllegalArgumentException("Invalid charge identity");
        }
        Objects.requireNonNull(usage, "usage");
        Map<String, List<ModelUsage>> records = charges.getOrDefault(identity, Map.of());
        List<ModelUsage> observed = records.get(chargeId);
        if (observed != null && observed.contains(usage)) {
            return;
        }
        if (observed == null ? records.size() >= 256 : observed.size() >= 16) {
            throw new IllegalStateException("Usage evidence bound exhausted");
        }
        charges
            .computeIfAbsent(identity, ignored -> new LinkedHashMap<>())
            .computeIfAbsent(chargeId, ignored -> new ArrayList<>())
            .add(usage);
    }

    @Override
    public synchronized UsageView usage(String runId) {
        BigDecimal observed = BigDecimal.ZERO;
        BigDecimal decision = BigDecimal.ZERO;
        BigDecimal limit = null;
        var unknown = new ArrayList<Identity>();
        boolean conflict = false;
        for (Attempt attempt : attempts.values()) {
            Identity id = attempt.reservation().identity();
            if (!id.runId().equals(runId)) {
                continue;
            }
            decision = decision.add(attempt.decisionCost());
            limit = attempt.reservation().runCostLimit();
            boolean complete = !charges.getOrDefault(id, Map.of()).isEmpty();
            for (List<ModelUsage> values : charges.getOrDefault(id, Map.of()).values()) {
                BigDecimal first = null;
                for (ModelUsage charge : values) {
                    if (charge.costReported()) {
                        if (first == null) {
                            first = charge.cost();
                        } else if (first.compareTo(charge.cost()) != 0) {
                            conflict = true;
                            first = first.max(charge.cost());
                        }
                    }
                }
                if (first == null) {
                    complete = false;
                } else {
                    observed = observed.add(first);
                }
            }
            if (!complete) {
                unknown.add(id);
            }
        }
        return new UsageView(observed, decision, unknown, conflict, limit != null && observed.compareTo(limit) > 0);
    }

    private Attempt replace(Attempt current, Outcome outcome) {
        Attempt next = new Attempt(current.reservation(), outcome, Optional.empty(), current.decisionCost(),
                Optional.empty(), Optional.empty());
        attempts.put(current.reservation().identity(), next);
        return next;
    }

    private Attempt required(Identity id) {
        Attempt value = attempts.get(id);
        if (value == null) {
            throw new IllegalStateException("Model attempt was not reserved");
        }
        return value;
    }

    private static boolean sameRequest(Reservation first, Reservation second) {
        return first.identity().equals(second.identity()) && first.bindingDigest().equals(second.bindingDigest())
                && first.policy().equals(second.policy()) && first.cost().equals(second.cost())
                && first.runCostLimit().compareTo(second.runCostLimit()) == 0;
    }
}
