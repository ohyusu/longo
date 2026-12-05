package io.github.ohyusu.longo.durable.runtime;

import io.github.ohyusu.longo.durable.child.DurableChildContinuation;
import io.github.ohyusu.longo.durable.context.DurableContextContinuation;
import io.github.ohyusu.longo.durable.evidence.EvidenceDigests;
import io.github.ohyusu.longo.durable.protocol.DurableAgentContinuation;
import com.alibaba.compileflow.engine.ProcessDefinition;
import com.alibaba.compileflow.engine.ProcessModelType;
import java.time.Instant;
import java.util.*;

/** One fixed three-branch graph. Disabled branches carry no invented controller origin. @hidden */
public final class DurableManagedProcess {
    public static final String CONTEXT_WAIT_NODE="contextControllerWait";
    public static final String CHILD_WAIT_NODE="childControllerWait";
    public static final String COLLECT_WAIT_NODE="childCollectWait";
    public static final ProcessDefinition.Classpath DEFINITION=ProcessDefinition.classpath(ProcessModelType.TBBPM,
            "durable-agent-managed-v1","META-INF/longo/processes/durable-agent-managed-v1.tbbpm.xml");
    private DurableManagedProcess(){}
    public record Branches(int schemaVersion, String runId, String foregroundFrameRef, Instant deadline,
            int enabledMask, String contextFrameRef, String childFrameRef) {
        public Branches {
            if(schemaVersion!=1||enabledMask<1||enabledMask>3)throw new IllegalArgumentException("Unknown Managed branch schema or mask");
            UUID.fromString(Objects.requireNonNull(runId,"runId"));foregroundFrameRef=EvidenceDigests.require(foregroundFrameRef);
            Objects.requireNonNull(deadline,"deadline");
            if(deadline.getNano()%1_000_000!=0)throw new IllegalArgumentException("Managed deadline requires whole milliseconds");
            if(contextEnabled(enabledMask)!=(contextFrameRef!=null)||childEnabled(enabledMask)!=(childFrameRef!=null))
                throw new IllegalArgumentException("Disabled branches cannot have invented frames");
            if(contextFrameRef!=null)contextFrameRef=EvidenceDigests.require(contextFrameRef);
            if(childFrameRef!=null)childFrameRef=EvidenceDigests.require(childFrameRef);
        }
        public boolean contextEnabled(){return contextEnabled(enabledMask);}
        public boolean childEnabled(){return childEnabled(enabledMask);}
        private static boolean contextEnabled(int mask){return(mask&1)!=0;}
        private static boolean childEnabled(int mask){return(mask&2)!=0;}
    }
    public static Map<String,Object> input(DurableAgentContinuation foreground, Instant deadline,
            Optional<DurableContextContinuation> context, Optional<DurableChildContinuation> child) {
        Objects.requireNonNull(foreground,"foreground");Objects.requireNonNull(context,"context");Objects.requireNonNull(child,"child");
        context.ifPresent(value->{if(!value.runId().equals(foreground.runId())||!value.route().equals("LOAD"))throw new IllegalArgumentException("Context must start in original Run");});
        child.ifPresent(value->{if(!value.runId().equals(foreground.runId())||!value.route().equals("LOAD"))throw new IllegalArgumentException("Child must start in original Run");});
        var branches=new Branches(1,foreground.runId(),foreground.frameRef(),deadline,(context.isPresent()?1:0)|(child.isPresent()?2:0),
                context.map(DurableContextContinuation::frameRef).orElse(null),child.map(DurableChildContinuation::frameRef).orElse(null));
        var value=new LinkedHashMap<String,Object>();value.put("continuation",foreground);value.put("managedBranches",branches);
        context.ifPresent(v->value.put("contextController",v));child.ifPresent(v->value.put("childController",v));
        return Map.copyOf(value);
    }
}
