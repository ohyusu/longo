package example.contextoperation;
import io.github.ohyusu.longo.api.wire.CommandIntentInput;
import static example.contextoperation.OperationFixture.*;
import io.github.ohyusu.longo.client.*;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.nio.file.*;
import java.time.Duration;
import java.util.Set;
/** Actual public HTTP consumer for an independently assembled host. No in-process runtime replacement. */
public final class ContextHttpMain {
    private ContextHttpMain(){}
    public static void main(String[] args){try{
        require(args.length==2,"CONFIG_AND_RESULT_REQUIRED");var config=JSON.readTree(read(Path.of(args[0]),65536));fields(config,Set.of("schema","sessionBaseUri","credentialFile","issuerId","subjectId","summaryPolicyId","controlDirectory"));require(text(config,"schema").equals("example.context-operation-http/1"),"CONFIG_SCHEMA");
        String credential=new String(read(Path.of(text(config,"credentialFile")),16384),StandardCharsets.UTF_8).strip();Path result=Path.of(args[1]);Path evidence=result.resolveSibling("evidence");
        var actor=new CommandIntentInput.IntentActor(text(config,"issuerId"),text(config,"subjectId"),CommandIntentInput.ActorKind.SERVICE);
        var materials=new SessionClient(URI.create(text(config,"sessionBaseUri")),()->credential,actor,Duration.ofSeconds(20));
        try(var client=AgentClient.open(ClientOptions.of(URI.create(text(config,"sessionBaseUri")),()->credential,text(config,"issuerId"),text(config,"subjectId"),ClientOptions.ActorKind.SERVICE,Duration.ofSeconds(20),4194304,1048576))){write(result,ContextScenario.run(client,text(config,"summaryPolicyId"),Path.of(text(config,"controlDirectory")),evidence,materials::material));}
    }catch(Exception failure){System.err.println("CONTEXT_CONSUMER_FAILED:"+failure.getClass().getSimpleName()+":"+failure.getMessage());System.exit(1);}}
}
