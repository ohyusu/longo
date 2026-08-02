package com.alibaba.compileflow.agent.testkit;

import com.alibaba.compileflow.agent.api.tool.EffectDescriptor;
import com.alibaba.compileflow.agent.api.Tool;
import com.alibaba.compileflow.agent.api.tool.ToolInvocation;
import com.alibaba.compileflow.agent.api.tool.ToolResult;
import com.alibaba.compileflow.agent.api.tool.ToolSpec;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Queue;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentLinkedQueue;

/** Scripted tool binding that captures every attempted invocation. */
public final class ScriptedTool {

    private final ToolSpec spec;
    private final Queue<Object> outcomes = new ConcurrentLinkedQueue<>();
    private final List<ToolInvocation> invocations =
            java.util.Collections.synchronizedList(new ArrayList<>());

    public ScriptedTool(
            String name,
            String description,
            String inputJsonSchema,
            EffectDescriptor effect) {
        this.spec = new ToolSpec(
                name,
                description,
                inputJsonSchema,
                effect,
                Set.of(),
                Map.of());
    }

    public ScriptedTool enqueue(ToolResult result) {
        outcomes.add(Objects.requireNonNull(result, "result"));
        return this;
    }

    public ScriptedTool enqueueFailure(RuntimeException failure) {
        outcomes.add(Objects.requireNonNull(failure, "failure"));
        return this;
    }

    public Tool tool() {
        return new Tool(spec, (invocation, context) -> {
            invocations.add(invocation);
            Object outcome = outcomes.poll();
            if (outcome == null) {
                return CompletableFuture.failedFuture(
                        new IllegalStateException(
                                "ScriptedTool has no outcome for " + spec.name()));
            }
            if (outcome instanceof RuntimeException failure) {
                return CompletableFuture.failedFuture(failure);
            }
            return CompletableFuture.completedFuture((ToolResult) outcome);
        });
    }

    public List<ToolInvocation> invocations() {
        synchronized (invocations) {
            return List.copyOf(invocations);
        }
    }
}
