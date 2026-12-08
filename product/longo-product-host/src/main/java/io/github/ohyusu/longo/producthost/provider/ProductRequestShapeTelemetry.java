package io.github.ohyusu.longo.producthost.provider;

import io.github.ohyusu.longo.api.content.MessageContent;
import io.github.ohyusu.longo.api.content.ResourceDescriptor;
import io.github.ohyusu.longo.api.message.AgentMessage;
import io.github.ohyusu.longo.api.message.MessageRole;
import io.github.ohyusu.longo.api.model.JsonOutputSchema;
import io.github.ohyusu.longo.api.model.ModelRequest;
import io.github.ohyusu.longo.api.model.ModelTool;
import io.github.ohyusu.longo.api.tool.ToolCall;
import io.github.ohyusu.longo.api.tool.ToolInput;
import io.github.ohyusu.longo.api.tool.ToolInputContract;
import io.github.ohyusu.longo.api.tool.ToolResultFact;
import io.github.ohyusu.longo.api.tool.ToolResultPayload;
import io.github.ohyusu.longo.producthost.context.ToolResultCompactionProjector;
import java.lang.ref.ReferenceQueue;
import java.lang.ref.WeakReference;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HexFormat;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.OptionalLong;

/**
 * Content-free comparison of consecutive Product-visible model requests.
 *
 * <p>This diagnoses whether Product preserved an append-only request shape. It
 * deliberately does not claim byte identity after Provider serialization or a
 * remote cache hit; only Provider-reported usage can establish the latter.
 * The previous request is retained only as SHA-256 fingerprints, never as a
 * second in-memory copy of prompts, code, Tool output or continuation payloads.</p>
 */
final class ProductRequestShapeTelemetry {
    private final MessageFingerprintCache messageFingerprints = new MessageFingerprintCache();
    private final Map<String, RequestShape> previousByPurpose = new HashMap<>();

    synchronized Observation observe(ModelRequest request) {
        return observe(request, ProductProviderTelemetryModel.DEFAULT_PURPOSE);
    }

    synchronized Observation observe(ModelRequest request, String purpose) {
        RequestShape current = RequestShape.capture(request, messageFingerprints);
        RequestShape previous = previousByPurpose.put(purpose, current);
        if (previous == null) {
            return new Observation(purpose, State.INITIAL, List.of(), 0, current.messageFingerprints().size(),
                    current.messageTokenEstimate(), current.contextManifest());
        }
        List<String> reasons = new ArrayList<>();
        int commonMessages = commonPrefix(previous.messageFingerprints(), current.messageFingerprints());
        if (!previous.systemMessageFingerprints().equals(current.systemMessageFingerprints())) {
            reasons.add("system");
        }
        if (!previous.toolsFingerprint().equals(current.toolsFingerprint())) {
            reasons.add("tools");
        }
        if (!previous.optionsFingerprint().equals(current.optionsFingerprint())) {
            reasons.add("options");
        }
        if (!previous.outputSchemaFingerprint().equals(current.outputSchemaFingerprint())) {
            reasons.add("output_schema");
        }
        if (commonMessages != previous.messageFingerprints().size()) {
            reasons.add("history_rewrite");
        }
        return new Observation(purpose, reasons.isEmpty() ? State.APPEND_ONLY : State.CHANGED, List.copyOf(reasons),
                commonMessages, current.messageFingerprints().size(), current.messageTokenEstimate(),
                current.contextManifest());
    }

    synchronized int computedMessageFingerprints() {
        return messageFingerprints.computed();
    }

    synchronized OptionalLong estimateAppendOnlyInputTokens(List<AgentMessage> messages, String purpose,
            ProductProviderUsage settledUsage) {
        if (!settledUsage.inputTokensReported()) {
            return OptionalLong.empty();
        }
        RequestShape previous = previousByPurpose.get(purpose);
        if (previous == null || messages.size() < previous.messageFingerprints().size()) {
            return OptionalLong.empty();
        }
        List<String> currentFingerprints = new ArrayList<>(messages.size());
        messages.forEach(message -> currentFingerprints.add(messageFingerprints.fingerprint(message)));
        if (commonPrefix(previous.messageFingerprints(), currentFingerprints) != previous.messageFingerprints().size()) {
            // A projection or policy change rewrote the request. The prior
            // Provider measurement no longer calibrates this shape safely.
            return OptionalLong.empty();
        }
        long currentEstimate = ToolResultCompactionProjector.estimatedProviderTokens(messages);
        long appendedEstimate = currentEstimate - previous.messageTokenEstimate();
        try {
            return OptionalLong.of(Math.addExact(settledUsage.inputTokens(), appendedEstimate));
        } catch (ArithmeticException overflow) {
            return OptionalLong.of(Long.MAX_VALUE);
        }
    }

