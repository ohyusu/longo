package io.github.ohyusu.longo.producthost.context;

import io.github.ohyusu.longo.api.tool.ToolResult;
import io.github.ohyusu.longo.api.content.MessageContent;
import io.github.ohyusu.longo.api.content.ResourceDescriptor;
import io.github.ohyusu.longo.api.message.AgentMessage;
import io.github.ohyusu.longo.api.message.MessageRole;
import io.github.ohyusu.longo.api.model.ModelRequest;
import io.github.ohyusu.longo.api.tool.ToolCall;
import io.github.ohyusu.longo.api.tool.ToolResultPayload;
import io.github.ohyusu.longo.harness.context.ContextProjector;
import io.github.ohyusu.longo.harness.step.CanonicalProviderRequestEvidence;
import io.github.ohyusu.longo.harness.step.HarnessStepContext;
import io.github.ohyusu.longo.harness.step.ContributionIdentity;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.ArrayList;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionStage;
import java.util.function.Consumer;
import java.util.function.ToLongFunction;

/**
 * Builds a bounded Provider-visible Tool-result view while the canonical
 * Session remains lossless.
 */
public final class ToolResultCompactionProjector implements ContextProjector {
    private static final long PROTOCOL_RESERVE = 50_000L;
    private static final int RETAIN_RECENT_RESULTS = 2;
    private static final int PREVIEW_BYTES = 1_024;
    private static final int MESSAGE_OVERHEAD_TOKENS = 64;
    private static final int MESSAGE_OVERHEAD_BYTES = 256;
    private static final int MAX_RECEIPT_SOURCE_REFS = 256;
    private static final ToLongFunction<List<AgentMessage>> LOCAL_TOKEN_ESTIMATOR =
            ToolResultCompactionProjector::estimatedProviderTokens;
    private final long highWatermarkTokens;
    private final long targetTokens;
    private final int retainedRecentResults;
    private final int headPreviewBytes;
    private final int tailPreviewBytes;
    private final Mode mode;
    private final Consumer<ProjectionReceipt> observer;
    private final ToLongFunction<List<AgentMessage>> inputTokenEstimator;

    /**
     * Explicit experimental policy; {@link #CAPACITY} remains the production default.
     */
    public enum Mode {
        CAPACITY("capacity-v1"),
        BUDGET_AWARE("budget-aware-v1");
        private final String id;

        Mode(String id) {
            this.id = id;
        }

        public String id() {
            return id;
        }
    }

    public ToolResultCompactionProjector(long contextWindowTokens, int maximumOutputTokens) {
        this(admissionTokens(contextWindowTokens, maximumOutputTokens),
                admissionTokens(contextWindowTokens, maximumOutputTokens) * 3 / 4, RETAIN_RECENT_RESULTS, PREVIEW_BYTES,
                PREVIEW_BYTES, Mode.CAPACITY, null, LOCAL_TOKEN_ESTIMATOR);
    }

    /**
     * Creates an explicitly selected projection arm without changing the default.
     */
    public ToolResultCompactionProjector(long contextWindowTokens, int maximumOutputTokens, Mode mode) {
        this(admissionTokens(contextWindowTokens, maximumOutputTokens),
                admissionTokens(contextWindowTokens, maximumOutputTokens) * 3 / 4, RETAIN_RECENT_RESULTS, PREVIEW_BYTES,
                PREVIEW_BYTES, mode, null, LOCAL_TOKEN_ESTIMATOR);
    }

    /**
     * Creates an explicitly selected projection arm with a content-free
     * observational receipt sink. Observer failures never change projection or
     * run outcome.
     */
    public ToolResultCompactionProjector(long contextWindowTokens, int maximumOutputTokens, Mode mode,
            Consumer<ProjectionReceipt> observer) {
        this(admissionTokens(contextWindowTokens, maximumOutputTokens),
                admissionTokens(contextWindowTokens, maximumOutputTokens) * 3 / 4, RETAIN_RECENT_RESULTS, PREVIEW_BYTES,
                PREVIEW_BYTES, mode, Objects.requireNonNull(observer, "observer"), LOCAL_TOKEN_ESTIMATOR);
    }

