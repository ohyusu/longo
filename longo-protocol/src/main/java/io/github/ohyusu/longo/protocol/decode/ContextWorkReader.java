package io.github.ohyusu.longo.protocol.decode;

import io.github.ohyusu.longo.api.identity.RunId;
import io.github.ohyusu.longo.api.identity.TurnId;
import io.github.ohyusu.longo.api.model.ModelUsage;
import io.github.ohyusu.longo.api.session.*;
import io.github.ohyusu.longo.api.wire.ContextWorkCodec;
import io.github.ohyusu.longo.protocol.json.*;
import java.math.BigDecimal;
import java.time.Instant;
import java.util.*;
import java.util.function.Supplier;

/** Strict, closed Context declarations. Parsing is not execution or disclosure authorization. @hidden */
public final class ContextWorkReader {
    private ContextWorkReader() {}
    private static final Set<String> NONE=Set.of();
    /**
     * Reads a versioned SUMMARY or RETRIEVAL preparation request with exact kind-specific fields.
     * The original Turn, revision, history head and optional deadline remain explicit.
     *
     * @param b closed context-preparation request object
     * @return the decoded request without starting Context work
     */
    public static ContextPreparationRequest preparation(RawJsonValue.ObjectValue b) {
        return request(()->{
            String kind=text(b,"kind");var required=new HashSet<>(Set.of("schema","kind","originTurn","expectedContextRevision","expectedHistoryHead","policyId"));
            if(kind.equals("SUMMARY"))required.add("maxSummaryCharacters");
            else if(kind.equals("RETRIEVAL"))required.addAll(Set.of("query","maxItems"));else throw JsonFields.invalid();
            JsonFields.exact(b,required,Set.of("deadline"));if(!text(b,"schema").equals("cfa.context-preparation/1"))throw JsonFields.invalid();
            TurnRef origin=ObservationReader.turnRef(obj(b,"originTurn"));long revision=wide(b,"expectedContextRevision"),head=wide(b,"expectedHistoryHead");String policy=text(b,"policyId");Optional<Instant> deadline=JsonFields.optional(b,"deadline").map(JsonFields::microInstant);
            return kind.equals("SUMMARY")?new ContextPreparationRequest.Summary(origin,revision,head,policy,deadline,integer(b,"maxSummaryCharacters"))
                    :new ContextPreparationRequest.Retrieval(origin,revision,head,policy,deadline,text(b,"query"),integer(b,"maxItems"));
        });
    }
    /**
     * Reads a proposed use of an original preparation's candidate at an expected Context revision.
     *
     * @param b closed object naming preparation, candidate material and expected revision
     * @return the decoded use declaration without adopting the candidate
     */
    public static ContextUse use(RawJsonValue.ObjectValue b) {return request(()->{JsonFields.exact(b,Set.of("preparation","candidateMaterialRef","expectedContextRevision"),NONE);return new ContextUse(ChildWorkReader.command(obj(b,"preparation")),text(b,"candidateMaterialRef"),wide(b,"expectedContextRevision"));});}
    /**
     * Reads the original preparation command targeted by a cancellation request.
     *
     * @param b closed object containing the preparation command reference
     * @return the original preparation command; no cancellation is dispatched
     */
    public static CommandRef cancellation(RawJsonValue.ObjectValue b) {return request(()->{JsonFields.exact(b,Set.of("preparation"),NONE);return ChildWorkReader.command(obj(b,"preparation"));});}
    /**
     * Reads Context-work acceptance result fields after the enclosing receipt has selected its result type.
     *
     * @param b result object containing the preparation kind and original execution identities
     * @return the accepted work result declaration
     */
    public static CommandReceipt.ContextWorkAccepted accepted(RawJsonValue.ObjectValue b) {
        JsonFields.exact(b,Set.of("type","kind","originTurn","originRunId","expectedContextRevision","expectedHistoryHead"),Set.of("modelCallId"));
        return new CommandReceipt.ContextWorkAccepted(receiptKind(text(b,"kind")),ObservationReader.turnRef(obj(b,"originTurn")),RunId.of(text(b,"originRunId")),JsonFields.optional(b,"modelCallId").map(v->TurnId.of(JsonFields.string(v))),wide(b,"expectedContextRevision"),wide(b,"expectedHistoryHead"));
    }
    /**
     * Reads a bounded, versioned Context-state observation.
     *
     * @param bytes UTF-8 JSON observation limited by the Context codec byte bound
     * @return the Session's Context revision and committed history head at the supplied read cut
     */
    public static ContextStateResponse state(byte[] bytes) {return observation(()->state(StrictJsonReader.read(bytes,ContextWorkCodec.MAX_BYTES)));}
    /**
     * Reads a Context-state document, rechecking its byte bound, envelope and exact fields.
     *
     * @param document already parsed JSON document retaining its original byte length
     * @return the validated Context-state observation
     */
    public static ContextStateResponse state(RawJsonDocument document) {return observation(()->{
        bound(document);var b=document.root();envelope(b,"cfa.context-state/1");JsonFields.exact(b,Set.of("apiVersion","schema","sessionRef","readCut","contextRevision","committedHistoryHead"),NONE);
        return new ContextStateResponse(session(obj(b,"sessionRef")),ObservationReader.cut(obj(b,"readCut")),wide(b,"contextRevision"),wide(b,"committedHistoryHead"));
    });}
    /**
     * Reads a bounded version-two Context-work observation with its original preparation and retained evidence.
     *
     * @param bytes UTF-8 JSON observation limited by the Context codec byte bound
     * @return the decoded work observation without executing or adopting Context work
     */
    public static ContextWorkResponse read(byte[] bytes) {return observation(()->read(StrictJsonReader.read(bytes,ContextWorkCodec.MAX_BYTES)));}
    /**
     * Reads a Context-work document and rejects unknown required semantics.
     * Retained model attempts and adoptions are bounded; an attempt observation remains a historical observation.
     *
     * @param document parsed document whose original byte length is checked again
     * @return the validated original work observation
     */
    public static ContextWorkResponse read(RawJsonDocument document) {return observation(()->{
        bound(document);var b=document.root();envelope(b,"cfa.context-work/2");
        JsonFields.exact(b,Set.of("apiVersion","schema","readCut","preparation","request","workRevision","deadline","execution","modelAttempts","adoptions"),Set.of("sourceManifestRef","candidate","attemptObservation","failureCode"));
        return new ContextWorkResponse(ObservationReader.cut(obj(b,"readCut")),CommandReceiptReader.read(obj(b,"preparation")),observedPreparation(obj(b,"request")),positive(b,"workRevision"),at(b,"deadline"),tag(ContextWorkResponse.Execution.class,text(b,"execution")),optText(b,"sourceManifestRef"),JsonFields.optional(b,"candidate").map(v->candidate(JsonFields.object(v))),array(b,"modelAttempts",16).stream().map(v->attempt(JsonFields.object(v))).toList(),JsonFields.optional(b,"attemptObservation").map(v->attemptObservation(JsonFields.object(v))),array(b,"adoptions",128).stream().map(v->adoption(JsonFields.object(v))).toList(),optText(b,"failureCode"));
    });}
    private static ContextPreparationRequest observedPreparation(RawJsonValue.ObjectValue b) {
        if (!text(b,"schema").equals("cfa.context-preparation/1")) throw new ObservationReadException(ObservationReadException.Reason.UNSUPPORTED_REQUIRED_SEMANTICS);
        tag(ContextPreparationRequest.Kind.class,text(b,"kind"));
        return preparation(b);
    }
    private static ContextPreparationRequest.Kind receiptKind(String value) {
        try {return ContextPreparationRequest.Kind.valueOf(value);} catch(IllegalArgumentException unknown) {throw new ReceiptReadException(ReceiptReadException.Reason.UNSUPPORTED_REQUIRED_SEMANTICS);}
    }
    private static ContextWorkResponse.Candidate candidate(RawJsonValue.ObjectValue b) {JsonFields.exact(b,Set.of("materialRef","sourceManifestRef","baseContextRevision","expiresAt","state"),NONE);return new ContextWorkResponse.Candidate(text(b,"materialRef"),text(b,"sourceManifestRef"),wide(b,"baseContextRevision"),at(b,"expiresAt"),tag(ContextWorkResponse.CandidateState.class,text(b,"state")));}
    private static ContextWorkResponse.ModelAttempt attempt(RawJsonValue.ObjectValue b) {JsonFields.exact(b,Set.of("attemptId","requestRef","usage"),Set.of("responseRef"));return new ContextWorkResponse.ModelAttempt(text(b,"attemptId"),text(b,"requestRef"),optText(b,"responseRef"),usage(obj(b,"usage")));}
    private static ContextWorkResponse.AttemptObservation attemptObservation(RawJsonValue.ObjectValue b) {
        JsonFields.exact(b,Set.of("stateRef","observedAt"),NONE);
        return new ContextWorkResponse.AttemptObservation(text(b,"stateRef"),at(b,"observedAt"));
    }
    private static ModelUsage usage(RawJsonValue.ObjectValue b) {
        JsonFields.exact(b,Set.of("inputTokens","outputTokens","cost","inputTokensReported","outputTokensReported","costReported"),NONE);
        String cost=text(b,"cost");if(!cost.matches("(0|[1-9][0-9]*)(\\.[0-9]+)?"))throw JsonFields.invalid();
        return new ModelUsage(wide(b,"inputTokens"),wide(b,"outputTokens"),new BigDecimal(cost),bool(b,"inputTokensReported"),bool(b,"outputTokensReported"),bool(b,"costReported"));
    }
    private static ContextWorkResponse.Adoption adoption(RawJsonValue.ObjectValue b) {JsonFields.exact(b,Set.of("turn","runId","providerTurnId","stepRef","contextRevision","at"),NONE);return new ContextWorkResponse.Adoption(ObservationReader.turnRef(obj(b,"turn")),RunId.of(text(b,"runId")),TurnId.of(text(b,"providerTurnId")),text(b,"stepRef"),positive(b,"contextRevision"),at(b,"at"));}
    private static <T>T request(Supplier<T> read){try{return read.get();}catch(CommandReadException known){throw known;}catch(IllegalArgumentException invalid){throw JsonFields.invalid();}}
    private static <T>T observation(Supplier<T> read){try{return read.get();}catch(ObservationReadException known){throw known;}catch(WireDecodeException invalid){throw new ObservationReadException(invalid.reason()==WireDecodeException.Reason.BYTE_LIMIT?ObservationReadException.Reason.BYTE_LIMIT:ObservationReadException.Reason.INVALID_OBSERVATION);}catch(ReceiptReadException invalid){throw new ObservationReadException(invalid.reason()==ReceiptReadException.Reason.UNSUPPORTED_REQUIRED_SEMANTICS?ObservationReadException.Reason.UNSUPPORTED_REQUIRED_SEMANTICS:ObservationReadException.Reason.INVALID_OBSERVATION);}catch(IllegalArgumentException invalid){throw new ObservationReadException(ObservationReadException.Reason.INVALID_OBSERVATION);}}
    private static <E extends Enum<E>>E tag(Class<E> type,String value){try{return Enum.valueOf(type,value);}catch(IllegalArgumentException unknown){throw new ObservationReadException(ObservationReadException.Reason.UNSUPPORTED_REQUIRED_SEMANTICS);}}
    private static void bound(RawJsonDocument document){if(document.byteLength()>ContextWorkCodec.MAX_BYTES)throw new ObservationReadException(ObservationReadException.Reason.BYTE_LIMIT);}
    private static void envelope(RawJsonValue.ObjectValue b,String schema){if(!text(b,"apiVersion").equals("1"))throw new ObservationReadException(ObservationReadException.Reason.UNSUPPORTED_API_VERSION);if(!text(b,"schema").equals(schema))throw new ObservationReadException(ObservationReadException.Reason.UNSUPPORTED_REQUIRED_SEMANTICS);}
    private static List<RawJsonValue> array(RawJsonValue.ObjectValue b,String k,int max){var a=JsonFields.array(JsonFields.required(b,k)).elements();if(a.size()>max)throw JsonFields.invalid();return a;}
    private static SessionRef session(RawJsonValue.ObjectValue b){JsonFields.exact(b,Set.of("scope","sessionId"),NONE);return SessionRef.of(text(b,"scope"),text(b,"sessionId"));}
    private static RawJsonValue.ObjectValue obj(RawJsonValue.ObjectValue b,String k){return JsonFields.object(JsonFields.required(b,k));}
    private static String text(RawJsonValue.ObjectValue b,String k){return JsonFields.string(JsonFields.required(b,k));}
    private static Optional<String> optText(RawJsonValue.ObjectValue b,String k){return JsonFields.optional(b,k).map(JsonFields::string);}
    private static long wide(RawJsonValue.ObjectValue b,String k){return JsonFields.wideUInt(JsonFields.required(b,k));}
    private static long positive(RawJsonValue.ObjectValue b,String k){return JsonFields.positiveCount(JsonFields.required(b,k));}
    private static int integer(RawJsonValue.ObjectValue b,String k){long value=positive(b,k);if(value>Integer.MAX_VALUE)throw JsonFields.invalid();return (int)value;}
    private static Instant at(RawJsonValue.ObjectValue b,String k){return JsonFields.microInstant(JsonFields.required(b,k));}
    private static boolean bool(RawJsonValue.ObjectValue b,String k){var v=JsonFields.required(b,k);if(v instanceof RawJsonValue.BooleanValue x)return x.value();throw JsonFields.invalid();}
}
