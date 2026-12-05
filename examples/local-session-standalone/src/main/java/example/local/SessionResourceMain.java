package example.local;

import io.github.ohyusu.longo.api.Agent;
import io.github.ohyusu.longo.api.Tool;
import io.github.ohyusu.longo.api.identity.MessageId;
import io.github.ohyusu.longo.api.identity.ToolCallId;
import io.github.ohyusu.longo.api.message.AgentMessage;
import io.github.ohyusu.longo.api.message.MessageRole;
import io.github.ohyusu.longo.api.model.*;
import io.github.ohyusu.longo.api.runtime.RunTermination;
import io.github.ohyusu.longo.api.tool.*;
import io.github.ohyusu.longo.api.wire.InternalMaterialCodec;
import io.github.ohyusu.longo.core.AgentRunnerOptions;
import io.github.ohyusu.longo.harness.AgentHarness;
import io.github.ohyusu.longo.harness.HarnessAgent;
import io.github.ohyusu.longo.harness.session.AgentSession;
import io.github.ohyusu.longo.api.session.CommandReceipt;
import io.github.ohyusu.longo.harness.session.SessionCommandRejectedException;
import io.github.ohyusu.longo.harness.session.TurnStatus;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.*;
import java.util.concurrent.*;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.Consumer;

/** Independent physical Session-owner oracle; SessionHandle detach is tested separately. */
public final class SessionResourceMain {
    private SessionResourceMain() {}

