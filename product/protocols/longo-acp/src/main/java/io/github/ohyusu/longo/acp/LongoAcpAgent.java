package io.github.ohyusu.longo.acp;

import java.util.Set;
import io.github.ohyusu.longo.api.content.MessageContent;
import io.github.ohyusu.longo.api.session.TurnResponse;
import com.agentclientprotocol.sdk.error.AcpErrorCodes;
import com.agentclientprotocol.sdk.error.AcpProtocolException;
import com.agentclientprotocol.sdk.json.TypeRef;
import com.agentclientprotocol.sdk.spec.AcpAgentTransport;
import com.agentclientprotocol.sdk.spec.AcpSchema;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.UUID;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.Callable;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.Semaphore;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.BiConsumer;
import reactor.core.publisher.Mono;
import reactor.core.scheduler.Scheduler;
import reactor.core.scheduler.Schedulers;

/**
 * Finite ACP v1 text/close edge over the common Session authority. The Host supplies
 * policy, Session creation and verifiable local-operation ownership. The official
 * transport owns framing, serialization and its writer; this edge owns only the
 * projection of these four requests and Session cancellation.
 */
public final class LongoAcpAgent implements AutoCloseable {
    private static final int PROTOCOL_VERSION = 1;
    private final AcpSessionFactory factory;
    private final Map<String, AcpSessionBinding> sessions = new ConcurrentHashMap<>();
    private final Set<AcpSessionBinding> unpublished = ConcurrentHashMap.newKeySet();
    private final Semaphore slots;
    private final Semaphore control = new Semaphore(1);
    private int creating;
    private final AcpAgentTransport transport;
    private final ThreadPoolExecutor workers;
    private final Scheduler scheduler;
    private final Duration operationTimeout;
    private final Object lifecycleLock = new Object();
    private boolean started;
    private boolean initialized;
    private boolean closing;
    private boolean transportClosed;
    private volatile Throwable transportFailure;

    /** Uses a bounded Local profile; the supplied transport is closed with this edge. */
    public LongoAcpAgent(AcpAgentTransport transport, AcpSessionFactory factory) {
        this(transport, factory, 16, Duration.ofMinutes(5));
    }

    /** Creates an edge without owning the Host's shared app, models or credentials. */
    public LongoAcpAgent(AcpAgentTransport transport, AcpSessionFactory factory, int maxSessions,
            Duration operationTimeout) {
        this.factory = Objects.requireNonNull(factory, "factory");
        this.transport = Objects.requireNonNull(transport, "transport");
        AcpSessionBinding.deadline(operationTimeout);
        this.operationTimeout = operationTimeout;
        if (maxSessions < 1 || maxSessions > 256) throw new IllegalArgumentException("Invalid Session bound");
        slots = new Semaphore(maxSessions);
        // Each prompt/factory already holds a Session slot; only one close may wait alongside them.
        workers = new ThreadPoolExecutor(maxSessions + 1, maxSessions + 1, 0, TimeUnit.MILLISECONDS,
                new ArrayBlockingQueue<>(maxSessions + 1), task -> {
                    var thread = new Thread(task, "longo-acp-handler");
                    thread.setDaemon(true);
                    return thread;
                });
        scheduler = Schedulers.fromExecutorService(workers);
        this.transport.setExceptionHandler(failed -> transportFailure = failed);
    }

    public void start() {
        synchronized (lifecycleLock) {
            requireOpen();
            if (started) throw new IllegalStateException("ACP already started");
            transport.start(this::receive).subscribe(ignored -> { }, failed -> transportFailure = failed);
            if (transportFailure != null) throw new IllegalStateException("ACP transport start failed", transportFailure);
            started = true;
        }
    }

    /** Starts and waits for transport termination. Stdio EOF drains pending requests and queued output before returning. */
    public void run() { start(); await(); }

    public void await() {
        synchronized (lifecycleLock) { if (!started) throw new IllegalStateException("ACP not started"); }
        if (transportFailure != null) throw new IllegalStateException("ACP transport failed", transportFailure);
        transport.awaitTermination().block();
        if (transportFailure != null) throw new IllegalStateException("ACP transport failed", transportFailure);
    }

