package io.github.ohyusu.longo.appserver.runtime;

import io.github.ohyusu.longo.appserver.protocol.AppProtocolLimits;

import io.github.ohyusu.longo.appserver.task.CodeQuestionProvider;
import java.util.Optional;
import java.util.concurrent.CompletionException;
import java.util.concurrent.ExecutionException;
import java.util.stream.Collectors;
import io.github.ohyusu.longo.appserver.protocol.AppProtocol;
import io.github.ohyusu.longo.appserver.protocol.ProtocolJson;
import io.github.ohyusu.longo.appserver.protocol.ProtocolTransport;
import io.github.ohyusu.longo.governance.approval.ApprovalDecision;
import io.github.ohyusu.longo.governance.approval.ApprovalRequest;
import io.github.ohyusu.longo.api.event.AgentEvent;
import io.github.ohyusu.longo.api.event.AgentEventCodes;
import io.github.ohyusu.longo.api.identity.ExactTextDigests;
import io.github.ohyusu.longo.api.identity.MessageId;
import io.github.ohyusu.longo.api.runtime.RunTermination;
import io.github.ohyusu.longo.code.CodeAgentService;
import io.github.ohyusu.longo.code.CodeAgentRun;
import io.github.ohyusu.longo.code.evidence.CodeRunOutcome;
import io.github.ohyusu.longo.code.evidence.CodeWorkspaceDiffEntry;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.TreeSet;
import java.util.UUID;
import java.util.concurrent.Flow;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.Consumer;
import java.util.function.Supplier;

/**
 * Demand-aware projection from generic Runtime events to the stable app protocol.
 */
final class RunEventProjector implements Flow.Subscriber<AgentEvent> {
    private static final int FINAL_TEXT_CHUNK_CHARACTERS = 48 * 1_024;
    private static final int MAX_COMPACT_DELTA_CHARACTERS = 48 * 1_024;
    private static final int MAX_RETAINED_SNAPSHOT_EVENTS = 10_000;
    private static final long MAX_RETAINED_SNAPSHOT_BYTES = 16L * 1_024 * 1_024;
    private static final int MAX_SNAPSHOT_PAGE_BYTES = 512 * 1_024;
    private final CodeAgentRun run;
    private final String sessionId;
    private final boolean assistantDeltas;
    private final ApprovalBroker approvals;
    private final QuestionBroker questions;
    private final Consumer<CodeApprovalReceipt> approvalReceiptSink;
    private final ProtocolTransport.Writer writer;
    private final MessageId initialInputId;
    private final Consumer<CodeRunOutcome> terminalListener;
    private final Supplier<Map<String, Object>> providerUsageDetails;
    private final Map<String, Object> runPresentationDetails;
    private final AtomicLong sequence = new AtomicLong();
    private final AtomicBoolean finalEmitted = new AtomicBoolean();
    private final Set<String> artifacts = new TreeSet<>();
    private final List<CodeApprovalReceipt> approvalReceipts = new ArrayList<>();
    private final List<AppProtocol.AppEvent> snapshotEvents = new ArrayList<>();
    private volatile Flow.Subscription subscription;
    private volatile boolean eventsDone;
    private volatile Throwable eventsFailure;
    private volatile boolean runtimeEventProjectionComplete = true;
    private volatile Integer runtimeLogicalModelCalls;
    private volatile boolean outcomeDone;
    private volatile CodeRunOutcome outcome;
    private volatile Throwable outcomeFailure;
    private CodeAgentService.WorkspaceDiffSnapshot liveDiffPageSource;
    private long snapshotBytes;
    private long frozenThroughSequence;
    private boolean snapshotComplete = true;

    RunEventProjector(CodeAgentRun run, String sessionId, boolean assistantDeltas, ApprovalBroker approvals,
            QuestionBroker questions, Consumer<CodeApprovalReceipt> approvalReceiptSink, ProtocolTransport.Writer writer,
            MessageId initialInputId, Consumer<CodeRunOutcome> terminalListener,
            Supplier<Map<String, Object>> providerUsageDetails, Map<String, Object> runPresentationDetails) {
        this.run = Objects.requireNonNull(run, "run");
        this.sessionId = Objects.requireNonNull(sessionId, "sessionId");
        this.assistantDeltas = assistantDeltas;
        this.approvals = Objects.requireNonNull(approvals, "approvals");
        this.questions = Objects.requireNonNull(questions, "questions");
        this.approvalReceiptSink = Objects.requireNonNull(approvalReceiptSink, "approvalReceiptSink");
        this.writer = Objects.requireNonNull(writer, "writer");
        this.initialInputId = Objects.requireNonNull(initialInputId, "initialInputId");
        this.terminalListener = Objects.requireNonNull(terminalListener, "terminalListener");
        this.providerUsageDetails = Objects.requireNonNull(providerUsageDetails, "providerUsageDetails");
        this.runPresentationDetails = Map.copyOf(runPresentationDetails);
    }

