package io.github.ohyusu.longo.durable.runtime;

import io.github.ohyusu.longo.durable.child.DurableChildContinuation;
import io.github.ohyusu.longo.durable.child.DurableChildProcessActions;
import io.github.ohyusu.longo.durable.context.*;
import io.github.ohyusu.longo.durable.protocol.DurableAgentContinuation;
import java.util.*;

/** Replayable original-input validation and publication ownership; no authority or side effects. @hidden */
public final class DurableManagedProcessActions {
    public static final String BEAN_NAME="compileflowDurableManagedActions";
    private final Optional<DurableContextProcessActions> context;
    private final Optional<DurableChildProcessActions> child;
    public DurableManagedProcessActions(Optional<DurableContextProcessActions> context,Optional<DurableChildProcessActions> child){
        this.context=Objects.requireNonNull(context);this.child=Objects.requireNonNull(child);
    }
    /** Validates exact frozen branch origins before the fork. False initializes all branches as nonowners. */
    public boolean initialize(DurableAgentContinuation foreground,DurableManagedProcess.Branches branches,
            DurableContextContinuation contextController,DurableChildContinuation childController){
        if(!foreground.runId().equals(branches.runId())||!foreground.frameRef().equals(branches.foregroundFrameRef())
                ||branches.contextEnabled()!=(contextController!=null)||branches.childEnabled()!=(childController!=null))throw new IllegalArgumentException("Managed original branch input mismatch");
        if(contextController!=null){
            if(!contextController.frameRef().equals(branches.contextFrameRef())||!contextController.route().equals("LOAD"))throw new IllegalArgumentException("Original Context frame mismatch");
            var origin=context.orElseThrow(()->new IllegalStateException("Context authority unavailable")).frame(contextController).origin();
            requireOrigin(branches,origin.runId(),origin.foregroundFrameRef(),origin.deadline());
        }
        if(childController!=null){
            if(!childController.frameRef().equals(branches.childFrameRef())||!childController.route().equals("LOAD"))throw new IllegalArgumentException("Original Child frame mismatch");
            var origin=child.orElseThrow(()->new IllegalStateException("Child authority unavailable")).frame(childController).origin();
            requireOrigin(branches,origin.runId(),origin.foregroundFrameRef(),origin.deadline());
        }
        return false;
    }
    public boolean foregroundOwner(){return true;}
    private static void requireOrigin(DurableManagedProcess.Branches original,String run,String frame,java.time.Instant deadline){
        if(!original.runId().equals(run)||!original.foregroundFrameRef().equals(frame)||!original.deadline().equals(deadline))
            throw new IllegalArgumentException("Controller origin changed original Run/frame/deadline");
    }
}