    private static int commonPrefix(List<String> previous, List<String> current) {
        int limit = Math.min(previous.size(), current.size());
        int index = 0;
        while (index < limit && previous.get(index).equals(current.get(index))) {
            index++;
        }
        return index;
    }

    enum State {
        INITIAL,
        APPEND_ONLY,
        CHANGED
    }

    record Observation(String purpose, State state, List<String> reasons, int commonPrefixMessages, int requestMessages,
            long messageTokenEstimate, ContextManifest contextManifest) {}

    /**
     * Content-free manifest of the sources admitted to one exact Product-visible request.
     */
    record ContextManifest(String digest, List<String> sources, int messages, int contextMessages,
            int projectionTaggedMessages, int toolDefinitions) {}

    private record RequestShape(List<String> messageFingerprints, List<String> systemMessageFingerprints,
            String toolsFingerprint, String optionsFingerprint, String outputSchemaFingerprint,
            long messageTokenEstimate, ContextManifest contextManifest) {
        static RequestShape capture(ModelRequest request, MessageFingerprintCache cache) {
            List<String> messages = new ArrayList<>(request.messages().size());
            List<String> systems = new ArrayList<>();
            LinkedHashSet<String> sources = new LinkedHashSet<>();
            int contextMessages = 0;
            int projectionTaggedMessages = 0;
            for (AgentMessage message : request.messages()) {
                String fingerprint = cache.fingerprint(message);
                messages.add(fingerprint);
                sources.add(source(message));
                if (message.role() == MessageRole.SYSTEM) {
                    systems.add(fingerprint);
                }
                if (message.role() == MessageRole.CONTEXT) {
                    contextMessages++;
                }
                if (projectionTagged(message)) {
                    projectionTaggedMessages++;
                }
            }
            String tools = Fingerprint.tools(request.tools());
            String options = Fingerprint.options(request.options());
            String outputSchema = Fingerprint.outputSchema(request.outputSchema());
            List<String> orderedSources = sources.stream().sorted(Comparator.naturalOrder()).toList();
            Fingerprint manifest = new Fingerprint("compileflow.product.context-manifest.v1");
            manifest.integer(messages.size());
            messages.forEach(manifest::text);
            manifest.integer(orderedSources.size());
            orderedSources.forEach(manifest::text);
            manifest.text(tools);
            manifest.text(options);
            manifest.text(outputSchema);
            ContextManifest contextManifest = new ContextManifest(manifest.finish(), orderedSources, messages.size(),
                    contextMessages, projectionTaggedMessages, request.tools().size());
            return new RequestShape(List.copyOf(messages), List.copyOf(systems), tools, options, outputSchema,
                    ToolResultCompactionProjector.estimatedProviderTokens(request.messages()), contextManifest);
        }

        private static String source(AgentMessage message) {
            return switch (message.role()) {
                case SYSTEM -> "system-authority";
                case USER -> "user-input";
                case ASSISTANT -> "assistant-history";
                case TOOL -> projectionTagged(message) ? "tool-result:projected" : "tool-result";
                case CONTEXT -> "context:"
                        + Fingerprint.sourceIdentity(message
                            .metadata()
                            .getOrDefault("harness.provider.id",
                                    message.metadata().getOrDefault("context.kind", "unspecified")));
            };
        }

        private static boolean projectionTagged(AgentMessage message) {
            return "true".equals(message.metadata().get("context.projected"))
                    || message.metadata().containsKey("product.request-shape")
                    || message.metadata().containsKey("context.kind");
        }
    }

    /**
     * Reuses immutable-message digests without extending message lifetime.
     */
    private static final class MessageFingerprintCache {
        private final ReferenceQueue<AgentMessage> collected = new ReferenceQueue<>();
        private final Map<IdentityWeakReference, String> fingerprints = new HashMap<>();
        private int computed;