    void start() {
        run.events().subscribe(this);
        approvals.attach(this::approvalRequested);
        questions.attach(this::questionRequested);
        run.outcome().whenComplete((value, failure) -> {
            outcome = value;
            outcomeFailure = unwrap(failure);
            outcomeDone = true;
            emitFinalIfReady();
        });
    }

    String runId() {
        return run.id().value();
    }

    synchronized SnapshotPage snapshot(long requestedSequence, int cursor, int maximum) {
        long currentSequence = sequence.get();
        if (requestedSequence < 0 || requestedSequence > currentSequence) {
            throw new IllegalArgumentException("Runtime snapshot watermark is outside the current Run");
        }
        if (maximum < 1 || maximum > AppProtocolLimits.MAX_RUNTIME_SNAPSHOT_EVENTS) {
            throw new IllegalArgumentException("Runtime snapshot page exceeds its event bound");
        }
        long resolvedSequence = requestedSequence == 0 ? currentSequence : requestedSequence;
        frozenThroughSequence = Math.max(frozenThroughSequence, resolvedSequence);
        if (!snapshotComplete) {
            if (cursor != 0) {
                throw new IllegalArgumentException("Incomplete Runtime snapshots have no page cursor");
            }
            return new SnapshotPage(resolvedSequence, 0, List.of(), -1, 0, false, false);
        }
        List<AppProtocol.AppEvent> stable =
                snapshotEvents
            .stream()
            .filter(event -> event.sequence() <= resolvedSequence)
            .toList();
        boolean terminal =
                stable
            .stream()
            .anyMatch(event -> event.type().equals("run/completed") || event.type().equals("run/failed"));
        if (cursor < 0 || cursor > stable.size()) {
            throw new IllegalArgumentException("Runtime snapshot cursor exceeds the stable watermark");
        }
        List<AppProtocol.AppEvent> page = new ArrayList<>();
        int bytes = 0;
        int index = cursor;
        while (index < stable.size() && page.size() < maximum) {
            AppProtocol.AppEvent event = stable.get(index);
            int eventBytes = encodedEventBytes(event);
            if (!page.isEmpty() && bytes + eventBytes > MAX_SNAPSHOT_PAGE_BYTES) {
                break;
            }
            page.add(event);
            bytes = Math.addExact(bytes, eventBytes);
            index++;
        }
        int next = index < stable.size() ? index : -1;
        return new SnapshotPage(resolvedSequence, cursor, List.copyOf(page), next, stable.size(), true, terminal);
    }

    CodeRunOutcome terminalOutcome() {
        return outcome;
    }

    boolean advertises(String uri) {
        synchronized (artifacts) {
            return artifacts.contains(uri);
        }
    }

