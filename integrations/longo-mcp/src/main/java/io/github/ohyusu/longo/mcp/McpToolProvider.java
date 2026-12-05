package io.github.ohyusu.longo.mcp;

import java.time.Instant;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.Function;
import java.util.function.Supplier;
import io.github.ohyusu.longo.api.Tool;
import io.github.ohyusu.longo.api.tool.EffectKind;
import io.github.ohyusu.longo.api.tool.ToolInput;
import io.github.ohyusu.longo.api.tool.ToolExecutionContext;
import io.github.ohyusu.longo.api.tool.ToolInvocation;
import io.github.ohyusu.longo.api.tool.ToolResult;
import io.github.ohyusu.longo.api.tool.ToolSpec;
import io.github.ohyusu.longo.harness.step.ContributionIdentity;
import io.github.ohyusu.longo.harness.step.HarnessStepContext;
import io.github.ohyusu.longo.harness.tool.ToolProvider;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionStage;
import tools.jackson.databind.JsonNode;

/** Opt-in modern MCP stdio Client for Host-approved Local READ Tools. Owns its server process.
 * No MCP Session, automatic call retry, WRITE, MRTR recovery, Tasks or rich-resource fetching is provided.
 * A completed close confirms local process and IO exit, never remote/business rollback.
 */
public final class McpToolProvider implements ToolProvider, AutoCloseable {
    private final McpServerSpec spec;
    private final McpAccessPolicy policy;
    private final ContributionIdentity identity;
    private final McpStdioChannel channel;
    private List<McpToolDescriptor> cached = List.of();
    private long expires;
    private long generation = -1;
    private volatile boolean closed;
    private final ThreadPoolExecutor workers = new ThreadPoolExecutor(
            4, 4, 0, TimeUnit.SECONDS, new ArrayBlockingQueue<>(32), task -> {
                Thread thread = new Thread(task, "cfa-mcp-call"); thread.setDaemon(true); return thread;
            }, new ThreadPoolExecutor.AbortPolicy());