    /**
     * Creates a Product projection using Provider-calibrated input pressure.
     */
    public ToolResultCompactionProjector(long contextWindowTokens, int maximumOutputTokens, Mode mode,
            Consumer<ProjectionReceipt> observer, ToLongFunction<List<AgentMessage>> inputTokenEstimator) {
        this(admissionTokens(contextWindowTokens, maximumOutputTokens),
                admissionTokens(contextWindowTokens, maximumOutputTokens) * 3 / 4, RETAIN_RECENT_RESULTS, PREVIEW_BYTES,
                PREVIEW_BYTES, mode, Objects.requireNonNull(observer, "observer"), inputTokenEstimator);
    }

    public ToolResultCompactionProjector(long highWatermarkTokens, long targetTokens, int retainedRecentResults,
            int previewBytes) {
        this(highWatermarkTokens, targetTokens, retainedRecentResults, previewBytes, previewBytes, Mode.CAPACITY, null,
                LOCAL_TOKEN_ESTIMATOR);
    }

    ToolResultCompactionProjector(long highWatermarkTokens, long targetTokens, int retainedRecentResults,
            int previewBytes, ToLongFunction<List<AgentMessage>> inputTokenEstimator) {
        this(highWatermarkTokens, targetTokens, retainedRecentResults, previewBytes, previewBytes, Mode.CAPACITY, null,
                inputTokenEstimator);
    }

    private ToolResultCompactionProjector(long highWatermarkTokens, long targetTokens, int retainedRecentResults,
            int headPreviewBytes, int tailPreviewBytes, Mode mode, Consumer<ProjectionReceipt> observer,
            ToLongFunction<List<AgentMessage>> inputTokenEstimator) {
        if (highWatermarkTokens < 1 || targetTokens < 1 || targetTokens >= highWatermarkTokens) {
            throw new IllegalArgumentException("Context projection requires 0 < target < high watermark");
        }
        if (retainedRecentResults < 1 || headPreviewBytes < 1 || tailPreviewBytes < 1) {
            throw new IllegalArgumentException("Context projection retention and preview must be positive");
        }
        this.highWatermarkTokens = highWatermarkTokens;
        this.targetTokens = targetTokens;
        this.retainedRecentResults = retainedRecentResults;
        this.headPreviewBytes = headPreviewBytes;
        this.tailPreviewBytes = tailPreviewBytes;
        this.mode = Objects.requireNonNull(mode, "mode");
        this.observer = observer;
        this.inputTokenEstimator = Objects.requireNonNull(inputTokenEstimator, "inputTokenEstimator");
    }

    @Override
    public ContributionIdentity identity() {
        return ContributionIdentity.of("tool-result-compaction", revision());
    }

