package io.github.ohyusu.longo.acp;

import io.github.ohyusu.longo.api.Agent;
import io.github.ohyusu.longo.api.content.MessageContent;
import io.github.ohyusu.longo.api.identity.MessageId;
import io.github.ohyusu.longo.api.message.AgentMessage;
import io.github.ohyusu.longo.api.model.*;
import io.github.ohyusu.longo.api.session.*;
import io.github.ohyusu.longo.harness.HarnessAgent;
import io.github.ohyusu.longo.harness.AgentHarness;
import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Proxy;
import java.time.Duration;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.*;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.BiConsumer;
import java.util.function.BiFunction;
import java.util.function.Consumer;

final class SessionFixture implements AutoCloseable {
    static final Duration BOUND = Duration.ofSeconds(5);
    final HarnessAgent owner;
    final SessionAccess access;
    final ParentScopeRef parent;
    SessionFixture(AgentModel model) throws Exception {
        owner = HarnessAgent.of(Agent.builder().id("acp-common-test").instructions("host policy").model(model).build(), AgentHarness.builder().build());
        access = owner.sessionAccess();
        parent = ParentScopeRef.of(await(access.creationScope()).scope());
    }
    Created create(CommandKey key) throws Exception {
        var reply = await(access.createSession(parent, CreateSessionRequest.defaults(), key));
        if (!(reply instanceof CommandReply.Accepted<CommandReceipt.SessionCreated> accepted)) throw new AssertionError("create");
        return new Created(accepted.receipt(), access.session(accepted.result().sessionRef()));
    }
    Created create() throws Exception { return create(CommandKey.of("create-" + UUID.randomUUID())); }
    static <T> T await(CompletionStage<T> value) throws Exception { return value.toCompletableFuture().get(5, TimeUnit.SECONDS); }
    static AcpSessionBinding.PromptResult projectPrompt(AcpSessionBinding binding, List<MessageContent> input,
            Duration bound, BiConsumer<String, String> output) {
        var operation = binding.reserve(input, bound);
        try { return binding.prompt(operation, output); }
        finally { binding.projected(null); }
    }
    static SessionHandle intercept(SessionHandle real, BiFunction<String, Object[], Object> action) {
        return (SessionHandle) Proxy.newProxyInstance(SessionHandle.class.getClassLoader(), new Class<?>[]{SessionHandle.class},
                (ignored, method, args) -> {
                    Object special = action.apply(method.getName(), args == null ? new Object[0] : args);
                    if (special != null) return special;
                    try { return method.invoke(real, args); }
                    catch (InvocationTargetException failed) { throw failed.getCause(); }
                });
    }
    record Created(CommandReceipt receipt, SessionHandle handle) {
        AcpSessionBinding bind(AcpSessionBinding.Resources resources) { return new AcpSessionBinding(receipt, handle, resources); }
    }
    static AcpSessionBinding.Resources stopped(AtomicInteger released) {
        return new AcpSessionBinding.Resources() {
            public boolean awaitStopped(TurnResponse terminal, Duration remaining) { return true; }
            public void release() { released.incrementAndGet(); }
        };
    }
    static final class ImmediateModel implements AgentModel {
        final List<ModelRequest> requests = new CopyOnWriteArrayList<>();
        public String id() { return "acp-common-immediate"; }
        public ModelCapabilities capabilities() { return ModelCapabilities.minimal(); }
        public CompletionStage<ModelResponse> generate(ModelRequest request, ModelCallContext context, Consumer<ModelStreamEvent> sink) {
            requests.add(request);
            return CompletableFuture.completedFuture(answer("answer-" + requests.size()));
        }
    }
    static ModelResponse answer(String text) {
        return ModelResponse.completed(AgentMessage.assistant(MessageId.of("answer-" + UUID.randomUUID()), text, List.of()));
    }
    static final class HeldModel implements AgentModel, AutoCloseable {
        final CountDownLatch entered = new CountDownLatch(1);
        final CountDownLatch release = new CountDownLatch(1);
        final CountDownLatch physicallyExited = new CountDownLatch(1);
        final CompletableFuture<ModelResponse> response = new CompletableFuture<>();
        volatile Thread thread;
        public String id() { return "acp-common-held"; }
        public ModelCapabilities capabilities() { return ModelCapabilities.minimal(); }
        public CompletionStage<ModelResponse> generate(ModelRequest request, ModelCallContext context, Consumer<ModelStreamEvent> sink) {
            thread = new Thread(() -> {
                entered.countDown();
                try { release.await(); response.complete(answer("released")); }
                catch (InterruptedException failure) { Thread.currentThread().interrupt(); response.completeExceptionally(failure); }
                finally { physicallyExited.countDown(); }
            }, "acp-test-owned-operation");
            thread.start();
            return response;
        }
        public void close() throws Exception { release.countDown(); if (thread != null) thread.join(5000); }
    }
    public void close() { owner.close(); }
}