    public static void main(String[] args) throws Exception {
        require(args.length == 0, "No arguments expected");
        absent("io.github.ohyusu.longo.http.SessionHttpServer");
        absent("io.github.ohyusu.longo.client.AgentClient");
        absent("io.github.ohyusu.longo.service.ManagedAgentService");
        absent("com.alibaba.compileflow.engine.ProcessEngine");
        absent("org.postgresql.Driver");
        absent("com.mysql.cj.jdbc.Driver");
        require(cfaThreads().isEmpty(), "Resource oracle needs an independent JVM with no other Longo instances");
        var provider = new SharedProvider();
        var handler = new SharedTool();
        var hostThreads = new CopyOnWriteArrayList<Thread>();
        AtomicInteger submittedRuns = new AtomicInteger();
        ExecutorService executor = Executors.newFixedThreadPool(2, task -> {
            Thread thread = new Thread(task, "local-consumer-borrowed-run-" + (hostThreads.size() + 1));
            hostThreads.add(thread);
            return thread;
        });
        Tool tool = new Tool(ToolSpec.builder("resource_lookup").description("Read the original resource marker")
                .inputSchema("{\"type\":\"object\",\"properties\":{\"marker\":{\"type\":\"string\"}},\"required\":[\"marker\"],\"additionalProperties\":false}")
                .build(), EffectKind.READ_ONLY, Duration.ofSeconds(10), handler);
        Agent definition = Agent.builder().id("session-resource-owner").version("1")
                .instructions("Use the original resource lookup result before answering")
                .model(provider).tool(tool).build();
        AgentRunnerOptions options = AgentRunnerOptions.builder().executor(task -> {
            submittedRuns.incrementAndGet();
            executor.execute(task);
        }).build();
        HarnessAgent owner = HarnessAgent.of(definition, AgentHarness.builder().build(), options);
        Map<String, Object> evidence = new TreeMap<>();
        try {
            require(owner.remainingSessionCapacity() == 64, "Fresh owner must expose its lifetime admission capacity");
            AgentSession a = owner.openSession();
            AgentSession b = owner.openSession();
            require(owner.remainingSessionCapacity() == 62, "Two Sessions must consume two lifetime slots");
            require(!a.id().equals(b.id()), "Original Sessions must be distinct");
            CommandReceipt first = complete(a, "RESOURCE_A", "a-original");
            List<Thread> ownedA = cfaThreads();
            requireThreadKinds(ownedA, a);
            CommandReceipt beforeClose = complete(b, "RESOURCE_B_BEFORE", "b-before");
            List<Thread> ownedBoth = cfaThreads();
            requireThreadKinds(ownedBoth, b);
            Thread originalBDispatcher = dispatcher(ownedBoth, b);
            require(provider.calls.get() == 4 && handler.calls.get() == 2,
                    "Both original Sessions must actually consume the same borrowed provider/tool");
            require(provider.closes.get() == 0 && handler.closes.get() == 0, "Borrowed resources closed before Session close");

            require(ownedA.stream().allMatch(Thread::isAlive), "Observed A resources ended before the explicit close oracle");
            a.close();
            require(owner.remainingSessionCapacity() == 62, "Session close must retain its receipt-bearing slot");
            awaitStopped(ownedA);
            require(a.snapshot().closed(), "Original Session A did not close admission");
            require(originalBDispatcher.isAlive(), "Closing A stopped B's original dispatcher");
            closed(() -> a.submit("rejected-after-close", "a-new"));
            closed(() -> a.cancel(first.targetTurn().orElseThrow().turnId(), "a-new-cancel"));
            require(a.receipt("a-new").isEmpty() && a.receipt("a-new-cancel").isEmpty(), "Closed Session admitted a new command");
            require(a.submit("RESOURCE_A", "a-original").equals(first), "Close replaced A's original receipt");
            require(a.command("a-original").orElseThrow().receipt().equals(first), "Close hid A's original command");
            require(provider.calls.get() == 4 && handler.calls.get() == 2, "Closed admission or receipt lookup executed work");
            require(provider.closes.get() == 0 && handler.closes.get() == 0, "Session close destroyed borrowed provider/tool");
            require(executor.submit(() -> "after-a").get(5, TimeUnit.SECONDS).equals("after-a"), "Session close destroyed borrowed executor");

            CommandReceipt afterClose = complete(b, "RESOURCE_B_AFTER", "b-after");
            require(!afterClose.targetTurn().orElseThrow().turnId().equals(beforeClose.targetTurn().orElseThrow().turnId()), "B did not execute a new original Turn");
            require(b.receipt("b-before").orElseThrow().equals(beforeClose), "B's earlier receipt changed");
            require(provider.calls.get() == 6 && handler.calls.get() == 3 && submittedRuns.get() == 3,
                    "Original provider/tool/run-entry counts changed");
            List<Thread> ownedAtOwnerClose = cfaThreads();
            requireThreadKinds(ownedAtOwnerClose, b);
            owner.close();
            require(owner.remainingSessionCapacity() == 0, "Closed owner cannot offer new Session admission");
            awaitStopped(ownedAtOwnerClose);
            require(cfaThreads().isEmpty(), "Owner left a live Longo thread in this independent JVM");
            require(b.snapshot().closed(), "Owner did not close original Session B");
            closed(() -> b.submit("rejected-after-owner-close", "b-new"));
            closed(() -> b.cancel(afterClose.targetTurn().orElseThrow().turnId(), "b-new-cancel"));
            require(b.receipt("b-new").isEmpty() && b.receipt("b-new-cancel").isEmpty(), "Owner-close admitted a new command");
            try {
                owner.openSession();
                throw new AssertionError("Closed owner admitted a Session");
            } catch (IllegalStateException expected) {
                require("Harness Agent is closed".equals(expected.getMessage()), "Wrong owner-closure refusal");
            }
            require(provider.closes.get() == 0 && handler.closes.get() == 0, "Owner destroyed borrowed provider/tool");
            require(executor.submit(() -> "after-owner").get(5, TimeUnit.SECONDS).equals("after-owner"), "Owner destroyed borrowed executor");
            require(!executor.isShutdown(), "Borrowed executor was shut down by Longo");
            require(!hostThreads.isEmpty() && hostThreads.stream().allMatch(Thread::isAlive), "Host-owned threads disappeared before host cleanup");
            require(provider.calls.get() == 6 && handler.calls.get() == 3 && submittedRuns.get() == 3,
                    "Closure or rejection dispatched extra work");
            evidence.put("observedOwnedThreads", Map.of("sessionA", terminated(ownedA), "ownerFinal", terminated(ownedAtOwnerClose)));
            evidence.put("sessionA", a.id().value());
            evidence.put("sessionB", b.id().value());
            evidence.put("originalTurnIds", List.of(first.targetTurn().orElseThrow().turnId(), beforeClose.targetTurn().orElseThrow().turnId(), afterClose.targetTurn().orElseThrow().turnId()));
            evidence.put("borrowedProviderCloseCallsBeforeHost", Integer.toString(provider.closes.get()));
            evidence.put("borrowedToolCloseCallsBeforeHost", Integer.toString(handler.closes.get()));
            evidence.put("hostExecutorUsableAfterSessionAndOwnerClose", true);
        } finally {
            // The application owns provider/tool/executor. Closing the Harness is deliberately idempotent.
            owner.close();
            handler.close();
            provider.close();
            executor.shutdown();
            if (!executor.awaitTermination(5, TimeUnit.SECONDS)) {
                executor.shutdownNow();
                require(executor.awaitTermination(5, TimeUnit.SECONDS), "Host executor failed to terminate");
            }
        }
        require(provider.closes.get() == 1 && handler.closes.get() == 1, "Borrowed resources were closed more than once");
        awaitStopped(hostThreads);
        require(cfaThreads().isEmpty(), "A late Longo thread survived owner cleanup");
        evidence.put("hostOwnedThreads", terminated(hostThreads));
        evidence.put("hostExecutorTerminatedByHost", executor.isTerminated());
        evidence.put("borrowedProviderCloseCallsAfterHost", Integer.toString(provider.closes.get()));
        evidence.put("borrowedToolCloseCallsAfterHost", Integer.toString(handler.closes.get()));
        evidence.put("artifactSources", Map.of("consumer", artifact(SessionResourceMain.class), "api", artifact(Agent.class),
                "core", artifact(AgentRunnerOptions.class), "harness", artifact(HarnessAgent.class)));
        evidence.put("sessions", "2");
        evidence.put("completedTurns", "3");
        evidence.put("modelCalls", Integer.toString(provider.calls.get()));
        evidence.put("toolCalls", Integer.toString(handler.calls.get()));
        evidence.put("actualRunSubmissions", Integer.toString(submittedRuns.get()));
        evidence.put("runExecutorOwnership", "HOST_BORROWED");
        evidence.put("resourceClose", "ORIGINAL_AGENT_SESSION_AND_HARNESS_OWNER");
        evidence.put("externalPendingWork", "NONE_IN_THIS_SCENARIO");
        evidence.put("qualification", "BOUNDED_SESSION_RESOURCE_OWNERSHIP");
        evidence.put("driver", "SESSION_RESOURCE_OWNER");
        evidence.put("passed", true);
        System.out.println(new String(InternalMaterialCodec.encode(evidence, 262144).bytes(), StandardCharsets.UTF_8));
    }