    @Override
    public CompletionStage<List<AgentMessage>> project(List<AgentMessage> messages, HarnessStepContext context) {
        Objects.requireNonNull(messages, "messages");
        Objects.requireNonNull(context, "context");
        long originalTokens = inputTokens(messages);
        CumulativeContextBudget.Window budget = mode == Mode.BUDGET_AWARE
                ? CumulativeContextBudget.select(context, highWatermarkTokens, targetTokens)
                : new CumulativeContextBudget.Window(highWatermarkTokens, targetTokens, false, "CONTEXT_CAPACITY");
        if (originalTokens <= budget.highWatermarkTokens()) {
            observe(context, messages, messages, originalTokens, originalTokens, 0, List.of(), false,
                    "BELOW_HIGH_WATERMARK");
            return CompletableFuture.completedFuture(messages);
        }

        List<AgentMessage> effective = new ArrayList<>(messages);
        long currentTokens = originalTokens;
        boolean[] retained = retainedResults(effective);
        int projected = 0;
        List<String> sourceRefs = new ArrayList<>();
        boolean sourceRefsTruncated = false;
        for (int index = 0; index < effective.size(); index++) {
            AgentMessage message = effective.get(index);
            if (retained[index] || message.role() != MessageRole.TOOL || !knownOutcome(message)) {
                continue;
            }
            if (currentTokens <= budget.targetTokens()) {
                continue;
            }
            AgentMessage replacement = project(message);
            long before = providerTokens(message);
            long after = providerTokens(replacement);
            if (after >= before) {
                continue;
            }
            effective.set(index, replacement);
            // Only the built-in estimate is additive. Rewriting a measured prefix may
            // invalidate a Provider calibration, so custom estimators see the exact view.
            currentTokens = inputTokenEstimator == LOCAL_TOKEN_ESTIMATOR
                    ? Math.max(0L, currentTokens - (before - after))
                    : inputTokens(effective);
            projected++;
            if (sourceRefs.size() < MAX_RECEIPT_SOURCE_REFS) {
                sourceRefs.add(sourceRef(message));
            } else {
                sourceRefsTruncated = true;
            }
        }
        if (projected == 0) {
            observe(context, messages, messages, originalTokens, originalTokens, 0, List.of(), false,
                    "NO_REDUCIBLE_RESULT");
            return CompletableFuture.completedFuture(messages);
        }

        List<AgentMessage> result = List.copyOf(effective);
        observe(context, messages, result, originalTokens, currentTokens, projected, sourceRefs, sourceRefsTruncated,
                budget.reason());
        return CompletableFuture.completedFuture(result);
    }

    boolean mayProject(List<AgentMessage> messages, HarnessStepContext context) {
        Objects.requireNonNull(messages, "messages");
        Objects.requireNonNull(context, "context");
        CumulativeContextBudget.Window budget = mode == Mode.BUDGET_AWARE
                ? CumulativeContextBudget.select(context, highWatermarkTokens, targetTokens)
                : new CumulativeContextBudget.Window(highWatermarkTokens, targetTokens, false, "CONTEXT_CAPACITY");
        return inputTokens(messages) > budget.highWatermarkTokens();
    }

    private String revision() {
        // Mode ids are stable configuration values; this identifies executable semantics.
        return mode.id() + "/3";
    }

    private long inputTokens(List<AgentMessage> messages) {
        long estimate = inputTokenEstimator.applyAsLong(messages);
        if (estimate < 0) {
            throw new IllegalStateException("Provider input-token estimator returned a negative value");
        }
        return estimate;
    }

    private void observe(HarnessStepContext context, List<AgentMessage> input, List<AgentMessage> output,
            long inputTokens, long outputTokens, int projected, List<String> sourceRefs, boolean sourceRefsTruncated,
            String reason) {
        if (observer == null) {
            return;
        }
        ProjectionReceipt receipt = new ProjectionReceipt(context.sessionId().map(Object::toString),
                context.runId().value(), context.turnId().value(), revision(), projected == 0 ? "UNCHANGED" : "APPLIED",
                reason, input.size(), output.size(), projected, inputTokens, outputTokens,
                Math.max(0L, inputTokens - outputTokens), conversationSha256(input), conversationSha256(output),
                sourceRefs, sourceRefsTruncated);
        try {
            observer.accept(receipt);
        } catch (RuntimeException ignored) {
            // Observability is never projection or delivery authority.
        }
    }

    private static String sourceRef(AgentMessage message) {
        String call = message
            .inResponseTo()
            .map(value -> value.value())
            .orElse("uncorrelated");
        return "tool-call:" + call + ":sha256:" + sha256(providerContent(message));
    }

    static String conversationSha256(List<AgentMessage> messages) {
        try {
            MessageDigest digest = MessageDigest.getInstance("SHA-256");
            CanonicalProviderRequestEvidence.update(digest, new ModelRequest(messages, List.of(), Map.of()));
            return HexFormat.of().formatHex(digest.digest());
        } catch (NoSuchAlgorithmException impossible) {
            throw new IllegalStateException("SHA-256 is required by Java", impossible);
        }
    }

