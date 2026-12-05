package io.github.ohyusu.longo.mcp;

import io.github.ohyusu.longo.api.tool.ToolInvocation;
import io.github.ohyusu.longo.harness.step.HarnessStepContext;
import java.util.Optional;

/** Host authority for one exact MCP application. Implementations must be bounded and thread safe. */
public interface McpAccessPolicy {
    /** Runs before every probe or process creation; reject by throwing. Verify the exact application digest,
     * executable/argv/cwd and allowed environment here. No environment is inherited by the adapter. */
    void authorizeStart(McpServerSpec server);
    /** Selects a Host-known READ Tool and local name for this Step. Empty omits it. Pin name/schema/digest
     * here; a remote readOnlyHint is not evidence of READ safety. This selection is not an invocation grant. */
    Optional<String> localToolName(McpServerSpec server, McpToolDescriptor tool, HarnessStepContext step);
    /** Rechecks current Host permissions on the writer immediately before dispatch of the original
     * occurrence. Invocation context/request metadata is intent, not a self-authorizing grant.
     * TTL, Step snapshots and remote payloads cannot replace this check. Reject by throwing. */
    void authorizeCall(McpServerSpec server, McpToolDescriptor tool, ToolInvocation invocation);
}
