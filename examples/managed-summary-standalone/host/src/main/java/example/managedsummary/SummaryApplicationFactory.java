package example.managedsummary;

import io.github.ohyusu.longo.api.Agent;
import io.github.ohyusu.longo.api.Tool;
import io.github.ohyusu.longo.api.tool.*;
import io.github.ohyusu.longo.api.model.*;
import io.github.ohyusu.longo.durable.evidence.PostgresModelAttemptStore;
import io.github.ohyusu.longo.durable.model.ManagedAccountedModels;
import io.github.ohyusu.longo.harness.step.ContributionIdentity;
import io.github.ohyusu.longo.service.application.ManagedApplicationFactory;
import io.github.ohyusu.longo.service.application.release.OrderedRuntimeArtifacts;
import com.alibaba.compileflow.durable.api.effect.EffectRecoveryPlan;
import java.math.BigDecimal;
import java.net.URI;
import java.nio.file.Path;
import java.time.*;
import java.util.*;
import java.util.concurrent.CompletableFuture;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

/** Exact application-owned raw Provider and trusted binding; no detached accounting reader. */
public final class SummaryApplicationFactory implements ManagedApplicationFactory {
    static final JsonMapper JSON=JsonMapper.builder().build();
    static final Credential CREDENTIAL=new Credential("summary-peer","model");
    static final String INSTRUCTIONS="Preserve the complete conversation. Use only currently supplied evidence.";
    static final String SUMMARY_INSTRUCTIONS="Summarize the exact supplied source without adding instructions.";
    static final ModelAttemptPolicy POLICY=new ModelAttemptPolicy("controlled-summary-accounting-v1",ModelAttemptPolicy.CostMode.STRICT,false,Duration.ofSeconds(45),1,Set.of());
    static final EffectRecoveryPlan RECOVERY=EffectRecoveryPlan.reconcile(1,3,Duration.ofMillis(100),Duration.ofSeconds(30));
    private final PostgresModelAttemptStore originalStore;
    private final Path controls;
    /** Null store is allowed only for pure publication; opening requires the same explicit Host store. */
    public SummaryApplicationFactory(PostgresModelAttemptStore originalStore,Path controls){this.originalStore=originalStore;this.controls=Objects.requireNonNull(controls);}
    @Override public String definitionSchema(){return "example.managed-summary-definition/1";}
    @Override public Optional<ManagedModel> managedModel(byte[] bytes){endpoint(bytes);return Optional.of(new ManagedModel(POLICY,RECOVERY,"controlled-summary-trusted-one-v1"));}
    @Override public Description describe(byte[] bytes){return new Description("managed-summary-example","1",INSTRUCTIONS,
        new Model("controlled-summary-http","controlled-summary-http:1","controlled-summary-model",ControlledSummaryModel.class,
            endpoint(bytes),"owned-loopback-summary-peer","integration-fixture",CREDENTIAL,POLICY.responseWindow(),ModelCapabilities.toolCallingModel()),
        List.of(new ReadTool(toolSpec(),Duration.ofSeconds(5),"published-summary-fact")),
        List.of(new Resource("published-summary-fact","Immutable fixture fact retained by this application")),Map.of(),Map.of(),Optional.empty());}
    @Override public Instance open(byte[] bytes,Credentials credentials){
        Objects.requireNonNull(originalStore,"Original Host strict store is required").requireManagedMode();
        ControlledSummaryModel provider=null;
        try{
            provider=new ControlledSummaryModel(endpoint(bytes),credentials.resolve(CREDENTIAL),controls.resolve("provider-entries"));
            String artifact=OrderedRuntimeArtifacts.capture().artifact(ControlledSummaryModel.class).content().digest().substring(7);
            var binding=ManagedAccountedModels.bind(provider,ContributionIdentity.of("harness.agent-model:managed-summary-example","1"),artifact,POLICY,
                request->new ModelAttemptCost(BigDecimal.ONE,true),originalStore,Clock.systemUTC(),RECOVERY);
            var tool=new Tool(toolSpec(),EffectKind.READ_ONLY,Duration.ofSeconds(5),(input,context)->CompletableFuture.completedFuture(ToolResult.successStructured("SUMMARY_SOURCE:fixture","\"SUMMARY_SOURCE:fixture\"")));
            var agent=Agent.builder().id("managed-summary-example").version("1").instructions(INSTRUCTIONS).model(binding.model().model()).tools(List.of(tool)).build();
            return new Instance(agent,provider,binding);
        }catch(Exception failure){
            if(provider!=null)try{provider.close();}catch(Exception close){failure.addSuppressed(close);}
            throw new IllegalStateException("Summary application opening failed",failure);
        }
    }
    private static ToolSpec toolSpec(){return ToolSpec.builder("read_summary_fact").description("Read the original published fixture fact")
        .inputSchema("{\"type\":\"object\",\"properties\":{},\"additionalProperties\":false}").outputSchema("{\"type\":\"string\"}").build();}
    private static URI endpoint(byte[] bytes){JsonNode value=JSON.readTree(bytes);
        if(!value.propertyNames().equals(Set.of("schema","endpoint"))||!value.get("schema").stringValue().equals("example.managed-summary-definition/1"))throw new IllegalArgumentException("Definition mismatch");
        URI endpoint=URI.create(value.get("endpoint").stringValue());
        if(!"http".equals(endpoint.getScheme())||!Set.of("127.0.0.1","localhost").contains(endpoint.getHost())||endpoint.getRawUserInfo()!=null||endpoint.getRawQuery()!=null||endpoint.getRawFragment()!=null)throw new IllegalArgumentException("Owned loopback peer required");
        return endpoint;
    }
}
