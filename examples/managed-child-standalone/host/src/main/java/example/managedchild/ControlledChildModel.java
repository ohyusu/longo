package example.managedchild;

import java.io.IOException;
import java.io.ByteArrayOutputStream;
import java.nio.ByteBuffer;
import io.github.ohyusu.longo.api.identity.MessageId;
import io.github.ohyusu.longo.api.message.AgentMessage;
import io.github.ohyusu.longo.api.model.*;
import io.github.ohyusu.longo.protocol.runtime.AgentObservationCodec;
import java.net.URI;
import java.net.http.*;
import java.nio.file.*;
import java.time.*;
import java.util.*;
import java.util.concurrent.*;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.Consumer;
import java.util.function.Function;
import tools.jackson.databind.json.JsonMapper;

/** Controlled application provider; exact request and response files are independent consumption evidence. */
public final class ControlledChildModel implements AgentModel, AutoCloseable {
    private static final JsonMapper JSON=JsonMapper.builder().build();
    private final URI endpoint;
    private final String credential;
    private final Path entries;
    private final ScheduledExecutorService executor;
    private final Set<Call> activeCalls = ConcurrentHashMap.newKeySet();
    private boolean closed;
    private final HttpClient http;
    private static final ConcurrentMap<Path,java.util.concurrent.atomic.AtomicInteger> COUNTERS=new ConcurrentHashMap<>();
    private final java.util.concurrent.atomic.AtomicInteger sequence;
    public ControlledChildModel(URI endpoint,String credential,Path entries)throws Exception {
        this.endpoint=Objects.requireNonNull(endpoint);this.credential=Objects.requireNonNull(credential);
        if(!"http".equals(endpoint.getScheme())||!Set.of("127.0.0.1","localhost").contains(endpoint.getHost())
            ||endpoint.getRawUserInfo()!=null||endpoint.getRawQuery()!=null||endpoint.getRawFragment()!=null||credential.isBlank())throw new IllegalArgumentException("Owned loopback peer required");
        this.entries=Objects.requireNonNull(entries);Files.createDirectories(entries);
        int existing;try(var files=Files.list(entries)){existing=(int)files.filter(p->p.getFileName().toString().matches("request-[0-9]{6}\\.json")).count();}
        int initial=existing;sequence=COUNTERS.computeIfAbsent(entries.toAbsolutePath().normalize(),p->new java.util.concurrent.atomic.AtomicInteger(initial));
        executor=Executors.newScheduledThreadPool(2);
        try {http=HttpClient.newBuilder().executor(executor).connectTimeout(Duration.ofSeconds(5)).build();}
        catch(RuntimeException failure){executor.shutdownNow();throw failure;}
    }
    @Override public String id(){return "controlled-child-http:1";}
    @Override public ModelCapabilities capabilities(){return ModelCapabilities.toolCallingModel();}
    @Override public synchronized CompletionStage<ModelResponse> generate(ModelRequest request,ModelCallContext context,Consumer<ModelStreamEvent> sink){
        if (closed) return CompletableFuture.failedFuture(new IllegalStateException("Controlled provider is closed"));
        context.cancellationToken().throwIfCancellationRequested();
        var remaining=Duration.between(Instant.now(),context.deadline());
        if(remaining.isZero()||remaining.isNegative())return CompletableFuture.failedFuture(new IllegalStateException("Original provider deadline elapsed"));
        Map<String,Object> value=new LinkedHashMap<>();value.put("schema","example.child-model-request/1");
        value.put("runId",context.runId().value());value.put("providerTurnId",context.turnId().value());
        value.put("singlePhysicalAttempt",context.singlePhysicalAttempt());value.put("deadline",context.deadline().toString());
        value.put("messages",AgentObservationCodec.encodeMessages(request.messages()));
        value.put("tools",request.tools().stream().map(ModelTool::name).toList());value.put("options",request.options());
        byte[] bytes=JSON.writeValueAsBytes(value);int entry;
        synchronized(sequence){entry=sequence.incrementAndGet();write("request-"+String.format(Locale.ROOT, "%06d", entry)+".json",bytes);}
        var wire=HttpRequest.newBuilder(endpoint).header("Authorization","Bearer "+credential).header("Content-Type","application/json")
            .timeout(remaining).POST(HttpRequest.BodyPublishers.ofByteArray(bytes)).build();
        return dispatch(wire,context,response->{
                byte[] raw=response.body();write("response-"+String.format(Locale.ROOT, "%06d", entry)+".json",raw);
                if(response.statusCode()!=200||raw.length>65536)throw new IllegalStateException("Controlled peer response rejected");
                var decoded=JSON.readValue(raw,Map.class);var exact=AgentObservationCodec.exactMap(decoded,Set.of("schema","text","toolCalls","usage"),"controlled child response");
                if(!"example.child-model-response/1".equals(exact.get("schema"))||!(exact.get("text") instanceof String text))throw new IllegalStateException("Controlled peer response shape");
                if(!(exact.get("toolCalls") instanceof List<?> rawCalls))throw new IllegalStateException("Exact tool proposal list required");
                var calls=rawCalls.stream().map(AgentObservationCodec::decodeToolCall).toList();
                return new ModelResponse(AgentMessage.assistant(MessageId.of("answer_"+context.turnId().value()),text,calls),
                    Optional.of("response_"+context.turnId().value()),ModelResponseStatus.COMPLETE,"stop",AgentObservationCodec.decodeUsage(exact.get("usage")),Map.of());
        });
    }
    private void write(String name,byte[] bytes){try{Files.write(entries.resolve(name),bytes,StandardOpenOption.CREATE_NEW);}catch(IOException error){throw new IllegalStateException("Provider probe write failed",error);}}

