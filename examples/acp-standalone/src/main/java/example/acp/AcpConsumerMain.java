package example.acp;

import com.agentclientprotocol.sdk.client.*;
import com.agentclientprotocol.sdk.client.transport.*;
import com.agentclientprotocol.sdk.spec.*;
import com.agentclientprotocol.sdk.error.*;
import tools.jackson.databind.json.JsonMapper;
import java.nio.file.*;
import java.time.Duration;
import java.util.*;
import java.util.concurrent.*;

/** Official SDK client communicating with a separate real Host process over stdio. */
public final class AcpConsumerMain {
    static final Duration BOUND=Duration.ofSeconds(20);
    static final JsonMapper JSON=new JsonMapper();
    public static void main(String[] args)throws Exception {
        if(args.length!=4)throw new IllegalArgumentException("endpoint credentialFile workspace evidenceDirectory");
        Path evidence=Path.of(args[3]);
        var params=AgentParameters.builder(Path.of(System.getProperty("java.home"),"bin","java").toString())
                .args("-Xmx128m","-cp",System.getProperty("java.class.path"),AcpHostMain.class.getName(),args[0],args[1],args[2],args[3]).inheritEnvironment(false).build();
        var transport=new StdioAcpClientTransport(params);
        List<Map<String,Object>> updates=new CopyOnWriteArrayList<>(), results=new ArrayList<>();
        List<String> stderr=new CopyOnWriteArrayList<>(); transport.setStdErrorHandler(stderr::add);
        try(var client=AcpClient.sync(transport).requestTimeout(BOUND).sessionUpdateHandler(n->{
            if(!(n.update() instanceof AcpSchema.AgentMessageChunk chunk)||!(chunk.content() instanceof AcpSchema.TextContent text))throw new IllegalStateException("UNEXPECTED_UPDATE");
            updates.add(Map.of("sessionId",n.sessionId(),"text",text.text(),"messageId",Objects.toString(chunk.messageId(),"")));
        }).build()){
            var initialized=client.initialize();check(initialized.protocolVersion()==1,"WIRE_VERSION");
            check(!initialized.agentCapabilities().loadSession()&&!initialized.agentCapabilities().promptCapabilities().image(),"CAPABILITIES");
            check(initialized.agentCapabilities().sessionCapabilities().close()!=null&&initialized.agentCapabilities().sessionCapabilities().additionalDirectories()==null,"SESSION_CAPABILITIES");
            var mcp=new AcpSchema.McpServerStdio("untrusted","/bin/false",List.of(),List.of());
            expectProtocol(()->client.newSession(new AcpSchema.NewSessionRequest(args[2],List.of(mcp))));
            try{client.newSession(new AcpSchema.NewSessionRequest(args[2],List.of(),List.of(args[2])));throw new IllegalStateException("ROOTS_ACCEPTED");}catch(AcpCapabilityException expected){ }
            expectProtocol(()->client.newSession(new AcpSchema.NewSessionRequest(Path.of(args[2]).getParent().toString(),List.of())));
            String a=client.newSession(new AcpSchema.NewSessionRequest(args[2],List.of())).sessionId();
            String b=client.newSession(new AcpSchema.NewSessionRequest(args[2],List.of())).sessionId();
            check(!a.equals(b),"SESSION_IDENTITY");
            expectProtocol(()->prompt(client,a," "));
            results.add(result("first",a,prompt(client,a,"A:first")));
            results.add(result("other",b,prompt(client,b,"B:first")));
            results.add(result("followup",a,prompt(client,a,"A:followup")));
            var firstRepeat=prompt(client,a,"A:repeat"); var secondRepeat=prompt(client,a,"A:repeat");
            check(!firstRepeat.meta().get("longo.runId").equals(secondRepeat.meta().get("longo.runId")),"NEW_INVOCATIONS_ARE_NOT_PERMANENTLY_DEDUPED");
            results.add(result("repeat1",a,firstRepeat));results.add(result("repeat2",a,secondRepeat));
            var held=CompletableFuture.supplyAsync(()->prompt(client,a,"A:cancel"));
            marker(evidence.resolve("provider-cancel-entered"));client.cancel(new AcpSchema.CancelNotification(a));
            var cancelled=held.get(15,TimeUnit.SECONDS);check(cancelled.stopReason()==AcpSchema.StopReason.CANCELLED,"PROVIDER_CANCEL_RESPONSE");
            check("FAILED".equals(cancelled.meta().get("longo.termination"))&&"model.cancelled-outcome-unknown".equals(cancelled.meta().get("longo.reasonCode"))&&"UNKNOWN".equals(cancelled.meta().get("longo.providerOutcome")),"UNKNOWN_FACT_PRESERVED");
            results.add(result("cancel-provider",a,cancelled));
            var read=CompletableFuture.supplyAsync(()->prompt(client,a,"A:cancel-read"));
            marker(evidence.resolve("tool-entered"));client.cancel(new AcpSchema.CancelNotification(a));
            var readCancelled=read.get(15,TimeUnit.SECONDS);check(readCancelled.stopReason()==AcpSchema.StopReason.CANCELLED,"READ_CANCEL_RESPONSE");
            results.add(result("cancel-read",a,readCancelled));
            var closing=CompletableFuture.supplyAsync(()->prompt(client,b,"B:close"));
            marker(evidence.resolve("provider-close-entered"));client.closeSession(new AcpSchema.CloseSessionRequest(b));
            var closeResult=closing.get(15,TimeUnit.SECONDS);check(closeResult.stopReason()==AcpSchema.StopReason.CANCELLED,"CLOSE_CANCEL_RESPONSE");results.add(result("close-active",b,closeResult));
            expectProtocol(()->prompt(client,b,"closed"));
            String c=client.newSession(new AcpSchema.NewSessionRequest(args[2],List.of())).sessionId();
            results.add(result("capacity-reused",c,prompt(client,c,"C:first")));
            client.closeSession(new AcpSchema.CloseSessionRequest(a));client.closeSession(new AcpSchema.CloseSessionRequest(c));
            check(updates.size()==6,"ORIGINAL_COMMITTED_UPDATES");
            for(var item:results)if(!item.get("case").toString().startsWith("cancel")&&!item.get("case").equals("close-active"))check(item.get("stopReason").equals("end_turn"),"SUCCESS_STOP_REASON");
        }finally{Files.write(evidence.resolve("client-stderr.json"),JSON.writeValueAsBytes(stderr));}
        marker(evidence.resolve("host-result.json"));
        var host=JSON.readTree(Files.readAllBytes(evidence.resolve("host-result.json")));check(host.path("finished").asBoolean()&&host.path("operationsEmpty").asBoolean(),"HOST_DRAIN");
        long pid=host.path("pid").asLong();long end=System.nanoTime()+TimeUnit.SECONDS.toNanos(3);
        while(ProcessHandle.of(pid).map(ProcessHandle::isAlive).orElse(false)&&System.nanoTime()<end)Thread.sleep(5);
        check(!ProcessHandle.of(pid).map(ProcessHandle::isAlive).orElse(false),"CHILD_PROCESS_EXIT");
        check(host.path("creates").asInt()==3&&host.path("submits").asInt()==9&&host.path("releases").asInt()==3,"ORIGINAL_COUNTS");
        Files.write(evidence.resolve("client-result.json"),JSON.writeValueAsBytes(Map.of("passed",true,"wireVersion",1,"sdkVersion","0.80.0","hostExited",true,"results",results,"updates",updates)));
    }
    static AcpSchema.PromptResponse prompt(AcpSyncClient client,String session,String text){return client.prompt(new AcpSchema.PromptRequest(session,List.of(new AcpSchema.TextContent(text))));}
    static Map<String,Object> result(String name,String session,AcpSchema.PromptResponse response){return Map.of("case",name,"sessionId",session,"stopReason",response.stopReason().toString(),"meta",response.meta());}
    static void marker(Path path)throws Exception{long end=System.nanoTime()+TimeUnit.SECONDS.toNanos(12);while(!Files.isRegularFile(path)&&System.nanoTime()<end)Thread.sleep(5);check(Files.isRegularFile(path),"MISSING_MARKER_"+path.getFileName());}
    static void expectProtocol(Runnable action){try{action.run();throw new IllegalStateException("UNSUPPORTED_ACCEPTED");}catch(AcpError expected){ }}
    static void check(boolean condition,String code){if(!condition)throw new IllegalStateException(code);}
}
