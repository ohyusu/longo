package io.github.ohyusu.longo.producthost;

import java.util.Objects;
import io.github.ohyusu.longo.appserver.task.CodeTaskRequest;
import io.github.ohyusu.longo.code.workspace.CodeWorkspace;
import io.github.ohyusu.longo.core.AgentRunnerOptions;
import io.github.ohyusu.longo.harness.AgentHarness;
import io.github.ohyusu.longo.harness.session.input.SessionInputInbox;
import io.github.ohyusu.longo.producthost.configuration.ProductHostConfiguration;
import io.github.ohyusu.longo.producthost.session.ProductSessionStore;
import io.github.ohyusu.longo.producthost.session.WorkspaceRunLeases;
import io.github.ohyusu.longo.producthost.provider.ProductModelHandle;
import java.util.Optional;

/**
 * Borrowed Product assembly shared by Local and Durable execution.
 * The Product owns workspace, credentials, policy and resource lifetime;
 * the selected runner owns execution and its recovery semantics.
 */
public record ProductTaskRuntime(CodeTaskRequest request, ProductHostConfiguration configuration,
        ProductSessionStore sessions, WorkspaceRunLeases.RunLease runLease, CodeWorkspace workspace,
        AgentHarness harness, AgentRunnerOptions options, SessionInputInbox inputInbox,
        Optional<ProductTaskExecution> execution, Optional<ProductModelHandle.Invocation> modelInvocation) {
    public ProductTaskRuntime {
        Objects.requireNonNull(modelInvocation, "modelInvocation");
    }

    public ProductTaskRuntime(CodeTaskRequest request, ProductHostConfiguration configuration,
            ProductSessionStore sessions, WorkspaceRunLeases.RunLease runLease, CodeWorkspace workspace,
            AgentHarness harness, AgentRunnerOptions options, SessionInputInbox inputInbox,
            Optional<ProductTaskExecution> execution) {
        this(request, configuration, sessions, runLease, workspace, harness, options, inputInbox, execution,
                Optional.empty());
    }
}