    /**
     * Content-free evidence for one projection decision.
     */
    public record ProjectionReceipt(Optional<String> sessionId, String runId, String turnId, String revision,
            String status, String reason, int inputMessages, int outputMessages, int projectedToolResults,
            long inputTokenEstimate, long outputTokenEstimate, long savedTokenEstimate, String inputSha256,
            String outputSha256, List<String> sourceRefs, boolean sourceRefsTruncated) {
        public ProjectionReceipt {
            sessionId = Objects.requireNonNull(sessionId, "sessionId");
            runId = Objects.requireNonNull(runId, "runId");
            turnId = Objects.requireNonNull(turnId, "turnId");
            revision = Objects.requireNonNull(revision, "revision");
            status = Objects.requireNonNull(status, "status");
            reason = Objects.requireNonNull(reason, "reason");
            inputSha256 = Objects.requireNonNull(inputSha256, "inputSha256");
            outputSha256 = Objects.requireNonNull(outputSha256, "outputSha256");
            sourceRefs = List.copyOf(sourceRefs);
        }
    }

    private boolean[] retainedResults(List<AgentMessage> messages) {
        boolean[] retained = new boolean[messages.size()];
        int results = 0;
        for (int index = messages.size() - 1; index >= 0 && results < retainedRecentResults; index--) {
            if (messages.get(index).role() == MessageRole.TOOL) {
                retained[index] = true;
                results++;
            }
        }
        return retained;
    }

    private AgentMessage project(AgentMessage original) {
        String content = providerContent(original);
        long contentBytes = utf8Bytes(content);
        String digest = sha256(content);
        String marker = "[Longo projected prior tool result]\n" + "tool="
                + original.toolResult().orElseThrow().toolName() + '\n' + "outcome="
                + original.toolResult().orElseThrow().outcome() + '\n' + "original_utf8_bytes=" + contentBytes + '\n'
                + "original_sha256=" + digest + '\n' + "head_preview:\n" + utf8Prefix(content, headPreviewBytes) + '\n'
                + "tail_preview:\n" + utf8Suffix(content, tailPreviewBytes) + '\n'
                + "The exact original remains in the canonical Session. Use context_inspect with this "
                + "message's tool-call id when that tool is available; otherwise re-run a narrower tool call.\n"
                + "[End Longo projected prior tool result]";
        Map<String, String> metadata = new LinkedHashMap<>(original.metadata());
        metadata.put("context.projected", "true");
        metadata.put("context.original-utf8-bytes", Long.toString(contentBytes));
        metadata.put("context.original-sha256", digest);
        return AgentMessage.tool(original.id(), original.inResponseTo().orElseThrow(), marker,
                original.toolResult().orElseThrow(), metadata);
    }

    private static boolean knownOutcome(AgentMessage message) {
        if (message.toolResult().isEmpty() || containsResources(message.toolResultPayload().orElseThrow())
                || message.toolResult().orElseThrow().outcome() == ToolResult.Outcome.UNKNOWN) {
            return false;
        }
        try {
            String content = providerContent(message);
            // Byte-addressed reaccess cannot preserve isolated UTF-16 units allowed by the API.
            return content.codePoints().noneMatch(value ->
                    value >= Character.MIN_SURROGATE && value <= Character.MAX_SURROGATE);
        } catch (IllegalStateException nonText) {
            return false;
        }
    }

    static boolean containsResources(ToolResultPayload payload) {
        return payload
            .parts()
            .stream()
            .anyMatch(part -> part instanceof ToolResultPayload.Resource);
    }

    /**
     * Deterministic transport-size proxy for offline projection comparisons; it is not a token count.
     */
    static long estimatedProviderBytes(List<AgentMessage> messages) {
        long bytes = 0;
        for (AgentMessage message : messages) {
            bytes = Math.addExact(bytes, providerBytes(message));
        }
        return bytes;
    }

