package example.contextoperation;

import io.github.ohyusu.longo.api.identity.ModelRequestProjection;
import io.github.ohyusu.longo.api.message.MessageRole;
import io.github.ohyusu.longo.harness.session.LocalSessionAccess;
import java.io.ByteArrayOutputStream;
import java.util.function.Consumer;
import java.util.stream.Collectors;
import static example.contextoperation.OperationFixture.*;
import io.github.ohyusu.longo.api.Agent;
import io.github.ohyusu.longo.api.Tool;
import io.github.ohyusu.longo.api.admission.AdmissionDecision;
import io.github.ohyusu.longo.api.model.*;
import io.github.ohyusu.longo.api.session.*;
import io.github.ohyusu.longo.api.tool.*;
import io.github.ohyusu.longo.api.wire.*;
import io.github.ohyusu.longo.client.*;
import io.github.ohyusu.longo.core.model.*;
import io.github.ohyusu.longo.deepseek.*;
import io.github.ohyusu.longo.harness.*;
import io.github.ohyusu.longo.harness.context.*;
import io.github.ohyusu.longo.harness.session.ContextOptions;
import io.github.ohyusu.longo.harness.step.*;
import io.github.ohyusu.longo.http.*;
import java.math.BigDecimal;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.nio.file.*;
import java.security.MessageDigest;
import java.time.*;
import java.util.*;
import java.util.concurrent.*;
import java.util.concurrent.atomic.*;
import tools.jackson.databind.JsonNode;

