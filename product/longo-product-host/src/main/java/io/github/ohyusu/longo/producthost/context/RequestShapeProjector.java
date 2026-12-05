package io.github.ohyusu.longo.producthost.context;

import io.github.ohyusu.longo.api.identity.MessageId;
import io.github.ohyusu.longo.api.message.AgentMessage;
import io.github.ohyusu.longo.api.message.MessageRole;
import io.github.ohyusu.longo.harness.context.ContextProjector;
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
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionStage;

/**
 * Experimental Product-owned request-shape policies. The stable-prefix arm
 * moves only immutable task snapshots; dynamic Context remains at the tail.
 */
public final class RequestShapeProjector implements ContextProjector {
    private static final Set<String> STABLE_TASK_SOURCES =
            Set.of("workspace-execution-environment", "repository-instructions");
    private final Mode mode;

    public enum Mode {
        CANONICAL("canonical-v1"),
        STABLE_TASK_PREFIX("stable-task-prefix-v1");
        private final String id;

        Mode(String id) {
            this.id = id;
        }

        public String id() {
            return id;
        }
    }

    public RequestShapeProjector(Mode mode) {
        this.mode = Objects.requireNonNull(mode, "mode");
    }

    @Override
    public ContributionIdentity identity() {
        return ContributionIdentity.of("product-request-shape", mode.id());
    }

    @Override
    public CompletionStage<List<AgentMessage>> project(List<AgentMessage> messages, HarnessStepContext context) {
        Objects.requireNonNull(messages, "messages");
        Objects.requireNonNull(context, "context");
        if (mode == Mode.CANONICAL) {
            return CompletableFuture.completedFuture(messages);
        }

        List<AgentMessage> stable = new ArrayList<>();
        List<AgentMessage> remaining = new ArrayList<>(messages.size());
        for (AgentMessage message : messages) {
            if (isStableTaskContext(message)) {
                stable.add(withStableIdentity(message));
            } else {
                remaining.add(message);
            }
        }
        if (stable.isEmpty()) {
            return CompletableFuture.completedFuture(messages);
        }
        int insertion = 0;
        while (insertion < remaining.size() && remaining.get(insertion).role() == MessageRole.SYSTEM) {
            insertion++;
        }
        List<AgentMessage> effective = new ArrayList<>(messages.size());
        effective.addAll(remaining.subList(0, insertion));
        effective.addAll(stable);
        effective.addAll(remaining.subList(insertion, remaining.size()));
        return CompletableFuture.completedFuture(List.copyOf(effective));
    }

    private static boolean isStableTaskContext(AgentMessage message) {
        return message.role() == MessageRole.CONTEXT
                && STABLE_TASK_SOURCES.contains(message.metadata().get("harness.provider.id"));
    }

    private static AgentMessage withStableIdentity(AgentMessage message) {
        Map<String, String> metadata = new LinkedHashMap<>(message.metadata());
        metadata.put("product.request-shape", "stable-task-prefix-v1");
        String source = metadata.get("harness.provider.id");
        String revision = metadata.getOrDefault("harness.provider.revision", "unknown");
        String text = message.requireTextOnly();
        String digest = sha256(source + '\n' + revision + '\n' + text);
        return AgentMessage.context(MessageId.of("pctx_" + digest.substring(0, 32)), text, metadata);
    }

    private static String sha256(String value) {
        try {
            return HexFormat
                .of()
                .formatHex(MessageDigest.getInstance("SHA-256").digest(value.getBytes(StandardCharsets.UTF_8)));
        } catch (NoSuchAlgorithmException impossible) {
            throw new IllegalStateException("SHA-256 is unavailable", impossible);
        }
    }
}