    /**
     * Conservative, provider-visible token estimate used only for local context admission.
     * ASCII/code-heavy content is estimated at roughly four UTF-8 bytes per token;
     * CJK and supplementary characters retain at least one token per code point.
     * Provider-reported usage remains the authority for accounting and telemetry.
     */
    public static long estimatedProviderTokens(List<AgentMessage> messages) {
        long tokens = 0;
        for (AgentMessage message : messages) {
            tokens = Math.addExact(tokens, providerTokens(message));
        }
        return tokens;
    }

    static long providerTokens(AgentMessage message) {
        long tokens = MESSAGE_OVERHEAD_TOKENS;
        if (message.role() == MessageRole.TOOL) {
            ToolResultPayload payload = message.toolResultPayload().orElseThrow();
            if (containsResources(payload)) {
                // Structured JSON accompanies resource parts; it cannot stand in for them.
                for (ToolResultPayload.Part part : payload.parts()) {
                    tokens = Math.addExact(tokens,
                            part instanceof ToolResultPayload.Text text
                            ? textTokens(text.value())
                            : resourceTokens(((ToolResultPayload.Resource) part).descriptor()));
                }
                return Math.addExact(tokens,
                        payload.structuredJson().map(ToolResultCompactionProjector::textTokens).orElse(0L));
            }
            String visible = payload.structuredJson().orElseGet(payload::requireTextOnly);
            return Math.addExact(tokens, textTokens(visible));
        }
        for (MessageContent part : message.content()) {
            tokens = Math.addExact(tokens,
                    part instanceof MessageContent.Text text
                    ? textTokens(text.value())
                    : resourceTokens(((MessageContent.Resource) part).descriptor()));
        }
        for (ToolCall call : message.toolCalls()) {
            tokens = Math.addExact(tokens, textTokens(call.id().value()));
            tokens = Math.addExact(tokens, textTokens(call.toolName()));
            tokens = Math.addExact(tokens, textTokens(call.input().raw()));
        }
        tokens = Math.addExact(tokens,
                message
                    .providerContinuation()
                    .map(value -> textTokens(value.payload()))
                    .orElse(0L));
        return tokens;
    }

    private static long providerBytes(AgentMessage message) {
        long bytes = MESSAGE_OVERHEAD_BYTES;
        for (MessageContent part : message.content()) {
            bytes = Math.addExact(bytes,
                    part instanceof MessageContent.Text text
                    ? utf8Bytes(text.value())
                    : resourceBytes(((MessageContent.Resource) part).descriptor()));
        }
        if (message.toolResultPayload().isPresent()) {
            ToolResultPayload payload = message.toolResultPayload().orElseThrow();
            for (ToolResultPayload.Part part : payload.parts()) {
                bytes = Math.addExact(bytes,
                        part instanceof ToolResultPayload.Text text
                        ? utf8Bytes(text.value())
                        : resourceBytes(((ToolResultPayload.Resource) part).descriptor()));
            }
            bytes = Math.addExact(bytes,
                    payload.structuredJson().map(ToolResultCompactionProjector::utf8Bytes).orElse(0L));
        }
        for (ToolCall call : message.toolCalls()) {
            bytes = Math.addExact(bytes, utf8Bytes(call.id().value()));
            bytes = Math.addExact(bytes, utf8Bytes(call.toolName()));
            bytes = Math.addExact(bytes, utf8Bytes(call.input().raw()));
        }
        bytes = Math.addExact(bytes, message
            .providerContinuation()
            .map(value -> utf8Bytes(value.payload()))
            .orElse(0L));
        return bytes;
    }

    private static String providerContent(AgentMessage message) {
        if (message.role() == MessageRole.TOOL) {
            ToolResultPayload payload = message.toolResultPayload().orElseThrow();
            return payload.structuredJson().orElseGet(payload::requireTextOnly);
        }
        return message.requireTextOnly();
    }

