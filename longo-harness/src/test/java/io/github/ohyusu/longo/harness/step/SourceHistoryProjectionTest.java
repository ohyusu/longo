package io.github.ohyusu.longo.harness.step;
import io.github.ohyusu.longo.api.identity.*;
import io.github.ohyusu.longo.api.message.*;
import io.github.ohyusu.longo.api.session.*;
import io.github.ohyusu.longo.api.tool.*;
import java.util.*;
import java.util.stream.IntStream;
import org.junit.jupiter.api.Test;
import static org.assertj.core.api.Assertions.*;

class SourceHistoryProjectionTest {
    static final String DIGEST="sha256:"+"a".repeat(64);
    static final MemoryClaimVersion CLAIM=new MemoryClaimVersion(new MemoryClaimRef(new MemoryScopeRef("memory"),CommandRef.of("scope","claim")),1,DIGEST);
    static AgentMessage system(){return AgentMessage.system(MessageId.of("system"),"runtime");}
    static AgentMessage user(){return AgentMessage.user(MessageId.of("user"),"original independent input");}
    static AgentMessage assistant(String id){return AgentMessage.assistant(MessageId.of(id),"derived text",List.of());}
    static MessageSourceLineage lineage(AgentMessage m,boolean current,boolean safe){return new MessageSourceLineage(m.id(),SourceMessageDigests.messageDigest(m),DIGEST,List.of(CLAIM),current,safe);}
    @Test void invalidDerivedHistoryIsPurelyDeletedWhileOriginalUserAndJournalListRemain() {
        var a=assistant("a");var b=assistant("b");var input=user();var original=List.of(system(),input,a,b);
        var result=SourceHistoryProjection.project(original,List.of(lineage(a,false,true),lineage(b,false,true)));
        assertThat(result.conversation()).containsExactly(system(),input);assertThat(original).containsExactly(system(),input,a,b);
        assertThat(result.omitted()).extracting(OmittedSourceMessage::messageId).containsExactly(a.id(),b.id());
        assertThat(result.history()).isEmpty();
    }
    @Test void noneRecallDoesNotDropCurrentHistoryLineage() {
        var a=assistant("a");var fact=lineage(a,true,true);
        var projected=SourceHistoryProjection.project(List.of(system(),user(),a),List.of(fact));
        assertThat(projected.history()).containsExactly(fact);assertThat(projected.history().get(0).claims()).containsExactly(CLAIM);
    }
    @Test void changedBytesOrSameTextWithNewIdCannotReuseOriginalLineage() {
        var a=assistant("a");var altered=AgentMessage.assistant(a.id(),"changed",List.of());
        assertThatThrownBy(()->SourceHistoryProjection.project(List.of(user(),altered),List.of(lineage(a,true,true)))).isInstanceOf(StepMaterializationException.class);
        assertThatThrownBy(()->SourceHistoryProjection.project(List.of(user(),assistant("renamed")),List.of(lineage(a,true,true)))).isInstanceOf(StepMaterializationException.class);
    }
    @Test void completeSettledReadGroupIsRemovedTogether() {
        var call=new ToolCall(ToolCallId.of("read-call"),"read","{}");
        var intent=AgentMessage.assistant(MessageId.of("intent"),"",List.of(call));
        var result=AgentMessage.tool(MessageId.of("result"),call.id(),"value",ToolResultFact.from("read",ToolResult.success("value")),Map.of());
        var projected=SourceHistoryProjection.project(List.of(system(),user(),intent,result),List.of(lineage(intent,false,true),lineage(result,true,true)));
        assertThat(projected.conversation()).containsExactly(system(),user());assertThat(projected.omitted()).hasSize(2);
    }
    @Test void unknownUnsafeOrUnsettledEffectsCannotBeRemoved() {
        var call=new ToolCall(ToolCallId.of("call"),"write","{}");var intent=AgentMessage.assistant(MessageId.of("intent"),"",List.of(call));
        var unknown=AgentMessage.tool(MessageId.of("unknown"),call.id(),"uncertain",new ToolResultFact("write",ToolResult.Outcome.UNKNOWN,ToolResult.Disposition.STOP,"UNKNOWN"),Map.of());
        assertThatThrownBy(()->SourceHistoryProjection.project(List.of(user(),intent),List.of(lineage(intent,false,true)))).isInstanceOf(StepMaterializationException.class);
        assertThatThrownBy(()->SourceHistoryProjection.project(List.of(user(),intent,unknown),List.of(lineage(intent,false,true),lineage(unknown,false,true)))).isInstanceOf(StepMaterializationException.class);
        assertThatThrownBy(()->SourceHistoryProjection.project(List.of(user(),assistant("a")),List.of(lineage(assistant("a"),false,false)))).isInstanceOf(StepMaterializationException.class);
    }
    @Test void cannotDeleteOriginalUserOrTreatUnprovenAssistantAsIndependent() {
        var input=user();
        assertThatThrownBy(()->SourceHistoryProjection.project(List.of(input),List.of(lineage(input,false,true)))).isInstanceOf(StepMaterializationException.class);
        assertThatThrownBy(()->SourceHistoryProjection.project(List.of(input,assistant("a")),List.of())).isInstanceOf(StepMaterializationException.class);
    }
    @Test void totalSourceClosureBoundRejectsRatherThanTruncates() {
        var sources=IntStream.range(0,257).mapToObj(i->new MemorySourceBinding(new MemorySourceRef.SubmissionSource(SessionRef.of("scope","s"+i),CommandRef.of("scope","input"+i)),DIGEST,1,MemorySourceBinding.Origin.USER_INPUT,List.of())).toList();
        assertThatThrownBy(()->new StepSourceEvidence(List.of(CLAIM),sources,List.of(),List.of())).isInstanceOf(IllegalArgumentException.class);
        assertThat(new StepSourceEvidence(List.of(CLAIM),sources.subList(0,256),List.of(),List.of()).sources()).hasSize(256);
    }
}