    synchronized AppProtocol.WorkspaceDiffResult diff(int cursor, int maximum,
            Supplier<CodeAgentService.WorkspaceDiffSnapshot> currentSnapshot) {
        Objects.requireNonNull(currentSnapshot, "currentSnapshot");
        CodeAgentService.WorkspaceDiffSnapshot snapshot;
        if (cursor == 0 || liveDiffPageSource == null) {
            snapshot = Objects.requireNonNull(currentSnapshot.get(), "Code service returned no workspace Diff");
            liveDiffPageSource = snapshot;
        } else {
            // An active workspace may change between page requests. Continue
            // from the exact cursor-zero snapshot instead of splicing two
            // different workspace states into one client result.
            snapshot = liveDiffPageSource;
        }
        Map<String, CodeWorkspaceDiffEntry> byPath = snapshot
            .entries()
            .stream()
            .collect(Collectors.toUnmodifiableMap(CodeWorkspaceDiffEntry::path, value -> value));
        if (byPath.size() != snapshot.changes().files().size()) {
            throw new IllegalStateException("Workspace Diff evidence is incomplete");
        }
        List<AppProtocol.DiffEntry> all =
                snapshot
            .changes()
            .files()
            .entrySet()
            .stream()
            .sorted(Map.Entry.comparingByKey())
            .map(entry -> {
                CodeWorkspaceDiffEntry exact = byPath.get(entry.getKey());
                if (exact == null || !exact.currentDigest().equals(entry.getValue())) {
                    throw new IllegalStateException("Workspace Diff evidence disagrees with its snapshot");
                }
                return new AppProtocol.DiffEntry(exact.path(), exact.baselineDigest(), exact.currentDigest(),
                        exact.additions(), exact.deletions(), exact.patchUri(), exact.patchDigest(), exact.patchBytes(),
                        exact.patchAvailable(), exact.unavailableReasonCode(), exact.unavailableReason());
            })
            .toList();
        if (cursor > all.size()) {
            throw new IllegalArgumentException("Workspace Diff cursor exceeds the snapshot");
        }
        int end = Math.min(all.size(), Math.addExact(cursor, maximum));
        List<AppProtocol.DiffEntry> page = all.subList(cursor, end);
        synchronized (artifacts) {
            snapshot
                .entries()
                .stream()
                .filter(CodeWorkspaceDiffEntry::patchAvailable)
                .forEach(value -> artifacts.add(value.patchUri()));
        }
        int next = end < all.size() ? end : -1;
        return new AppProtocol.WorkspaceDiffResult(runId(), cursor, page, next, all.size(), snapshot.truncated());
    }

    synchronized Optional<AppProtocol.WorkspaceDiffResult> retainedDiffContinuation(int cursor, int maximum) {
        if (cursor == 0) {
            liveDiffPageSource = null;
            return Optional.empty();
        }
        // A terminal transition cannot splice a new immutable snapshot into
        // pages already opened while the Run was active.
        return liveDiffPageSource == null
                ? Optional.empty()
                : Optional.of(diff(cursor, maximum, () -> {
            throw new IllegalStateException("A continued Diff page requires its retained snapshot");
        }));
    }

    @Override
    public void onSubscribe(Flow.Subscription value) {
        if (subscription != null) {
            value.cancel();
            return;
        }
        subscription = Objects.requireNonNull(value, "value");
        Map<String, Object> details = new LinkedHashMap<>(runPresentationDetails);
        details.put("state", run.state().name());
        details.put("messageId", initialInputId.value());
        emit("run/started", "", "", false, Map.copyOf(details), () -> value.request(1));
    }

    @Override
    public void onNext(AgentEvent event) {
        Objects.requireNonNull(event, "event");
        Flow.Subscription current = subscription;
        if (current == null) {
            return;
        }
        String code = event.code().value();
        if (code.equals(AgentEventCodes.RUN_COMPLETED.value()) || code.equals(AgentEventCodes.RUN_FAILED.value())
                || code.equals(AgentEventCodes.RUN_CANCELLED.value())) {
            runtimeEventProjectionComplete = Boolean.parseBoolean(event
                .attributes()
                .getOrDefault("eventProjectionComplete", "true"));
            String logicalCalls = event.attributes().get("logicalModelCalls");
            if (logicalCalls != null) {
                int parsed = Integer.parseInt(logicalCalls);
                if (parsed < 0 || !Integer.toString(parsed).equals(logicalCalls)) {
                    throw new IllegalArgumentException("Invalid Runtime logical model-call count");
                }
                runtimeLogicalModelCalls = parsed;
            }
        }
        Projection projection = project(event);
        if (projection == null) {
            current.request(1);
            return;
        }
        emit(projection.type(), event.turnId().map(Object::toString).orElse(""), event
            .toolCallId()
            .map(Object::toString)
            .orElse(""), projection.authoritative(), projection.data(), () -> current.request(1));
    }

    @Override
    public void onError(Throwable failure) {
        eventsFailure = unwrap(failure);
        eventsDone = true;
        emitFinalIfReady();
    }

    @Override
    public void onComplete() {
        eventsDone = true;
        emitFinalIfReady();
    }

    void cancel(String reason) {
        Flow.Subscription current = subscription;
        if (current != null) {
            current.cancel();
        }
        run.cancel(reason);
    }

