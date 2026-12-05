package io.github.ohyusu.longo.durable.runtime;

import io.github.ohyusu.longo.durable.child.DurableChildContinuation;
import io.github.ohyusu.longo.durable.child.DurableChildControllerAuthority;
import io.github.ohyusu.longo.durable.admission.DurableAgentWaitDescriptionProvider;
import io.github.ohyusu.longo.durable.context.*;
import io.github.ohyusu.longo.durable.protocol.DurableAgentContinuation;
import io.github.ohyusu.longo.durable.protocol.DurableAgentProcess;
import com.alibaba.compileflow.common.extension.ExtensionRealization;
import com.alibaba.compileflow.durable.spi.wait.*;
import java.util.*;

/** Pure descriptions of the exact bundled Waits from detached Process state; no evidence I/O. @hidden */
@ExtensionRealization
public final class DurableManagedWaitDescriptionProvider implements DurableWaitDescriptionProvider {
    private final DurableWaitDescriptionProvider fallback;
    /** Creates only pure description helpers; no original authority or resource is borrowed. */
    public DurableManagedWaitDescriptionProvider(){
        this(new DurableAgentWaitDescriptionProvider());
    }
    @Override public boolean support(DurableWaitDescriptionContext waiting){
        if(waiting==null)return false;
        String code=waiting.processCode(),node=waiting.nodeId();
        boolean interaction=DurableAgentWaitDescriptionProvider.TOOL_APPROVAL_NODE.equals(node)
                ||DurableAgentWaitDescriptionProvider.USER_QUESTION_NODE.equals(node);
        if(DurableAgentProcess.DEFINITION.code().equals(code))return interaction;
        if(DurableManagedProcess.DEFINITION.code().equals(code))
            return interaction||DurableManagedProcess.CONTEXT_WAIT_NODE.equals(node)
                    ||DurableManagedProcess.CHILD_WAIT_NODE.equals(node)||DurableManagedProcess.COLLECT_WAIT_NODE.equals(node);
        return false;
    }
    public DurableManagedWaitDescriptionProvider(DurableWaitDescriptionProvider fallback){
        this.fallback=Objects.requireNonNull(fallback);
    }
    @Override public Map<String,Object> describeWait(DurableWaitDescriptionContext waiting)throws Exception {
        if(!DurableManagedProcess.DEFINITION.code().equals(waiting.processCode()))return fallback.describeWait(waiting);
        if(DurableManagedProcess.CHILD_WAIT_NODE.equals(waiting.nodeId())){
            if(!(waiting.state().get("childController") instanceof DurableChildContinuation value)||!value.route().equals("WAIT"))throw new IllegalStateException("Child Wait missing original frame");
            return Map.of("schema","cfa.child-controller-wait/1","runId",value.runId(),"controllerFrameRef",value.frameRef(), "waitRequestId",value.waitRequestId(),
                    "deadline",deadline(waiting.state(),"childDeadline").toString());
        }
        if(DurableManagedProcess.CONTEXT_WAIT_NODE.equals(waiting.nodeId())){
            if(!(waiting.state().get("contextController") instanceof DurableContextContinuation value)||!value.route().equals("WAIT"))throw new IllegalStateException("Context Wait missing original frame");
            return Map.of("schema","cfa.context-controller-wait/1","runId",value.runId(),"controllerFrameRef",value.frameRef(), "waitRequestId",value.waitRequestId(),
                    "deadline",deadline(waiting.state(),"contextDeadline").toString());
        }
        if(DurableManagedProcess.COLLECT_WAIT_NODE.equals(waiting.nodeId())){
            if(!(waiting.state().get("childCollect") instanceof DurableChildControllerAuthority.PreparedCollect value)
                    ||!(waiting.state().get("continuation") instanceof DurableAgentContinuation foreground)
                    ||!foreground.runId().equals(value.runId())||!foreground.frameRef().equals(value.inputFrameRef()))throw new IllegalStateException("Collect Wait missing original Tool occurrence");
            return Map.of("schema","cfa.child-collect-wait/1","runId",value.runId(),"inputFrameRef",value.inputFrameRef(),
                    "toolEffectId",value.toolEffectId(),"requestRef",value.requestRef(),"deadline",value.deadline().toString());
        }
        boolean approval=DurableAgentWaitDescriptionProvider.TOOL_APPROVAL_NODE.equals(waiting.nodeId());
        boolean question=DurableAgentWaitDescriptionProvider.USER_QUESTION_NODE.equals(waiting.nodeId());
        if(!approval&&!question)return fallback.describeWait(waiting);
        if(!(waiting.state().get("continuation") instanceof DurableAgentContinuation value)||(approval?!value.approval():!value.question()))throw new IllegalStateException("Original interaction missing");
        return Map.copyOf(value.interaction());
    }
    private static java.time.Instant deadline(Map<String,Object> state,String key){
        if(!(state.get(key) instanceof java.time.Instant value)||value.getNano()%1_000_000!=0)
            throw new IllegalStateException("Wait requires its original exact-millisecond "+key);
        return value;
    }

}
