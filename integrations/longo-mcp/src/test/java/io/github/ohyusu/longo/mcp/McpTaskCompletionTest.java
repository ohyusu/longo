package io.github.ohyusu.longo.mcp;

import static org.junit.jupiter.api.Assertions.*;

import io.github.ohyusu.longo.api.identity.AgentId;
import io.github.ohyusu.longo.api.identity.RunId;
import io.github.ohyusu.longo.api.identity.TurnId;
import io.github.ohyusu.longo.api.tool.ToolInvocation;
import io.github.ohyusu.longo.harness.step.ContributionIdentity;
import io.github.ohyusu.longo.harness.step.HarnessStepContext;
import java.nio.file.Path;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.CompletionException;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Supplier;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

@Timeout(10)
class McpTaskCompletionTest {
    @Test
    void selectionErrorSettlesItsOriginalStageBeforeEscapingTheWorker() throws Exception {
        AssertionError fatal = new AssertionError("selection failed");
        CountDownLatch escaped = new CountDownLatch(1);
        AtomicReference<Throwable> observed = new AtomicReference<>();
        AtomicInteger selections = new AtomicInteger();
        try (var provider = provider(() -> {
            if (selections.incrementAndGet() == 1) {
                observeEscape(escaped, observed);
                throw fatal;
            }
            return Optional.of("read");
        })) {
            var original = provider.tools(step()).toCompletableFuture();
            assertTrue(escaped.await(2, TimeUnit.SECONDS), "the callback failure must leave its worker");
            assertSame(fatal, observed.get());
            assertTrue(original.isDone(), "an exited owned task must not leave its public stage pending");
            assertSame(fatal, assertThrows(CompletionException.class, original::join).getCause());
            assertEquals(1, provider.tools(step()).toCompletableFuture().get(2, TimeUnit.SECONDS).size());
            assertEquals(2, selections.get());
        }
    }

    @Test
    void callerCancellationRemainsTerminalWhenTheEnteredCallbackLaterFails() throws Exception {
        AssertionError fatal = new AssertionError("selection failed after cancellation");
        CountDownLatch entered = new CountDownLatch(1), release = new CountDownLatch(1), escaped = new CountDownLatch(1);
        AtomicReference<Throwable> observed = new AtomicReference<>();
        try (var provider = provider(() -> {
            observeEscape(escaped, observed);
            entered.countDown();
            try {
                if (!release.await(5, TimeUnit.SECONDS)) throw new AssertionError("test callback was not released");
            } catch (InterruptedException interrupted) {
                Thread.currentThread().interrupt();
                throw new AssertionError(interrupted);
            }
            throw fatal;
        })) {
            var original = provider.tools(step()).toCompletableFuture();
            try {
                assertTrue(entered.await(2, TimeUnit.SECONDS));
                assertTrue(original.cancel(false));
            } finally {
                release.countDown();
            }
            assertTrue(escaped.await(2, TimeUnit.SECONDS));
            assertSame(fatal, observed.get());
            assertTrue(original.isCancelled());
        }
    }

    @Test
    void ordinarySelectionExceptionAlreadyCompletesThePublicStage() throws Exception {
        IllegalStateException failure = new IllegalStateException("selection denied");
        try (var provider = provider(() -> { throw failure; })) {
            var original = provider.tools(step()).toCompletableFuture();
            ExecutionException observed = assertThrows(ExecutionException.class,
                    () -> original.get(2, TimeUnit.SECONDS));
            assertSame(failure, observed.getCause());
        }
    }

    private static void observeEscape(CountDownLatch escaped, AtomicReference<Throwable> observed) {
        // This handler belongs only to the worker about to fail; no global handler or scheduler is changed.
        Thread.currentThread().setUncaughtExceptionHandler((thread, failure) -> {
            observed.set(failure);
            escaped.countDown();
        });
    }

    private static McpToolProvider provider(Supplier<Optional<String>> selection) throws Exception {
        var process = new McpCatalogTest.ScriptProcess((request, peer) -> {
            assertEquals("tools/list", request.path("method").asString());
            peer.result(request, Map.of("resultType", "complete", "ttlMs", 60_000,
                    "tools", List.of(Map.of("name", "read", "inputSchema", Map.of("type", "object")))));
        });
        var channel = new McpStdioChannel(process, Duration.ofSeconds(4), Duration.ofSeconds(2));
        var spec = new McpServerSpec("completion", List.of("/not-launched"), Path.of("/not-probed"),
                Map.of(), "a".repeat(64), Duration.ofSeconds(4), Duration.ofSeconds(2));
        return new McpToolProvider(spec, new McpAccessPolicy() {
            public void authorizeStart(McpServerSpec ignored) { fail("fixture must not launch"); }
            public Optional<String> localToolName(McpServerSpec ignored, McpToolDescriptor descriptor,
                    HarnessStepContext step) { return selection.get(); }
            public void authorizeCall(McpServerSpec ignored, McpToolDescriptor descriptor, ToolInvocation invocation) {
                fail("discovery must not invoke a Tool");
            }
        }, ContributionIdentity.of("completion", "1"), channel);
    }

    private static HarnessStepContext step() {
        return HarnessStepContext.builder(AgentId.of("agent"), RunId.of("run"), TurnId.of("turn"),
                Instant.now().plusSeconds(10)).build();
    }
}
