package io.github.ohyusu.longo.appserver.runtime;

import io.github.ohyusu.longo.api.tool.ToolInput;
import io.github.ohyusu.longo.appserver.store.ProjectApprovalGrantStore;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Supplier;
import java.util.stream.Collectors;
import io.github.ohyusu.longo.appserver.protocol.AppProtocol;
import io.github.ohyusu.longo.governance.approval.ApprovalDecision;
import io.github.ohyusu.longo.governance.approval.ApprovalProvider;
import io.github.ohyusu.longo.governance.approval.ApprovalRequest;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionStage;
import java.util.function.Consumer;

/**
 * Exact-call approval bridge whose decisions are released after wire acknowledgement.
 */
final class ApprovalBroker implements ApprovalProvider, AutoCloseable {
    private static final int MAX_PENDING = 1_024;
    private static final int MAX_ARGUMENT_BYTES = 524_288;
    private final boolean enabled;
    private final SessionApprovalGrants grants;
    private final String sessionId;
    private final Map<String, Pending> pending = new LinkedHashMap<>();
    private final List<Notice> unpublished = new ArrayList<>();
    private final List<CompletableFuture<ApprovalDecision>> awaitingWire = new ArrayList<>();
    private Consumer<Notice> listener;
    private boolean closed;

    ApprovalBroker(boolean enabled, SessionApprovalGrants grants, String sessionId) {
        this.enabled = enabled;
        this.grants = Objects.requireNonNull(grants, "grants");
        this.sessionId = Objects.requireNonNull(sessionId, "sessionId");
    }

    @Override
    public CompletionStage<ApprovalDecision> request(ApprovalRequest request) {
        Objects.requireNonNull(request, "request");
        CompletableFuture<ApprovalDecision> decision = new CompletableFuture<>();
        synchronized (this) {
            if (closed) {
                decision.complete(rejected("Protocol connection is closed"));
                return decision;
            }
            if (!enabled) {
                ApprovalDecision rejected = rejected("Client did not negotiate approval requests");
                unpublished.add(
                        new Notice(request, false, null, null, false, null, rejected,
                                releaseAfterWire(decision, rejected)));
            } else if (pending.size() >= MAX_PENDING) {
                ApprovalDecision rejected = rejected("Protocol approval capacity is exhausted");
                unpublished.add(
                        new Notice(request, false, null, null, false, null, rejected,
                                releaseAfterWire(decision, rejected)));
            } else if (pending.containsKey(request.approvalId())) {
                ApprovalDecision rejected = rejected("Duplicate approval identity");
                unpublished.add(
                        new Notice(request, false, null, null, false, null, rejected,
                                releaseAfterWire(decision, rejected)));
            } else {
                boolean representable = request.call().input() instanceof ToolInput.Json
                        && request.call().input().raw().getBytes(StandardCharsets.UTF_8).length <= MAX_ARGUMENT_BYTES
                        && request.call().input().raw().length() <= 262_144;
                SessionApprovalGrants.Offers offers = grants.offers(sessionId, request);
                SessionApprovalGrants.Lifetime active =
                        representable ? grants.active(sessionId, offers).orElse(null) : null;
                if (active != null) {
                    ApprovalDecision approved = new ApprovalDecision(ApprovalDecision.Outcome.APPROVED,
                            active == SessionApprovalGrants.Lifetime.PROJECT ? "compileflow-project-grant" : "compile"
                            + "flow-session-grant",
                            "Automatically approved by an active "
                            + (active == SessionApprovalGrants.Lifetime.PROJECT
                            ? "canonical-workspace project"
                            : "Runtime Session") + " grant", Instant.now());
                    unpublished.add(
                            new Notice(request, true, offers.session(), offers.project(), true, active, approved,
                                    releaseAfterWire(decision, approved)));
                } else if (!representable) {
                    ApprovalDecision rejected = rejected("Exact tool arguments exceed the protocol approval bound");
                    unpublished.add(
                            new Notice(request, false, offers.session(), offers.project(), false, null, rejected,
                                    releaseAfterWire(decision, rejected)));
                } else {
                    Pending value = new Pending(request, decision, offers);
                    pending.put(request.approvalId(), value);
                    decision.whenComplete((ignored, failure) -> {
                        synchronized (ApprovalBroker.this) {
                            pending.remove(request.approvalId(), value);
                        }
                    });
                    unpublished.add(
                            new Notice(request, representable, offers.session(), offers.project(), false, null, null, () -> {}));
                }
            }
        }
        publish();
        return decision;
    }