    private Mono<AcpSchema.JSONRPCMessage> receive(Mono<AcpSchema.JSONRPCMessage> incoming) {
        return incoming.flatMap(message -> {
            if (message instanceof AcpSchema.JSONRPCRequest request) {
                try { return request(request); }
                catch (RuntimeException failed) { return send(failure(request.id(), failed)); }
            }
            if (message instanceof AcpSchema.JSONRPCNotification notification
                    && "session/cancel".equals(notification.method())) {
                // This runs at ingress and captures the original Operation before any worker scheduling.
                try {
                    requireInitialized();
                    var cancel = params(notification.params(), new TypeRef<AcpSchema.CancelNotification>() { });
                    AcpSessionBinding binding = cancel.sessionId() == null ? null : sessions.get(cancel.sessionId());
                    if (binding != null) binding.cancel();
                } catch (AcpProtocolException invalid) {
                    // Invalid notifications have no request ID and receive no JSON-RPC response.
                }
            }
            // Generic $/cancel_request is optional; this profile continues the original request.
            return Mono.empty();
        });
    }

    private Mono<AcpSchema.JSONRPCMessage> request(AcpSchema.JSONRPCRequest request) {
        if ("initialize".equals(request.method()))
            return send(success(request.id(), initialize(params(request.params(),
                    new TypeRef<AcpSchema.InitializeRequest>() { }))));
        requireInitialized();
        if ("session/new".equals(request.method())) {
            AcpSessionRequest intent = reserveCreation(params(request.params(),
                    new TypeRef<AcpSchema.NewSessionRequest>() { }));
            return dispatch(request, () -> newSession(intent), this::creationNotStarted, (ignored, failed) -> { });
        }
        if ("session/prompt".equals(request.method())) {
            var prompt = params(request.params(), new TypeRef<AcpSchema.PromptRequest>() { });
            AcpSessionBinding binding = requireSession(prompt.sessionId());
            var operation = binding.reserve(text(prompt.prompt()), operationTimeout);
            return dispatch(request, () -> prompt(binding, operation, prompt.sessionId()),
                    () -> binding.notStarted(operation), (ignored, failed) -> binding.projected(failed));
        }
        if ("session/close".equals(request.method())) {
            var close = params(request.params(), new TypeRef<AcpSchema.CloseSessionRequest>() { });
            AcpSessionBinding binding = requireSession(close.sessionId());
            if (!control.tryAcquire()) throw error(AcpErrorCodes.INTERNAL_ERROR, "CONTROL_CAPACITY");
            binding.fenceClose();
            return dispatch(request, () -> closeSession(close.sessionId(), binding), control::release,
                    (ignored, failed) -> { });
        }
        throw error(AcpErrorCodes.METHOD_NOT_FOUND, "METHOD_NOT_SUPPORTED");
    }

    private <T> T params(Object value, TypeRef<T> type) {
        T result = transport.unmarshalParams(value, type);
        if (result == null) throw error(AcpErrorCodes.INVALID_PARAMS, "MISSING_PARAMS");
        return result;
    }

    private Mono<AcpSchema.JSONRPCMessage> dispatch(AcpSchema.JSONRPCRequest request, Callable<?> work,
            Runnable notStarted, BiConsumer<Void, Throwable> projected) {
        var executing = new AtomicBoolean();
        // Own the subscribed work independently of an inbound subscription being disposed at EOF.
        var completion = Mono.fromCallable(() -> {
                    executing.set(true);
                    return work.call();
                }).subscribeOn(scheduler)
                .map(result -> success(request.id(), result))
                .onErrorResume(failed -> {
                    if (!executing.get()) {
                        notStarted.run();
                        return Mono.just(failure(request.id(), AcpSessionBinding.failure("EXECUTION_NOT_STARTED")));
                    }
                    return Mono.just(failure(request.id(), failed));
                })
                // Explicit SDK writer admission exposes failure instead of replyThrough's dropped-response path.
                .flatMap(transport::sendMessage)
                .doOnSuccess(ignored -> projected.accept(null, null))
                .doOnError(failed -> projected.accept(null, failed))
                .toFuture();
        return Mono.fromFuture(completion, true).then(Mono.empty());
    }

