package io.github.ohyusu.longo.producthost.context;

import java.util.HashSet;
import java.util.LinkedHashMap;
import io.github.ohyusu.longo.api.identity.ExactTextDigests;
import io.github.ohyusu.longo.api.identity.MessageId;
import io.github.ohyusu.longo.api.identity.ModelRequestProjection;
import io.github.ohyusu.longo.api.message.AgentMessage;
import io.github.ohyusu.longo.api.message.MessageRole;
import io.github.ohyusu.longo.api.model.ModelRequest;
import io.github.ohyusu.longo.api.tool.ToolCall;
import io.github.ohyusu.longo.api.tool.ToolResult;
import io.github.ohyusu.longo.harness.context.ContextProjector;
import io.github.ohyusu.longo.harness.step.ContributionIdentity;
import io.github.ohyusu.longo.harness.step.HarnessStepContext;
import io.github.ohyusu.longo.producthost.session.ProductToolExchangeCheckpointState;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.HexFormat;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionStage;
import tools.jackson.core.JacksonException;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.json.JsonMapper;

/**
 * Replaces old complete Tool exchanges with a deterministic Provider-only
 * checkpoint while preserving the lossless canonical Session.
 */
public final class ToolExchangeCheckpointProjector implements ContextProjector {
    private static final int RETAIN_RECENT_EXCHANGES = 8;
    private static final long RETAIN_RECENT_EXCHANGE_TOKENS = 20_000L;
    private static final int MAX_DETAILS = 64;
    private static final int MAX_OLDER_TOOL_NAMES = 32;
    private static final int MAX_ARGUMENT_VALUE_CHARACTERS = 240;
    private static final int MAX_ARGUMENT_DETAIL_CHARACTERS = 1_024;
    private static final int MAX_PATCH_PATHS = 16;
    private static final int MAX_RESULT_DETAIL_CHARACTERS = 320;
    private static final Set<String> USEFUL_ARGUMENTS = Set.of("command", "depth", "file", "filepath", "files", "limit",
            "offset", "path", "paths", "pattern", "query", "root", "symbol", "target");
    private static final ObjectMapper JSON = JsonMapper.builder().build();
    private final long contextHighWatermark;
    private final long contextTarget;
    private final RevisionedProjectionStateStore<ProductToolExchangeCheckpointState> stateStore;

    public ToolExchangeCheckpointProjector(long contextWindowTokens, int maximumOutputTokens) {
        this(contextWindowTokens, maximumOutputTokens,
                RevisionedProjectionStateStore.inMemory(ProductToolExchangeCheckpointState::revision));
    }

    public ToolExchangeCheckpointProjector(long contextWindowTokens, int maximumOutputTokens,
            RevisionedProjectionStateStore<ProductToolExchangeCheckpointState> stateStore) {
        contextHighWatermark = ToolResultCompactionProjector.admissionTokens(contextWindowTokens, maximumOutputTokens);
        contextTarget = contextHighWatermark * 3 / 4;
        this.stateStore = Objects.requireNonNull(stateStore, "stateStore");
    }

    ToolExchangeCheckpointProjector(long contextHighWatermark, long contextTarget) {
        this(contextHighWatermark, contextTarget,
                RevisionedProjectionStateStore.inMemory(ProductToolExchangeCheckpointState::revision));
    }

    ToolExchangeCheckpointProjector(long contextHighWatermark, long contextTarget,
            RevisionedProjectionStateStore<ProductToolExchangeCheckpointState> stateStore) {
        if (contextHighWatermark < 2 || contextTarget < 1 || contextTarget >= contextHighWatermark) {
            throw new IllegalArgumentException("Tool exchange checkpoint requires 0 < target < high watermark");
        }
        this.contextHighWatermark = contextHighWatermark;
        this.contextTarget = contextTarget;
        this.stateStore = Objects.requireNonNull(stateStore, "stateStore");
    }

    @Override
    public ContributionIdentity identity() {
        return ContributionIdentity.of("tool-exchange-checkpoint", "3");
    }

