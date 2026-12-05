package io.github.ohyusu.longo.harness.step;
import io.github.ohyusu.longo.api.identity.*;
import io.github.ohyusu.longo.api.message.*;
import io.github.ohyusu.longo.api.tool.ToolResult;
import io.github.ohyusu.longo.core.causal.AgentTranscript;
import java.util.*;

/** Deterministic deletion of invalid derived history. It never rewrites the journal,
 * original USER input, or any retained message. Only the owner may supply lineage. @hidden */
public final class SourceHistoryProjection {
    private SourceHistoryProjection() {}
    /**
     * Immutable projected history and the owner facts retained for its inclusions and omissions.
     */
    public record Result(List<AgentMessage> conversation,List<MessageSourceLineage> history,List<OmittedSourceMessage> omitted) {
        /**
         * Copies a projection result without rewriting any message.
         *
         * @param conversation retained original messages in their original order
         * @param history lineage of retained messages
         * @param omitted payload-free facts identifying omitted original messages
         */
        public Result {conversation=List.copyOf(conversation);history=List.copyOf(history);omitted=List.copyOf(omitted);}
    }
    /**
     * Removes invalid derived history only when exact owner lineage proves the omission safe.
     * A Tool intention and its results are treated as a complete group. Original USER and
     * SYSTEM input, unsettled groups, and UNKNOWN Tool effects cannot be hidden by this projection.
     *
     * @param conversation original conversation of at most 65536 messages
     * @param lineage owner-supplied exact lineage of at most 65536 messages
     * @return the retained original messages with their lineage and explicit omission facts
     * @throws StepMaterializationException if identities, lineage, group closure, or effect-safety checks fail
     */
    public static Result project(List<AgentMessage> conversation,List<MessageSourceLineage> lineage) {
        if(conversation.size()>65536||lineage.size()>65536)throw failure("History bound");
        Map<MessageId,MessageSourceLineage> facts=new LinkedHashMap<>();
        for(var fact:lineage) if(facts.putIfAbsent(fact.messageId(),fact)!=null)throw failure("Duplicate lineage identity");
        Map<MessageId,AgentMessage> messages=new LinkedHashMap<>();
        Map<ToolCallId,AgentMessage> calls=new HashMap<>(),results=new HashMap<>();
        Set<MessageId> remove=new HashSet<>();
        for(var m:conversation){
            if(messages.putIfAbsent(m.id(),m)!=null)throw failure("Duplicate message identity");
            var fact=facts.get(m.id());
            if(fact!=null && !SourceMessageDigests.messageDigest(m).equals(fact.messageDigest()))throw failure("Message changed since source proof");
            if(fact==null && (m.role()==MessageRole.ASSISTANT||m.role()==MessageRole.TOOL))throw failure("Derived history has no owned lineage");
            if(fact!=null&&!fact.current())remove.add(m.id());
            for(var c:m.toolCalls())if(calls.putIfAbsent(c.id(),m)!=null)throw failure("Duplicate ToolCall identity");
            m.inResponseTo().ifPresent(id->{if(results.putIfAbsent(id,m)!=null)throw failure("Duplicate ToolResult identity");});
        }
        if(!messages.keySet().containsAll(facts.keySet()))throw failure("Lineage outside actual history");
        boolean changed;
        do {
            changed=false;
            for(var id:new ArrayList<>(remove)){
                var m=messages.get(id);
                if(m.inResponseTo().isPresent()){
                    var intent=calls.get(m.inResponseTo().orElseThrow());
                    if(intent==null)throw failure("ToolResult has no original intent");
                    changed|=remove.add(intent.id());
                }
                for(var c:m.toolCalls()){
                    var result=results.get(c.id());if(result==null)throw failure("Unsettled Tool group cannot be omitted");
                    changed|=remove.add(result.id());
                }
            }
        }while(changed);
        List<AgentMessage> retained=new ArrayList<>();List<MessageSourceLineage> kept=new ArrayList<>();List<OmittedSourceMessage> omitted=new ArrayList<>();
        for(var m:conversation){
            var fact=facts.get(m.id());
            if(remove.contains(m.id())){
                if(m.role()==MessageRole.USER||m.role()==MessageRole.SYSTEM||fact==null||!fact.safeToOmit())throw failure("Omission would hide independent input or required effect");
                if(m.role()==MessageRole.TOOL && (m.toolResult().isEmpty()||m.toolResult().orElseThrow().outcome()==ToolResult.Outcome.UNKNOWN))throw failure("Unknown Tool effect cannot be omitted");
                omitted.add(new OmittedSourceMessage(m.id(),fact.messageDigest(),fact.materialRef(),"memory.source-invalidated"));
            } else {retained.add(m);if(fact!=null)kept.add(fact);}
        }
        AgentTranscript.effectiveModelContext(retained);
        return new Result(retained,kept,omitted);
    }
    private static StepMaterializationException failure(String message){return new StepMaterializationException("memory.source-invalidated",message);}
}
