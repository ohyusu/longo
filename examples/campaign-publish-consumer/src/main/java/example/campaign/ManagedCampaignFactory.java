package example.campaign;

import io.github.ohyusu.longo.api.Agent;
import io.github.ohyusu.longo.api.identity.*;
import io.github.ohyusu.longo.api.message.*;
import io.github.ohyusu.longo.api.model.*;
import io.github.ohyusu.longo.api.tool.*;
import io.github.ohyusu.longo.api.wire.InternalMaterialCodec;
import io.github.ohyusu.longo.durable.business.ManagedBusinessAdapter;
import io.github.ohyusu.longo.durable.material.TargetResource;
import io.github.ohyusu.longo.service.application.ManagedApplicationFactory;
import java.net.URI;
import java.time.Duration;
import java.util.*;
import java.util.concurrent.*;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.Consumer;

/** Ordinary business implementation using the same public READ/WRITE author and borrowed enterprise resources. */
public final class ManagedCampaignFactory implements ManagedApplicationFactory {
    static final String SCHEMA = "example.managed-campaign-definition/1";
    static final String MODEL_ID = "controlled-managed-campaign-v1";
    static final String TOOL = "publishCampaign", READ_TOOL = "readCampaign";
    static final String OUTPUT_SCHEMA = "{\"type\":\"object\"}";
    static final Credential MODEL_CREDENTIAL = new Credential("campaign-fixture-credentials", "controlled-model");
    static final Credential TARGET_CREDENTIAL = new Credential("campaign-fixture-credentials", "owned-pg-target");
    private final CampaignTarget target;
    private final ManagedCampaignAdapter adapter;
    private final TargetResource resource;
    private final boolean allowPlanning;
    final AtomicInteger modelCalls = new AtomicInteger(), readCalls = new AtomicInteger();

    public ManagedCampaignFactory(CampaignTarget target, ManagedCampaignAdapter adapter, TargetResource resource, boolean allowPlanning) {
        this.target = Objects.requireNonNull(target); this.adapter = Objects.requireNonNull(adapter);
        this.resource = Objects.requireNonNull(resource); this.allowPlanning = allowPlanning;
    }
    public String definitionSchema() { return SCHEMA; }
    static byte[] definition(String scope, String campaign, String key, String input) {
        return InternalMaterialCodec.encode(Map.of("schema", SCHEMA, "scope", scope, "campaignId", campaign,
                "businessKey", key, "input", input), 65536).bytes();
    }
    private static Map<String,String> definition(byte[] bytes) {
        var fields = io.github.ohyusu.longo.protocol.json.StrictJsonReader.read(bytes,65536).root().members();
        if (!fields.keySet().equals(Set.of("schema","scope","campaignId","businessKey","input"))) throw new IllegalArgumentException("Exact campaign definition required");
        var result = new TreeMap<String,String>();
        fields.forEach((key,value) -> {
            if (!(value instanceof io.github.ohyusu.longo.protocol.json.RawJsonValue.StringValue text))
                throw new IllegalArgumentException("Campaign definition fields must be exact strings");
            result.put(key,text.value());
        });
        if (!SCHEMA.equals(result.get("schema"))) throw new IllegalArgumentException("Unsupported campaign definition");
        return Map.copyOf(result);
    }