        String fingerprint(AgentMessage message) {
            removeCollected();
            IdentityWeakReference lookup = new IdentityWeakReference(message, null);
            String existing = fingerprints.get(lookup);
            if (existing != null) {
                return existing;
            }
            String created = Fingerprint.message(message);
            fingerprints.put(new IdentityWeakReference(message, collected), created);
            computed++;
            return created;
        }

        int computed() {
            return computed;
        }

        private void removeCollected() {
            IdentityWeakReference reference;
            while ((reference = (IdentityWeakReference) collected.poll()) != null) {
                fingerprints.remove(reference);
            }
        }
    }

    private static final class IdentityWeakReference extends WeakReference<AgentMessage> {
        private final int identityHash;

        private IdentityWeakReference(AgentMessage message, ReferenceQueue<AgentMessage> queue) {
            super(message, queue);
            identityHash = System.identityHashCode(message);
        }

        @Override
        public boolean equals(Object other) {
            if (this == other) {
                return true;
            }
            AgentMessage message = get();
            return message != null && other instanceof IdentityWeakReference that && message == that.get();
        }

        @Override
        public int hashCode() {
            return identityHash;
        }
    }

    /**
     * Exact semantic fingerprinting without retaining Provider-visible content.
     */
    private static final class Fingerprint {
        private final MessageDigest digest;

        private Fingerprint(String domain) {
            try {
                digest = MessageDigest.getInstance("SHA-256");
            } catch (NoSuchAlgorithmException impossible) {
                throw new IllegalStateException("SHA-256 is required by the Java platform", impossible);
            }
            text(domain);
        }

        static String message(AgentMessage message) {
            boolean scoped = message.providerContinuation().flatMap(continuation -> continuation.routeFingerprint()).isPresent();
            Fingerprint value = new Fingerprint(scoped ? "compileflow.product.request-shape.message.v2"
                    : "compileflow.product.request-shape.message.v1");
            value.text(message.id().value());
            value.text(message.role().name());
            value.integer(message.content().size());
            message.content().forEach(value::content);
            value.integer(message.toolCalls().size());
            message.toolCalls().forEach(value::toolCall);
            value.optionalText(message.inResponseTo().map(id -> id.value()));
            value.bool(message.providerContinuation().isPresent());
            message
                .providerContinuation()
                .ifPresent(continuation -> {
                    value.text(continuation.providerId());
                    value.optionalText(continuation.modelId());
                    value.text(continuation.protocol());
                    value.text(continuation.payload());
                    if (scoped) value.optionalText(continuation.routeFingerprint());
                });
            value.bool(message.toolResultPayload().isPresent());
            message.toolResultPayload().ifPresent(value::toolPayload);
            value.bool(message.toolResult().isPresent());
            message.toolResult().ifPresent(value::toolResult);
            value.stringMap(message.metadata());
            return value.finish();
        }

        static String tools(List<ModelTool> tools) {
            Fingerprint value = new Fingerprint("compileflow.product.request-shape.tools.v1");
            value.integer(tools.size());
            for (ModelTool tool : tools) {
                value.text(tool.name());
                value.text(tool.description());
                value.toolInputContract(tool.inputContract());
                value.text(tool.outputSchemaDialect().uri());
                value.optionalText(tool.outputJsonSchema());
            }
            return value.finish();
        }

        static String options(Map<String, Object> options) {
            Fingerprint value = new Fingerprint("compileflow.product.request-shape.options.v1");
            value.optionMap(options);
            return value.finish();
        }

        static String outputSchema(Optional<JsonOutputSchema> outputSchema) {
            Fingerprint value = new Fingerprint("compileflow.product.request-shape.output-schema.v1");
            value.bool(outputSchema.isPresent());
            outputSchema.ifPresent(schema -> {
                value.text(schema.name());
                value.text(schema.description());
                value.text(schema.schema());
                value.text(schema.dialect().uri());
            });
            return value.finish();
        }

        static String sourceIdentity(String value) {
            if (value.matches("[A-Za-z0-9._:/-]{1,256}")) {
                return value;
            }
            Fingerprint fingerprint = new Fingerprint("compileflow.product.context-source.v1");
            fingerprint.text(value);
            return "sha256:" + fingerprint.finish();
        }

