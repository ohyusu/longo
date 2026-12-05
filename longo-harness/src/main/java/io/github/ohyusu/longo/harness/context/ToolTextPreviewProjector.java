package io.github.ohyusu.longo.harness.context;

import io.github.ohyusu.longo.api.session.OutputRef;
import io.github.ohyusu.longo.api.identity.*;
import io.github.ohyusu.longo.api.message.*;
import io.github.ohyusu.longo.api.model.ModelRequest;
import io.github.ohyusu.longo.api.tool.*;
import io.github.ohyusu.longo.api.wire.*;
import io.github.ohyusu.longo.harness.step.*;
import java.nio.charset.StandardCharsets;
import java.security.*;
import java.util.*;
import java.util.concurrent.*;

/**
 * Explicitly enabled lossy previews of original, completely settled READ text results.
 * Canonical Session facts remain unchanged. This policy never retrieves omitted text or invokes Tools.
 * The byte option bounds head plus tail UTF-8 text, not marker overhead, complete requests, or tokens.
 * Current-authorized original text is available through the original Turn outputs then content reads.
 */
public final class ToolTextPreviewProjector implements ContextProjector {
    private final int maxPreviewTextBytes;
    private final int keepRecentResults;
    private final ContributionIdentity identity;
    private ToolTextPreviewProjector(int maxPreviewTextBytes,int keepRecentResults) {
        if(maxPreviewTextBytes<1 || maxPreviewTextBytes>1_048_576 || keepRecentResults<0
                || keepRecentResults>HarnessStepContext.ABSOLUTE_MAX_CONVERSATION_MESSAGES)
            throw new IllegalArgumentException("Preview text must be 1..1048576 bytes and recent results 0..65536");
        this.maxPreviewTextBytes=maxPreviewTextBytes;this.keepRecentResults=keepRecentResults;
        identity=ContributionIdentity.of("tool-text-preview","v1-bytes-"+maxPreviewTextBytes+"-recent-"+keepRecentResults);
    }
    /**
     * Explicit opt-in; registration is required and no policy is installed by default.
     *
     * @param maxPreviewTextBytes head-plus-tail UTF-8 text limit from one byte through one MiB, excluding marker overhead
     * @param keepRecentResults number of recent Tool result messages preserved without preview, from zero through 65536
     * @return the explicitly configured preview projector
     */
    public static ToolTextPreviewProjector of(int maxPreviewTextBytes,int keepRecentResults) {
        return new ToolTextPreviewProjector(maxPreviewTextBytes,keepRecentResults);
    }
    @Override public ContributionIdentity identity() { return identity; }
    /** Missing first-party original binding evidence preserves the exact input. */
    @Override public CompletionStage<List<AgentMessage>> project(List<AgentMessage> messages,HarnessStepContext context) {
        Objects.requireNonNull(context);return CompletableFuture.completedFuture(List.copyOf(messages));
    }
    /**
     * First-party owner input; ordinary ContextProjector instances never receive these proofs. @hidden
     *
     * @param messages exact bounded original Step messages
     * @param context original Step context
     * @param sources first-party original binding proofs for settled READ result groups
     * @return completed projection with eligible older text results replaced by bounded previews
     */
    public CompletionStage<List<AgentMessage>> projectOwned(List<AgentMessage> messages,HarnessStepContext context,
            List<ToolTextPreviewGroup> sources) {
        Objects.requireNonNull(context);messages=List.copyOf(messages);sources=List.copyOf(sources);
        if(messages.size()>HarnessStepContext.ABSOLUTE_MAX_CONVERSATION_MESSAGES || sources.size()>messages.size())
            throw new IllegalArgumentException("Preview input exceeds the original Step bound");
        Map<MessageId,Integer> positions=new HashMap<>();
        for(int n=0;n<messages.size();n++)if(positions.putIfAbsent(messages.get(n).id(),n)!=null)
            return CompletableFuture.completedFuture(messages);
        Set<MessageId> recent=new HashSet<>();
        for(int n=messages.size()-1;n>=0&&recent.size()<keepRecentResults;n--)
            if(messages.get(n).role()==MessageRole.TOOL)recent.add(messages.get(n).id());
        List<AgentMessage> output=new ArrayList<>(messages);Set<MessageId> consumed=new HashSet<>();
        for(var group:sources) {
            Integer start=positions.get(group.proposalId());
            if(start==null || group.results().size()>messages.size()-start-1
                    || !SourceMessageDigests.messageDigest(messages.get(start)).equals(group.proposalDigest()))continue;
            var proposal=messages.get(start);boolean exact=proposal.toolCalls().size()==group.results().size();
            for(int n=0;exact&&n<group.results().size();n++) {
                var source=group.results().get(n);var message=messages.get(start+n+1);
                exact=message.id().equals(source.messageId()) && !consumed.contains(message.id()) && !recent.contains(message.id())
                        && message.role()==MessageRole.TOOL && message.inResponseTo().filter(source.callId()::equals).isPresent()
                        && proposal.toolCalls().get(n).id().equals(source.callId())
                        && SourceMessageDigests.messageDigest(message).equals(source.messageDigest())
                        && message.toolResult().filter(f->f.outcome()==ToolResult.Outcome.SUCCEEDED && f.admission()!=ToolResult.ResultAdmission.REJECTED).isPresent()
                        && message.toolResultPayload().filter(p->p.structuredJson().isEmpty() && p.parts().stream().allMatch(ToolResultPayload.Text.class::isInstance)).isPresent();
                if(exact) {
                    var material=PublicContentCodec.toolResultPayload(message.toolResultPayload().orElseThrow());
                    exact=source.output().kind()==OutputRef.Kind.TOOL_RESULT
                            && material.digest().equals(source.output().contentRef()) && material.byteLength()==source.output().byteLength();
                }
            }
            if(!exact)continue;
            for(int n=0;n<group.results().size();n++) {
                var source=group.results().get(n);var original=messages.get(start+n+1);consumed.add(original.id());
                var payload=original.toolResultPayload().orElseThrow();
                String text=payload.requireTextOnly();byte[] bytes=text.getBytes(StandardCharsets.UTF_8);
                if(bytes.length<=maxPreviewTextBytes)continue;
                int head=Math.min(bytes.length,(maxPreviewTextBytes+1)/2);while(head>0&&head<bytes.length&&(bytes[head]&0xc0)==0x80)head--;
                int tail=Math.max(head,bytes.length-maxPreviewTextBytes/2);while(tail<bytes.length&&(bytes[tail]&0xc0)==0x80)tail++;
                String marker=marker(group,source,bytes,head,tail);
                var replacement=AgentMessage.tool(original.id(),source.callId(),marker,original.toolResult().orElseThrow(),original.metadata());
                if(canonicalBytes(replacement)<canonicalBytes(original))output.set(start+n+1,replacement);
            }
        }
        return CompletableFuture.completedFuture(List.copyOf(output));
    }
    private static String marker(ToolTextPreviewGroup group,ToolTextPreviewGroup.ResultSource result,byte[] text,int head,int tail) {
        var source=Map.of("turn",Map.of("sessionRef",Map.of("scope",group.turn().sessionRef().scope(),"sessionId",group.turn().sessionRef().sessionId()),"turnId",group.turn().turnId()),"output",Map.of("outputId",result.output().outputId(),
                "kind",result.output().kind().name(),"contentRef",result.output().contentRef(),"byteLength",Long.toString(result.output().byteLength()),"mediaType",result.output().mediaType()));
        String json=new String(InternalMaterialCodec.encode(source,16_384).bytes(),StandardCharsets.UTF_8);
        String digest;try{digest="sha256:"+HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(text));}
        catch(NoSuchAlgorithmException impossible){throw new IllegalStateException(impossible);}
        return "[Longo tool text preview; incomplete=true]\nsource="+json+"\ntextSha256="+digest
                +"\ntextUtf8Bytes="+text.length+"\nheadRange=[0,"+head+")\ntailRange=["+tail+","+text.length+")"
                +"\nheadPreview:\n"+new String(text,0,head,StandardCharsets.UTF_8)
                +"\ntailPreview:\n"+new String(text,tail,text.length-tail,StandardCharsets.UTF_8)
                +"\n[End preview. Omitted text is unknown here. Read original Turn outputs then content with current READ permission.]";
    }
    private static long canonicalBytes(AgentMessage message) {
        Counter counter=new Counter();ModelRequestProjection.update(counter,new ModelRequest(List.of(message),List.of(),Map.of()));return counter.bytes;
    }
    private static final class Counter extends MessageDigest {
        long bytes;Counter(){super("canonical-byte-count");}
        @Override protected void engineUpdate(byte b){bytes++;}
        @Override protected void engineUpdate(byte[] b,int offset,int length){bytes+=length;}
        @Override protected byte[] engineDigest(){return new byte[0];}
        @Override protected void engineReset(){bytes=0;}
    }
}