    private Projection project(AgentEvent event) {
        String code = event.code().value();
        if (code.equals(AgentEventCodes.RUN_STARTED.value()) || code.equals(AgentEventCodes.RUN_COMPLETED.value())
                || code.equals(AgentEventCodes.RUN_FAILED.value()) || code.equals(AgentEventCodes.RUN_CANCELLED.value())) {
            return null;
        }
        Map<String, Object> data = attributes(event, false);
        if (code.equals(AgentEventCodes.TURN_PREPARED.value())) {
            return new Projection("turn/started", false, data);
        }
        if (code.equals(AgentEventCodes.MODEL_STARTED.value())) {
            return new Projection("assistant/start", false, data);
        }
        if (code.equals(AgentEventCodes.MODEL_DELTA.value())) {
            return assistantDeltas ? new Projection("assistant/delta", false, data) : null;
        }
        if (code.equals(AgentEventCodes.MODEL_TOOL_CALL_DELTA.value())) {
            return assistantDeltas ? new Projection("assistant/tool-call-delta", false, data) : null;
        }
        if (code.equals(AgentEventCodes.MODEL_RESPONSE_OBSERVED.value())) {
            return new Projection("assistant/end", true, data);
        }
        if (code.equals(AgentEventCodes.MODEL_USAGE_OBSERVED.value())) {
            return new Projection("provider/usage", true, data);
        }
        if (code.equals(AgentEventCodes.FINALIZATION_CONTINUED.value())) {
            return new Projection("assistant/retracted", true, data);
        }
        if (code.equals(AgentEventCodes.MODEL_PROVIDER_EVENT.value())
                && "product.provider-call-v1".equals(data.get("providerCode"))) {
            return new Projection("provider/call", true, data);
        }
        if (code.equals(AgentEventCodes.MODEL_PROVIDER_EVENT.value())
                && "product.provider-retry-v1".equals(data.get("providerCode"))) {
            return new Projection("provider/retry", false, providerRetry(data));
        }
        if (code.equals(AgentEventCodes.MODEL_PROVIDER_EVENT.value())
                && ("deepseek.reasoning.started".equals(data.get("providerCode"))
                || "deepseek.reasoning.progress".equals(data.get("providerCode")))) {
            return new Projection("provider/progress", false, providerActivity(data));
        }
        if (code.equals(AgentEventCodes.TOOL_PROPOSED.value())) {
            return new Projection("tool/proposed", false, data);
        }
        if (code.equals(AgentEventCodes.TOOL_STARTED.value())) {
            return new Projection("tool/started", false, data);
        }
        if (code.equals(AgentEventCodes.TOOL_PROGRESS.value())) {
            return new Projection("tool/progress", false, data);
        }
        if (code.equals(AgentEventCodes.TOOL_SUCCEEDED.value()) || code.equals(AgentEventCodes.TOOL_FAILED.value())
                || code.equals(AgentEventCodes.TOOL_RESULT_REJECTED.value())) {
            return new Projection("tool/finished", true, data);
        }
        if (code.equals(AgentEventCodes.STEERING_ACCEPTED.value())
                || code.equals(AgentEventCodes.FOLLOW_UP_ACCEPTED.value())) {
            return new Projection("run/input-queued", true,
                    withFact(data, "placement",
                            code.equals(AgentEventCodes.STEERING_ACCEPTED.value()) ? "STEERING" : "FOLLOW_UP"));
        }
        if (code.equals(AgentEventCodes.STEERING_CONSUMED.value())
                || code.equals(AgentEventCodes.FOLLOW_UP_CONSUMED.value())) {
            return new Projection("run/input-consumed", true,
                    withFact(data, "placement",
                            code.equals(AgentEventCodes.STEERING_CONSUMED.value()) ? "STEERING" : "FOLLOW_UP"));
        }
        if (code.equals(AgentEventCodes.MODEL_OUTCOME_UNKNOWN.value())
                || code.equals(AgentEventCodes.TOOL_OUTCOME_UNKNOWN.value())) {
            return new Projection("operation/unknown", true, data);
        }
        return new Projection("runtime/event", false, attributes(event, true));
    }

    private static Map<String, Object> attributes(AgentEvent event, boolean includeCode) {
        Map<String, Object> data = new LinkedHashMap<>();
        if (includeCode) {
            data.put("runtimeCode", event.code().value());
        }
        event
            .attributes()
            .entrySet()
            .stream()
            .sorted(Map.Entry.comparingByKey())
            .forEach(entry -> data.put(entry.getKey(), entry.getValue()));
        return Map.copyOf(data);
    }

