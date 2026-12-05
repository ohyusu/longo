package io.github.ohyusu.longo.testkit;

import java.util.Collections;
import io.github.ohyusu.longo.api.Tool;
import io.github.ohyusu.longo.api.tool.EffectKind;
import io.github.ohyusu.longo.api.tool.ToolInvocation;
import io.github.ohyusu.longo.api.tool.ToolResult;
import io.github.ohyusu.longo.api.tool.ToolSpec;
import java.util.ArrayList;
import java.time.Duration;
import java.util.List;
import java.util.Objects;
import java.util.Queue;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentLinkedQueue;

/**
 * Scripted tool binding that captures every attempted invocation.
 */
public final class ScriptedTool {
    private final ToolSpec spec;
    private final EffectKind effectKind;
    private final Duration timeout;
    private final Queue<Object> outcomes = new ConcurrentLinkedQueue<>();
    private final List<ToolInvocation> invocations = Collections.synchronizedList(new ArrayList<>());

    /**
     * Creates a scripted binding for one authoritative tool contract.
     *
     * @param name stable tool name
     * @param description model-visible usage guidance
     * @param inputJsonSchema Draft 2020-12 input schema
     * @param effectKind minimal business-mutation classification
     */
    public ScriptedTool(String name, String description, String inputJsonSchema, EffectKind effectKind) {
        this(name, description, inputJsonSchema, effectKind, Duration.ofSeconds(30));
    }

    /**
     * Creates a scripted binding with an explicit execution timeout.
     *
     * @param name stable Tool name
     * @param description model-visible usage guidance
     * @param inputJsonSchema Draft 2020-12 input schema
     * @param effectKind minimal business-mutation classification
     * @param timeout cooperative execution timeout
     */
    public ScriptedTool(String name, String description, String inputJsonSchema, EffectKind effectKind,
            Duration timeout) {
        this.spec = ToolSpec.builder(name).description(description).inputSchema(inputJsonSchema).build();
        this.effectKind = Objects.requireNonNull(effectKind, "effectKind");
        this.timeout = Objects.requireNonNull(timeout, "timeout");
    }

    /**
     * @param result authoritative result for the next invocation
     * @return this scripted tool
     */
    public ScriptedTool enqueue(ToolResult result) {
        outcomes.add(Objects.requireNonNull(result, "result"));
        return this;
    }

    /**
     * @param failure failure returned by the next invocation
     * @return this scripted tool
     */
    public ScriptedTool enqueueFailure(RuntimeException failure) {
        outcomes.add(Objects.requireNonNull(failure, "failure"));
        return this;
    }

    /**
     * @return executable Tool view sharing this script and invocation log
     */
    public Tool tool() {
        return new Tool(spec, effectKind, timeout, (invocation, context) -> {
            invocations.add(invocation);
            Object outcome = outcomes.poll();
            if (outcome == null) {
                return CompletableFuture.failedFuture(
                        new IllegalStateException("ScriptedTool has no outcome for " + spec.name()));
            }
            if (outcome instanceof RuntimeException failure) {
                return CompletableFuture.failedFuture(failure);
            }
            return CompletableFuture.completedFuture((ToolResult) outcome);
        });
    }

    /**
     * @return immutable snapshot of attempted invocations in call order
     */
    public List<ToolInvocation> invocations() {
        synchronized (invocations) {
            return List.copyOf(invocations);
        }
    }
}