    McpToolProvider(McpServerSpec spec, McpAccessPolicy policy, ContributionIdentity identity,
            McpStdioChannel channel) {
        this.spec = spec; this.policy = policy; this.identity = identity; this.channel = channel;
    }
    /** Opens one exact Host-authorized application. The identity must change when Host policy/executable
     * semantics change. Mutable current invocation permission is still rechecked before every write. */
    public static McpToolProvider open(McpServerSpec spec, McpAccessPolicy policy, ContributionIdentity identity) {
        Objects.requireNonNull(spec); Objects.requireNonNull(policy); Objects.requireNonNull(identity);
        policy.authorizeStart(spec); // First external action: denial performs no filesystem/process/network probes.
        McpStdioChannel channel = McpStdioChannel.launch(spec);
        try {
            boolean changes = McpCodec.discovery(channel.request("server/discover", Map.of()));
            if (changes) channel.subscribeTools();
            return new McpToolProvider(spec, policy, identity, channel);
        } catch (RuntimeException failure) {
            try { channel.close(); } catch (RuntimeException cleanup) { failure.addSuppressed(cleanup); }
            throw failure;
        }
    }
    @Override public ContributionIdentity identity() { return identity; }
    @Override public CompletionStage<List<Tool>> tools(HarnessStepContext step) {
        Objects.requireNonNull(step);
        return submit(() -> materialize(step));
    }
    private List<Tool> materialize(HarnessStepContext step) {
            List<Tool> tools = new ArrayList<>(); Set<String> names = new HashSet<>();
            for (McpToolDescriptor descriptor : catalog(step)) {
                Optional<String> selected = Objects.requireNonNull(policy.localToolName(spec, descriptor, step));
                if (selected.isEmpty()) continue;
                String localName = selected.orElseThrow();
                if (!names.add(localName)) throw new McpFailure("mcp.local-name-duplicate", false);
                ToolSpec.Builder declaration = ToolSpec.builder(localName).description(descriptor.description())
                        .inputSchema(descriptor.inputSchema());
                descriptor.outputSchema().ifPresent(declaration::outputSchema);
                tools.add(new Tool(declaration.build(), EffectKind.READ_ONLY, spec.requestTimeout(), (invocation, context) -> {
                    AtomicBoolean cancelled = new AtomicBoolean();
                    Instant budgetEnd = Instant.now().plus(spec.requestTimeout());
                    Instant deadline = context.deadline().isBefore(budgetEnd) ? context.deadline() : budgetEnd;
                    ToolExecutionContext combined = new ToolExecutionContext(deadline,
                            () -> cancelled.get() || context.cancellationToken().isCancellationRequested());
                    return submit(() -> invoke(localName, descriptor, invocation, combined), cancelled,
                            code -> ToolResult.terminalFailure(code, "MCP invocation was not dispatched"));
                }));
            }
            return List.copyOf(tools);
    }
    private synchronized List<McpToolDescriptor> catalog(HarnessStepContext step) {
        if (closed) throw new McpFailure("mcp.closed", false);
        long current = channel.catalogGeneration();
        if (generation == current && System.nanoTime() < expires) return cached;
        List<McpToolDescriptor> collected = new ArrayList<>(); Set<String> names = new HashSet<>();
        Set<String> cursors = new HashSet<>(); String cursor = null; long ttl = 60_000; int bytes = 0;
        for (int page = 0; page < 32; page++) {
            Map<String, Object> params = cursor == null ? Map.of() : Map.of("cursor", cursor);
            JsonNode reply = channel.request("tools/list", params, () -> {}, step.cancellationToken(), step.deadline());
            JsonNode result = McpCodec.complete(reply, false);
            bytes += McpCodec.JSON.writeValueAsBytes(result).length;
            if (bytes > 4_194_304) throw new McpFailure("mcp.catalog-budget", false);
            JsonNode entries = result.get("tools");
            if (entries == null || !entries.isArray()) throw new McpFailure("mcp.catalog-invalid", false);
            ttl = Math.min(ttl, McpCodec.ttl(result));
            for (JsonNode entry : entries) {
                McpToolDescriptor tool = McpCodec.descriptor(entry);
                if (!names.add(tool.name()) || collected.size() == 128) throw new McpFailure("mcp.catalog-budget", false);
                collected.add(tool);
            }
            JsonNode next = result.get("nextCursor");
            if (next == null) {
                cached = List.copyOf(collected);
                generation = current;
                expires = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(ttl);
                return cached;
            }
            cursor = McpCodec.string(result, "nextCursor", 8192, false);
            if (!cursors.add(cursor)) throw new McpFailure("mcp.catalog-cycle", false);
        }
        throw new McpFailure("mcp.catalog-pages", false);
    }
    private ToolResult invoke(String localName, McpToolDescriptor descriptor, ToolInvocation invocation, ToolExecutionContext context) {
        try {
            if (closed || !localName.equals(invocation.toolName()) || !(invocation.input() instanceof ToolInput.Json))
                throw new McpFailure("mcp.invocation-invalid", false);
            JsonNode arguments = McpCodec.arguments(invocation.input().raw());
            JsonNode result = channel.request("tools/call", Map.of("name", descriptor.name(), "arguments", arguments),
                    () -> policy.authorizeCall(spec, descriptor, invocation), context.cancellationToken(),
                    context.deadline());
            return McpCodec.toolResult(result);
        } catch (McpFailure failure) {
            return failure.dispatched ? ToolResult.unknown(failure.code, "MCP original invocation outcome is unknown")
                    : ToolResult.terminalFailure(failure.code, "MCP invocation was not dispatched");
        } catch (RuntimeException invalidResult) {
            return ToolResult.unknown("mcp.result-invalid", "MCP original invocation result could not be admitted");
        }
    }
    private <T> CompletionStage<T> submit(Supplier<T> body) {
        return submit(body, new AtomicBoolean(), null);
    }
    private <T> CompletionStage<T> submit(Supplier<T> body,
            AtomicBoolean cancelled, Function<String, T> notStarted) {
        OwnedTask<T> task = new OwnedTask<>(body, cancelled, notStarted);
        if (closed) task.reject("mcp.closed");
        else {
            try { workers.execute(task); }
            catch (RejectedExecutionException full) {
                task.reject("mcp.capacity");
            }
        }
        return task.result;
    }
    @Override public void close() {
        closed = true;
        long end = System.nanoTime() + spec.closeTimeout().toNanos();
        for (Runnable queued : workers.shutdownNow()) ((OwnedTask<?>) queued).cancelBeforeStart();
        RuntimeException failure = null;
        try { channel.close(); } catch (RuntimeException unconfirmed) { failure = unconfirmed; }
        try {
            if (!workers.awaitTermination(Math.max(0, end - System.nanoTime()), TimeUnit.NANOSECONDS))
                throw new McpFailure("mcp.close-unconfirmed", true);
        } catch (InterruptedException interrupted) {
            Thread.currentThread().interrupt(); throw new McpFailure("mcp.close-unconfirmed", true);
        }
        if (failure != null) throw failure;
    }
    private static final class OwnedTask<T> implements Runnable {
        final Supplier<T> body;
        final AtomicBoolean cancelled;
        final CompletableFuture<T> result;
        final Function<String, T> notStarted;
        OwnedTask(Supplier<T> body, AtomicBoolean cancelled,
                Function<String, T> notStarted) {
            this.body = body; this.cancelled = cancelled; this.notStarted = notStarted;
            this.result = new CompletableFuture<>() {
                @Override public boolean cancel(boolean interrupt) { cancelled.set(true); return super.cancel(interrupt); }
            };
        }
        @Override public void run() {
            if (cancelled.get()) return;
            try { result.complete(body.get()); }
            catch (RuntimeException | Error failure) {
                result.completeExceptionally(failure);
                if (failure instanceof Error fatal) throw fatal;
            }
        }
        void reject(String code) {
            if (notStarted == null) result.completeExceptionally(new McpFailure(code, false));
            else result.complete(notStarted.apply(code));
        }
        void cancelBeforeStart() { cancelled.set(true); reject("mcp.closed"); }
    }
}