    private static long resourceBytes(ResourceDescriptor descriptor) {
        long bytes = utf8Bytes(descriptor.mediaType())
                + descriptor.name().map(ToolResultCompactionProjector::utf8Bytes).orElse(0L);
        if (descriptor instanceof ResourceDescriptor.Embedded embedded) {
            return Math.addExact(bytes, embedded.data().length);
        }
        if (descriptor instanceof ResourceDescriptor.Reference reference) {
            return Math.addExact(bytes, utf8Bytes(reference.uri().toString()));
        }
        ResourceDescriptor.ProviderOwned provider = (ResourceDescriptor.ProviderOwned) descriptor;
        return Math.addExact(bytes, utf8Bytes(provider.providerId()) + utf8Bytes(provider.resourceId()));
    }

    private static long resourceTokens(ResourceDescriptor descriptor) {
        long tokens = textTokens(descriptor.mediaType())
                + descriptor.name().map(ToolResultCompactionProjector::textTokens).orElse(0L);
        if (descriptor instanceof ResourceDescriptor.Embedded embedded) {
            return Math.addExact(tokens, divideRoundUp(embedded.data().length, 3));
        }
        if (descriptor instanceof ResourceDescriptor.Reference reference) {
            return Math.addExact(tokens, textTokens(reference.uri().toString()));
        }
        ResourceDescriptor.ProviderOwned provider = (ResourceDescriptor.ProviderOwned) descriptor;
        return Math.addExact(tokens, Math.addExact(textTokens(provider.providerId()), textTokens(provider.resourceId())));
    }

    private static long textTokens(String value) {
        if (value.isEmpty()) {
            return 0;
        }
        long asciiBytes = 0;
        long nonAsciiTokens = 0;
        for (int offset = 0; offset < value.length(); ) {
            int codePoint = value.codePointAt(offset);
            offset += Character.charCount(codePoint);
            if (codePoint <= 0x7f) {
                asciiBytes++;
            } else {
                // CJK-heavy text is commonly close to one token per code point;
                // supplementary symbols are conservatively budgeted as two.
                nonAsciiTokens = Math.addExact(nonAsciiTokens, codePoint > 0xffff ? 2 : 1);
            }
        }
        return Math.addExact(divideRoundUp(asciiBytes, 4), nonAsciiTokens);
    }

    private static long divideRoundUp(long value, long divisor) {
        return value == 0 ? 0 : 1 + (value - 1) / divisor;
    }

    static long admissionTokens(long contextWindowTokens, int maximumOutputTokens) {
        if (contextWindowTokens < 1 || maximumOutputTokens < 1
                || maximumOutputTokens >= contextWindowTokens - PROTOCOL_RESERVE) {
            throw new IllegalArgumentException("Context window must leave room for output and protocol reserve");
        }
        return contextWindowTokens - maximumOutputTokens - PROTOCOL_RESERVE;
    }

    private static long utf8Bytes(String value) {
        long bytes = 0;
        for (int offset = 0; offset < value.length(); ) {
            int codePoint = value.codePointAt(offset);
            bytes += encodedBytes(codePoint);
            offset += Character.charCount(codePoint);
        }
        return bytes;
    }

    private static String utf8Prefix(String value, int maximumBytes) {
        StringBuilder result = new StringBuilder();
        int bytes = 0;
        for (int offset = 0; offset < value.length(); ) {
            int codePoint = value.codePointAt(offset);
            int encoded = encodedBytes(codePoint);
            if (bytes + encoded > maximumBytes) {
                break;
            }
            result.appendCodePoint(codePoint);
            bytes += encoded;
            offset += Character.charCount(codePoint);
        }
        return result.toString();
    }

    private static String utf8Suffix(String value, int maximumBytes) {
        int start = value.length();
        int bytes = 0;
        while (start > 0) {
            int codePoint = value.codePointBefore(start);
            int encoded = encodedBytes(codePoint);
            if (bytes + encoded > maximumBytes) {
                break;
            }
            start -= Character.charCount(codePoint);
            bytes += encoded;
        }
        return value.substring(start);
    }

    private static int encodedBytes(int codePoint) {
        if (codePoint <= 0x7f) {
            return 1;
        }
        if (codePoint <= 0x7ff) {
            return 2;
        }
        if (codePoint <= 0xffff) {
            return 3;
        }
        return 4;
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
}
