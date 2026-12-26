package io.github.ohyusu.longo.harness.session;

import io.github.ohyusu.longo.api.admission.AdmissionDecision;
import io.github.ohyusu.longo.api.model.ModelCallContext;
import io.github.ohyusu.longo.api.model.ModelRequest;
import io.github.ohyusu.longo.api.model.ModelResponse;
import io.github.ohyusu.longo.api.tool.ToolExecutionContext;
import io.github.ohyusu.longo.api.tool.ToolInvocation;
import io.github.ohyusu.longo.harness.step.HarnessStepContext;
import io.github.ohyusu.longo.harness.step.HarnessStepSnapshot;
import io.github.ohyusu.longo.harness.step.LocalSourcePermit;
import io.github.ohyusu.longo.harness.step.PreparedSourceContext;
import io.github.ohyusu.longo.harness.step.StepSourceEvidence;
import io.github.ohyusu.longo.harness.step.StepSourceResolver;
import java.util.List;
import java.util.function.Supplier;

/** Current original-source READ fences surround the existing source resolver at actual boundaries. */
final class LocalForkSources implements StepSourceResolver {
    private final AgentSession session;
    private final AgentSession.TurnEntry turn;
    private final StepSourceResolver base;

    LocalForkSources(AgentSession session, AgentSession.TurnEntry turn, StepSourceResolver base) {
        this.session = session; this.turn = turn; this.base = base;
    }

    private void requireCurrent() {
        if (session.closed || session.active != turn || turn.status.terminal())
            throw new SessionAppendRejectedException("fork.scope-closed", "Original fork scope is closed");
        try { session.forkOrigin.verify(session); session.forkOrigin.requireCurrent(); }
        catch (RuntimeException denied) {
            throw new SessionAppendRejectedException("fork.source-unavailable", "Original fork source is unavailable");
        }
    }

    @Override public PreparedSourceContext prepare(HarnessStepContext original) {
        synchronized (session.lock) {
            requireCurrent();
            return base == null ? new PreparedSourceContext(original, List.of(), StepSourceEvidence.NONE)
                    : base.prepare(original);
        }
    }

    @Override public LocalSourcePermit bind(PreparedSourceContext prepared, HarnessStepSnapshot snapshot) {
        synchronized (session.lock) {
            requireCurrent();
            var delegate = base == null ? null : base.bind(prepared, snapshot);
            var permit = new LocalSourcePermit() {
                private boolean admitted;
                private boolean observed;
                private AdmissionDecision boundary(Supplier<AdmissionDecision> action) {
                    synchronized (session.lock) {
                        try { requireCurrent(); return action.get(); }
                        catch (SessionAppendRejectedException rejected) {
                            return AdmissionDecision.reject(rejected.reasonCode(), rejected.getMessage());
                        }
                    }
                }
                @Override public StepSourceEvidence sourceEvidence() { return prepared.evidence(); }
                @Override public AdmissionDecision admitProvider(ModelRequest request, ModelCallContext context) {
                    return boundary(() -> {
                        if (admitted || request != snapshot.providerRequest()
                                || !context.runId().equals(prepared.context().runId())
                                || !context.turnId().equals(prepared.context().turnId())) return mismatch();
                        var result = delegate == null ? AdmissionDecision.accept() : delegate.admitProvider(request, context);
                        admitted = result.outcome() == AdmissionDecision.Outcome.ACCEPT;
                        return result;
                    });
                }
                @Override public AdmissionDecision recheckProvider() {
                    return boundary(() -> {
                        if (!admitted || observed) return mismatch();
                        return delegate == null ? AdmissionDecision.accept() : delegate.recheckProvider();
                    });
                }
                @Override public AdmissionDecision observeProvider(ModelResponse response) {
                    return boundary(() -> {
                        if (!admitted || observed) return mismatch();
                        observed = true;
                        return delegate == null ? AdmissionDecision.accept() : delegate.observeProvider(response);
                    });
                }
                @Override public AdmissionDecision admitTool(ToolInvocation invocation, ToolExecutionContext context) {
                    return boundary(() -> {
                        if (!admitted || !observed || !invocation.runId().equals(prepared.context().runId())
                                || !invocation.turnId().equals(prepared.context().turnId())) return mismatch();
                        return delegate == null ? AdmissionDecision.accept() : delegate.admitTool(invocation, context);
                    });
                }
                @Override public AdmissionDecision beforeCausalAppend(CausalBoundary boundary, List<SessionEntry> entries) {
                    return boundary(() -> {
                        if (!admitted || !observed || entries.stream().anyMatch(e -> !e.runId().equals(prepared.context().runId())))
                            return mismatch();
                        return delegate == null ? AdmissionDecision.accept() : delegate.beforeCausalAppend(boundary, entries);
                    });
                }
                private AdmissionDecision mismatch() {
                    return AdmissionDecision.reject("fork.step-binding-mismatch", "Fork source permit belongs to another Step");
                }
            };
            turn.sourcePermit = permit;
            return permit;
        }
    }
}
