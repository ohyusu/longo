package io.github.ohyusu.longo.harness.session;

import io.github.ohyusu.longo.api.profile.EffectiveProfile.ContextLimits;
import io.github.ohyusu.longo.api.session.ContextPreparationRequest;
import io.github.ohyusu.longo.api.session.SessionRef;
import io.github.ohyusu.longo.api.wire.CommandIntentInput.IntentActor;
import io.github.ohyusu.longo.api.wire.WireScalars;
import io.github.ohyusu.longo.harness.context.ContextRetrievalBinding;
import java.time.Duration;
import java.util.List;
import java.util.Objects;
import java.util.function.Predicate;

/** Explicit local Context capability with at least one preparation kind and borrowed, trusted Host policies. */
public record ContextOptions(List<SummaryPolicy> summaries, List<RetrievalPolicy> retrievals,
        ContextLimits limits, Duration candidateLifetime) {
    /**
     * Copies the declared policies and validates the local Context capability bounds.
     * Policy identities are unique within each preparation kind; declaring a policy
     * does not grant a request permission to use it.
     *
     * @param summaries zero through 16 distinct summary policies
     * @param retrievals zero through 16 distinct retrieval policies; at least one preparation kind is nonempty
     * @param limits Context resource limits
     * @param candidateLifetime candidate lifetime from one second through seven days
     * @throws IllegalArgumentException if policies or the candidate lifetime violate their bounds
     */
    public ContextOptions {
        summaries = List.copyOf(summaries); retrievals = List.copyOf(retrievals);
        Objects.requireNonNull(limits); Objects.requireNonNull(candidateLifetime);
        if ((summaries.isEmpty() && retrievals.isEmpty()) || summaries.size() > 16 || retrievals.size() > 16
                || summaries.stream().map(SummaryPolicy::id).distinct().count() != summaries.size()
                || retrievals.stream().map(RetrievalPolicy::id).distinct().count() != retrievals.size()
                || candidateLifetime.compareTo(Duration.ofSeconds(1)) < 0
                || candidateLifetime.compareTo(Duration.ofDays(7)) > 0)
            throw new IllegalArgumentException("Context policy bounds");
    }
    /**
     * Enables the declared preparation kinds with standard bounds and a five-minute candidate lifetime.
     *
     * @param summaries trusted summary policies with distinct identities
     * @param retrievals trusted retrieval policies with distinct identities
     * @return the bounded local Context declaration
     */
    public static ContextOptions of(List<SummaryPolicy> summaries, List<RetrievalPolicy> retrievals) {
        return new ContextOptions(summaries, retrievals, ContextLimits.standard(), Duration.ofMinutes(5));
    }
    /** Authenticated owner context; the request does not supply model or source authority. */
    public record PolicyContext(SessionRef session, IntentActor actor, ContextPreparationRequest request) {
        /**
         * Retains the owner-supplied policy inputs; authentication and request authority remain with the Host.
         *
         * @param session original Session
         * @param actor owner-supplied authenticated actor declaration
         * @param request original Context preparation request
         */
        public PolicyContext { Objects.requireNonNull(session); Objects.requireNonNull(actor); Objects.requireNonNull(request); }
    }
    /** Instructions and current permission for the original Step's accounted model, with no Tool authority. */
    public record SummaryPolicy(String id, String generation, String instructions, Predicate<PolicyContext> allowed) {
        /**
         * Validates a borrowed summary policy for the original Step's accounted model.
         *
         * @param id opaque summary policy identity
         * @param generation opaque policy generation
         * @param instructions nonblank summary instructions of at most 65536 UTF-16 code units
         * @param allowed current trusted permission predicate; it grants no Tool authority
         * @throws IllegalArgumentException if an identity or instruction bound is invalid
         */
        public SummaryPolicy {
            id = WireScalars.opaqueRef(id, "summaryPolicy"); generation = WireScalars.opaqueRef(generation, "policyGeneration");
            Objects.requireNonNull(instructions); Objects.requireNonNull(allowed);
            if (instructions.isBlank() || instructions.length() > 65536) throw new IllegalArgumentException("Summary instructions bound");
        }
        @Override public String toString() { return "SummaryPolicy[redacted]"; }
    }
    /** Exact borrowed source bindings. Predicates must be nonblocking and must not reenter an owner. */
    public record RetrievalPolicy(String id, String generation, List<ContextRetrievalBinding> sources,
            Predicate<PolicyContext> allowed) {
        /**
         * Copies exact borrowed source bindings and validates their distinct bounded identities.
         *
         * @param id opaque retrieval policy identity
         * @param generation opaque policy generation
         * @param sources one through 16 borrowed sources with distinct identities
         * @param allowed current nonblocking permission predicate that must not reenter the owner
         * @throws IllegalArgumentException if policy identities or source bounds are invalid
         */
        public RetrievalPolicy {
            id = WireScalars.opaqueRef(id, "retrievalPolicy"); generation = WireScalars.opaqueRef(generation, "policyGeneration");
            sources = List.copyOf(sources); Objects.requireNonNull(allowed);
            if (sources.isEmpty() || sources.size() > 16 || sources.stream().map(ContextRetrievalBinding::id).distinct().count() != sources.size())
                throw new IllegalArgumentException("Retrieval sources bound");
        }
        @Override public String toString() { return "RetrievalPolicy[redacted]"; }
    }
    @Override public String toString() { return "ContextOptions[bounded]"; }
}