    @Override
    public CompletionStage<List<AgentMessage>> project(List<AgentMessage> messages, HarnessStepContext context) {
        Objects.requireNonNull(messages, "messages");
        Objects.requireNonNull(context, "context");
        ProductToolExchangeCheckpointState loaded = stateStore.load().orElse(null);
        ProductToolExchangeCheckpointState active = validFor(loaded, context.conversation()) ? loaded : null;
        List<AgentMessage> current = active == null ? messages : apply(active, messages);
        CumulativeContextBudget.Window budget =
                CumulativeContextBudget.select(context, contextHighWatermark, contextTarget);
        long currentTokens = ToolResultCompactionProjector.estimatedProviderTokens(current);
        if (currentTokens <= activationTokens(context, budget)) {
            return CompletableFuture.completedFuture(current);
        }

        List<Exchange> exchanges = exchanges(current);
        int candidateCount = checkpointableExchanges(exchanges, budget);
        if (candidateCount == 0) {
            return CompletableFuture.completedFuture(current);
        }

        int formatVersion = ProductToolExchangeCheckpointState.CURRENT_FORMAT_VERSION;
        String sourceSha256 = sourceSha256(context.conversation(), formatVersion);
        LinkedHashSet<String> omittedIds = new LinkedHashSet<>();
        if (active != null) {
            omittedIds.addAll(active.omittedMessageIds());
        }
        long sourceTokens = ToolResultCompactionProjector.estimatedProviderTokens(messages);
        long omittedTokens = messages
            .stream()
            .filter(message -> omittedIds.contains(message.id().value()))
            .mapToLong(ToolResultCompactionProjector::providerTokens)
            .sum();
        SummaryAccumulator summaries = new SummaryAccumulator();
        omittedExchanges(context.conversation(), omittedIds).forEach(summaries::add);
        long projectedTokens = currentTokens;
        String summary = active == null ? "" : active.summary();
        long revision = loaded == null ? 1 : loaded.revision() + 1;
        for (int index = 0; index < candidateCount; index++) {
            Exchange exchange = exchanges.get(index);
            if (!checkpointable(exchange)) {
                continue;
            }
            for (int messageIndex = exchange.start(); messageIndex < exchange.endExclusive(); messageIndex++) {
                omittedIds.add(current.get(messageIndex).id().value());
            }
            omittedTokens = Math.addExact(omittedTokens, exchange.tokens());
            summaries.add(exchange);
            summary = summaries.render();
            AgentMessage checkpoint = checkpoint(omittedIds.size(), summary, sourceSha256, revision);
            projectedTokens = Math.addExact(Math.subtractExact(sourceTokens, omittedTokens),
                    ToolResultCompactionProjector.providerTokens(checkpoint));
            if (projectedTokens <= budget.targetTokens()) {
                break;
            }
        }
        List<AgentMessage> projected = apply(omittedIds, summary, messages, sourceSha256, revision);
        projectedTokens = ToolResultCompactionProjector.estimatedProviderTokens(projected);
        if (summary.isBlank() || projectedTokens >= currentTokens || projectedTokens >= sourceTokens) {
            return CompletableFuture.completedFuture(current);
        }

        long expectedRevision = loaded == null ? 0 : loaded.revision();
        ProductToolExchangeCheckpointState next = new ProductToolExchangeCheckpointState(formatVersion,
                expectedRevision + 1, context.conversation().size(), sourceSha256, List.copyOf(omittedIds), summary,
                sourceTokens, projectedTokens);
        if (!stateStore.compareAndSet(expectedRevision, next)) {
            ProductToolExchangeCheckpointState winner = stateStore.load().orElse(null);
            return CompletableFuture.completedFuture(
                    validFor(winner, context.conversation()) ? apply(winner, messages) : current);
        }
        return CompletableFuture.completedFuture(apply(next, messages));
    }

    boolean mayProject(List<AgentMessage> messages, HarnessStepContext context) {
        Objects.requireNonNull(messages, "messages");
        Objects.requireNonNull(context, "context");
        ProductToolExchangeCheckpointState active = stateStore.load().orElse(null);
        if (validFor(active, context.conversation())) {
            return true;
        }
        if (exchanges(messages).size() <= RETAIN_RECENT_EXCHANGES) {
            return false;
        }
        // Tool providers see the canonical conversation before earlier projectors add
        // their bounded Context items. Expose exact re-access conservatively once
        // pressure is elevated so the first checkpointed request cannot lack it.
        if (CumulativeContextBudget.elevated(context)) {
            return true;
        }
        CumulativeContextBudget.Window budget =
                CumulativeContextBudget.select(context, contextHighWatermark, contextTarget);
        return ToolResultCompactionProjector.estimatedProviderTokens(messages) > budget.highWatermarkTokens();
    }