    /** Keeps body completion, original deadline and the actual HTTP subscription under one owner. */
    private synchronized CompletionStage<ModelResponse> dispatch(HttpRequest wire, ModelCallContext context,
            Function<HttpResponse<byte[]>, ModelResponse> decode) {
        if (closed) return CompletableFuture.failedFuture(new IllegalStateException("Controlled provider is closed"));
        checkBoundary(context);
        var call = new Call();
        activeCalls.add(call);
        try {
            call.exchange = http.sendAsync(wire, ignored -> call.body);
            call.setMonitor(executor.scheduleAtFixedRate(() -> {
                try { checkBoundary(context); }
                catch (RuntimeException failure) { call.finish(null, failure); }
            }, 0, 10, TimeUnit.MILLISECONDS));
            call.exchange.whenComplete((response, failure) -> {
                if (call.settled.get()) return;
                if (failure != null) { call.finish(null, failure); return; }
                try {
                    checkBoundary(context);
                    ModelResponse decoded = decode.apply(response);
                    checkBoundary(context);
                    call.finish(decoded, null);
                } catch (RuntimeException invalid) { call.finish(null, invalid); }
            });
        } catch (RuntimeException failure) { call.finish(null, failure); }
        return call.result;
    }

    /** Physical cancellation precedes public completion, including caller cancellation. */
    private final class Call {
        private final BoundedBody body = new BoundedBody();
        private final AtomicBoolean settled = new AtomicBoolean();
        private final CompletableFuture<ModelResponse> result = new CompletableFuture<>() {
            @Override public boolean cancel(boolean mayInterruptIfRunning) {
                return finish(null, new CancellationException("Controlled model call was cancelled")) || isCancelled();
            }
        };
        private CompletableFuture<HttpResponse<byte[]>> exchange;
        private volatile ScheduledFuture<?> monitor;

        private void setMonitor(ScheduledFuture<?> value) {
            monitor = value;
            if (settled.get()) value.cancel(false);
        }

        private boolean finish(ModelResponse response, Throwable failure) {
            if (!settled.compareAndSet(false, true)) return false;
            var currentMonitor = monitor;
            if (currentMonitor != null) currentMonitor.cancel(false);
            body.cancel();
            if (exchange != null) exchange.cancel(true);
            activeCalls.remove(this);
            // Cancelling the exchange can invoke its callback inline; the first outcome already owns this call.
            if (failure == null) result.complete(response);
            else result.completeExceptionally(failure);
            return true;
        }
    }

    private static void checkBoundary(ModelCallContext context) {
        context.cancellationToken().throwIfCancellationRequested();
        if (!Instant.now().isBefore(context.deadline()))
            throw new CompletionException(new HttpTimeoutException("Original provider deadline elapsed"));
    }

    private static final class BoundedBody implements HttpResponse.BodySubscriber<byte[]> {
        private final CompletableFuture<byte[]> result = new CompletableFuture<>();
        private final ByteArrayOutputStream bytes = new ByteArrayOutputStream();
        private Flow.Subscription subscription;
        private boolean cancelled;
        @Override public CompletionStage<byte[]> getBody() { return result; }
        @Override public synchronized void onSubscribe(Flow.Subscription value) {
            if (cancelled || subscription != null) { value.cancel(); return; }
            subscription = value;
            value.request(1);
        }
        @Override public synchronized void onNext(List<ByteBuffer> buffers) {
            if (cancelled) return;
            for (ByteBuffer buffer : buffers) {
                int count = Math.min(buffer.remaining(), 65537 - bytes.size());
                byte[] chunk = new byte[count];
                buffer.get(chunk);
                bytes.writeBytes(chunk);
                if (bytes.size() == 65537) {
                    result.complete(bytes.toByteArray());
                    cancel();
                    return;
                }
            }
            subscription.request(1);
        }
        @Override public synchronized void onError(Throwable failure) { result.completeExceptionally(failure); }
        @Override public synchronized void onComplete() { result.complete(bytes.toByteArray()); }
        private synchronized void cancel() {
            cancelled = true;
            if (subscription != null) subscription.cancel();
            result.cancel(false);
        }
    }

    @Override public synchronized void close() throws Exception {
        closed = true;
        for (var call : List.copyOf(activeCalls))
            call.finish(null, new IllegalStateException("Controlled provider is closed"));
        executor.shutdown();
        try {
            if (!executor.awaitTermination(10, TimeUnit.SECONDS)) {
                executor.shutdownNow();
                if (!executor.awaitTermination(10, TimeUnit.SECONDS))
                    throw new IllegalStateException("Provider executor did not exit");
            }
        } catch (InterruptedException interrupted) {
            executor.shutdownNow();
            Thread.currentThread().interrupt();
            throw interrupted;
        }
    }
}