/** Thin public Host assembly for the same consumer scenario; no private runtime/test imports. */
public final class ContextHostMain {
    static final CommandIntentInput.IntentActor ACTOR=new CommandIntentInput.IntentActor("context-consumer","operator",CommandIntentInput.ActorKind.SERVICE);
    static final String SUMMARY_POLICY="context-summary", RETRIEVAL_POLICY="context-retrieval";
    private ContextHostMain(){}
    public static void main(String[] args){try{
        require(args.length==2,"CONFIG_AND_RESULT_REQUIRED");run(JSON.readTree(read(Path.of(args[0]),65536)),Path.of(args[1]));
    }catch(Exception failure){System.err.println("CONTEXT_HOST_CONSUMER_FAILED:"+failure.getClass().getSimpleName()+":"+failure.getMessage());System.exit(1);}}
    static void run(JsonNode config,Path resultFile)throws Exception {
        fields(config,Set.of("schema","driver","scenario","endpointUri","credentialFile","controlDirectory"));
        require(text(config,"schema").equals("example.context-operation-host/1"),"CONFIG_SCHEMA");
        String driver=text(config,"driver"),scenario=text(config,"scenario");require(Set.of("direct","http").contains(driver),"EXACT_DRIVER");require(Set.of("normal","baseline","retrieval","retrieval-revoke","budget","cas","cancel","deadline","ack","revoke-final","revoke-tool").contains(scenario),"EXACT_SCENARIO");
        Path evidence=resultFile.resolveSibling("evidence"),control=Path.of(text(config,"controlDirectory"));Files.createDirectories(evidence);
        var observation=new HostObservation(evidence,control);
        String key=new String(read(Path.of(text(config,"credentialFile")),16384),StandardCharsets.UTF_8).strip();
        Map<String,Object> result;
        try(var adapter=new DeepSeekChatCompletionsModel(URI.create(text(config,"endpointUri")),key,"context-operation-fixture",2048,DeepSeekReasoningEffort.OFF,Duration.ofSeconds(45))) {
            var clock=Clock.systemUTC();var store=new InMemoryModelAttemptStore(clock);
            var policy=new ModelAttemptPolicy("context-fixture-attempt-v1",ModelAttemptPolicy.CostMode.ESTIMATED,false,Duration.ofSeconds(40),1,Set.of());
            var accounted=new AccountedAgentModel(adapter,store,policy,request->new ModelAttemptCost(new BigDecimal("0.01"),false),clock).decorateProvider(observation::measured);
            var agent=Agent.builder().id("context-operation-agent").version("1").instructions(SYSTEM).model(accounted).tools(List.of(observation.readDocument())).build();
            var harness=AgentHarness.builder().maxRequestBytes(262144).stepAdmissionGate(observation.gate()).build();
            var ownerBuilder = HarnessAgent.builder(agent, harness).context(observation.options());
            if (scenario.equals("budget")) {
                ownerBuilder.maxSessionUpdates(2);
            }
            try(var owner=ownerBuilder.build();var connection=new Connection(driver,owner,scenario.equals("ack"),resultFile.getParent())) {
                result=switch(scenario){
                    case "normal" -> ContextScenario.run(connection.access,SUMMARY_POLICY,control,evidence,connection.materials);
                    case "baseline" -> ContextScenario.runBaseline(connection.access,control,evidence);
                    case "retrieval", "retrieval-revoke" -> ContextRetrievalScenario.run(connection.access,SUMMARY_POLICY,RETRIEVAL_POLICY,control,evidence,observation::actualEntries,()->connection.denied.set("READ"),()->connection.denied.set(""),scenario.equals("retrieval-revoke")?Optional.of(()->observation.sourceAllowed.set(false)):Optional.empty());
                    case "budget", "cas", "cancel", "deadline", "ack", "revoke-final", "revoke-tool" -> ContextFaultScenario.run(scenario,connection.access,SUMMARY_POLICY,RETRIEVAL_POLICY,control,evidence,new ContextFaultScenario.Controls(observation::actualEntries,()->observation.sourceAllowed.set(false),()->{ContextScenario.waitFile(control.resolve("cas-step-entered.json"),Duration.ofSeconds(15));observation.casRelease.complete(AdmissionDecision.accept());},()->ContextScenario.waitFile(control.resolve("summary-partial-observed.json"),Duration.ofSeconds(15)),()->ContextScenario.waitFile(control.resolve("summary-late-observed.json"),Duration.ofSeconds(15)),resultFile.getParent().resolve("ack-proxy")),ACTOR);
                    default -> throw new IllegalStateException("UNHANDLED_SCENARIO");
                };
                require(observation.tools.get()==1,"EXACT_ONE_ORIGINAL_READ_TOOL");
            }
        }finally{observation.save();}
        var report=new LinkedHashMap<String,Object>(result);report.put("driver",driver);report.put("hostAssembly","PUBLIC_LOCAL_WITH_REAL_ACCOUNTED_DEEPSEEK_ADAPTER");report.put("actualReadTools",observation.tools.get());report.put("providerUsage","UNKNOWN");report.put("hostClosed",true);
        write(resultFile,report);if(Set.of("normal","baseline").contains(scenario))observation.finalCanonical(result);
    }

