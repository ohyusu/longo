package io.github.ohyusu.longo.durable.session;

import io.github.ohyusu.longo.api.session.CommandReceipt;
import io.github.ohyusu.longo.api.session.TurnRef;
import io.github.ohyusu.longo.api.runtime.AgentResult;
import io.github.ohyusu.longo.api.session.InteractionRef;
import java.util.List;
import java.util.Optional;
import java.util.Objects;
import io.github.ohyusu.longo.api.session.TurnView.Publication;
import java.time.Instant;
import io.github.ohyusu.longo.durable.protocol.DurableAgentResult;

/**
 * First-party current Turn view; internal Run identity is not a public control handle.
 * @hidden
 */
public record TurnView(TurnRef ref, CommandReceipt submitReceipt, long revision, State state,
        Optional<TerminationReason> termination, Optional<AgentResult> result, Instant acceptedAt,
        Optional<Binding> binding, Optional<Instant> terminalAt, Optional<DurableAgentResult> sourceResult,
        ReadCut readCut, OutputPage outputs, EffectPage effects, List<InteractionRef> waitingInteractions,
        Optional<Publication> publication) {
    /**
     * Copies and validates the exact interactions explaining a WAITING progress observation.
     *
     * @param ref exact Turn identity
     * @param submitReceipt original accepted SUBMIT receipt
     * @param revision authority revision covering this Turn observation
     * @param state current queued, bound, waiting or terminal progress
     * @param termination retained terminal reason, when terminalized
     * @param result authorized Agent result, when available and disclosable
     * @param acceptedAt original command acceptance instant
     * @param binding original execution binding, or empty before binding
     * @param terminalAt retained terminalization instant, when present
     * @param sourceResult authorized native result used to form this observation, when available
     * @param readCut authority revision and current disclosure view
     * @param outputs selected authorized output snapshot
     * @param effects selected effect evidence and its explicit coverage
     * @param waitingInteractions distinct interactions for this exact bound Turn, present only in WAITING state
     * @param publication explicit foreground publication, independent of native execution settlement
     * @throws IllegalArgumentException if waiting progress lacks a binding or the exact bounded interaction set
     */
    public TurnView {
        Objects.requireNonNull(publication, "publication");
        waitingInteractions = List.copyOf(waitingInteractions);
        if ((state == State.WAITING) != !waitingInteractions.isEmpty() || waitingInteractions.size() > 256
                || waitingInteractions.stream().anyMatch(i -> !i.turnRef().equals(ref))
                || waitingInteractions.stream().distinct().count() != waitingInteractions.size()
                || (state == State.WAITING && binding.isEmpty())) {
            throw new IllegalArgumentException("Waiting progress must identify this bound Turn's interactions");
        }
    }

    /**
     * Original execution binding; its native Run identity is not a public control capability.
     *
     * @param boundAt database instant when the Turn was bound
     * @param historyHead committed history horizon selected for that execution
     * @param executionId original native Run identity
     */
    public record Binding(Instant boundAt, long historyHead, String executionId) {}

    /** Terminal Turn classification adopted by the Session authority. */
    public enum TerminationReason {
        /** The completed execution outcome was adopted for this Turn. */
        COMPLETED,
        /** The Turn terminalized through cancellation. */
        CANCELLED,
        /** A failure terminalized the Turn. */
        FAILED,
        /** The frozen duration or deadline budget terminalized the Turn. */
        DEADLINE_EXCEEDED
    }

    /** Session-owned progress, independent of individual physical worker activity. */
    public enum State {
        /** Accepted input has no execution binding yet. */
        QUEUED,
        /** The Turn is bound and has neither a terminal observation nor an exposed pending interaction. */
        RUNNING,
        /** The bound Turn has exact pending interactions listed in this view. */
        WAITING,
        /** Original foreground or cancellation is closed while required Child disposition is unresolved. */
        BLOCKED_CHILD_WORK,
        /** Original native work requires operator review; this is neither failure nor non-execution proof. */
        BLOCKED_EFFECT_REVIEW,
        /** The authority retained this Turn's terminal observation. */
        TERMINAL
    }
}
