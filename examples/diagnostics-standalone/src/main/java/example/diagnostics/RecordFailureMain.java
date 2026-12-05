package example.diagnostics;

import java.io.IOException;
import java.io.UncheckedIOException;
import io.github.ohyusu.longo.api.*;
import io.github.ohyusu.longo.api.identity.*;
import io.github.ohyusu.longo.api.message.*;
import io.github.ohyusu.longo.api.model.*;
import io.github.ohyusu.longo.api.runtime.*;
import io.github.ohyusu.longo.api.tool.*;
import io.github.ohyusu.longo.api.wire.InternalMaterialCodec;
import io.github.ohyusu.longo.core.*;
import io.github.ohyusu.longo.core.diagnostics.AgentDiagnostics;
import io.github.ohyusu.longo.diagnostics.LocalDiagnostics;
import java.nio.file.*;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.*;
import java.util.concurrent.*;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.Consumer;

/** Consumer-owned real model/tool calls, followed by an original invalid-schema failure. */
public final class RecordFailureMain {
    private static final String SECRET="PRIVATE-LOCAL-PROMPT-AND-TOOL-RESULT";
    private RecordFailureMain() {}
    public static void main(String[] args) throws Exception {
        if(args.length!=1)throw new IllegalArgumentException("Usage: RecordFailureMain existing-private-directory");
        Path directory=Path.of(args[0]);AtomicInteger models=new AtomicInteger(),tools=new AtomicInteger();
        Path entryLog=directory.resolve("entries.log");Files.createFile(entryLog);
        AgentDiagnostics recording=LocalDiagnostics.recording(AgentDiagnostics.Limits.defaults());
        AgentResult plain,original;
        try(AgentRunner runner=AgentRunners.create()) {plain=runner.run(definition(models,tools,entryLog),AgentRequest.text(SECRET));}
        try(AgentRunner runner=AgentRunners.create(AgentRunnerOptions.builder().diagnostics(recording).build())) {
            original=runner.run(definition(models,tools,entryLog),AgentRequest.text(SECRET));
        }
        require(original.termination()==RunTermination.MODEL_FAILURE,"Original failure classification changed");
        require(original.terminalFailure().orElseThrow().reasonCode().equals("model.structured-output-invalid"),"Original schema failure absent");
        require(plain.termination()==original.termination() && plain.terminalFailure().orElseThrow().reasonCode().equals(original.terminalFailure().orElseThrow().reasonCode()),"Recording changed this execution result");
        require(models.get()==4 && tools.get()==2,"Original actual entry counts changed");
        String share=new String(recording.share(original.runId()),StandardCharsets.UTF_8);
        require(!share.contains(SECRET) && !share.contains(original.runId().value()),"Share projection disclosed sensitive content");
        require(share.contains("PROVIDER_REDUCTION") && share.contains("REJECTED_BY_REDUCER"),"Failure layer evidence absent");
        LocalDiagnostics.share(recording,original.runId(),directory.resolve("share.json"));
        var receipt=LocalDiagnostics.sensitiveReplay(recording,original.runId(),directory.resolve("sensitive.json"));
        byte[] evidence=InternalMaterialCodec.encode(Map.of("schema","example.diagnostic-recording/v1","providerCalls",Integer.toString(models.get()),
                "toolCalls",Integer.toString(tools.get()),"recordedProviderCalls","2","recordedToolCalls","1",
                "termination",original.termination().name(),"reasonCode",original.terminalFailure().orElseThrow().reasonCode(),
                "replayDigest",receipt.digest(),"replayBytes",Long.toString(receipt.length())),16384).bytes();
        Files.write(directory.resolve("recording.json"),evidence,StandardOpenOption.CREATE_NEW);
        System.out.write(evidence);System.out.println();
    }
    private static Agent definition(AtomicInteger models,AtomicInteger tools,Path entryLog) {
        AgentModel model=new AgentModel() {
            public String id(){return "consumer-controlled-model";}
            public ModelCapabilities capabilities(){return ModelCapabilities.toolCallingAndStructuredOutputModel();}
            public CompletionStage<ModelResponse> generate(ModelRequest request,ModelCallContext context,Consumer<ModelStreamEvent> events) {
                entry(entryLog,"MODEL");int call=models.incrementAndGet();AgentMessage last=request.messages().get(request.messages().size()-1);
                if(last.role()==MessageRole.USER) {
                    return CompletableFuture.completedFuture(ModelResponse.completed(AgentMessage.assistant(MessageId.of("proposal-"+call),"",
                            List.of(new ToolCall(ToolCallId.of("call-"+call),"read_original","{}")))));
                }
                require(last.role()==MessageRole.TOOL,"Original Tool result was not supplied to the provider");
                require(last.toolResultPayload().orElseThrow().parts().stream().anyMatch(p -> p instanceof ToolResultPayload.Text t && t.value().equals(SECRET)),"Original Tool payload was changed");
                return CompletableFuture.completedFuture(ModelResponse.completed(AgentMessage.assistant(MessageId.of("invalid-"+call),SECRET,List.of())));
            }
        };
        Tool read=new Tool(ToolSpec.builder("read_original").description("Read an original local value").inputSchema("{\"type\":\"object\",\"additionalProperties\":false}").build(),
                EffectKind.READ_ONLY,Duration.ofSeconds(10),(invocation,context)->{entry(entryLog,"TOOL");tools.incrementAndGet();return CompletableFuture.completedFuture(ToolResult.success(SECRET));});
        return Agent.builder().id("diagnostic-consumer").version("1").instructions(SECRET).model(model).tool(read)
                .outputSchema(JsonOutputSchema.of("Answer","{\"type\":\"integer\"}")).build();
    }
    private static void entry(Path path,String kind) {
        try {Files.writeString(path,kind+"\n",StandardCharsets.UTF_8,StandardOpenOption.APPEND);}
        catch(IOException error){throw new UncheckedIOException(error);}
    }
    private static void require(boolean condition,String message){if(!condition)throw new IllegalStateException(message);}
}