    void attach(Consumer<Notice> value) {
        synchronized (this) {
            if (listener != null) {
                throw new IllegalStateException("Approval listener is already attached");
            }
            listener = Objects.requireNonNull(value, "value");
        }
        publish();
    }

    Decision claim(AppProtocol.ApprovalRespondParams response) {
        Objects.requireNonNull(response, "response");
        ApprovalDecision.Outcome outcome = response.outcome() == AppProtocol.ApprovalOutcome.APPROVED
                ? ApprovalDecision.Outcome.APPROVED
                : ApprovalDecision.Outcome.REJECTED;
        boolean reusableScope = response.scope() != AppProtocol.ApprovalScope.ONCE;
        Pending value;
        Instant decidedAt;
        synchronized (this) {
            if (closed) {
                throw new IllegalStateException("Protocol approval bridge is closed");
            }
            value = pending.get(response.approvalId());
            if (value == null || value.claimed()) {
                throw new IllegalArgumentException("Approval identity is not pending");
            }
            if (reusableScope && outcome != ApprovalDecision.Outcome.APPROVED) {
                throw new IllegalArgumentException("Only an approved request can install a reusable grant");
            }
            SessionApprovalGrants.Offer selected = value.offers().forScope(response.scope());
            if (reusableScope && (selected == null || !grants.canGrant(sessionId, selected))) {
                throw new IllegalArgumentException("The pending approval has no available reusable scope");
            }
            decidedAt = Instant.now();
            if (!decidedAt.isBefore(value.request().expiresAt())) {
                pending.remove(response.approvalId(), value);
                value.future().complete(new ApprovalDecision(ApprovalDecision.Outcome.EXPIRED,
                        "compileflow-app-server", "Approval expired before decision", decidedAt));
                throw new IllegalArgumentException("Approval identity has expired");
            }
            value.claimed(true);
        }
        ApprovalDecision decision = new ApprovalDecision(outcome, response.actor(), response.reason(), decidedAt);
        SessionApprovalGrants.Offer selected = value.offers().forScope(response.scope());
        AtomicReference<ApprovalDecision> committed =
                new AtomicReference<>(decision);
        Runnable commit =
                selected != null && selected.lifetime() == SessionApprovalGrants.Lifetime.PROJECT
                ? () -> {
            try {
                commitProjectGrant(value, selected, response.actor(), decision.decidedAt());
            } catch (ProjectApprovalGrantStore.CapacityExceededException full) {
                committed.set(
                        rejected("Project approval capacity was exhausted before activation; no grant was installed"));
            }
        }
                : () -> {};
        return new Decision(value.request(), committed::get, response.scope(), selected, commit, () -> {
            synchronized (ApprovalBroker.this) {
                if (closed || pending.get(response.approvalId()) != value) {
                    return;
                }
                if (selected != null && selected.lifetime() == SessionApprovalGrants.Lifetime.RUNTIME_SESSION) {
                    grants.grant(sessionId, selected, response.actor(), decision.decidedAt());
                }
                pending.remove(response.approvalId(), value);
            }
            value.future().complete(committed.get());
        });
    }

    private synchronized void commitProjectGrant(Pending value, SessionApprovalGrants.Offer selected, String actor,
            Instant decidedAt) {
        if (closed || !value.claimed()) {
            throw new IllegalStateException("Protocol connection closed before project approval acknowledgement");
        }
        grants.grant(sessionId, selected, actor, decidedAt);
    }