    private static CommandReceipt complete(AgentSession session, String marker, String key) throws Exception {
        CommandReceipt receipt = session.submit(marker, key);
        var outcome = session.completion(receipt.targetTurn().orElseThrow().turnId()).toCompletableFuture().get(15, TimeUnit.SECONDS);
        require(outcome.status() == TurnStatus.SUCCEEDED && outcome.termination().orElseThrow() == RunTermination.COMPLETED,
                "Original Session did not complete: " + marker);
        require(outcome.text().equals("resource:" + marker), "Original provider did not consume its Tool result");
        return receipt;
    }

    private static void closed(Runnable action) {
        try {
            action.run();
            throw new AssertionError("Closed original Session admitted a command");
        } catch (SessionCommandRejectedException expected) {
            require(expected.code().equals("SESSION_SEALED"), "Wrong original Session closure code");
        }
    }

    private static List<Thread> cfaThreads() {
        return Thread.getAllStackTraces().keySet().stream()
                .filter(t -> t.isAlive() && t.getName().startsWith("longo-"))
                .sorted(Comparator.comparingLong(Thread::getId)).toList();
    }

    private static Thread dispatcher(List<Thread> threads, AgentSession session) {
        String name = "longo-session-dispatch-" + session.id().value();
        return threads.stream().filter(t -> t.getName().equals(name)).findFirst()
                .orElseThrow(() -> new IllegalStateException("Actual Session dispatcher thread was not observed"));
    }

    private static void requireThreadKinds(List<Thread> threads, AgentSession session) {
        require(dispatcher(threads, session).isAlive(), "Actual Session dispatcher is not alive before closure");
        require(threads.stream().anyMatch(t -> t.getName().startsWith("longo-session-boundary-")),
                "Actual Session boundary thread was not observed");
        require(threads.stream().anyMatch(t -> t.getName().startsWith("longo-boundary-")),
                "Actual Kernel boundary thread was not observed");
    }

