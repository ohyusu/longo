package io.github.ohyusu.longo.service.application;

import io.github.ohyusu.longo.api.Agent;
import io.github.ohyusu.longo.api.Tool;
import io.github.ohyusu.longo.api.model.*;
import io.github.ohyusu.longo.api.tool.*;
import io.github.ohyusu.longo.durable.child.DurableChildCollectBinding;
import java.net.URI;
import java.time.Duration;
import java.util.*;
import java.util.concurrent.CompletionStage;
import java.util.function.Consumer;
import org.junit.jupiter.api.Test;
import static io.github.ohyusu.longo.service.application.ManagedApplicationFactory.*;
import static org.junit.jupiter.api.Assertions.*;

class ApplicationChildrenPublicationTest {
    static final Duration WINDOW=Duration.ofSeconds(10);
    static final String SCHEMA="{\"type\":\"object\"}";
    static final class Model implements AgentModel {
        public String id(){return "child-author-model";}
        public ModelCapabilities capabilities(){return new ModelCapabilities(true,true);}
        public CompletionStage<ModelResponse> generate(ModelRequest r,ModelCallContext c,Consumer<ModelStreamEvent> s){throw new AssertionError("Author must not invoke model");}
    }
    static Description description(int count,String firstName,String firstResource){
        var tools=new ArrayList<ReadTool>();var resources=new ArrayList<Resource>();
        for(int i=0;i<count;i++){String resource=i==0?firstResource:"resource-"+i;String name=i==0?firstName:"read_"+i;
            resources.add(new Resource(resource,"Original resource "+i));tools.add(new ReadTool(ToolSpec.builder(name).description("Original read "+i).inputSchema(SCHEMA).outputSchema(SCHEMA).build(),WINDOW,resource));}
        return new Description("child-author","v1"," exact original instructions ",new ManagedApplicationFactory.Model("controlled","child-author-model","model",Model.class,URI.create("http://127.0.0.1/generate"),"endpoint","account",new Credential("fixture","model"),WINDOW,new ModelCapabilities(true,true)),tools,resources,Map.of("option","original"),Map.of("tag","original"),Optional.of(JsonOutputSchema.of("answer",SCHEMA)));
    }
    static Agent agent(Description d){
        var b=Agent.builder().id(d.agentId()).version(d.version()).instructions(d.instructions()).model(new Model()).modelOptions(d.modelOptions()).metadata(d.metadata());
        d.outputSchema().ifPresent(b::outputSchema);b.tools(d.tools().stream().map(t->new Tool(t.spec(),EffectKind.READ_ONLY,t.timeout(),(call,context)->{throw new AssertionError("Author must not invoke tool");})).toList());return b.build();
    }
    @Test void verifiesCompleteOriginalBeforeAttachingExactFirstPartyTool(){
        var d=description(1,"read","original");var original=agent(d);var next=ApplicationPublication.augmentChildren(d,original);
        assertEquals(1,original.tools().size());assertEquals(2,next.tools().size());assertSame(original.tools().get(0),next.tools().get(0));assertSame(DurableChildCollectBinding.tool(),next.tools().get(1));
        assertSame(original.model(),next.model());assertEquals(original.id(),next.id());assertEquals(original.version(),next.version());assertEquals(original.instructions(),next.instructions());assertEquals(original.modelOptions(),next.modelOptions());assertEquals(original.metadata(),next.metadata());assertEquals(original.outputSchema(),next.outputSchema());
        var binding=DurableChildCollectBinding.create(next,"a".repeat(64));assertTrue(DurableChildCollectBinding.isCollect(binding));assertEquals("harness.agent:child-author",binding.tool().provider().id());
    }
    @Test void rejectsBothFactoryOwnedReservedToolNames(){for(String name:List.of("child_submit","child_collect")){var d=description(1,name,"original");assertThrows(IllegalArgumentException.class,()->ApplicationPublication.augmentChildren(d,agent(d)));}}
    @Test void rejectsFactoryOwnedChildResource(){var d=description(1,"read",DurableChildCollectBinding.RESOURCE);assertThrows(IllegalArgumentException.class,()->ApplicationPublication.augmentChildren(d,agent(d)));}
    @Test void reservesOneSlotWithinTheExistingSixteenToolAndResourceBound(){var d=description(15,"read","original");assertEquals(16,ApplicationPublication.augmentChildren(d,agent(d)).tools().size());var full=description(16,"read","original");assertThrows(IllegalArgumentException.class,()->ApplicationPublication.augmentChildren(full,agent(full)));}
    @Test void doesNotHideOriginalAgentMismatchBehindCollectionAugmentation(){var d=description(1,"read","original");var source=agent(d);var changed=Agent.builder().id(source.id().value()).version(source.version()).instructions(source.instructions()).model(source.model()).modelOptions(source.modelOptions()).metadata(Map.of("tag","changed")).tools(source.tools());source.outputSchema().ifPresent(changed::outputSchema);assertThrows(IllegalArgumentException.class,()->ApplicationPublication.augmentChildren(d,changed.build()));}
    @Test void reservedJavaHandlersCannotExecuteOrWait(){var tool=DurableChildCollectBinding.tool();assertThrows(IllegalStateException.class,()->tool.handler().execute(null,null));assertTrue(tool.spec().outputJsonSchema().orElseThrow().contains("cfa.child-delivery/1"));}
}