    synchronized boolean isPending(String approvalId) {
        Pending value = pending.get(approvalId);
        return value != null && !value.claimed();
    }

    private Runnable releaseAfterWire(CompletableFuture<ApprovalDecision> future, ApprovalDecision decision) {
        awaitingWire.add(future);
        return () -> {
            ApprovalDecision released = decision;
            synchronized (ApprovalBroker.this) {
                if (!awaitingWire.remove(future)) {
                    return;
                }
                if (closed) {
                    released = rejected("Protocol connection closed before approval receipt");
                }
            }
            future.complete(released);
        };
    }

    private void publish() {
        Consumer<Notice> current;
        List<Notice> notices;
        synchronized (this) {
            current = listener;
            if (current == null || unpublished.isEmpty()) {
                return;
            }
            notices = List.copyOf(unpublished);
            unpublished.clear();
        }
        notices.forEach(current);
    }

    @Override
    public void close() {
        List<CompletableFuture<ApprovalDecision>> unresolved;
        synchronized (this) {
            if (closed) {
                return;
            }
            closed = true;
            unresolved = pending
                .values()
                .stream()
                .map(Pending::future)
                .collect(Collectors.toCollection(ArrayList::new));
            unresolved.addAll(awaitingWire);
            pending.clear();
            awaitingWire.clear();
            unpublished.clear();
        }
        ApprovalDecision decision = rejected("Protocol connection closed before approval");
        unresolved.forEach(future -> future.complete(decision));
    }

    private static ApprovalDecision rejected(String reason) {
        return new ApprovalDecision(ApprovalDecision.Outcome.REJECTED, "compileflow-app-server", reason, Instant.now());
    }

    record Notice(ApprovalRequest request, boolean representable, SessionApprovalGrants.Offer sessionOffer,
            SessionApprovalGrants.Offer projectOffer, boolean autoApproved,
            SessionApprovalGrants.Lifetime autoApprovedLifetime, ApprovalDecision resolution, Runnable release) {
        Notice {
            Objects.requireNonNull(request, "request");
            Objects.requireNonNull(release, "release");
        }

        Notice(ApprovalRequest request, boolean representable) {
            this(request, representable, null, null, false, null, null, () -> {});
        }
    }

    record Decision(ApprovalRequest request, Supplier<ApprovalDecision> currentDecision,
            AppProtocol.ApprovalScope scope, SessionApprovalGrants.Offer selectedOffer, Runnable commit,
            Runnable release) {
        Decision {
            Objects.requireNonNull(request, "request");
            Objects.requireNonNull(currentDecision, "currentDecision");
            Objects.requireNonNull(scope, "scope");
            Objects.requireNonNull(commit, "commit");
            Objects.requireNonNull(release, "release");
        }

        ApprovalDecision decision() {
            return currentDecision.get();
        }

        @Override
        public AppProtocol.ApprovalScope scope() {
            return decision().outcome() == ApprovalDecision.Outcome.APPROVED ? scope : AppProtocol.ApprovalScope.ONCE;
        }

        @Override
        public SessionApprovalGrants.Offer selectedOffer() {
            return decision().outcome() == ApprovalDecision.Outcome.APPROVED ? selectedOffer : null;
        }
    }

    private static final class Pending {
        private final ApprovalRequest request;
        private final CompletableFuture<ApprovalDecision> future;
        private final SessionApprovalGrants.Offers offers;
        private boolean claimed;

        private Pending(ApprovalRequest request, CompletableFuture<ApprovalDecision> future,
                SessionApprovalGrants.Offers offers) {
            this.request = request;
            this.future = future;
            this.offers = offers;
        }

        ApprovalRequest request() {
            return request;
        }

        CompletableFuture<ApprovalDecision> future() {
            return future;
        }

        SessionApprovalGrants.Offers offers() {
            return offers;
        }

        boolean claimed() {
            return claimed;
        }

        void claimed(boolean value) {
            claimed = value;
        }
    }
}