    private Mono<AcpSchema.JSONRPCMessage> send(AcpSchema.JSONRPCResponse response) {
        return transport.sendMessage(response).then(Mono.empty());
    }

    private static AcpSchema.JSONRPCResponse success(Object id, Object result) {
        return new AcpSchema.JSONRPCResponse("2.0", id, result, null);
    }

    private static AcpSchema.JSONRPCResponse failure(Object id, Throwable failed) {
        AcpProtocolException protocol;
        if (failed instanceof AcpProtocolException value) protocol = value;
        else if (failed instanceof AcpSessionBinding.Failure value)
            protocol = error(value.code.equals("CONCURRENT_PROMPT") ? AcpErrorCodes.INVALID_REQUEST
                    : AcpErrorCodes.INTERNAL_ERROR, "LONGO_" + value.code);
        else protocol = error(AcpErrorCodes.INTERNAL_ERROR, "LONGO_REQUEST_FAILED");
        return new AcpSchema.JSONRPCResponse("2.0", id, null, AcpSchema.JSONRPCError.from(protocol));
    }

    private AcpSchema.InitializeResponse initialize(AcpSchema.InitializeRequest request) {
        Objects.requireNonNull(request, "request");
        synchronized (lifecycleLock) {
            requireOpen();
            if (initialized) throw error(AcpErrorCodes.INVALID_REQUEST, "ALREADY_INITIALIZED");
            initialized = true;
        }
        var sessionCapabilities = new AcpSchema.SessionCapabilities(null, Map.of(), null, null, null, null, null);
        var capabilities = new AcpSchema.AgentCapabilities(false, sessionCapabilities,
                new AcpSchema.McpCapabilities(false, false), new AcpSchema.PromptCapabilities(false, false, false),
                null, null, Map.of());
        String version = LongoAcpAgent.class.getPackage().getImplementationVersion();
        return new AcpSchema.InitializeResponse(PROTOCOL_VERSION, capabilities, List.of(),
                new AcpSchema.Implementation("longo", version == null ? "development" : version,
                        "Longo Session Agent"), Map.of());
    }

    private AcpSessionRequest reserveCreation(AcpSchema.NewSessionRequest request) {
        if (request.mcpServers() != null && !request.mcpServers().isEmpty()
                || request.additionalDirectories() != null && !request.additionalDirectories().isEmpty())
            throw error(AcpErrorCodes.INVALID_PARAMS, "MCP_AND_ADDITIONAL_ROOTS_UNSUPPORTED");
        String cwd = request.cwd();
        if (cwd == null || cwd.isBlank() || cwd.length() > 32_768)
            throw error(AcpErrorCodes.INVALID_PARAMS, "INVALID_WORKSPACE");
        AcpSessionRequest intent;
        try { intent = new AcpSessionRequest(Path.of(cwd)); }
        catch (IllegalArgumentException invalid) { throw error(AcpErrorCodes.INVALID_PARAMS, "INVALID_WORKSPACE"); }
        synchronized (lifecycleLock) {
            requireOpen();
            if (!slots.tryAcquire()) throw error(AcpErrorCodes.INTERNAL_ERROR, "SESSION_CAPACITY");
            creating++;
        }
        return intent;
    }

    private void creationNotStarted() {
        synchronized (lifecycleLock) {
            slots.release();
            creating--;
            lifecycleLock.notifyAll();
        }
    }

    private AcpSchema.NewSessionResponse newSession(AcpSessionRequest intent) {
        AcpSessionBinding binding = null;
        boolean published = false;
        try {
            synchronized (lifecycleLock) { requireOpen(); }
            binding = Objects.requireNonNull(factory.open(intent, AcpSessionBinding.key("create")), "binding");
            synchronized (lifecycleLock) {
                requireOpen();
                for (int i = 0; i < 16; i++) {
                    String id = "acp_" + UUID.randomUUID();
                    if (sessions.putIfAbsent(id, binding) == null) {
                        published = true;
                        return new AcpSchema.NewSessionResponse(id, null, null, Map.of());
                    }
                }
            }
            throw error(AcpErrorCodes.INTERNAL_ERROR, "SESSION_ID_UNAVAILABLE");
        } finally {
            try {
                if (!published) {
                    // Creation stays owned until publication or actual cleanup, including a failing cleanup.
                    if (binding == null) slots.release();
                    else {
                        unpublished.add(binding);
                        binding.close(operationTimeout);
                        if (unpublished.remove(binding)) slots.release();
                    }
                }
            } finally {
                synchronized (lifecycleLock) { creating--; lifecycleLock.notifyAll(); }
            }
        }
    }