    /** Reusable trusted bindings and actual entrance counters for the same package's negative trajectories. */
    static final class HostObservation {
        final Path evidence,control;final AtomicInteger tools=new AtomicInteger(),sourceReads=new AtomicInteger(),unauthorizedReads=new AtomicInteger(),forbiddenRanks=new AtomicInteger(),stepSequence=new AtomicInteger();
        final AtomicBoolean sourceAllowed=new AtomicBoolean(true),summaryAllowed=new AtomicBoolean(true);
        final CompletableFuture<AdmissionDecision> casRelease=new CompletableFuture<>();
        final List<Map<String,Object>> steps=Collections.synchronizedList(new ArrayList<>()),reads=Collections.synchronizedList(new ArrayList<>()),usage=Collections.synchronizedList(new ArrayList<>());
        HostObservation(Path evidence,Path control){this.evidence=evidence;this.control=control;}
        ContextOptions options(){
            var allowed=new ContextRetrievalBinding("allowed-corpus","1",query->sourceAllowed.get()&&query.actor().equals(ACTOR),query->{
                sourceReads.incrementAndGet();return CompletableFuture.completedFuture(List.of(new ContextRetrievedDocument("retention","1","RETRIEVED_FACT: retention is 30 days",Optional.empty()),new ContextRetrievedDocument("forbidden-decoy","1","FORBIDDEN_DOCUMENT_MARKER",Optional.empty())));
            },(query,document)->sourceAllowed.get()&&query.actor().equals(ACTOR)&&document.id().equals("retention"),(query,document)->{if(!document.id().equals("retention"))forbiddenRanks.incrementAndGet();return 1;});
            var denied=new ContextRetrievalBinding("denied-corpus","1",query->false,query->{unauthorizedReads.incrementAndGet();return CompletableFuture.completedFuture(List.of(new ContextRetrievedDocument("denied-secret","1","FORBIDDEN_DOCUMENT_MARKER",Optional.empty())));},(query,document)->false,(query,document)->{forbiddenRanks.incrementAndGet();return 1;});
            return ContextOptions.of(List.of(new ContextOptions.SummaryPolicy(SUMMARY_POLICY,"1","Summarize only the supplied immutable source prefix. Retain the exact HEAD_VALUE, MIDDLE_VALUE and TAIL_VALUE when present. Never invent a missing fact.",context->summaryAllowed.get()&&context.actor().equals(ACTOR))),List.of(new ContextOptions.RetrievalPolicy(RETRIEVAL_POLICY,"1",List.of(allowed,denied),context->sourceAllowed.get()&&context.actor().equals(ACTOR))));
        }
        Tool readDocument(){return new Tool(ToolSpec.builder("read_document").description("Read the fixed complete synthetic source document exactly once.").inputSchema("{\"type\":\"object\",\"additionalProperties\":false,\"properties\":{}}").build(),EffectKind.READ_ONLY,Duration.ofSeconds(10),(call,context)->{
            fields(JSON.readTree(call.input().raw()),Set.of());tools.incrementAndGet();reads.add(Map.of("runId",call.runId().value(),"callId",call.callId().value(),"textSha256",sha(DOCUMENT.getBytes(StandardCharsets.UTF_8)),"textUtf8Bytes",DOCUMENT.getBytes(StandardCharsets.UTF_8).length));return CompletableFuture.completedFuture(ToolResult.success(DOCUMENT));
        });}
        AgentModel measured(AgentModel delegate){return new AgentModel(){
            public String id(){return delegate.id();}public java.util.Optional<String> executionScope(){return delegate.executionScope();}public ModelCapabilities capabilities(){return delegate.capabilities();}
            public CompletionStage<ModelResponse> generate(ModelRequest request,ModelCallContext context,Consumer<ModelStreamEvent> sink){
                return delegate.generate(request,context,event->{
                    if(request.tools().isEmpty()&&event instanceof ModelStreamEvent.OutputTextDelta delta&&delta.text().contains("LATE_USAGE_PARTIAL"))try{write(control.resolve("summary-partial-observed.json"),Map.of("runId",context.runId().value(),"modelCallId",context.turnId().value(),"actualAdapterParsedDelta",true));}catch(Exception failure){throw new IllegalStateException(failure);}
                    sink.accept(event);
                }).whenComplete((response,problem)->{
                    Throwable failure=problem;while(failure instanceof CompletionException&&failure.getCause()!=null)failure=failure.getCause();
                    ModelUsage facts=response!=null?response.usage():failure instanceof ModelExecutionException known?known.usage():ModelUsage.unreported();
                    var row=new LinkedHashMap<String,Object>();row.put("runId",context.runId().value());row.put("modelCallId",context.turnId().value());row.put("tools",request.tools().size());row.put("inputTokens",facts.inputTokens());row.put("outputTokens",facts.outputTokens());row.put("inputTokensReported",facts.inputTokensReported());row.put("outputTokensReported",facts.outputTokensReported());row.put("costReported",facts.costReported());row.put("outcome",response==null?"FAILURE":"RESPONSE");row.put("failureCode",failure instanceof ModelExecutionException known?known.errorCode():"");usage.add(row);
                    if(request.tools().isEmpty()&&Files.exists(control.resolve("summary-partial-observed.json")))try{write(control.resolve("summary-late-observed.json"),row);}catch(Exception observedFailure){throw new IllegalStateException(observedFailure);}
                });
            }
        };}
        HarnessStepAdmissionGate gate(){return new HarnessStepAdmissionGate(){
            public ContributionIdentity identity(){return ContributionIdentity.of("context-operation-consumer-evidence","1");}
            public CompletionStage<AdmissionDecision> admit(Agent agent,HarnessStepSnapshot snapshot,HarnessStepContext context){try{
                var capture=new CaptureDigest();ModelRequestProjection.update(capture,snapshot.providerRequest());byte[] raw=capture.bytes.toByteArray();String digest=sha(raw);
                require(raw.length==snapshot.manifest().requestEvidence().canonicalBytes()&&digest.equals(snapshot.manifest().requestEvidence().sha256()),"COMPLETE_CANONICAL_REQUEST_MEASUREMENT");
                String file=String.format("canonical-request-%03d.bytes",stepSequence.getAndIncrement());Files.write(evidence.resolve(file),raw,StandardOpenOption.CREATE_NEW);
                var row=new LinkedHashMap<String,Object>();row.put("runId",context.runId().value());row.put("providerTurnId",context.turnId().value());row.put("providerTurnNumber",context.providerTurnNumber());row.put("stepDigest",snapshot.digest());row.put("canonicalBytes",raw.length);row.put("canonicalSha256",digest);row.put("canonicalFile",file);row.put("sourceEvidence",snapshot.sourceEvidence().fields());row.put("sourceEvidenceDigest",snapshot.sourceEvidence().digest());steps.add(row);
                String task=snapshot.providerRequest().messages().stream().filter(message->message.role()==MessageRole.USER).map(message->message.requireTextOnly()).reduce((left,right)->right).orElse("");
                if(task.startsWith("CONTEXT_CASE cas-")){write(control.resolve("cas-step-entered.json"),Map.of("runId",context.runId().value(),"stepDigest",snapshot.digest()));return casRelease;}
                return CompletableFuture.completedFuture(AdmissionDecision.accept());
            }catch(Exception failure){return CompletableFuture.failedFuture(failure);}}
        };}
        ContextCounterexamples.Entries actualEntries()throws Exception {
            long providers;try(var files=Files.list(control.getParent().resolve("evidence"))){providers=files.filter(p->p.getFileName().toString().matches("provider-attempt-[0-9]+\\.json")).count();}
            return new ContextCounterexamples.Entries(providers,sourceReads.get(),unauthorizedReads.get(),forbiddenRanks.get(),tools.get());
        }
        void save()throws Exception {write(evidence.resolve("host-progress.json"),Map.of("steps",steps,"reads",reads,"usage",usage,"sourceReads",sourceReads.get(),"unauthorizedSourceReads",unauthorizedReads.get(),"forbiddenRanks",forbiddenRanks.get()));}
        void finalCanonical(Map<String,Object> result)throws Exception {
            var turns=(List<?>)result.get("turns");var last=(Map<?,?>)turns.get(turns.size()-1);String runId=(String)last.get("runId");var matches=steps.stream().filter(s->runId.equals(s.get("runId"))).toList();require(matches.size()==1,"ONE_ACTUAL_FINAL_STEP");write(evidence.resolve("final-canonical-row.json"),matches.get(0));
        }
    }
    static final class Connection implements AutoCloseable {
        final SessionAccess access;
        final ContextScenario.MaterialReader materials;
        final AtomicReference<String> denied = new AtomicReference<>("");
        private final SessionHttpServer server;
        private final AgentClient client;