    private static Map<String, Object> withFact(Map<String, Object> facts, String name, Object value) {
        Map<String, Object> extended = new LinkedHashMap<>(facts);
        extended.put(name, value);
        return Map.copyOf(extended);
    }

    private static Map<String, Object> providerActivity(Map<String, Object> facts) {
        Map<String, Object> activity = new LinkedHashMap<>();
        activity.put("providerCode", facts.get("providerCode"));
        if (facts.containsKey("characters")) {
            activity.put("characters", facts.get("characters"));
        }
        if (facts.containsKey("summary")) {
            activity.put("summary", facts.get("summary"));
        }
        return Map.copyOf(activity);
    }

    private static Map<String, Object> providerRetry(Map<String, Object> facts) {
        Map<String, Object> retry = new LinkedHashMap<>();
        retry.put("providerCode", facts.get("providerCode"));
        retry.put("phase", facts.get("phase"));
        retry.put("failureCode", facts.get("failureCode"));
        retry.put("failedAttempt", facts.get("failedAttempt"));
        retry.put("nextAttempt", facts.get("nextAttempt"));
        retry.put("maxAttempts", facts.get("maxAttempts"));
        retry.put("delayMillis", facts.get("delayMillis"));
        return Map.copyOf(retry);
    }

    private void approvalRequested(ApprovalBroker.Notice notice) {
        // Approval belongs to the Governance boundary, not Kernel events.
        // The broker is the causal source and can publish immediately while
        // the single Tool admission gate awaits its decision.
        if (notice.resolution() != null) {
            AppProtocol.ApprovalScope scope = notice.autoApproved()
                    ? notice.autoApprovedLifetime() == SessionApprovalGrants.Lifetime.PROJECT
                    ? AppProtocol.ApprovalScope.PROJECT
                    : AppProtocol.ApprovalScope.SESSION
                    : AppProtocol.ApprovalScope.ONCE;
            SessionApprovalGrants.Offer selected = scope == AppProtocol.ApprovalScope.PROJECT
                    ? notice.projectOffer()
                    : scope == AppProtocol.ApprovalScope.SESSION ? notice.sessionOffer() : null;
            emitApproval(notice, () -> approvalResolved(notice.request(), notice.resolution(), scope, selected, true,
                    notice.release()));
            return;
        }
        emitApproval(notice, notice.release());
    }

    /**
     * Emits the accepted manual decision before releasing Tool admission.
     */
    void approvalResolved(ApprovalBroker.Decision resolution) {
        Objects.requireNonNull(resolution, "resolution");
        // The request acknowledgement has reached the wire before this callback runs.
        // Only now may a cross-process grant become durable; the authoritative
        // resolution event and exact Tool release remain ordered after that commit.
        resolution.commit().run();
        approvalResolved(resolution.request(), resolution.decision(), resolution.scope(), resolution.selectedOffer(),
                false, resolution.release());
    }

    private void questionRequested(QuestionBroker.Notice notice) {
        CodeQuestionProvider.Request request = notice.request();
        Map<String, Object> data = new LinkedHashMap<>();
        data.put("interactionId", request.interactionId());
        data.put("question", request.question());
        data.put("options", request.options());
        data.put("allowFreeText", request.allowFreeText());
        data.put("expiresAt", request.expiresAt().toString());
        emit("question/requested", request.turnId().value(), request.toolCallId().value(), true, Map.copyOf(data), () -> {});
    }

    /**
     * Emits the exact answer receipt before releasing the waiting Product Tool.
     */
    void questionAnswered(QuestionBroker.Decision decision) {
        Objects.requireNonNull(decision, "decision");
        Map<String, Object> data = Map.of("interactionId", decision.request().interactionId(), "answer",
                decision.answer().value(), "answeredAt", decision.answer().answeredAt().toString());
        emit("question/answered", decision.request().turnId().value(), decision.request().toolCallId().value(), true,
                data, decision.release());
    }