    private AcpSchema.PromptResponse prompt(AcpSessionBinding binding, AcpSessionBinding.Operation operation,
            String sessionId) {
        try {
            var projected = binding.prompt(operation, (outputId, content) ->
                    transport.sendMessage(new AcpSchema.JSONRPCNotification("session/update",
                            new AcpSchema.SessionNotification(sessionId, new AcpSchema.AgentMessageChunk(
                                    new AcpSchema.TextContent(content), outputId))))
                            .block(Duration.ofNanos(AcpSessionBinding.remaining(operation.end))));
            TurnResponse result = projected.response();
            var termination = result.turn().progress().termination().orElseThrow();
            AcpSchema.StopReason stop = switch (termination.reason()) {
                case COMPLETED -> AcpSchema.StopReason.END_TURN;
                case CANCELLED -> {
                    if (!projected.cancellationApplied()) throw error(AcpErrorCodes.INTERNAL_ERROR, "CANCEL_APPLICATION_UNCONFIRMED");
                    yield AcpSchema.StopReason.CANCELLED;
                }
                case FAILED -> {
                    if (projected.cancellationApplied() && termination.code().orElse("").equals("model.cancelled-outcome-unknown"))
                        yield AcpSchema.StopReason.CANCELLED;
                    throw error(AcpErrorCodes.INTERNAL_ERROR, "LONGO_TURN_FAILED");
                }
                case DEADLINE_EXCEEDED -> throw error(AcpErrorCodes.INTERNAL_ERROR, "LONGO_TURN_DEADLINE_EXCEEDED");
            };
            Map<String, Object> diagnostic = new LinkedHashMap<>();
            result.turn().binding().executionRef().ifPresent(ref -> diagnostic.put("longo.runId", ref.id()));
            diagnostic.put("longo.termination", termination.reason().name());
            termination.code().ifPresent(code -> diagnostic.put("longo.reasonCode", code));
            if (termination.code().orElse("").equals("model.cancelled-outcome-unknown"))
                diagnostic.put("longo.providerOutcome", "UNKNOWN");
            return new AcpSchema.PromptResponse(stop, Map.copyOf(diagnostic));
        } catch (AcpSessionBinding.Failure failed) {
            if (failed.code.equals("CANCELLED_BEFORE_SUBMIT"))
                return new AcpSchema.PromptResponse(AcpSchema.StopReason.CANCELLED, Map.of());
            throw failed;
        }
    }

    private AcpSchema.CloseSessionResponse closeSession(String sessionId, AcpSessionBinding binding) {
        try {
            binding.closeAfterResponse(operationTimeout);
            if (sessions.remove(sessionId, binding)) slots.release();
            return new AcpSchema.CloseSessionResponse(Map.of());
        } finally {
            control.release();
        }
    }

    private AcpSessionBinding requireSession(String id) {
        if (id == null || id.isBlank()) throw error(AcpErrorCodes.INVALID_PARAMS, "INVALID_SESSION_ID");
        AcpSessionBinding binding = sessions.get(id);
        if (binding == null) throw error(AcpErrorCodes.RESOURCE_NOT_FOUND, "SESSION_NOT_FOUND");
        return binding;
    }