        private void content(MessageContent content) {
            if (content instanceof MessageContent.Text text) {
                text("text");
                text(text.value());
                return;
            }
            text("resource");
            resource(((MessageContent.Resource) content).descriptor());
        }

        private void resource(ResourceDescriptor resource) {
            if (resource instanceof ResourceDescriptor.Embedded embedded) {
                text("embedded");
                text(embedded.mediaType());
                optionalText(embedded.name());
                bytes(embedded.data());
                return;
            }
            if (resource instanceof ResourceDescriptor.Reference reference) {
                text("reference");
                text(reference.uri().toString());
                text(reference.mediaType());
                optionalText(reference.expiresAt().map(Object::toString));
                optionalText(reference.name());
                return;
            }
            ResourceDescriptor.ProviderOwned provider = (ResourceDescriptor.ProviderOwned) resource;
            text("provider-owned");
            text(provider.providerId());
            text(provider.resourceId());
            text(provider.mediaType());
            optionalText(provider.name());
        }

        private void toolCall(ToolCall call) {
            text(call.id().value());
            text(call.toolName());
            text(call.input() instanceof ToolInput.Json ? "json" : "free-form");
            text(call.input().raw());
            stringMap(call.metadata());
        }

        private void toolPayload(ToolResultPayload payload) {
            integer(payload.parts().size());
            for (ToolResultPayload.Part part : payload.parts()) {
                if (part instanceof ToolResultPayload.Text text) {
                    text("text");
                    text(text.value());
                } else {
                    text("resource");
                    resource(((ToolResultPayload.Resource) part).descriptor());
                }
            }
            optionalText(payload.structuredJson());
        }

        private void toolResult(ToolResultFact result) {
            text(result.toolName());
            text(result.outcome().name());
            text(result.admission().name());
            text(result.disposition().name());
            text(result.errorCode());
            text(result.admissionCode());
        }

        private void toolInputContract(ToolInputContract contract) {
            if (contract instanceof ToolInputContract.JsonSchema json) {
                text("json-schema");
                text(json.schema());
                text(json.dialect().uri());
                return;
            }
            ToolInputContract.FreeForm freeForm = (ToolInputContract.FreeForm) contract;
            text("free-form");
            bool(freeForm.grammar().isPresent());
            freeForm.grammar().ifPresent(grammar -> {
                text(grammar.syntax().name());
                text(grammar.definition());
            });
        }

        private void optionMap(Map<String, ?> values) {
            integer(values.size());
            values
                .entrySet()
                .stream()
                .sorted(Map.Entry.comparingByKey())
                .forEach(entry -> {
                    text(entry.getKey());
                    option(entry.getValue());
                });
        }

        private void option(Object value) {
            if (value instanceof String text) {
                text("string");
                text(text);
            } else if (value instanceof Boolean bool) {
                text("boolean");
                bool(bool);
            } else if (value instanceof Number number) {
                text(number.getClass().getName());
                text(number.toString());
            } else if (value instanceof List<?> list) {
                text("list");
                integer(list.size());
                list.forEach(this::option);
            } else {
                text("map");
                @SuppressWarnings("unchecked")
                Map<String, ?> map = (Map<String, ?>) value;
                optionMap(map);
            }
        }

        private void stringMap(Map<String, String> values) {
            integer(values.size());
            values
                .entrySet()
                .stream()
                .sorted(Map.Entry.comparingByKey())
                .forEach(entry -> {
                    text(entry.getKey());
                    text(entry.getValue());
                });
        }

        private void optionalText(Optional<String> value) {
            bool(value.isPresent());
            value.ifPresent(this::text);
        }

        private void bool(boolean value) {
            digest.update((byte) (value ? 1 : 0));
        }

        private void integer(int value) {
            digest.update((byte) (value >>> 24));
            digest.update((byte) (value >>> 16));
            digest.update((byte) (value >>> 8));
            digest.update((byte) value);
        }

        private void text(String value) {
            // API text preserves every UTF-16 code unit, including isolated surrogates.
            integer(value.length());
            for (int index = 0; index < value.length(); index++) {
                char unit = value.charAt(index);
                digest.update((byte) (unit >>> 8));
                digest.update((byte) unit);
            }
        }

        private void bytes(byte[] value) {
            integer(value.length);
            digest.update(value);
        }

        private String finish() {
            return HexFormat.of().formatHex(digest.digest());
        }
    }
}