    private void approvalResolved(ApprovalRequest request, ApprovalDecision decision, AppProtocol.ApprovalScope scope,
            SessionApprovalGrants.Offer selectedOffer, boolean automatic, Runnable afterWrite) {
        CodeApprovalReceipt receipt = approvalReceipt(request, decision, scope, selectedOffer, automatic);
        // Commit Product evidence before publishing the authoritative receipt
        // and before releasing Tool admission. A Product Host persistence
        // failure therefore remains fail-closed.
        approvalReceiptSink.accept(receipt);
        synchronized (approvalReceipts) {
            if (approvalReceipts
                .stream()
                .noneMatch(value -> value.approvalId().equals(receipt.approvalId()))) {
                approvalReceipts.add(receipt);
            }
        }
        emit("approval/resolved", request.turnId().value(), request.call().id().value(), true, receipt.data(),
                afterWrite);
    }

    private CodeApprovalReceipt approvalReceipt(ApprovalRequest request, ApprovalDecision decision,
            AppProtocol.ApprovalScope scope, SessionApprovalGrants.Offer selectedOffer, boolean automatic) {
        CodeApprovalReceipt.Scope receiptScope = switch (scope) {
            case ONCE -> CodeApprovalReceipt.Scope.ONCE;
            case SESSION -> CodeApprovalReceipt.Scope.SESSION;
            case PROJECT -> CodeApprovalReceipt.Scope.PROJECT;
        };
        return new CodeApprovalReceipt(sessionId, request.runId(), request.turnId(), request.call().id().value(),
                request.approvalId(), request.call().toolName(), sha256(request.call().input().raw()),
                request.effectKind(), request.policy(), request.expiresAt(),
                decision.outcome() == ApprovalDecision.Outcome.APPROVED
                ? CodeApprovalReceipt.Outcome.APPROVED
                : CodeApprovalReceipt.Outcome.REJECTED, decision.actor(), decision.reason(), decision.decidedAt(),
                receiptScope, automatic, selectedOffer == null ? "" : selectedOffer.scopeId(),
                selectedOffer == null ? "" : selectedOffer.kind());
    }

    private void emitApproval(ApprovalBroker.Notice notice, Runnable afterWrite) {
        ApprovalRequest request = notice.request();
        Map<String, Object> call = new LinkedHashMap<>();
        call.put("callId", request.call().id().value());
        call.put("toolName", request.call().toolName());
        call.put("argumentsSha256", sha256(request.call().input().raw()));
        if (notice.representable() && request.call().input().raw().length() <= 262_144) {
            call.put("argumentsJson", request.call().input().raw());
        }
        Map<String, Object> effect = new LinkedHashMap<>();
        effect.put("kind", request.effectKind().name());
        effect.put("timeout", request.timeout().toString());
        Map<String, Object> data = new LinkedHashMap<>();
        data.put("approvalId", request.approvalId());
        data.put("policy", request.policy());
        data.put("expiresAt", request.expiresAt().toString());
        boolean representable = notice.representable() && request.call().input().raw().length() <= 262_144;
        data.put("representable", representable);
        data.put("autoApproved", notice.autoApproved());
        SessionApprovalGrants.Offer offer = notice.sessionOffer();
        if (representable && offer != null) {
            data.put("sessionGrant",
                    Map.of("scopeId", offer.scopeId(), "kind", offer.kind(), "label", offer.label(), "lifetime",
                            "RUNTIME_SESSION"));
        }
        SessionApprovalGrants.Offer projectOffer = notice.projectOffer();
        if (representable && projectOffer != null) {
            data.put("projectGrant",
                    Map.of("scopeId", projectOffer.scopeId(), "kind", projectOffer.kind(), "label", projectOffer.label(),
                            "lifetime", "PROJECT"));
        }
        if (notice.autoApproved()) {
            String lifetime =
                    Objects.requireNonNull(notice.autoApprovedLifetime(), "auto-approved grant lifetime").name();
            data.put("autoApprovedBy", lifetime);
            data.put("explanation",
                    lifetime.equals("PROJECT")
                    ? "Active canonical-workspace project grant auto-approved this exact call"
                    : "Active Runtime Session grant auto-approved this exact call");
        }
        data.put("call", Map.copyOf(call));
        data.put("tool",
                Map.of("name", request.tool().name(), "description", request.tool().description(), "effect",
                        Map.copyOf(effect)));
        emit(!representable
                ? "warning/protocol-bound"
                : notice.autoApproved() ? "approval/auto-approved" : "approval/requested", request.turnId().value(),
                request.call().id().value(), false, Map.copyOf(data), afterWrite);
    }

