package io.github.ohyusu.longo.producthost.context;

import io.github.ohyusu.longo.api.message.AgentMessage;
import io.github.ohyusu.longo.api.message.MessageRole;
import io.github.ohyusu.longo.appserver.task.CodeCollaborationMode;
import io.github.ohyusu.longo.harness.context.ContextProjector;
import io.github.ohyusu.longo.harness.step.ContributionIdentity;
import io.github.ohyusu.longo.harness.step.HarnessStepContext;
import java.util.ArrayList;
import java.util.List;
import java.util.Objects;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionStage;

/**
 * Projects the Java-admitted collaboration posture into the latest user turn.
 *
 * <p>Every run emits an explicit block so switching back to default supersedes
 * an older plan instruction retained in Session history. Enforcement remains
 * in {@code ProductToolPolicy}; this projection only teaches the model how to
 * behave inside the authority already granted by Java.</p>
 */
public final class ProductCollaborationModeProjection implements ContextProjector {
    private static final String OPEN = "<compileflow-collaboration-mode>";
    private static final String CLOSE = "</compileflow-collaboration-mode>";
    private static final String DEFAULT = OPEN + "\n"
            + "Mode: Default. Any earlier Plan-mode instruction is no longer active. Complete the user's request "
            + "within the tools and authority available for this run.\n" + CLOSE;
    private static final String PLAN = OPEN + "\n"
            + "Mode: Plan. Explore the actual workspace using available read-only tools, resolve discoverable facts "
            + "before asking questions, and return a decision-complete implementation plan. Do not edit files, run "
            + "commands, or otherwise implement the plan. If the user asks for execution, plan that execution.\n"
            + CLOSE;
    private final CodeCollaborationMode mode;

    public ProductCollaborationModeProjection(CodeCollaborationMode mode) {
        this.mode = Objects.requireNonNull(mode, "mode");
    }

    @Override
    public ContributionIdentity identity() {
        return ContributionIdentity.of("product-collaboration-mode", "1-" + mode.name().toLowerCase());
    }

    @Override
    public CompletionStage<List<AgentMessage>> project(List<AgentMessage> messages, HarnessStepContext context) {
        Objects.requireNonNull(messages, "messages");
        Objects.requireNonNull(context, "context");
        int target = latestUser(messages);
        if (target < 0) {
            return CompletableFuture.completedFuture(messages);
        }
        AgentMessage current = messages.get(target);
        String text = current.requireTextOnly();
        String block = mode == CodeCollaborationMode.PLAN ? PLAN : DEFAULT;
        var metadata = new java.util.LinkedHashMap<>(current.metadata());
        String prior = metadata.put("product.collaboration-projection", mode.name());
        String previousBlock = CodeCollaborationMode.PLAN.name().equals(prior) ? PLAN : DEFAULT;
        if (prior != null && text.startsWith(previousBlock + "\n\n")) {
            text = text.substring(previousBlock.length() + 2);
        }
        AgentMessage.Builder builder = AgentMessage
            .builder(current.id(), MessageRole.USER)
            .text(block + "\n\n" + text)
            .metadata(metadata);
        current.inResponseTo().ifPresent(builder::inResponseTo);
        ArrayList<AgentMessage> projected = new ArrayList<>(messages);
        projected.set(target, builder.build());
        return CompletableFuture.completedFuture(List.copyOf(projected));
    }

    private static int latestUser(List<AgentMessage> messages) {
        for (int index = messages.size() - 1; index >= 0; index--) {
            if (messages.get(index).role() == MessageRole.USER) {
                return index;
            }
        }
        return -1;
    }
}