    private static long activationTokens(HarnessStepContext context, CumulativeContextBudget.Window budget) {
        return CumulativeContextBudget.elevated(context) ? budget.targetTokens() : budget.highWatermarkTokens();
    }

    private static int checkpointableExchanges(List<Exchange> exchanges, CumulativeContextBudget.Window budget) {
        long retainedTokenFloor = Math.min(RETAIN_RECENT_EXCHANGE_TOKENS, Math.max(1L, budget.targetTokens() / 2));
        int retained = 0;
        long retainedTokens = 0;
        for (
                int index = exchanges.size() - 1;
                index >= 0 && (retained < RETAIN_RECENT_EXCHANGES || retainedTokens < retainedTokenFloor);
                index--) {
            retained++;
            retainedTokens = Math.addExact(retainedTokens, exchanges.get(index).tokens());
        }
        int candidates = Math.max(0, exchanges.size() - retained);
        return candidates;
    }

    private static boolean validFor(ProductToolExchangeCheckpointState state, List<AgentMessage> canonical) {
        if (state == null || canonical.size() < state.sourceMessageCount()) {
            return false;
        }
        List<AgentMessage> prefix = canonical.subList(0, state.sourceMessageCount());
        if (!sourceSha256(prefix, state.formatVersion()).equals(state.sourceSha256())) {
            return false;
        }
        Set<String> prefixIds = new HashSet<>();
        prefix.forEach(message -> prefixIds.add(message.id().value()));
        Set<String> omittedIds = new HashSet<>(state.omittedMessageIds());
        return prefixIds.containsAll(omittedIds) && exchanges(prefix)
            .stream()
            .filter(exchange -> omittedIds.contains(exchange.assistant().id().value())
                    || exchange.results().stream().anyMatch(result -> omittedIds.contains(result.id().value())))
            .allMatch(ToolExchangeCheckpointProjector::checkpointable);
    }

    private static boolean checkpointable(Exchange exchange) {
        // An unresolved execution fact must remain visible. context_inspect also
        // cannot restore the resource parts of a mixed exchange.
        return exchange.results().stream().noneMatch(result ->
                result.toolResult().orElseThrow().outcome() == ToolResult.Outcome.UNKNOWN
                        || ToolResultCompactionProjector.containsResources(result.toolResultPayload().orElseThrow()));
    }

    private static List<AgentMessage> apply(ProductToolExchangeCheckpointState state, List<AgentMessage> messages) {
        return apply(new LinkedHashSet<>(state.omittedMessageIds()), state.summary(), messages, state.sourceSha256(),
                state.revision());
    }

    private static List<AgentMessage> apply(Set<String> omittedIds, String summary, List<AgentMessage> messages,
            String sourceSha256, long revision) {
        int insertion = -1;
        int omittedCount = 0;
        for (int index = 0; index < messages.size(); index++) {
            if (omittedIds.contains(messages.get(index).id().value())) {
                if (insertion < 0) {
                    insertion = index;
                }
                omittedCount++;
            }
        }
        if (insertion < 0) {
            return messages;
        }
        AgentMessage checkpoint = checkpoint(omittedIds.size(), summary, sourceSha256, revision);
        List<AgentMessage> effective = new ArrayList<>(messages.size() - omittedCount + 1);
        for (int index = 0; index < messages.size(); index++) {
            if (index == insertion) {
                effective.add(checkpoint);
            }
            AgentMessage message = messages.get(index);
            if (!omittedIds.contains(message.id().value())) {
                effective.add(message);
            }
        }
        return List.copyOf(effective);
    }

