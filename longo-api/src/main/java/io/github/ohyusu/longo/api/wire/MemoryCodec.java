package io.github.ohyusu.longo.api.wire;

import io.github.ohyusu.longo.api.session.*;
import java.time.Instant;
import java.util.*;
/** Sole bounded canonical writer for explicit Memory intents, claims and observations. @hidden */
public final class MemoryCodec {
    private MemoryCodec(){}
    static RestrictedJcs.Value node(Object value){return InternalMaterialCodec.node(value,1,new int[1]);}
    /**
     * Projects the complete original command reference.
     *
     * @param v original command scope and identity
     * @return scope and command identity fields
     */
    public static Map<String,Object> command(CommandRef v){return Map.of("scope",v.scope(),"commandId",v.commandId());}
    /**
     * Projects the complete original Session reference.
     *
     * @param v original Session scope and identity
     * @return scope and Session identity fields
     */
    public static Map<String,Object> session(SessionRef v){return Map.of("scope",v.scope(),"sessionId",v.sessionId());}
    /**
     * Projects the original Turn reference with its owning Session.
     *
     * @param v original Turn identity
     * @return Session reference and Turn identity fields
     */
    public static Map<String,Object> turn(TurnRef v){return Map.of("sessionRef",session(v.sessionRef()),"turnId",v.turnId());}
    /**
     * Projects a Memory claim's stable scope and first contribution identity.
     *
     * @param v original Memory claim reference
     * @return Memory scope and first contribution fields
     */
    public static Map<String,Object> claimRef(MemoryClaimRef v){return Map.of("memoryScope",v.scope().value(),"firstContribution",command(v.firstContribution()));}
    /**
     * Projects one exact retained Memory claim version.
     *
     * @param v claim reference, revision and material reference
     * @return claim-version fields with the revision encoded as decimal text
     */
    public static Map<String,Object> version(MemoryClaimVersion v){return Map.of("claimRef",claimRef(v.claim()),"revision",Long.toString(v.revision()),"materialRef",v.materialRef());}
    /**
     * Projects an explicit submission or output source reference.
     *
     * @param v complete declared source identity
     * @return discriminated source fields without resolving source content
     */
    public static Map<String,Object> source(MemorySourceRef v){
        if(v instanceof MemorySourceRef.SubmissionSource s)return Map.of("kind","SUBMISSION","sessionRef",session(s.session()),"submission",command(s.submission()));
        var s=(MemorySourceRef.OutputSource)v;var o=s.output();return Map.of("kind","OUTPUT","turnRef",turn(s.turn()),"output",Map.of("outputId",o.outputId(),"kind",o.kind().name(),"contentRef",o.contentRef(),"byteLength",Long.toString(o.byteLength()),"mediaType",o.mediaType()));
    }
    /**
     * Computes the canonical identity of the supplied source reference.
     *
     * @param v complete declared submission or output source
     * @return digest of its bounded source projection, without an authorization claim
     */
    public static String sourceIdentity(MemorySourceRef v){return InternalMaterialCodec.encode(source(v),16384).digest();}
    /**
     * Projects the explicit claim versions selected for Memory use.
     *
     * @param v Memory scope and ordered selected claim versions
     * @return Memory-use fields without selecting additional claims
     */
    public static Map<String,Object> use(MemoryUse v){return Map.of("memoryScope",v.scope().value(),"claims",v.claims().stream().map(MemoryCodec::version).toList());}
    static RestrictedJcs.Value requestNode(MemoryWriteRequest v){var m=new LinkedHashMap<String,Object>();m.put("memoryScope",v.scope().value());v.expected().ifPresent(x->m.put("expected",version(x)));m.put("kind",v.kind().name());m.put("text",v.text());v.validFrom().ifPresent(x->m.put("validFrom",WireScalars.microInstant(x)));v.validUntil().ifPresent(x->m.put("validUntil",WireScalars.microInstant(x)));m.put("sources",v.sources().stream().map(MemoryCodec::source).toList());return node(m);}
    static RestrictedJcs.Value requestNode(MemoryRevokeRequest v){return node(Map.of("memoryScope",v.scope().value(),"source",source(v.source()),"expectedSourceRevision",Long.toString(v.expectedSourceRevision())));}
    /**
     * Projects a retained source binding and its inherited claim versions.
     *
     * @param v declared source material, revision, origin and inherited claims
     * @return complete source-binding fields
     */
    public static Map<String,Object> binding(MemorySourceBinding v){return Map.of("source",source(v.source()),"materialRef",v.materialRef(),"revision",Long.toString(v.revision()),"origin",v.origin().name(),"inheritedClaims",v.inheritedClaims().stream().map(MemoryCodec::version).toList());}
    private static Map<String,Object> claimFields(MemoryClaimRef ref,long revision,MemoryWriteRequest.Kind kind,String text,Optional<Instant> from,Optional<Instant> until,Instant recordedAt,CommandRef contribution,List<MemorySourceBinding> sources){
        var m=new LinkedHashMap<String,Object>();m.put("schema","cfa.memory-claim/1");m.put("claimRef",claimRef(ref));m.put("revision",Long.toString(revision));m.put("kind",kind.name());m.put("text",text);from.ifPresent(x->m.put("validFrom",WireScalars.microInstant(x)));until.ifPresent(x->m.put("validUntil",WireScalars.microInstant(x)));m.put("recordedAt",WireScalars.microInstant(recordedAt));m.put("contribution",command(contribution));m.put("sources",sources.stream().map(MemoryCodec::binding).toList());return m;
    }
    /**
     * Encodes the claim-content preimage without embedding its own material reference.
     *
     * @param ref stable original claim reference
     * @param revision exact claim revision
     * @param kind declared kind of Memory contribution
     * @param text claim text
     * @param from optional validity start
     * @param until optional validity end
     * @param recordedAt original recording time
     * @param contribution original contribution command
     * @param sources ordered retained source bindings
     * @return bounded canonical claim material used to compute its reference
     */
    public static CanonicalMaterial claimMaterial(MemoryClaimRef ref,long revision,MemoryWriteRequest.Kind kind,String text,Optional<Instant> from,Optional<Instant> until,Instant recordedAt,CommandRef contribution,List<MemorySourceBinding> sources){return InternalMaterialCodec.encode(claimFields(ref,revision,kind,text,from,until,recordedAt,contribution,sources),1048576);}
    /**
     * Projects the complete declared claim together with its material reference.
     *
     * @param v retained claim version and content
     * @return claim fields including the declared material reference
     */
    public static Map<String,Object> claim(MemoryClaim v){var m=claimFields(v.version().claim(),v.version().revision(),v.kind(),v.text(),v.validFrom(),v.validUntil(),v.recordedAt(),v.contribution(),v.sources());m.put("materialRef",v.version().materialRef());return m;}
    /**
     * Encodes the supplied complete Memory-scope observation at its declared read cut.
     *
     * @param v Memory claims, source state and coverage for the original Session and scope
     * @return bounded canonical Memory-scope response
     */
    public static CanonicalMaterial encode(MemoryScopeResponse v){var m=new LinkedHashMap<String,Object>();m.put("apiVersion","1");m.put("schema","cfa.memory-scope/1");m.put("sessionRef",session(v.sessionRef()));m.put("memoryScope",v.scope().value());m.put("readCut",Map.of("scope",v.readCut().scope(),"revision",Long.toString(v.readCut().revision()),"viewRef",v.readCut().viewRef(),"observedAt",WireScalars.microInstant(v.readCut().observedAt())));m.put("coverage","COMPLETE_FOR_SCOPE");m.put("closed",v.closed());m.put("claims",v.claims().stream().map(x->{var a=new LinkedHashMap<String,Object>();a.put("claim",claim(x.claim()));a.put("memoryRevision",Long.toString(x.memoryRevision()));a.put("current",x.current());a.put("usable",x.usable());x.reasonCode().ifPresent(y->a.put("reasonCode",y));return a;}).toList());m.put("sources",v.sources().stream().map(x->{var a=new LinkedHashMap<String,Object>();a.put("source",source(x.source()));a.put("materialRef",x.materialRef());a.put("revision",Long.toString(x.revision()));a.put("memoryRevision",Long.toString(x.memoryRevision()));a.put("revoked",x.revoked());x.revocation().ifPresent(y->a.put("revocation",command(y)));return a;}).toList());return InternalMaterialCodec.encode(m,SessionObservationCodec.MAX_BYTES);}
}
