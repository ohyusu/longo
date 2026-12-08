package example.context;

import io.github.ohyusu.longo.api.identity.ModelRequestProjection;
import io.github.ohyusu.longo.api.model.AgentModel;
import io.github.ohyusu.longo.api.model.ModelCallContext;
import io.github.ohyusu.longo.api.model.ModelCapabilities;
import io.github.ohyusu.longo.api.model.ModelRequest;
import io.github.ohyusu.longo.api.model.ModelResponse;
import io.github.ohyusu.longo.api.model.ModelStreamEvent;
import io.github.ohyusu.longo.api.model.ModelUsage;
import java.io.ByteArrayOutputStream;
import java.util.function.Consumer;
import io.github.ohyusu.longo.api.Agent;
import io.github.ohyusu.longo.api.Tool;
import io.github.ohyusu.longo.api.admission.AdmissionDecision;
import io.github.ohyusu.longo.api.content.MessageContent;
import io.github.ohyusu.longo.api.session.*;
import io.github.ohyusu.longo.api.tool.*;
import io.github.ohyusu.longo.api.wire.*;
import io.github.ohyusu.longo.deepseek.DeepSeekChatCompletionsModel;
import io.github.ohyusu.longo.deepseek.DeepSeekReasoningEffort;
import io.github.ohyusu.longo.harness.step.*;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.nio.file.*;
import java.security.MessageDigest;
import java.time.Duration;
import java.util.*;
import java.util.concurrent.*;
import java.util.concurrent.atomic.AtomicInteger;
import tools.jackson.core.StreamReadConstraints;
import tools.jackson.core.StreamReadFeature;
import tools.jackson.core.json.JsonFactory;
import tools.jackson.databind.DeserializationFeature;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

/** Bounded application helpers, independent of product test classes. */
final class ContextFixture {
    static final String SYSTEM = "Use only the actual tool text in this request. Preview text is incomplete. Report missing evidence instead of guessing. Do not rerun a tool to recover omitted text.";
    static final String P = "Preference: report only values present in current evidence.";
    static final String DOCUMENT = "HEAD_VALUE: edge-amber-7\n" + "filler 检索🙂 alpha beta gamma\n".repeat(220)
            + "MIDDLE_VALUE: mid-cobalt-29\n" + "filler 检索🙂 alpha beta gamma\n".repeat(220) + "TAIL_VALUE: tail-olive-3\n";
    static final JsonMapper JSON = JsonMapper.builder(JsonFactory.builder().enable(StreamReadFeature.STRICT_DUPLICATE_DETECTION)
            .streamReadConstraints(StreamReadConstraints.builder().maxDocumentLength(1048576).maxNestingDepth(32)
                    .maxStringLength(262144).maxNameLength(256).build()).build())
            .enable(DeserializationFeature.FAIL_ON_TRAILING_TOKENS).build();
    private ContextFixture() {}