    private static AgentMessage checkpoint(int omittedMessages, String summary, String sourceSha256, long revision) {
        String checkpointDigest = sha256(sourceSha256 + '\n' + revision + '\n' + summary);
        return AgentMessage.context(MessageId.of("product-checkpoint-" + checkpointDigest.substring(0, 32)), summary,
                Map.of("context.kind", "tool-exchange-checkpoint", "context.revision", Long.toString(revision),
                        "context.omitted-messages", Integer.toString(omittedMessages), "context.source-sha256",
                        sourceSha256));
    }

    private static List<Exchange> omittedExchanges(List<AgentMessage> canonical, Set<String> omittedIds) {
        return exchanges(canonical)
            .stream()
            .filter(exchange -> omittedIds.contains(exchange.assistant().id().value()))
            .toList();
    }

    /**
     * The v3 digest domain preserves optional fields and collection boundaries.
     * The sidecar format selects how to identify the runner's SYSTEM message.
     */
    private static String sourceSha256(List<AgentMessage> messages, int formatVersion) {
        try {
            MessageDigest digest = MessageDigest.getInstance("SHA-256");
            ExactTextDigests.updateFramed(digest, "compileflow-tool-exchange-source-v3");
            ModelRequestProjection.update(digest,
                    new ModelRequest(CheckpointSource.forDigest(messages, formatVersion), List.of(), Map.of()));
            return HexFormat.of().formatHex(digest.digest());
        } catch (NoSuchAlgorithmException impossible) {
            throw new IllegalStateException("SHA-256 is required by Java", impossible);
        }
    }

    private static List<Exchange> exchanges(List<AgentMessage> messages) {
        List<Exchange> exchanges = new ArrayList<>();
        for (int index = 0; index < messages.size(); index++) {
            AgentMessage assistant = messages.get(index);
            if (assistant.role() != MessageRole.ASSISTANT || assistant.toolCalls().isEmpty()) {
                continue;
            }
            int end = index + 1 + assistant.toolCalls().size();
            if (end > messages.size()) {
                continue;
            }
            boolean complete = true;
            List<AgentMessage> results = new ArrayList<>(assistant.toolCalls().size());
            for (int offset = 0; offset < assistant.toolCalls().size(); offset++) {
                AgentMessage result = messages.get(index + 1 + offset);
                if (result.role() != MessageRole.TOOL
                        || !result.inResponseTo().orElseThrow().equals(assistant.toolCalls().get(offset).id())) {
                    complete = false;
                    break;
                }
                results.add(result);
            }
            if (!complete) {
                continue;
            }
            long tokens = 0;
            for (int messageIndex = index; messageIndex < end; messageIndex++) {
                tokens = Math.addExact(tokens, ToolResultCompactionProjector.providerTokens(messages.get(messageIndex)));
            }
            exchanges.add(new Exchange(index, end, assistant, List.copyOf(results), tokens));
            index = end - 1;
        }
        return List.copyOf(exchanges);
    }

    private static final class SummaryAccumulator {
        private final ArrayDeque<CallDetail> recent = new ArrayDeque<>(MAX_DETAILS);
        private final Map<String, Integer> olderCounts = new LinkedHashMap<>();
        private int exchanges;
        private int otherOlderCalls;
        private int totalCalls;

        private void add(Exchange exchange) {
            exchanges++;
            for (int offset = 0; offset < exchange.assistant().toolCalls().size(); offset++) {
                if (recent.size() == MAX_DETAILS) {
                    CallDetail older = recent.removeFirst();
                    String toolName = older.call().toolName();
                    if (olderCounts.containsKey(toolName) || olderCounts.size() < MAX_OLDER_TOOL_NAMES) {
                        olderCounts.merge(toolName, 1, Integer::sum);
                    } else {
                        otherOlderCalls++;
                    }
                }
                recent.addLast(
                        new CallDetail(exchange.assistant().toolCalls().get(offset), exchange.results().get(offset)));
                totalCalls++;
            }
        }

