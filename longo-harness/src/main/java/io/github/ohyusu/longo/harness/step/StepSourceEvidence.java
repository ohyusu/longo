package io.github.ohyusu.longo.harness.step;
import io.github.ohyusu.longo.api.identity.MessageId;
import io.github.ohyusu.longo.api.session.CommandRef;
import io.github.ohyusu.longo.api.session.MemoryClaimVersion;
import io.github.ohyusu.longo.api.session.MemorySourceBinding;
import io.github.ohyusu.longo.api.wire.InternalMaterialCodec;
import io.github.ohyusu.longo.api.wire.MemoryCodec;
import java.util.List;
import java.util.Map;
import java.util.HashSet;
import java.util.Objects;
/** Typed original references only; never ancestor bodies or inferred authority. */
public record StepSourceEvidence(List<MemoryClaimVersion> claims,List<MemorySourceBinding> sources,
        List<MessageSourceLineage> history,List<OmittedSourceMessage> omitted,
        List<ContextOperationEvidence> operations) {
    /**
     * Empty source evidence, with no claims, history, omissions, or selected Context operations.
     */
    public static final StepSourceEvidence NONE=new StepSourceEvidence(List.of(),List.of(),List.of(),List.of());
    /**
     * Creates source evidence without a selected Context operation.
     *
     * @param claims distinct original Memory claim versions
     * @param sources distinct original source bindings
     * @param history current retained message lineage
     * @param omitted disjoint original omission facts
     */
    public StepSourceEvidence(List<MemoryClaimVersion> claims,List<MemorySourceBinding> sources,
            List<MessageSourceLineage> history,List<OmittedSourceMessage> omitted) {
        this(claims,sources,history,omitted,List.of());
    }
    /**
     * Copies bounded original references and checks their structural consistency.
     * Retained history must be current and refer only to the supplied claim versions;
     * retained and omitted message identities must be disjoint.
     *
     * @param claims at most 128 distinct claim versions
     * @param sources at most 256 bindings with distinct source identities
     * @param history at most 65536 current retained-message lineage facts
     * @param omitted at most 65536 disjoint omitted-message facts
     * @param operations at most 16 selected Context operations with distinct commands and projected messages
     * @throws IllegalArgumentException if a bound, identity uniqueness rule, or retained-lineage constraint fails
     */
    public StepSourceEvidence {
        claims=List.copyOf(claims);sources=List.copyOf(sources);history=List.copyOf(history);omitted=List.copyOf(omitted);
        operations=List.copyOf(operations);
        if(claims.size()>128||sources.size()>256||history.size()>65536||omitted.size()>65536||operations.size()>16)
            throw new IllegalArgumentException("Source closure bound");
        if(new HashSet<>(claims).size()!=claims.size() || new HashSet<>(sources.stream().map(MemorySourceBinding::source).toList()).size()!=sources.size())
            throw new IllegalArgumentException("Duplicate source identity");
        var ids=new HashSet<MessageId>();
        for(var value:history) {
            if(!value.current()||!ids.add(value.messageId())||!claims.containsAll(value.claims()))
                throw new IllegalArgumentException("Retained history lineage mismatch");
        }
        for(var value:omitted) if(!ids.add(value.messageId())) throw new IllegalArgumentException("Retained/omitted overlap");
        var commands=new HashSet<CommandRef>();
        var projections=new HashSet<MessageId>();
        for(var operation:operations) if(!commands.add(operation.operation())||!projections.add(operation.projectedMessageId()))
            throw new IllegalArgumentException("Duplicate Context operation or projected message identity");
    }
    /**
     * Tests whether this declaration carries any original source facts.
     *
     * @return true when all five source collections are empty
     */
    public boolean isEmpty(){return claims.isEmpty()&&sources.isEmpty()&&history.isEmpty()&&omitted.isEmpty()&&operations.isEmpty();}
    /**
     * Projects the bounded canonical reference fields used by the actual Step source identity.
     *
     * @return typed original reference fields without ancestor bodies or inferred permissions
     */
    public Map<String,Object> fields() {
        return Map.of("format","cfa.step-source/1","claims",claims.stream().map(MemoryCodec::version).toList(),
                "sources",sources.stream().map(MemoryCodec::binding).toList(),
                "history",history.stream().map(v->Map.of("messageId",v.messageId().value(),"messageDigest",v.messageDigest(),
                    "materialRef",v.materialRef(),"claims",v.claims().stream().map(MemoryCodec::version).toList())).toList(),
                "omitted",omitted.stream().map(v->Map.of("messageId",v.messageId().value(),"messageDigest",v.messageDigest(),
                    "materialRef",v.materialRef(),"reasonCode",v.reasonCode())).toList(),
                "operations",operations.stream().map(ContextOperationEvidence::fields).toList());
    }
    /**
     * Encodes the canonical original source-reference fields within the four-MiB material bound.
     *
     * @return the canonical Step source material digest
     */
    public String digest(){return InternalMaterialCodec.encode(fields(),4*1024*1024).digest();}
    @Override public String toString(){return "StepSourceEvidence[claims="+claims.size()+", sources="+sources.size()+", history="+history.size()+", omitted="+omitted.size()+", operations="+operations.size()+"]";}
}
