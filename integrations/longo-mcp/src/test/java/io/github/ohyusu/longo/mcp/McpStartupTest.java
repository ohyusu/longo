package io.github.ohyusu.longo.mcp;

import static org.junit.jupiter.api.Assertions.*;
import io.github.ohyusu.longo.api.tool.ToolInvocation;
import io.github.ohyusu.longo.harness.step.ContributionIdentity;
import io.github.ohyusu.longo.harness.step.HarnessStepContext;
import java.nio.file.Path;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.Test;

class McpStartupTest {
    @Test void deniedLaunchPrecedesMissingExecutableAndDirectoryProbe() {
        var spec = new McpServerSpec("denied", List.of("/nonexistent-cfa-mcp/executable"),
                Path.of("/nonexistent-cfa-mcp/directory"), Map.of("PRIVATE_KEY", "never-print"), "a".repeat(64),
                Duration.ofSeconds(1), Duration.ofSeconds(1));
        AtomicInteger selection = new AtomicInteger(); RuntimeException denied = new IllegalStateException("Host denied");
        var policy = new McpAccessPolicy() {
            public void authorizeStart(McpServerSpec exact) { assertSame(spec, exact); throw denied; }
            public Optional<String> localToolName(McpServerSpec s, McpToolDescriptor t, HarnessStepContext c) {
                selection.incrementAndGet(); return Optional.empty();
            }
            public void authorizeCall(McpServerSpec s, McpToolDescriptor t, ToolInvocation i) { fail(); }
        };
        assertSame(denied, assertThrows(RuntimeException.class,
                () -> McpToolProvider.open(spec, policy, ContributionIdentity.of("denied", "1"))));
        assertEquals(0, selection.get());
        assertFalse(spec.toString().contains("never-print"));
        assertFalse(spec.toString().contains("executable"));
    }
}
