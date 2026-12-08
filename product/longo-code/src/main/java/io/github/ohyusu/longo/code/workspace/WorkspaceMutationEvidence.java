package io.github.ohyusu.longo.code.workspace;

import io.github.ohyusu.longo.api.identity.RunId;
import io.github.ohyusu.longo.api.identity.TurnId;
import io.github.ohyusu.longo.api.message.AgentMessage;
import io.github.ohyusu.longo.api.message.MessageRole;
import io.github.ohyusu.longo.api.model.AgentModel;
import io.github.ohyusu.longo.api.model.ModelAttemptPolicy;
import io.github.ohyusu.longo.api.model.ModelAttemptStore;
import io.github.ohyusu.longo.api.model.ModelCallContext;
import io.github.ohyusu.longo.api.model.ModelCapabilities;
import io.github.ohyusu.longo.api.model.ModelRequest;
import io.github.ohyusu.longo.api.model.ModelResponse;
import io.github.ohyusu.longo.api.model.ModelStreamEvent;
import io.github.ohyusu.longo.api.tool.ToolCall;
import io.github.ohyusu.longo.api.tool.ToolInvocation;
import io.github.ohyusu.longo.api.tool.ToolResult;
import io.github.ohyusu.longo.api.tool.ToolResultPayload;
import io.github.ohyusu.longo.code.evidence.CodeDigests;
import io.github.ohyusu.longo.code.evidence.CodeJson;
import io.github.ohyusu.longo.core.model.ModelAttemptEvidence;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.CompletionStage;
import java.util.function.Consumer;

/**
 * Ephemeral, bounded evidence for complete replacements. A receipt records what
 * this workspace emitted; a turn basis records what survived into the exact
 * model request. Neither is restored from historical workspace observations.
 */
final class WorkspaceMutationEvidence {
    private static final int MAX_RECEIPTS = 4_096;
    private static final int MAX_TURNS = 128;
    private final Map<ReceiptKey, Receipt> receipts = new LinkedHashMap<>();
    private final Map<TurnKey, Set<FileVersion>> turns = new LinkedHashMap<>();

    record FileVersion(String path, String sha256) {}

    synchronized void read(ToolInvocation invocation, ToolResult result, List<Map<String, Object>> returnedFiles) {
        List<FileVersion> complete = new ArrayList<>();
        for (Map<String, Object> file : returnedFiles) {
            if (!Boolean.FALSE.equals(file.get("truncated"))
                    || !Boolean.FALSE.equals(file.get("partialEndLine"))
                    || !Integer.valueOf(1).equals(file.get("startLine"))
                    || !Objects.equals(file.get("endLine"), file.get("totalLines"))
                    || !(file.get("content") instanceof String)
                    || !(file.get("path") instanceof String path)
                    || !(file.get("sha256") instanceof String sha256)) {
                continue;
            }
            complete.add(new FileVersion(path, sha256));
        }
        remember(invocation, result, Optional.empty(), complete);
    }

    synchronized void authored(ToolInvocation invocation, ToolResult result, List<FileVersion> complete) {
        remember(invocation, result, Optional.of(CodeDigests.sha256(invocation.input().raw())), complete);
    }

    private void remember(ToolInvocation invocation, ToolResult result, Optional<String> inputDigest,
            List<FileVersion> complete) {
        if (complete.isEmpty() || result.outcome() != ToolResult.Outcome.SUCCEEDED) {
            return;
        }
        Optional<String> digest = payloadDigest(result.payload());
        if (digest.isEmpty()) {
            return;
        }
        receipts.put(new ReceiptKey(invocation.runId(), invocation.callId().value(), invocation.toolName()),
                new Receipt(digest.orElseThrow(), inputDigest, List.copyOf(complete)));
        trim(receipts, MAX_RECEIPTS);
    }

    synchronized boolean permits(ToolInvocation invocation, String path, String sha256) {
        return turns.getOrDefault(new TurnKey(invocation.runId(), invocation.turnId()), Set.of())
            .contains(new FileVersion(path, sha256));
    }

    synchronized void clear() {
        receipts.clear();
        turns.clear();
    }

    AgentModel bind(AgentModel delegate) {
        Objects.requireNonNull(delegate, "model");
        if (delegate instanceof RequestModel bound && bound.evidence == this) {
            return delegate;
        }
        return delegate instanceof ModelAttemptEvidence accounting
                ? new AccountedRequestModel(delegate, this, accounting)
                : new RequestModel(delegate, this);
    }