    static DeepSeekChatCompletionsModel model(JsonNode config) throws Exception {
        String key = new String(read(Path.of(text(config, "credentialFile")), 16384), StandardCharsets.UTF_8).strip();
        return new DeepSeekChatCompletionsModel(URI.create(text(config, "endpointUri")), key, "context-preview-fixture", 2048,
                DeepSeekReasoningEffort.OFF, Duration.ofSeconds(30));
    }
    static Tool readDocument(AtomicInteger count,List<Map<String,Object>> receipts) {
        return new Tool(ToolSpec.builder("read_document").description("Read the fixed complete synthetic source document exactly once.")
                .inputSchema("{\"type\":\"object\",\"additionalProperties\":false,\"properties\":{}}")
                .build(),EffectKind.READ_ONLY,Duration.ofSeconds(10),(call,context)->{
                    fields(JSON.readTree(call.input().raw()),Set.of());count.incrementAndGet();
                    receipts.add(Map.of("runId",call.runId().value(),"callId",call.callId().value(),"textSha256",sha(DOCUMENT.getBytes(StandardCharsets.UTF_8)),"textUtf8Bytes",DOCUMENT.getBytes(StandardCharsets.UTF_8).length));
                    return CompletableFuture.completedFuture(ToolResult.success(DOCUMENT));
                });
    }
    static HarnessStepAdmissionGate gate(List<Map<String,Object>> steps,Path evidence) {
        return new HarnessStepAdmissionGate() {
            public ContributionIdentity identity(){return ContributionIdentity.of("context-preview-consumer-evidence","1");}
            public CompletionStage<AdmissionDecision> admit(Agent agent,HarnessStepSnapshot snapshot,HarnessStepContext context){
                try {
                    var capture=new CaptureDigest();ModelRequestProjection.update(capture,snapshot.providerRequest());
                    byte[] raw=capture.bytes.toByteArray();String digest=sha(raw);
                    require(raw.length==snapshot.manifest().requestEvidence().canonicalBytes()&&digest.equals(snapshot.manifest().requestEvidence().sha256()),"COMPLETE_CANONICAL_REQUEST_MEASUREMENT");
                    String file=String.format("canonical-request-%03d.bytes",steps.size());Files.write(evidence.resolve(file),raw,StandardOpenOption.CREATE_NEW);
                    var row=new LinkedHashMap<String,Object>();row.put("runId",context.runId().value());row.put("providerTurnId",context.turnId().value());row.put("providerTurnNumber",context.providerTurnNumber());
                    row.put("stepDigest",snapshot.digest());row.put("canonicalBytes",raw.length);row.put("canonicalSha256",digest);row.put("canonicalFile",file);row.put("sourceEvidence",snapshot.sourceEvidence().fields());row.put("sourceEvidenceDigest",snapshot.sourceEvidence().digest());
                    row.put("messages",snapshot.providerRequest().messages().stream().map(m->{var v=new LinkedHashMap<String,Object>();v.put("messageId",m.id().value());v.put("role",m.role().name());v.put("text",m.content().stream().filter(MessageContent.Text.class::isInstance).map(MessageContent.Text.class::cast).map(MessageContent.Text::value).toList());v.put("metadata",m.metadata());v.put("callIds",m.toolCalls().stream().map(c->c.id().value()).toList());m.inResponseTo().ifPresent(c->v.put("inResponseTo",c.value()));m.toolResult().ifPresent(f->v.put("toolFact",Map.of("toolName",f.toolName(),"outcome",f.outcome().name(),"admission",f.admission().name(),"disposition",f.disposition().name(),"errorCode",f.errorCode(),"admissionCode",f.admissionCode())));return v;}).toList());
                    row.put("toolNames",snapshot.tools().stream().map(t->t.tool().spec().name()).toList());row.put("cumulativeUsage",usage(context.cumulativeUsage()));steps.add(row);
                    return CompletableFuture.completedFuture(AdmissionDecision.accept());
                }catch(Exception failure){return CompletableFuture.failedFuture(failure);}
            }
        };
    }
    static Map<String,Object> usage(ModelUsage value){return Map.of("inputTokensReported",value.inputTokensReported(),"outputTokensReported",value.outputTokensReported(),"costReported",value.costReported(),"inputTokensKnownPortion",value.inputTokens(),"outputTokensKnownPortion",value.outputTokens(),"costKnownPortion",value.cost().toPlainString());}
    static AgentModel measured(AgentModel delegate,List<Map<String,Object>> usage){
        return new AgentModel(){
            public String id(){return delegate.id();}
            public java.util.Optional<String> executionScope(){return delegate.executionScope();}
            public ModelCapabilities capabilities(){return delegate.capabilities();}
            public CompletionStage<ModelResponse> generate(ModelRequest request,ModelCallContext context,Consumer<ModelStreamEvent> sink){
                long start=System.nanoTime();return delegate.generate(request,context,sink).thenApply(response->{usage.add(Map.of("runId",context.runId().value(),"providerTurnId",context.turnId().value(),"usage",usage(response.usage()),"elapsedNanos",System.nanoTime()-start));return response;});
            }
        };
    }
    static final class CaptureDigest extends MessageDigest {
        final ByteArrayOutputStream bytes=new ByteArrayOutputStream();CaptureDigest(){super("capture");}
        protected void engineUpdate(byte input){bytes.write(input);}protected void engineUpdate(byte[] input,int offset,int length){bytes.write(input,offset,length);}
        protected byte[] engineDigest(){try{return MessageDigest.getInstance("SHA-256").digest(bytes.toByteArray());}catch(Exception e){throw new IllegalStateException(e);}}
        protected void engineReset(){bytes.reset();}
    }
    static CommandReply.Accepted<CommandReceipt.TurnAccepted> submit(SessionHandle handle, String key, String caseName,
            String extra, Optional<MemoryUse> use) throws Exception {
        SubmitRequest request = SubmitRequest.text("CONTEXT_CASE " + caseName + (extra.isEmpty() ? "" : "\n" + extra));
        request = use.isPresent() ? request.withMemory(use.orElseThrow()) : request.withoutMemory();
        var original = accepted(await(handle.submit(request, CommandKey.of(key))));
        var repeat = accepted(await(handle.submit(request, CommandKey.of(key))));
        sameReceipt(original, repeat);
        var lookup = await(handle.command(original.lookupRef().key()));
        require(lookup.status() == CommandLookup.Status.FOUND
                && Arrays.equals(CommandReceiptCodec.encode(lookup.commandView().orElseThrow().receipt()).bytes(), CommandReceiptCodec.encode(original.receipt()).bytes()),
                "ORIGINAL_COMMAND_LOOKUP_CHANGED");
        return original;
    }
    static <R extends CommandReceipt.Result> void sameReceipt(CommandReply.Accepted<R> first, CommandReply.Accepted<R> repeat) {
        require(Arrays.equals(CommandReceiptCodec.encode(first.receipt()).bytes(), CommandReceiptCodec.encode(repeat.receipt()).bytes()), "ORIGINAL_RECEIPT_CHANGED");
    }
    static Done terminal(SessionHandle handle, TurnRef turn, Path evidence, String label) throws Exception {
        long end = System.nanoTime() + TimeUnit.SECONDS.toNanos(40);
        TurnResponse state;
        do {
            state = await(handle.turn(turn));
            if (state.turn().progress().state() == TurnView.Progress.State.TERMINAL) break;
            Thread.sleep(15);
        } while (System.nanoTime() < end);
        Files.write(evidence.resolve(label + "-turn.json"), SessionObservationCodec.encode(state).bytes(), StandardOpenOption.CREATE_NEW);
        require(state.turn().progress().state() == TurnView.Progress.State.TERMINAL, "TURN_NOT_TERMINAL:" + label);
        List<OutputRef> outputs = new ArrayList<>(); List<String> texts = new ArrayList<>(); Map<String, String> materials = new LinkedHashMap<>();
        Optional<OutputCursor> cursor = Optional.of(OutputCursor.first(state)); int pages = 0;
        while (cursor.isPresent()) {
            require(++pages <= 16, "OUTPUT_PAGE_BOUND");
            var page = await(handle.outputs(cursor.orElseThrow(), PageReadLimits.maximum()));
            for (var item : page.items()) {
                outputs.add(item);
                var material = await(handle.content(PublicMaterialRef.from(item), ContentReadOptions.of(262144)));
                byte[] raw = materialBytes(material);
                materials.put(item.outputId(), sha(raw));
                if (material instanceof PublicContent.Message message)
                    for (var part : message.content()) if (part instanceof MessageContent.Text t) texts.add(t.value());
            }
            cursor = cursor.orElseThrow().next(page);
        }
        Done result = new Done(state, List.copyOf(outputs), List.copyOf(texts), Map.copyOf(materials));
        write(evidence.resolve(label + "-outputs.json"), result.evidence()); return result;
    }
    record Done(TurnResponse state, List<OutputRef> outputs, List<String> texts, Map<String,String> materialHashes) {
        OutputRef message() { return outputs.stream().filter(o -> o.kind() == OutputRef.Kind.MESSAGE).reduce((a,b) -> b).orElseThrow(); }
        String reason() { return state.turn().progress().termination().orElseThrow().reason().name(); }
        Map<String,Object> evidence() { return Map.of("runId", state.turn().binding().executionRef().map(TurnView.ExecutionRef::id).orElse(""),
                "turnId", state.turn().turnRef().turnId(), "termination", reason(), "outputs", texts, "materials", materialHashes,
                "code", state.turn().progress().termination().orElseThrow().code().orElse("")); }
    }
    static byte[] materialBytes(PublicContent content) {
        if (content instanceof PublicContent.Message m) return PublicContentCodec.messagePayload(m.content()).bytes();
        if (content instanceof PublicContent.ToolResult t) return PublicContentCodec.toolResultPayload(t.payload()).bytes();
        throw new IllegalStateException("UNPLANNED_PUBLIC_MATERIAL_KIND");
    }
    static void unchanged(SessionHandle handle, Done original) throws Exception {
        for (var output : original.outputs()) {
            var material = await(handle.content(PublicMaterialRef.from(output), ContentReadOptions.of(262144)));
            require(sha(materialBytes(material)).equals(original.materialHashes().get(output.outputId())), "ORIGINAL_OUTPUT_BYTES_CHANGED");
        }
    }
    static MemorySourceRef source(SessionHandle handle, CommandReply.Accepted<CommandReceipt.TurnAccepted> submit) {
        return new MemorySourceRef.SubmissionSource(handle.ref(), submit.receipt().commandRef());
    }
    static void fields(JsonNode value, Set<String> expected) { require(value != null && value.isObject() && value.propertyNames().equals(expected), "EXACT_JSON_FIELDS"); }
    static String text(JsonNode value, String name) { var v=value.get(name);require(v!=null&&v.isString()&&!v.stringValue().isBlank()&&v.stringValue().length()<=262144,"BOUNDED_TEXT");return v.stringValue(); }
    static <R extends CommandReceipt.Result> CommandReply.Accepted<R> accepted(CommandReply<R> value) { require(value instanceof CommandReply.Accepted<?>,"COMMAND_NOT_ACCEPTED");return (CommandReply.Accepted<R>)value; }
    static void rejected(CommandReply<?> value,String label) { require(value instanceof CommandReply.Rejected<?>, "DEFINITE_REJECTION_REQUIRED:"+label); }
    static <T> T await(CompletionStage<T> value) throws Exception { return value.toCompletableFuture().get(20,TimeUnit.SECONDS); }
    static byte[] read(Path path,int max)throws Exception { require(Files.isRegularFile(path,LinkOption.NOFOLLOW_LINKS)&&!Files.isSymbolicLink(path),"REGULAR_INPUT_REQUIRED");try(var stream=Files.newInputStream(path,StandardOpenOption.READ,LinkOption.NOFOLLOW_LINKS)){byte[] data=stream.readNBytes(max+1);require(data.length<=max,"INPUT_BOUND");return data;} }
    static void write(Path path,Object value)throws Exception { Files.write(path,JSON.writeValueAsBytes(value),StandardOpenOption.CREATE_NEW); }
    static String sha(byte[] value){try{return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(value));}catch(Exception e){throw new IllegalStateException(e);}}
    static void require(boolean value,String code){if(!value)throw new IllegalStateException(code);}
}
