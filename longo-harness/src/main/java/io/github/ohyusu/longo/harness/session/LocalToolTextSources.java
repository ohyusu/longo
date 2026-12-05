package io.github.ohyusu.longo.harness.session;

import io.github.ohyusu.longo.api.identity.MessageId;
import io.github.ohyusu.longo.api.message.*;
import io.github.ohyusu.longo.api.session.*;
import io.github.ohyusu.longo.api.tool.*;
import io.github.ohyusu.longo.api.wire.PublicContentCodec;
import io.github.ohyusu.longo.harness.step.*;
import java.util.*;

/** Read-only proof extraction from the original owned journal and original Tool binding. */
final class LocalToolTextSources {
    private LocalToolTextSources() {}
    static List<ToolTextPreviewGroup> resolve(AgentSession owner, AgentSession.TurnEntry current, HarnessStepContext context) {
        synchronized(owner.lock) {
            if(owner.closed || owner.active!=current || current.status.terminal()
                    || current.executionId==null || !current.executionId.equals(context.runId().value())
                    || context.cancellationToken().isCancellationRequested()) return List.of();
            Map<MessageId,SessionEntry> originals=new HashMap<>();
            for(var entry:owner.committed) if(originals.putIfAbsent(entry.message().id(),entry)!=null) return List.of();
            Map<String,AgentSession.TurnEntry> runs=new HashMap<>();
            for(var turn:owner.turns.values()) if(turn.executionId!=null && runs.putIfAbsent(turn.executionId,turn)!=null) return List.of();
            List<ToolTextPreviewGroup> groups=new ArrayList<>(); var messages=context.conversation();
            for(int at=0;at<messages.size();at++) {
                var proposal=messages.get(at); if(proposal.role()!=MessageRole.ASSISTANT || proposal.toolCalls().isEmpty()) continue;
                var original=originals.get(proposal.id()); if(original==null || !original.message().equals(proposal)) continue;
                var sourceTurn=runs.get(original.runId().value()); if(sourceTurn==null) continue;
                int size=proposal.toolCalls().size(); if(size>messages.size()-at-1) continue;
                List<ToolTextPreviewGroup.ResultSource> results=new ArrayList<>(); boolean safe=true;
                for(int index=0;index<size;index++) {
                    var call=proposal.toolCalls().get(index); var message=messages.get(at+index+1);
                    var entry=originals.get(message.id()); var binding=sourceTurn.toolSources.get(call.id().value());
                    if(binding==null || binding.proposalSequence()!=original.sequence()
                            || !binding.executionId().equals(original.runId().value()) || binding.kind()!=EffectKind.READ_ONLY
                            || !Boolean.TRUE.equals(binding.dispatchable()) || entry==null || !entry.message().equals(message)
                            || !entry.runId().equals(original.runId()) || entry.sequence()!=original.sequence()+index+1
                            || message.role()!=MessageRole.TOOL || !message.inResponseTo().filter(call.id()::equals).isPresent()
                            || message.toolResult().isEmpty() || !message.toolResult().get().toolName().equals(call.toolName())
                            || message.toolResult().get().outcome()!=ToolResult.Outcome.SUCCEEDED
                            || message.toolResult().get().admission()==ToolResult.ResultAdmission.REJECTED
                            || message.toolResultPayload().isEmpty()) { safe=false; break; }
                    var payload=message.toolResultPayload().get();
                    if(payload.structuredJson().isPresent() || payload.parts().stream().anyMatch(p->!(p instanceof ToolResultPayload.Text))) {safe=false;break;}
                    var material=PublicContentCodec.toolResultPayload(payload);
                    var output=OutputRef.of("output_"+entry.sequence(),OutputRef.Kind.TOOL_RESULT,material.digest(),material.byteLength(),"application/json");
                    results.add(new ToolTextPreviewGroup.ResultSource(message.id(),SourceMessageDigests.messageDigest(message),call.id(),output));
                }
                if(safe) groups.add(new ToolTextPreviewGroup(TurnRef.of(owner.publicRef,sourceTurn.turnRef().turnId()),
                        original.runId().value(),proposal.id(),SourceMessageDigests.messageDigest(proposal),results));
                at+=size;
            }
            return List.copyOf(groups);
        }
    }
}