        private String render() {
            StringBuilder text = new StringBuilder();
            text
                .append("[Longo deterministic history checkpoint]\n")
                .append("Earlier complete tool exchanges were removed from this Provider request only. ")
                .append("The canonical Session remains exact. Continue from the retained recent messages and current ")
                .append(
                        "workspace state; use context_inspect with a listed tool-call id only when exact old output is needed.\n")
                .append("Dropped exchanges: ")
                .append(exchanges)
                .append(".\n");
            for (CallDetail detail : recent) {
                ToolCall call = detail.call();
                AgentMessage result = detail.result();
                text
                    .append("- id=")
                    .append(call.id().value())
                    .append(" tool=")
                    .append(call.toolName())
                    .append(" outcome=")
                    .append(result.toolResult().orElseThrow().outcome());
                String arguments = usefulArguments(call);
                if (!arguments.isBlank()) {
                    text.append(" args=").append(arguments);
                }
                String resultDetail = usefulResult(call.toolName(), result);
                if (!resultDetail.isBlank()) {
                    text.append(" result=").append(resultDetail);
                }
                text.append('\n');
            }
            if (totalCalls > MAX_DETAILS) {
                text.append("Older omitted detail counts: ");
                olderCounts.forEach((name, count) -> text.append(name).append('=').append(count).append(' '));
                if (otherOlderCalls > 0) {
                    text.append("other=").append(otherOlderCalls).append(' ');
                }
                text.append('\n');
            }
            text.append("[End Longo deterministic history checkpoint]");
            return text.toString();
        }
    }

    private static String usefulArguments(ToolCall call) {
        try {
            JsonNode root = JSON.readTree(call.input().raw());
            if (root == null || !root.isObject()) {
                return "input_sha256=" + sha256(call.input().raw());
            }
            List<String> fields = new ArrayList<>();
            for (Map.Entry<String, JsonNode> property : root.properties()) {
                String normalized = property.getKey().toLowerCase(Locale.ROOT);
                if (normalized.contains("patch")) {
                    fields.add(property.getKey() + "_sha256=" + sha256(property.getValue().toString()));
                    fields.addAll(
                            patchPaths(
                                    property.getValue().isString() ? property.getValue().stringValue() : property
                                        .getValue()
                                        .toString()));
                } else if (USEFUL_ARGUMENTS.contains(normalized)) {
                    fields.add(
                                    property.getKey() + '='
                            + bounded(property.getValue().isString()
                                    ? property.getValue().stringValue()
                                    : property.getValue().toString(), MAX_ARGUMENT_VALUE_CHARACTERS));
                }
            }
            return fields.isEmpty()
                    ? "input_sha256=" + sha256(call.input().raw())
                    : bounded(String.join(" ", fields), MAX_ARGUMENT_DETAIL_CHARACTERS);
        } catch (JacksonException invalidJson) {
            return "input_sha256=" + sha256(call.input().raw());
        }
    }

    private static List<String> patchPaths(String patch) {
        LinkedHashSet<String> paths = new LinkedHashSet<>();
        for (String line : patch.lines().toList()) {
            for (String prefix : List.of("*** Add File: ", "*** Update File: ", "*** Delete File: ")) {
                if (line.startsWith(prefix)) {
                    paths.add("path=" + bounded(line.substring(prefix.length()).trim(), MAX_ARGUMENT_VALUE_CHARACTERS));
                    if (paths.size() == MAX_PATCH_PATHS) {
                        return List.copyOf(paths);
                    }
                }
            }
        }
        return List.copyOf(paths);
    }

    private static String usefulResult(String toolName, AgentMessage result) {
        var fact = result.toolResult().orElseThrow();
        if (fact.outcome() == ToolResult.Outcome.SUCCEEDED
                && !toolName.equals("run_command") && !toolName.equals("edit_file") && !toolName.equals("write_file")
                && !toolName.equals("apply_patch")) {
            return "";
        }
        try {
            var payload = result.toolResultPayload().orElseThrow();
            String content = payload.structuredJson().orElseGet(payload::requireTextOnly);
            return bounded(content.replace('\n', ' ').replace('\r', ' '), MAX_RESULT_DETAIL_CHARACTERS);
        } catch (IllegalStateException nonText) {
            return "non-text-result";
        }
    }

    private static String bounded(String value, int maximumCharacters) {
        if (value.length() <= maximumCharacters) {
            return value;
        }
        return value.substring(0, maximumCharacters) + "... sha256=" + sha256(value);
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

    private record Exchange(int start, int endExclusive, AgentMessage assistant, List<AgentMessage> results,
            long tokens) {}

    private record CallDetail(ToolCall call, AgentMessage result) {}
}