    private void emitFinalIfReady() {
        if (!eventsDone || !outcomeDone || !finalEmitted.compareAndSet(false, true)) {
            return;
        }
        CodeRunOutcome current = outcome;
        if (current == null) {
            Map<String, Object> data = Map.of("reasonCode", "app-server.projection-failed", "explanation",
                    "Runtime outcome could not be projected", "runtimeEventsFailed", eventsFailure != null,
                    "productOutcomeFailed", outcomeFailure != null);
            emit("run/failed", "", "", true, data, () -> {});
            terminalListener.accept(null);
            return;
        }
        synchronized (artifacts) {
            current
                .artifacts()
                .forEach(value -> artifacts.add(value.uri()));
        }
        new TerminalEmission(current).start();
    }

    private void emit(String type, String turnId, String toolCallId, boolean authoritative, Map<String, Object> data,
            Runnable afterWrite) {
        AppProtocol.AppEvent event;
        synchronized (this) {
            event = new AppProtocol.AppEvent(1, "appevt_" + UUID.randomUUID(), sessionId, runId(), turnId, toolCallId,
                    sequence.incrementAndGet(), Instant.now().toString(), type, authoritative, data);
            retainSnapshotEvent(event);
            writer.send(ProtocolJson.notification("run/event", event), afterWrite);
        }
    }

    private void retainSnapshotEvent(AppProtocol.AppEvent event) {
        if (!snapshotComplete) {
            return;
        }
        AppProtocol.AppEvent retained = compactVolatileProjection(event);
        if (retained != event) {
            AppProtocol.AppEvent previous = snapshotEvents.remove(snapshotEvents.size() - 1);
            snapshotBytes -= encodedEventBytes(previous);
        }
        long retainedBytes = encodedEventBytes(retained);
        if (snapshotEvents.size() >= MAX_RETAINED_SNAPSHOT_EVENTS
                || snapshotBytes + retainedBytes > MAX_RETAINED_SNAPSHOT_BYTES) {
            snapshotComplete = false;
            snapshotEvents.clear();
            snapshotBytes = 0;
            return;
        }
        snapshotEvents.add(retained);
        snapshotBytes += retainedBytes;
    }

    private AppProtocol.AppEvent compactAssistantDelta(AppProtocol.AppEvent event) {
        if (!event.type().equals("assistant/delta") || snapshotEvents.isEmpty()) {
            return event;
        }
        AppProtocol.AppEvent previous = snapshotEvents.get(snapshotEvents.size() - 1);
        if (!previous.type().equals("assistant/delta") || previous.sequence() <= frozenThroughSequence
                || !previous.turnId().equals(event.turnId()) || !previous.toolCallId().equals(event.toolCallId())
                || !previous.data().keySet().equals(Set.of("text")) || !event.data().keySet().equals(Set.of("text"))
                || !(previous.data().get("text") instanceof String before)
                || !(event.data().get("text") instanceof String delta)
                || before.length() + delta.length() > MAX_COMPACT_DELTA_CHARACTERS) {
            return event;
        }
        return new AppProtocol.AppEvent(event.schemaVersion(), event.eventId(), event.sessionId(), event.runId(),
                event.turnId(), event.toolCallId(), event.sequence(), event.occurredAt(), event.type(),
                event.authoritative(), Map.of("text", before + delta));
    }

    private AppProtocol.AppEvent compactVolatileProjection(AppProtocol.AppEvent event) {
        AppProtocol.AppEvent assistant = compactAssistantDelta(event);
        if (assistant != event || snapshotEvents.isEmpty()
                || !(event.type().equals("provider/progress") || event.type().equals("tool/progress"))) {
            return assistant;
        }
        AppProtocol.AppEvent previous = snapshotEvents.get(snapshotEvents.size() - 1);
        if (!previous.type().equals(event.type()) || previous.sequence() <= frozenThroughSequence
                || !previous.turnId().equals(event.turnId()) || !previous.toolCallId().equals(event.toolCallId())
                || previous.authoritative() || event.authoritative()) {
            return event;
        }
        return new AppProtocol.AppEvent(event.schemaVersion(), event.eventId(), event.sessionId(), event.runId(),
                event.turnId(), event.toolCallId(), event.sequence(), event.occurredAt(), event.type(), false,
                event.data());
    }

    private static int encodedEventBytes(AppProtocol.AppEvent event) {
        return ProtocolJson.notification("run/event", event).length;
    }