    @Override public Description describe(byte[] bytes) {
        var value = definition(bytes);
        var online = new OnlineResource("CAMPAIGN","owned-campaign-postgres","owned-campaign-target","campaign",
                value.get("campaignId"),TARGET_CREDENTIAL);
        var read = new ReadTool(ToolSpec.builder(READ_TOOL).description("Read the exact bound campaign draft")
                .inputSchema("{\"type\":\"object\",\"additionalProperties\":false,\"properties\":{}}")
                .outputSchema(OUTPUT_SCHEMA).build(),Duration.ofSeconds(20),"campaign-read");
        var write = new BusinessWrite(ToolSpec.builder(TOOL).description("Publish the exact versioned campaign draft")
                .inputSchema(CampaignConsumer.INPUT_SCHEMA).outputSchema(OUTPUT_SCHEMA).build(),
                Duration.ofSeconds(30),"campaign-write",value.get("scope"),ManagedCampaignAdapter.class);
        return new Description("managed-campaign-consumer","1","Read the original campaign draft, request exact publication: "+value.get("input"),
                new Model("controlled-fixture",MODEL_ID,"fixture-model",ControlledModel.class,URI.create("http://127.0.0.1:1"),
                        "controlled-campaign-model","no-paid-account",MODEL_CREDENTIAL,Duration.ofSeconds(20),ModelCapabilities.toolCallingModel()),
                List.of(read),List.of(Resource.online("campaign-read","Original draft read",online),
                        Resource.online("campaign-write","Conditional publication and permanent receipt",online)),
                Map.of(),Map.of(),Optional.empty(),List.of(write));
    }
    @Override public Instance open(byte[] bytes, Credentials credentials) {
        var definition = definition(bytes);
        if (!target.scope.equals(definition.get("scope")) || !target.campaignId.equals(definition.get("campaignId"))
                || !target.businessKey.equals(definition.get("businessKey"))) throw new IllegalArgumentException("Original campaign binding required");
        var description = describe(bytes);
        var agent = Agent.builder().id(description.agentId()).version(description.version()).instructions(description.instructions())
                .model(new ControlledModel(allowPlanning,definition.get("input"),modelCalls))
                .tools(List.of(ManagedApplicationFactory.onlineTool(description.tools().get(0)),
                        ManagedApplicationFactory.businessTool(description.businessWrites().get(0)))).build();
        return new Instance(agent, () -> {}, Map.of(READ_TOOL,this::read),Map.<String,ManagedBusinessAdapter>of(TOOL,adapter));
    }
    private ToolResult read(OnlineReadRequest original, ToolExecutionContext execution) {
        if (!resource.equals(original.resource()) || !original.invocation().toolName().equals(READ_TOOL)
                || !original.invocation().input().raw().equals("{}")) throw new IllegalArgumentException("Exact original READ required");
        if (!java.time.Instant.now().isBefore(execution.deadline()) || execution.cancellationToken().isCancellationRequested())
            return ToolResult.terminalFailure("campaign.read_cancelled","Campaign read stopped before target access");
        readCalls.incrementAndGet();
        try (var c=target.database.getConnection(); var q=c.prepareStatement(
                "SELECT revision,state,content_digest,content_text FROM campaign_draft WHERE scope=? AND campaign_id=?")) {
            q.setQueryTimeout(5); q.setString(1,target.scope); q.setString(2,target.campaignId);
            try (var rows=q.executeQuery()) {
                if (!rows.next()) throw new IllegalStateException("Original campaign missing");
                var value=Map.<String,Object>of("campaignId",target.campaignId,"revision",Long.toString(rows.getLong(1)),
                        "state",rows.getString(2),"contentDigest",rows.getString(3),"content",rows.getString(4));
                if (rows.next()) throw new IllegalStateException("Ambiguous original campaign");
                return ToolResult.successJson(CampaignConsumer.JSON.writeValueAsString(value));
            }
        } catch (java.sql.SQLException failure) { throw new IllegalStateException("Campaign read unavailable",failure); }
    }

    /** A no-network fixture model; retained Tool observations alone select subsequent stages. */
    public static final class ControlledModel implements AgentModel {
        private final boolean allowPlanning; private final String input; private final AtomicInteger calls;
        ControlledModel(boolean allowPlanning,String input,AtomicInteger calls) {
            this.allowPlanning=allowPlanning;this.input=input;this.calls=calls;
        }
        public String id(){return MODEL_ID;}
        public ModelCapabilities capabilities(){return ModelCapabilities.toolCallingModel();}
        public CompletionStage<ModelResponse> generate(ModelRequest request,ModelCallContext context,Consumer<ModelStreamEvent> sink) {
            int count=calls.incrementAndGet();
            long observed=request.messages().stream().filter(message->message.role()==MessageRole.TOOL).count();
            if (observed>2 || observed<2&&!allowPlanning) throw new AssertionError("Historical READ or WRITE proposal must never be replayed");
            AgentMessage result;
            if (observed==2) result=AgentMessage.assistant(MessageId.of("campaign-final-"+context.runId().value()),"The original campaign receipt was observed.",List.of());
            else result=AgentMessage.assistant(MessageId.of("campaign-proposal-"+context.runId().value()+"-"+count),"",
                    List.of(new ToolCall(ToolCallId.of(observed==0?"campaign-read-call":"campaign-write-call"),observed==0?READ_TOOL:TOOL,observed==0?"{}":input)));
            return CompletableFuture.completedFuture(ModelResponse.completed(result));
        }
    }
}
