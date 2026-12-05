package io.github.ohyusu.longo.api.wire;

import java.math.BigDecimal;
import io.github.ohyusu.longo.api.session.*;
import io.github.ohyusu.longo.api.model.ModelUsage;
import java.util.*;

/** Closed canonical Context operation writer. References never grant current authority. @hidden */
public final class ContextWorkCodec {
    private ContextWorkCodec() {}
    /**
     * Maximum UTF-8 byte length of one canonical Context material.
     */
    public static final int MAX_BYTES = 1048576;
    static RestrictedJcs.Value node(Object value) { return InternalMaterialCodec.node(value,1,new int[1]); }
    /**
     * Projects the exact summary or retrieval preparation request.
     *
     * @param v declared origin Turn, revision fences, policy and preparation parameters
     * @return discriminated preparation fields preserving the supplied deadline
     */
    public static Map<String,Object> request(ContextPreparationRequest v) {
        var m=new LinkedHashMap<String,Object>();m.put("schema","cfa.context-preparation/1");m.put("kind",v.kind().name());
        m.put("originTurn",MemoryCodec.turn(v.originTurn()));m.put("expectedContextRevision",n(v.expectedContextRevision()));
        m.put("expectedHistoryHead",n(v.expectedHistoryHead()));m.put("policyId",v.policyId());
        v.deadline().ifPresent(x->m.put("deadline",WireScalars.microInstant(x)));
        if(v instanceof ContextPreparationRequest.Summary x)m.put("maxSummaryCharacters",n(x.maxSummaryCharacters()));
        else {var x=(ContextPreparationRequest.Retrieval)v;m.put("query",x.query());m.put("maxItems",n(x.maxItems()));}
        return m;
    }
    /**
     * Projects the explicit use of one prepared Context candidate.
     *
     * @param v original preparation command, candidate reference and expected Context revision
     * @return candidate-use fields without admitting or adopting that candidate
     */
    public static Map<String,Object> use(ContextUse v) {return Map.of("preparation",MemoryCodec.command(v.preparation()),"candidateMaterialRef",v.candidateMaterialRef(),"expectedContextRevision",n(v.expectedContextRevision()));}
    static RestrictedJcs.Value requestNode(ContextPreparationRequest v) {return node(request(v));}
    static RestrictedJcs.Value cancelNode(CommandRef ref) {return node(Map.of("preparation",MemoryCodec.command(ref)));}
    /**
     * Projects the original accepted Context-work identity and revision fences.
     *
     * @param v declared acceptance identifying the origin Run and optional model call
     * @return original acceptance fields without creating another operation
     */
    public static Map<String,Object> accepted(CommandReceipt.ContextWorkAccepted v) {
        var m=new LinkedHashMap<String,Object>();m.put("kind",v.kind().name());m.put("originTurn",MemoryCodec.turn(v.originTurn()));
        m.put("originRunId",v.originRunId().value());v.modelCallId().ifPresent(x->m.put("modelCallId",x.value()));
        m.put("expectedContextRevision",n(v.expectedContextRevision()));m.put("expectedHistoryHead",n(v.expectedHistoryHead()));return m;
    }
    /**
     * Projects a candidate's retained material, source manifest and validity declaration.
     *
     * @param v candidate observation from the original preparation
     * @return candidate reference, base revision, expiry and state fields
     */
    public static Map<String,Object> candidate(ContextWorkResponse.Candidate v) {return Map.of("materialRef",v.materialRef(),"sourceManifestRef",v.sourceManifestRef(),"baseContextRevision",n(v.baseContextRevision()),"expiresAt",WireScalars.microInstant(v.expiresAt()),"state",v.state().name());}
    /**
     * Projects declared model usage together with its reporting flags.
     *
     * @param v token and cost quantities with their reported or unreported status
     * @return usage fields with decimal quantities preserved as wire text
     */
    public static Map<String,Object> usage(ModelUsage v) {return Map.of("inputTokens",n(v.inputTokens()),"outputTokens",n(v.outputTokens()),"cost",cost(v.cost()),"inputTokensReported",v.inputTokensReported(),"outputTokensReported",v.outputTokensReported(),"costReported",v.costReported());}
    /**
     * Projects one original model attempt and its retained request and response references.
     *
     * @param v original model-attempt observation
     * @return attempt identity, optional response reference and declared usage fields
     */
    public static Map<String,Object> attempt(ContextWorkResponse.ModelAttempt v) {var m=new LinkedHashMap<String,Object>();m.put("attemptId",v.attemptId());m.put("requestRef",v.requestRef());v.responseRef().ifPresent(x->m.put("responseRef",x));m.put("usage",usage(v.usage()));return m;}
    /**
     * Computes the identity of the exact original-call attempt projection; never reads or reserves work.
     *
     * @param origin original accepted summary preparation identifying its Run and model call
     * @param attempts ordered original model-attempt observations with distinct attempt identities
     * @return digest of the bounded canonical attempt projection
     */
    public static String attemptStateRef(CommandReceipt.ContextWorkAccepted origin, List<ContextWorkResponse.ModelAttempt> attempts) {
        Objects.requireNonNull(origin, "origin");
        if (origin.kind() != ContextPreparationRequest.Kind.SUMMARY) throw new IllegalArgumentException("Retrieval has no model call");
        var facts = List.copyOf(attempts);
        if (facts.size() > 16 || facts.stream().map(ContextWorkResponse.ModelAttempt::attemptId).distinct().count() != facts.size())
            throw new IllegalArgumentException("Model attempt observation bound");
        return InternalMaterialCodec.encode(Map.of("schema", "cfa.context-attempt-observation/1",
                "originTurn", MemoryCodec.turn(origin.originTurn()), "originRunId", origin.originRunId().value(),
                "modelCallId", origin.modelCallId().orElseThrow().value(),
                "modelAttempts", facts.stream().map(ContextWorkCodec::attempt).toList()), MAX_BYTES).digest();
    }
    /**
     * Projects an already observed attempt-state reference and its observation time.
     *
     * @param v retained attempt projection observation
     * @return state reference and observation-time fields
     */
    public static Map<String,Object> attemptObservation(ContextWorkResponse.AttemptObservation v) {
        return Map.of("stateRef", v.stateRef(), "observedAt", WireScalars.microInstant(v.observedAt()));
    }
    /**
     * Projects the declared adoption into its original Turn, Run and Context revision.
     *
     * @param v retained candidate-adoption observation
     * @return adoption identities, Step reference, Context revision and time
     */
    public static Map<String,Object> adoption(ContextWorkResponse.Adoption v) {return Map.of("turn",MemoryCodec.turn(v.turn()),"runId",v.runId().value(),"providerTurnId",v.providerTurnId().value(),"stepRef",v.stepRef(),"contextRevision",n(v.contextRevision()),"at",WireScalars.microInstant(v.at()));}
    private static Map<String,Object> cut(ReadCut v) {return Map.of("scope",v.scope(),"revision",n(v.revision()),"viewRef",v.viewRef(),"observedAt",WireScalars.microInstant(v.observedAt()));}
    /**
     * Encodes the supplied Session Context state at its declared read cut.
     *
     * @param v complete typed Context-state observation
     * @return bounded canonical state response
     */
    public static CanonicalMaterial encode(ContextStateResponse v) {return InternalMaterialCodec.encode(Map.of("apiVersion","1","schema","cfa.context-state/1","sessionRef",MemoryCodec.session(v.sessionRef()),"readCut",cut(v.readCut()),"contextRevision",n(v.contextRevision()),"committedHistoryHead",n(v.committedHistoryHead())),MAX_BYTES);}
    /**
     * Encodes the original preparation, attempts, candidate and adoption observations.
     *
     * @param v complete typed Context-work observation
     * @return bounded canonical work response without granting current authority
     */
    public static CanonicalMaterial encode(ContextWorkResponse v) {
        var m=new LinkedHashMap<String,RestrictedJcs.Value>();m.put("apiVersion",node("1"));m.put("schema",node("cfa.context-work/2"));
        m.put("readCut",node(cut(v.readCut())));m.put("preparation",CommandReceiptCodec.receiptNode(v.preparation()));m.put("request",requestNode(v.request()));
        m.put("workRevision",node(n(v.workRevision())));m.put("deadline",node(WireScalars.microInstant(v.deadline())));m.put("execution",node(v.execution().name()));
        v.sourceManifestRef().ifPresent(x->m.put("sourceManifestRef",node(x)));v.candidate().ifPresent(x->m.put("candidate",node(candidate(x))));
        m.put("modelAttempts",node(v.modelAttempts().stream().map(ContextWorkCodec::attempt).toList()));m.put("adoptions",node(v.adoptions().stream().map(ContextWorkCodec::adoption).toList()));
        v.attemptObservation().ifPresent(x->m.put("attemptObservation",node(attemptObservation(x))));
        v.failureCode().ifPresent(x->m.put("failureCode",node(x)));return new CanonicalMaterial(RestrictedJcs.encode(RestrictedJcs.object(m),MAX_BYTES));
    }
    private static String cost(BigDecimal value) {
        long scale=value.scale(), precision=value.precision();
        long plainLength=scale>0?Math.max(1L,precision-scale)+1L+scale:precision-scale;
        if(plainLength>MAX_BYTES)throw new IllegalArgumentException("Context usage cost exceeds wire bound");
        return value.toPlainString();
    }
    private static String n(long v) {return Long.toString(v);}
}