    private static String sha256(String value) {
        try {
            return HexFormat
                .of()
                .formatHex(MessageDigest.getInstance("SHA-256").digest(value.getBytes(StandardCharsets.UTF_8)));
        } catch (NoSuchAlgorithmException impossible) {
            throw new IllegalStateException("SHA-256 is required by Java", impossible);
        }
    }

    private static Throwable unwrap(Throwable failure) {
        Throwable current = failure;
        while (current != null && current.getCause() != null
                && (current instanceof CompletionException
                || current instanceof ExecutionException)) {
            current = current.getCause();
        }
        return current;
    }

    /**
     * Produces one terminal frame only after the preceding frame reached the
     * wire. Besides bounding memory, this prevents a terminal replay running
     * on the protocol writer thread from filling that writer's own queue and
     * waiting forever for itself to drain it.
     */
    private final class TerminalEmission {
        private final CodeRunOutcome terminal;
        private final List<TerminalValue> values;
        private int valueIndex;
        private int offset;
        private int chunkIndex;
        private boolean unknownEmitted;
        private boolean finalQueued;

        private TerminalEmission(CodeRunOutcome terminal) {
            this.terminal = terminal;
            List<TerminalValue> collected = new ArrayList<>();
            collected.add(new TerminalValue("assistant", terminal.runtimeResult().text()));
            terminal
                .runtimeResult()
                .structuredOutput()
                .ifPresent(value -> collected.add(new TerminalValue("structured", value.json())));
            values = List.copyOf(collected);
        }

        private void start() {
            emitNext();
        }

        private void emitNext() {
            if (valueIndex < values.size()) {
                TerminalValue current = values.get(valueIndex);
                if (offset < current.text().length()) {
                    int end = Math.min(current.text().length(), offset + FINAL_TEXT_CHUNK_CHARACTERS);
                    if (end < current.text().length() && Character.isHighSurrogate(current.text().charAt(end - 1))) {
                        end--;
                    }
                    int index = chunkIndex++;
                    String chunk = current.text().substring(offset, end);
                    offset = end;
                    emit(current.kind() + "/final-chunk", "", "", false, Map.of("index", index, "text", chunk),
                            this::emitNext);
                    return;
                }
                valueIndex++;
                offset = 0;
                int chunks = chunkIndex;
                chunkIndex = 0;
                emit(current.kind() + "/final", "", "", true,
                        Map.of("characters", current.text().length(), "chunks", chunks, "sha256", ExactTextDigests.sha256(current.text())),
                        this::emitNext);
                return;
            }
            if (!unknownEmitted && terminal.status() == CodeRunOutcome.Status.UNKNOWN) {
                unknownEmitted = true;
                emit("operation/unknown", "", "", true, Map.of("scope", "run", "reasonCode", terminal.reasonCode()),
                        this::emitNext);
                return;
            }
            if (!finalQueued) {
                finalQueued = true;
                String type =
                        terminal.runtimeResult().termination() == RunTermination.COMPLETED
                        ? "run/completed"
                        : "run/failed";
                // Mark query state immediately before the authoritative final
                // is queued. FIFO then guarantees clients cannot observe that
                // final and race a terminal query ahead of this transition.
                terminalListener.accept(terminal);
                Map<String, Object> data = new LinkedHashMap<>(CodeRunEvidenceProjection.terminalData(terminal,
                        eventsFailure == null && runtimeEventProjectionComplete,
                        Objects.requireNonNull(providerUsageDetails.get(), "providerUsageDetails returned null"),
                        runPresentationDetails));
                Integer logicalCalls = runtimeLogicalModelCalls;
                if (logicalCalls != null) {
                    data.put("logicalModelCalls", logicalCalls);
                }
                synchronized (approvalReceipts) {
                    data.put("approvalReceipts", approvalReceipts.stream().map(CodeApprovalReceipt::data).toList());
                }
                emit(type, "", "", true, Map.copyOf(data), () -> {});
            }
        }
    }

    private record TerminalValue(String kind, String text) {
        private TerminalValue {
            Objects.requireNonNull(kind, "kind");
            Objects.requireNonNull(text, "text");
        }
    }

    private record Projection(String type, boolean authoritative, Map<String, Object> data) {}

    record SnapshotPage(long snapshotSequence, int cursor, List<AppProtocol.AppEvent> events, int nextCursor,
            int totalEvents, boolean complete, boolean terminal) {
        SnapshotPage {
            events = List.copyOf(events);
        }
    }
}