    private static void awaitStopped(List<Thread> threads) throws InterruptedException {
        long end = System.nanoTime() + TimeUnit.SECONDS.toNanos(10);
        for (Thread thread : threads) {
            long remaining = end - System.nanoTime();
            if (remaining > 0) thread.join(Math.max(1, TimeUnit.NANOSECONDS.toMillis(remaining)));
        }
        require(threads.stream().noneMatch(Thread::isAlive), "Observed owned threads did not terminate within ten seconds");
    }

    private static List<Map<String, Object>> terminated(List<Thread> threads) {
        return threads.stream().map(t -> {
            require(!t.isAlive() && t.getState() == Thread.State.TERMINATED, "Thread termination is not confirmed");
            Map<String, Object> fact = new TreeMap<>();
            fact.put("id", Long.toString(t.getId()));
            fact.put("name", t.getName());
            fact.put("aliveBeforeClose", true);
            fact.put("alive", false);
            fact.put("state", t.getState().name());
            return fact;
        }).toList();
    }

    private static String artifact(Class<?> type) throws Exception {
        Path source = Path.of(type.getProtectionDomain().getCodeSource().getLocation().toURI()).toRealPath();
        require(Files.isRegularFile(source) && source.getFileName().toString().endsWith(".jar"), "Actual regular JAR source required");
        return source.toString();
    }

    private static void absent(String name) throws ClassNotFoundException {
        try {
            Class.forName(name, false, SessionResourceMain.class.getClassLoader());
            throw new IllegalStateException("Forbidden dependency present: " + name);
        } catch (ClassNotFoundException expected) { /* Expected from the exact independent Direct classpath. */ }
    }

    private static void require(boolean condition, String message) {
        if (!condition) throw new IllegalStateException(message);
    }

    private static String input(String marker) { return "{\"marker\":\"" + marker + "\"}"; }

    private static final class SharedProvider implements AgentModel, AutoCloseable {
        final AtomicInteger calls = new AtomicInteger(), closes = new AtomicInteger(), ids = new AtomicInteger();
        @Override public String id() { return "resource-shared-provider"; }
        @Override public ModelCapabilities capabilities() { return ModelCapabilities.toolCallingModel(); }
        @Override public CompletionStage<ModelResponse> generate(ModelRequest request, ModelCallContext context,
                Consumer<ModelStreamEvent> events) {
            require(closes.get() == 0, "Borrowed provider was closed");
            calls.incrementAndGet();
            String marker = request.messages().stream().filter(m -> m.role() == MessageRole.USER)
                    .reduce((old, current) -> current).orElseThrow().requireTextOnly();
            require(Set.of("RESOURCE_A", "RESOURCE_B_BEFORE", "RESOURCE_B_AFTER").contains(marker), "Unexpected input reached provider");
            var last = request.messages().get(request.messages().size() - 1);
            MessageId message = MessageId.of("resource-message-" + ids.incrementAndGet());
            if (last.role() == MessageRole.USER) {
                return CompletableFuture.completedFuture(ModelResponse.completed(AgentMessage.assistant(message, "",
                        List.of(new ToolCall(ToolCallId.of("resource-call-" + ids.incrementAndGet()), "resource_lookup", input(marker))))));
            }
            require(last.role() == MessageRole.TOOL && last.toolResultPayload().orElseThrow().requireTextOnly().equals("observed:" + marker)
                    && last.toolResultPayload().orElseThrow().structuredJson().orElseThrow().equals(input(marker)), "Original Tool result was not consumed");
            return CompletableFuture.completedFuture(ModelResponse.completed(AgentMessage.assistant(message, "resource:" + marker, List.of())));
        }
        @Override public void close() { closes.incrementAndGet(); }
    }

    private static final class SharedTool implements ToolHandler, AutoCloseable {
        final AtomicInteger calls = new AtomicInteger(), closes = new AtomicInteger();
        @Override public CompletionStage<ToolResult> execute(ToolInvocation invocation, ToolExecutionContext context) {
            require(closes.get() == 0, "Borrowed Tool was closed");
            calls.incrementAndGet();
            String marker = Set.of("RESOURCE_A", "RESOURCE_B_BEFORE", "RESOURCE_B_AFTER").stream()
                    .filter(value -> invocation.input().raw().equals(input(value))).findFirst().orElseThrow();
            return CompletableFuture.completedFuture(ToolResult.successStructured("observed:" + marker, input(marker)));
        }
        @Override public void close() { closes.incrementAndGet(); }
    }
}
