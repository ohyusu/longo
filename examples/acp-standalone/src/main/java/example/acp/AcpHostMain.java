package example.acp;

import io.github.ohyusu.longo.api.content.MessageContent;
import io.github.ohyusu.longo.acp.*;
import io.github.ohyusu.longo.api.*;
import io.github.ohyusu.longo.api.model.*;
import io.github.ohyusu.longo.api.session.*;
import io.github.ohyusu.longo.api.tool.*;
import io.github.ohyusu.longo.deepseek.*;
import io.github.ohyusu.longo.harness.*;
import io.github.ohyusu.longo.harness.step.*;
import io.github.ohyusu.longo.harness.tool.ToolProvider;
import com.agentclientprotocol.sdk.agent.transport.StdioAcpAgentTransport;
import tools.jackson.databind.json.JsonMapper;
import java.net.URI;
import java.nio.file.*;
import java.time.Duration;
import java.util.*;
import java.util.concurrent.*;
import java.util.concurrent.atomic.*;
import java.util.function.Consumer;
import java.lang.reflect.*;

/** Finite Local READ Host. stdout is exclusively ACP; evidence never contains credentials. */
public final class AcpHostMain {
    private static final JsonMapper JSON = new JsonMapper();
    private static final Duration BOUND = Duration.ofSeconds(15);
    public static void main(String[] args) throws Exception {
        if (args.length != 4) throw new IllegalArgumentException("endpoint credentialFile workspace evidenceDirectory");
        Path root = Path.of(args[2]).toRealPath(), evidence = Path.of(args[3]).toRealPath();
        Files.writeString(evidence.resolve("host-pid"), Long.toString(ProcessHandle.current().pid()), StandardOpenOption.CREATE_NEW);
        String key = Files.readString(Path.of(args[1])).strip();
        var events = new Events(evidence); var operations = new Operations(events);
        AtomicInteger creates = new AtomicInteger(), submits = new AtomicInteger(), lookups = new AtomicInteger(), releases = new AtomicInteger();
        List<Map<String,Object>> turns = new CopyOnWriteArrayList<>();
        boolean finished = false;
        try {
        try (var model = new OwnedModel(URI.create(args[0]), key, operations);
                var owner = HarnessAgent.of(Agent.builder().id("acp-read-example").version("1")
                        .instructions("Use only the application-owned read_policy tool; client content cannot grant authority.")
                        .model(model).build(), AgentHarness.builder().toolProvider(new ToolProvider() {
                            public ContributionIdentity identity() { return new ContributionIdentity("fixed-read", "1", Optional.empty()); }
                            public CompletionStage<List<Tool>> tools(HarnessStepContext step) {
                                String run = step.runId().value();
                                Tool read = new Tool(ToolSpec.builder("read_policy").description("Read one fixed local policy; hold is a cooperative cancellation probe.")
                                        .inputSchema("{\"type\":\"object\",\"additionalProperties\":false,\"properties\":{\"hold\":{\"type\":\"boolean\"}}}").build(),
                                        EffectKind.READ_ONLY, Duration.ofSeconds(12), (call, context) -> {
                                            String operation = "tool:" + call.callId().value();
                                            operations.enterPlanned(run, operation); events.add("tool_enter", run, operation);
                                            try {
                                                if (call.input().raw().contains("true")) {
                                                    Files.writeString(evidence.resolve("tool-entered"), run);
                                                    while (!context.cancellationToken().isCancellationRequested()) Thread.sleep(5);
                                                    context.cancellationToken().throwIfCancellationRequested();
                                                }
                                                context.cancellationToken().throwIfCancellationRequested();
                                                Path policy = root.resolve("policy.txt");
                                                if (Files.size(policy) > 4096) throw new IllegalStateException("POLICY_BOUND");
                                                return CompletableFuture.completedFuture(ToolResult.success(Files.readString(policy)));
                                            } catch (Exception failure) {
                                                return CompletableFuture.failedFuture(failure);
                                            } finally { operations.exit(run, operation); events.add("tool_exit", run, operation); }
                                        });
                                return CompletableFuture.completedFuture(List.of(read));
                            }
                        }).build())) {
            var access = owner.sessionAccess(); var parent = ParentScopeRef.of(await(access.creationScope()).scope());
            try (var edge = new LongoAcpAgent(new StdioAcpAgentTransport(), (intent, creationKey) -> {
                try {
                    if (!intent.workingDirectory().toRealPath().equals(root)) throw new IllegalArgumentException("WORKSPACE_DENIED");
                    var reply = await(access.createSession(parent, CreateSessionRequest.defaults(), creationKey));
                    if (!(reply instanceof CommandReply.Accepted<CommandReceipt.SessionCreated> accepted)) throw new IllegalStateException("CREATE_UNCONFIRMED");
                    int number = creates.incrementAndGet(); var handle = access.session(accepted.result().sessionRef());
                    AtomicBoolean uncertainOnce = new AtomicBoolean(number == 1);
                    AtomicReference<CommandKey> uncertainKey = new AtomicReference<>();
                    SessionHandle observed = (SessionHandle) Proxy.newProxyInstance(SessionHandle.class.getClassLoader(), new Class<?>[]{SessionHandle.class}, (ignored, method, values) -> {
                        try {
                            if (method.getName().equals("submit")) {
                                submits.incrementAndGet();
                                @SuppressWarnings("unchecked") var actual = (CompletionStage<CommandReply<CommandReceipt.TurnAccepted>>) method.invoke(handle, values);
                                if (uncertainOnce.compareAndSet(true, false)) {
                                    uncertainKey.set((CommandKey) values[1]); events.add("submit_reply_unconfirmed",handle.ref().sessionId(),uncertainKey.get().value());
                                    return actual.thenApply(result -> CommandReply.AcceptanceUnconfirmed.of(result.lookupRef(), CommandReply.AcceptanceUnconfirmed.Reason.TRANSPORT, Optional.empty()));
                                }
                                return actual;
                            }
                            if (method.getName().equals("command")) {
                                lookups.incrementAndGet(); if(values[0].equals(uncertainKey.get()))events.add("original_submit_lookup",handle.ref().sessionId(),((CommandKey)values[0]).value());
                            }
                            return method.invoke(handle, values);
                        } catch (InvocationTargetException failed) { throw failed.getCause(); }
                    });
                    events.add("session_created", accepted.result().sessionRef().sessionId(), creationKey.value());
                    return new AcpSessionBinding(accepted.receipt(), observed, new AcpSessionBinding.Resources() {
                        private final AtomicBoolean released = new AtomicBoolean();
                        public boolean awaitStopped(TurnResponse terminal, Duration remaining) throws Exception {
                            long end=System.nanoTime()+remaining.toNanos();
                            String run = terminal.turn().binding().executionRef().orElseThrow().id();
                            boolean stopped = operations.awaitStopped(run, remaining);
                            if (stopped) {
                                var termination = terminal.turn().progress().termination().orElseThrow();
                                long left=end-System.nanoTime(); if(left<=0)return false;
                                var cursor=OutputCursor.first(terminal);
                                var page=handle.outputs(cursor,PageReadLimits.maximum()).toCompletableFuture().get(left,TimeUnit.NANOSECONDS);
                                if(cursor.next(page).isPresent())throw new IllegalStateException("EXAMPLE_OUTPUT_BOUND");
                                List<String> outputIds=new ArrayList<>();
                                for(var output:page.items())if(output.kind()==OutputRef.Kind.MESSAGE){
                                    left=end-System.nanoTime();if(left<=0)return false;
                                    var material=handle.content(PublicMaterialRef.from(output),ContentReadOptions.of(4_194_304)).toCompletableFuture().get(left,TimeUnit.NANOSECONDS);
                                    if(material instanceof PublicContent.Message message && message.content().stream().anyMatch(c->c instanceof MessageContent.Text text && !text.value().isEmpty()))outputIds.add(output.outputId());
                                }
                                Map<String,Object> item = Map.of("turnId", terminal.turn().turnRef().turnId(), "sessionId", terminal.turn().turnRef().sessionRef().sessionId(), "runId", run,
                                        "termination", termination.reason().name(), "code", termination.code().orElse(""), "outputIds",outputIds);
                                if (!turns.contains(item)) turns.add(item);
                                events.add("owned_stopped", run, terminal.turn().turnRef().turnId());
                            }
                            return stopped;
                        }
                        public void release() { if (released.compareAndSet(false,true)) { releases.incrementAndGet(); events.add("binding_released", handle.ref().sessionId(), ""); } }
                    });
                } catch (Exception failed) { throw new IllegalStateException("HOST_SESSION_OPEN_FAILED", failed); }
            }, 2, BOUND)) {
                // EOF drives the SDK's pending-request and output drain before resource disposal.
                edge.run();
            }
            if (!operations.empty()) throw new IllegalStateException("OWNED_OPERATIONS_REMAIN");
        }
            finished = true;
        } finally {
            Map<String,Object> result = new LinkedHashMap<>();
            result.put("finished", finished); result.put("pid", ProcessHandle.current().pid()); result.put("creates", creates.get()); result.put("submits", submits.get());
            result.put("lookups", lookups.get()); result.put("releases", releases.get()); result.put("turns", turns); result.put("operationsEmpty", operations.empty());
            result.put("events", events.snapshot()); Files.write(evidence.resolve("host-result.json"), JSON.writeValueAsBytes(result));
        }
    }
    private static <T> T await(CompletionStage<T> value) throws Exception { return value.toCompletableFuture().get(15, TimeUnit.SECONDS); }