    private synchronized void observe(ModelRequest request, ModelCallContext context) {
        Map<String, ToolCall> visibleCalls = new HashMap<>();
        for (AgentMessage message : request.messages()) {
            if (message.role() == MessageRole.ASSISTANT) {
                for (ToolCall call : message.toolCalls()) {
                    visibleCalls.put(call.id().value(), call);
                }
            }
        }
        Set<FileVersion> complete = new LinkedHashSet<>();
        for (AgentMessage message : request.messages()) {
            if (message.role() != MessageRole.TOOL || message.toolResult().isEmpty()
                    || message.inResponseTo().isEmpty()) {
                continue;
            }
            var fact = message.toolResult().orElseThrow();
            if (fact.outcome() != ToolResult.Outcome.SUCCEEDED
                    || fact.admission() != ToolResult.ResultAdmission.ACCEPTED) {
                continue;
            }
            String callId = message.inResponseTo().orElseThrow().value();
            Receipt receipt = receipts.get(new ReceiptKey(context.runId(), callId, fact.toolName()));
            if (receipt == null || !payloadDigest(message.toolResultPayload().orElseThrow())
                    .equals(Optional.of(receipt.payloadDigest()))) {
                continue;
            }
            if (receipt.inputDigest().isPresent()) {
                ToolCall call = visibleCalls.get(callId);
                if (call == null || !call.toolName().equals(fact.toolName())
                        || !CodeDigests.sha256(call.input().raw()).equals(receipt.inputDigest().orElseThrow())) {
                    continue;
                }
            }
            complete.addAll(receipt.files());
        }
        turns.put(new TurnKey(context.runId(), context.turnId()), Set.copyOf(complete));
        trim(turns, MAX_TURNS);
    }

    private static Optional<String> payloadDigest(ToolResultPayload payload) {
        // Workspace tools emit one exact text part plus the same structured JSON.
        // A projected marker, changed presentation, or resource is not that receipt.
        if (payload.parts().size() != 1 || !(payload.parts().get(0) instanceof ToolResultPayload.Text text)
                || payload.structuredJson().isEmpty()) {
            return Optional.empty();
        }
        return Optional.of(CodeDigests.sha256(CodeJson.write(List.of(text.value(),
                payload.structuredJson().orElseThrow()))));
    }

    private static <K, V> void trim(Map<K, V> values, int maximum) {
        while (values.size() > maximum) {
            var first = values.keySet().iterator();
            first.next();
            first.remove();
        }
    }

    private record ReceiptKey(RunId runId, String callId, String toolName) {}
    private record TurnKey(RunId runId, TurnId turnId) {}
    private record Receipt(String payloadDigest, Optional<String> inputDigest, List<FileVersion> files) {}

    private static class RequestModel implements AgentModel {
        private final AgentModel delegate;
        private final WorkspaceMutationEvidence evidence;

        private RequestModel(AgentModel delegate, WorkspaceMutationEvidence evidence) {
            this.delegate = delegate;
            this.evidence = evidence;
        }

        @Override
        public String id() {
            return delegate.id();
        }

        @Override
        public Optional<String> executionScope() {
            return delegate.executionScope();
        }

        @Override
        public ModelCapabilities capabilities() {
            return delegate.capabilities();
        }

        @Override
        public CompletionStage<ModelResponse> generate(ModelRequest request, ModelCallContext context,
                Consumer<ModelStreamEvent> eventSink) {
            evidence.observe(request, context);
            return delegate.generate(request, context, eventSink);
        }
    }

    private static final class AccountedRequestModel extends RequestModel implements ModelAttemptEvidence {
        private final ModelAttemptEvidence accounting;

        private AccountedRequestModel(AgentModel delegate, WorkspaceMutationEvidence evidence,
                ModelAttemptEvidence accounting) {
            super(delegate, evidence);
            this.accounting = accounting;
        }

        @Override
        public String modelId() {
            return accounting.modelId();
        }

        @Override
        public Optional<String> modelExecutionScope() {
            return accounting.modelExecutionScope();
        }

        @Override
        public ModelAttemptPolicy policy() {
            return accounting.policy();
        }

        @Override
        public Optional<AcceptedOutcome> acceptedOutcome(ModelRequest request, ModelCallContext context) {
            return accounting.acceptedOutcome(request, context);
        }

        @Override
        public List<ModelAttemptStore.AttemptEvidence> physicalAttempts(ModelRequest request, ModelCallContext context) {
            return accounting.physicalAttempts(request, context);
        }
    }
}