    private static List<MessageContent> text(List<AcpSchema.ContentBlock> blocks) {
        if (blocks == null || blocks.isEmpty() || blocks.size() > 256)
            throw error(AcpErrorCodes.INVALID_PARAMS, "INVALID_PROMPT_BLOCKS");
        List<MessageContent> input = new ArrayList<>();
        long bytes = 0;
        boolean visible = false;
        for (var block : blocks) {
            if (!(block instanceof AcpSchema.TextContent part))
                throw error(AcpErrorCodes.INVALID_PARAMS, "ONLY_TEXT_SUPPORTED");
            if (part.text() == null) throw error(AcpErrorCodes.INVALID_PARAMS, "INVALID_TEXT");
            bytes += part.text().getBytes(StandardCharsets.UTF_8).length;
            if (bytes > 4_194_304) throw error(AcpErrorCodes.INVALID_PARAMS, "PROMPT_BOUND");
            visible |= !part.text().isBlank();
            input.add(MessageContent.text(part.text()));
        }
        if (!visible) throw error(AcpErrorCodes.INVALID_PARAMS, "EMPTY_PROMPT");
        return List.copyOf(input);
    }

    private void requireInitialized() {
        synchronized (lifecycleLock) {
            requireOpen();
            if (!initialized) throw error(AcpErrorCodes.INVALID_REQUEST, "NOT_INITIALIZED");
        }
    }

    private void requireOpen() {
        if (closing) throw error(AcpErrorCodes.INTERNAL_ERROR, "EDGE_CLOSING");
        if (transportFailure != null) throw error(AcpErrorCodes.INTERNAL_ERROR, "TRANSPORT_FAILED");
    }

    private static AcpProtocolException error(int code, String diagnostic) {
        return new AcpProtocolException(code, diagnostic);
    }

    /**
     * Stops owned bindings and workers and disposes this edge. Direct disposal is not an output delivery guarantee:
     * the transport can discard queued writes here. A stdio Host uses {@link #run()} through EOF first;
     * a successful session/close response is queued after the original prompt response and prior updates.
     */
    @Override
    public void close() {
        long end = AcpSessionBinding.deadline(operationTimeout);
        synchronized (lifecycleLock) {
            closing = true;
            workers.shutdown();
            while (creating != 0) {
                long left = end - System.nanoTime();
                if (left <= 0) throw AcpSessionBinding.failure("SESSION_CREATION_NOT_STOPPED");
                try { TimeUnit.NANOSECONDS.timedWait(lifecycleLock, left); }
                catch (InterruptedException interrupted) {
                    Thread.currentThread().interrupt();
                    throw AcpSessionBinding.failure("WAIT_INTERRUPTED");
                }
            }
        }
        Throwable failure = null;
        for (var binding : List.copyOf(unpublished)) {
            try {
                binding.close(operationTimeout);
                if (unpublished.remove(binding)) slots.release();
            } catch (RuntimeException | Error unfinished) {
                if (failure == null) failure = unfinished; else if (failure != unfinished) failure.addSuppressed(unfinished);
            }
        }
        for (var entry : List.copyOf(sessions.entrySet())) {
            try {
                entry.getValue().close(operationTimeout);
                if (sessions.remove(entry.getKey(), entry.getValue())) slots.release();
            } catch (RuntimeException | Error unfinished) {
                if (failure == null) failure = unfinished; else if (failure != unfinished) failure.addSuppressed(unfinished);
            }
        }
        try {
            if (!workers.awaitTermination(Math.max(0, end - System.nanoTime()), TimeUnit.NANOSECONDS))
                throw AcpSessionBinding.failure("WORKERS_NOT_STOPPED");
            scheduler.dispose();
        } catch (InterruptedException interrupted) {
            Thread.currentThread().interrupt();
            if (failure == null) failure = AcpSessionBinding.failure("WAIT_INTERRUPTED");
        } catch (RuntimeException | Error unfinished) {
            if (failure == null) failure = unfinished; else if (failure != unfinished) failure.addSuppressed(unfinished);
        }
        synchronized (lifecycleLock) {
            if (!transportClosed) {
                try { transport.closeGracefully().block(operationTimeout); transportClosed = true; }
                catch (RuntimeException | Error unfinished) {
                    if (failure == null) failure = unfinished; else if (failure != unfinished) failure.addSuppressed(unfinished);
                }
            }
        }
        if (failure instanceof RuntimeException runtime) throw runtime;
        if (failure instanceof Error fatal) throw fatal;
    }
}
