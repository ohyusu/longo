package example.managedchild;

import io.github.ohyusu.longo.api.Agent;
import io.github.ohyusu.longo.api.Tool;
import io.github.ohyusu.longo.api.model.ModelCapabilities;
import io.github.ohyusu.longo.api.tool.EffectKind;
import io.github.ohyusu.longo.api.tool.ToolSpec;
import io.github.ohyusu.longo.service.application.ManagedApplicationFactory;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.time.Duration;
import java.util.*;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

/** Application-owned original READ declaration, before first-party Child collection is attached. */
public final class ChildApplicationFactory implements ManagedApplicationFactory {
    static final JsonMapper JSON=JsonMapper.builder().build();
    static final Credential CREDENTIAL=new Credential("child-peer","model");
    private final Path entries;
    public ChildApplicationFactory(Path entries){this.entries=Objects.requireNonNull(entries);}
    public String definitionSchema(){return "example.managed-child-definition/1";}
    public Description describe(byte[] original){
        JsonNode value=read(original);
        String role=text(value,"role"),endpoint=text(value,"endpoint");
        var spec=ToolSpec.builder("read_original").description("Read the original published fixture declaration.")
                .inputSchema("{\"type\":\"object\",\"properties\":{},\"additionalProperties\":false}")
                .outputSchema("{\"type\":\"object\",\"properties\":{\"text\":{\"type\":\"string\"}},\"required\":[\"text\"],\"additionalProperties\":false}").build();
        return new Description("managed-child-"+role,"v1",role.equals("parent")?"Complete the original parent task using the exact original required child deliveries.":"Answer only the original child goal.",
                new Model("controlled-child-http","controlled-child-http:1","fixture",ControlledChildModel.class,URI.create(endpoint),"owned-loopback","child-account",CREDENTIAL,Duration.ofSeconds(55),ModelCapabilities.toolCallingModel()),
                List.of(new ReadTool(spec,Duration.ofSeconds(5),"fixture-definition")),List.of(new Resource("fixture-definition","Exact original public fixture declaration")),Map.of(),Map.of("role",role),Optional.empty());
    }
    public Instance open(byte[] original,Credentials credentials){
        var description=describe(original);ControlledChildModel model=null;
        try{
            model=new ControlledChildModel(description.model().endpoint(),credentials.resolve(CREDENTIAL),entries);
            var originalTool=new Tool(description.tools().get(0).spec(),EffectKind.READ_ONLY,description.tools().get(0).timeout(),(invocation,context)->{throw new AssertionError("First Child chain must not invoke the unused original READ tool");});
            var agent=Agent.builder().id(description.agentId()).version(description.version()).instructions(description.instructions()).model(model).tools(List.of(originalTool)).modelOptions(description.modelOptions()).metadata(description.metadata()).build();
            return new Instance(agent,model);
        }catch(Exception failure){if(model!=null)try{model.close();}catch(Exception close){failure.addSuppressed(close);}throw new IllegalStateException("Controlled child application unavailable",failure);}
    }
    static JsonNode read(byte[] original){
        if(original.length==0||original.length>65536)throw new IllegalArgumentException("Exact bounded definition required");
        JsonNode value=JSON.readTree(original);if(!value.propertyNames().equals(Set.of("schema","role","endpoint"))||!text(value,"schema").equals("example.managed-child-definition/1")||!Set.of("parent","target").contains(text(value,"role")))throw new IllegalArgumentException("Exact definition shape");
        URI uri=URI.create(text(value,"endpoint"));if(!"http".equals(uri.getScheme())||!Set.of("127.0.0.1","localhost").contains(uri.getHost())||uri.getRawUserInfo()!=null||uri.getRawQuery()!=null||uri.getRawFragment()!=null||!"/generate".equals(uri.getPath()))throw new IllegalArgumentException("Owned exact peer required");return value;
    }
    static String text(JsonNode value,String key){JsonNode part=value.get(key);if(part==null||!part.isString()||part.stringValue().isBlank())throw new IllegalArgumentException("Text required: "+key);return part.stringValue();}
}