        Connection(String mode, HarnessAgent owner, boolean ack, Path output) throws Exception {
            require(!ack || mode.equals("http"), "ACK_REQUIRES_REAL_HTTP");
            if (mode.equals("direct")) {
                access = owner.sessionAccess(ACTOR, "context-owner", p -> !p.name().equals(denied.get()));
                server = null;
                client = null;
                materials = (scope, digest) -> await(((LocalSessionAccess) access).readContent(scope, digest));
            } else {
                String token = UUID.randomUUID().toString();
                SessionHttpServer acquiredServer = SessionHttpServer.localV1(owner,
                        supplied -> supplied.equals(token)
                                ? Optional.of(new SessionPrincipal("context-tenant", "context-app", ACTOR,
                                        "sha256:" + "c".repeat(64),
                                        EnumSet.allOf(SessionPrincipal.Permission.class).stream()
                                                .filter(p -> !p.name().equals(denied.get()))
                                                .collect(Collectors.toUnmodifiableSet())))
                                : Optional.empty(),
                        "context-tenant", "context-app", 0, 8, 32);
                AgentClient acquiredClient = null;
                try {
                    URI endpoint = acquiredServer.uri();
                    if (ack) {
                        write(output.resolve("host-http-ready.json"),
                                Map.of("sessionBaseUri", acquiredServer.uri().toString()));
                        Path ready = output.resolve("ack-proxy/ready.json");
                        ContextScenario.waitFile(ready, Duration.ofSeconds(15));
                        endpoint = URI.create(text(JSON.readTree(read(ready, 65536)), "sessionBaseUri"));
                    }
                    acquiredClient = AgentClient.open(ClientOptions.of(endpoint, () -> token, ACTOR.issuerId(),
                            ACTOR.subjectId(), ClientOptions.ActorKind.SERVICE, Duration.ofSeconds(20),
                            4194304, 1048576));
                    var raw = new SessionClient(endpoint, () -> token, ACTOR, Duration.ofSeconds(20));
                    server = acquiredServer;
                    client = acquiredClient;
                    access = client;
                    materials = raw::material;
                } catch (Exception | Error failure) {
                    if (acquiredClient != null) {
                        try {
                            acquiredClient.close();
                        } catch (Exception | Error cleanupFailure) {
                            if (cleanupFailure != failure) {
                                failure.addSuppressed(cleanupFailure);
                            }
                        }
                    }
                    try {
                        acquiredServer.close();
                    } catch (Exception | Error cleanupFailure) {
                        if (cleanupFailure != failure) {
                            failure.addSuppressed(cleanupFailure);
                        }
                    }
                    throw failure;
                }
            }
        }

        public void close() {
            Throwable primaryFailure = null;
            try {
                if (client != null) {
                    client.close();
                }
            } catch (RuntimeException | Error failure) {
                primaryFailure = failure;
                throw failure;
            } finally {
                if (server != null) {
                    try {
                        server.close();
                    } catch (RuntimeException | Error cleanupFailure) {
                        if (primaryFailure == null) {
                            throw cleanupFailure;
                        }
                        if (cleanupFailure != primaryFailure) {
                            primaryFailure.addSuppressed(cleanupFailure);
                        }
                    }
                }
            }
        }
    }
    static final class CaptureDigest extends MessageDigest {
        final ByteArrayOutputStream bytes=new ByteArrayOutputStream();CaptureDigest(){super("capture");}
        protected void engineUpdate(byte value){bytes.write(value);}protected void engineUpdate(byte[] input,int offset,int length){bytes.write(input,offset,length);}protected byte[] engineDigest(){try{return MessageDigest.getInstance("SHA-256").digest(bytes.toByteArray());}catch(Exception e){throw new IllegalStateException(e);}}protected void engineReset(){bytes.reset();}
    }
}
