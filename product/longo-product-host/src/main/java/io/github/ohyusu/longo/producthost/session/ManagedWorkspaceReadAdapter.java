package io.github.ohyusu.longo.producthost.session;

import io.github.ohyusu.longo.api.session.SessionRef;
import io.github.ohyusu.longo.api.Tool;
import io.github.ohyusu.longo.api.tool.*;
import io.github.ohyusu.longo.code.workspace.WorkspaceTools;
import io.github.ohyusu.longo.durable.postgres.VerifiedWorkspaceRead;
import com.alibaba.compileflow.durable.runtime.worker.EffectInvocation;
import java.time.Instant;
import java.util.Objects;

/** Original registered Workspace reads; paths, lifecycle and current access remain Host-owned. */
final class ManagedWorkspaceReadAdapter {
    static final String RESOURCE = "workspace-read";
    static final String CREDENTIAL = "workspace-read-access";
    static final String AUDIENCE = "original-workspace";
    static final String LOGICAL_ACCESS = "original-workspace-read";
    private final WorkspaceExecutionResources resources;
    private final String toolName;

    ManagedWorkspaceReadAdapter(WorkspaceExecutionResources resources, String toolName) {
        this.resources = Objects.requireNonNull(resources); this.toolName = Objects.requireNonNull(toolName);
        if (WorkspaceTools.readOnlyDeclarations().stream().noneMatch(tool -> tool.spec().name().equals(toolName)))
            throw new IllegalArgumentException("Unknown Workspace read tool");
    }

    ToolResult execute(VerifiedWorkspaceRead read) {
        Runnable original = () -> {
            if (EffectInvocation.current().orElse(null) != read.nativeInvocation()
                    || !"DISPATCH".equals(read.nativeInvocation().operation())
                    || !read.nativeInvocation().runId().equals(read.invocation().runId().value()))
                throw new IllegalStateException("Workspace read native invocation differs");
        };
        return readOriginal(read.turn().sessionRef(), read.invocation(), read.deadline(), original);
    }

    /** Package-owned implementation exercised independently of native origin admission. */
    ToolResult readOriginal(SessionRef originalSession, ToolInvocation invocation, Instant deadline, Runnable originalGuard) {
        if (!toolName.equals(invocation.toolName())) throw new IllegalArgumentException("Workspace read tool differs");
        Thread owner = Thread.currentThread();
        Runnable guard = () -> {
            if (owner.isInterrupted() || !Instant.now().isBefore(deadline))
                throw new IllegalStateException("Workspace read deadline or cancellation reached");
        };
        originalGuard.run();
        guard.run();
        var binding = resources.resolveOriginal(originalSession, WorkspaceExecutionResources.Access.READ).toCompletableFuture().join();
        guard.run();
        var result = resources.withPreparedObservation(binding, WorkspaceExecutionResources.Access.READ, paths -> {
            guard.run();
            var tool = WorkspaceTools.readOnlyTools(paths, resources.artifactRoot(binding)).stream()
                    .filter(value -> value.spec().name().equals(toolName)).findFirst().orElseThrow();
            return invokeRead(tool, invocation, deadline, owner);
        }).toCompletableFuture().join();
        // Async original-creation lookup may complete on another thread; only the caller owns native authority.
        originalGuard.run();
        return result;
    }

    /** The synchronous observer owns its completed result, including bounded TIMEOUT/PARTIAL observations. */
    static ToolResult invokeRead(Tool tool, ToolInvocation invocation, Instant deadline, Thread owner) {
        if (tool.effectKind() != EffectKind.READ_ONLY || !tool.spec().name().equals(invocation.toolName()))
            throw new IllegalArgumentException("Workspace read declaration differs");
        if (owner.isInterrupted() || !Instant.now().isBefore(deadline))
            throw new IllegalStateException("Workspace read deadline or cancellation reached before entry");
        // Deadline and cancellation remain distinct: search/list can return their own authoritative partial result.
        return Objects.requireNonNull(tool.handler().execute(invocation,
                new ToolExecutionContext(deadline, owner::isInterrupted)).toCompletableFuture().join());
    }
}