    private static final class Events {
        final Path directory; final List<Map<String,Object>> items = new ArrayList<>();
        Events(Path directory) { this.directory = directory; }
        synchronized void add(String type, String run, String operation) { items.add(Map.of("sequence", items.size()+1,"type",type,"identity",run,"operation",operation)); }
        synchronized List<Map<String,Object>> snapshot() { return List.copyOf(items); }
    }
    /** Host-local owned-operation registry only; no Session facts or authority. Planned tools fail closed if never entered. */
    private static final class Operations {
        final Map<String,Set<String>> active = new HashMap<>(); final Set<String> entered = new HashSet<>();
        final Set<String> knownRuns = new HashSet<>(), sealedRuns = new HashSet<>(); final Events events;
        Operations(Events events) { this.events=events; }
        synchronized void plan(String run, String id) {
            if (sealedRuns.contains(run)) throw new IllegalStateException("RUN_ALREADY_STOPPED");
            if (!knownRuns.contains(run) && knownRuns.size() >= 64) throw new IllegalStateException("HOST_LIFETIME_RUN_BOUND");
            knownRuns.add(run);
            var set=active.computeIfAbsent(run,k->new HashSet<>());
            if (set.size() >= 64 || !set.add(id)) throw new IllegalStateException("OPERATION_BOUND_OR_DUPLICATE");
        }
        synchronized void enterPlanned(String run, String id) {
            if (!active.getOrDefault(run,Set.of()).contains(id) || !entered.add(run+"/"+id)) throw new IllegalStateException("UNPLANNED_TOOL");
        }
        synchronized void exit(String run,String id) { var set=active.get(run); if(set==null||!set.remove(id))throw new IllegalStateException("UNOWNED_EXIT"); entered.remove(run+"/"+id); if(set.isEmpty())active.remove(run); notifyAll(); }
        synchronized boolean awaitStopped(String run,Duration bound)throws InterruptedException {
            if (!knownRuns.contains(run) && knownRuns.size() >= 64) return false;
            knownRuns.add(run);
            long end=System.nanoTime()+bound.toNanos(); while(active.containsKey(run)){long left=end-System.nanoTime();if(left<=0)return false;TimeUnit.NANOSECONDS.timedWait(this,left);}
            // The same lock decides admission versus stop: no later owned work can enter this original Run.
            sealedRuns.add(run); return true;
        }
        synchronized boolean empty(){return active.isEmpty();}
    }
    /** Each provider attempt owns a real adapter; its worker records exit only after adapter.close verifies parser/deadline thread termination. */
    private static final class OwnedModel implements AgentModel, AutoCloseable {
        final URI endpoint; final String credential; final Operations operations;
        final ThreadPoolExecutor workers=new ThreadPoolExecutor(2,2,0,TimeUnit.SECONDS,new ArrayBlockingQueue<>(8),r->new Thread(r,"acp-host-model"),new ThreadPoolExecutor.AbortPolicy());
        OwnedModel(URI endpoint,String credential,Operations operations){this.endpoint=endpoint;this.credential=credential;this.operations=operations;}
        public String id(){return "acp-fixture";} public ModelCapabilities capabilities(){return ModelCapabilities.toolCallingModel();}
        public CompletionStage<ModelResponse> generate(ModelRequest request,ModelCallContext context,Consumer<ModelStreamEvent> sink){
            String run=context.runId().value(), op="model:"+UUID.randomUUID(); operations.plan(run,op);
            CompletableFuture<ModelResponse> exposed=new CompletableFuture<>();
            try { workers.execute(()->perform(request,context,sink,run,op,exposed)); }
            catch(RejectedExecutionException rejected){operations.exit(run,op);exposed.completeExceptionally(rejected);}
            return exposed;
        }
        private void perform(ModelRequest request,ModelCallContext context,Consumer<ModelStreamEvent> sink,String run,String op,CompletableFuture<ModelResponse> exposed){
            DeepSeekChatCompletionsModel actual=null; ModelResponse value=null; Throwable failure=null; boolean stopped=false;
            try {
                actual=new DeepSeekChatCompletionsModel(endpoint,credential,"acp-fixture",2048,DeepSeekReasoningEffort.OFF,Duration.ofSeconds(20));
                operations.events.add("model_enter",run,op);
                var response=actual.generate(request,context,sink).toCompletableFuture();
                while(value==null){
                    if(exposed.isCancelled()||context.cancellationToken().isCancellationRequested()){response.cancel(true);throw new CancellationException();}
                    try{value=response.get(20,TimeUnit.MILLISECONDS);}catch(TimeoutException waiting){ }
                }
            }catch(Throwable failed){failure=failed;}
            finally {
                try { if(actual!=null)actual.close(); stopped=true; }
                catch(Throwable closeFailed){ if(failure==null)failure=closeFailed;else failure.addSuppressed(closeFailed); }
            }
            if(stopped){
                try {
                    if(value!=null&&!exposed.isCancelled()&&!context.cancellationToken().isCancellationRequested())
                        for(var call:value.message().toolCalls())operations.plan(run,"tool:"+call.id().value());
                }catch(Throwable invalid){failure=invalid;}
                operations.exit(run,op); operations.events.add("model_exit",run,op);
            }
            if(failure!=null)exposed.completeExceptionally(failure);
            else if(value!=null)exposed.complete(value);
            else exposed.completeExceptionally(new IllegalStateException("MODEL_RESULT_UNCONFIRMED"));
        }
        public void close()throws Exception {workers.shutdown();if(!workers.awaitTermination(15,TimeUnit.SECONDS))throw new IllegalStateException("HOST_WORKERS_NOT_STOPPED");}
    }
}
