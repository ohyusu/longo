package io.github.ohyusu.longo.protocol.decode;
import java.time.Instant;
import java.util.function.Supplier;
import io.github.ohyusu.longo.api.session.*;
import io.github.ohyusu.longo.api.wire.*;
import io.github.ohyusu.longo.protocol.json.*;
import java.util.*;
/** Closed Memory reader; declaration parsing never grants current use authority. @hidden */
public final class MemoryReader {
 private MemoryReader(){}
 private static <T>T request(Supplier<T> decode){try{return decode.get();}catch(CommandReadException classified){throw classified;}catch(IllegalArgumentException malformed){throw JsonFields.invalid();}}
 /**
  * Reads a closed Memory contribution request, preserving optional expected version and validity interval.
  *
  * @param b contribution object with scope, claim kind, text and original sources
  * @return the decoded request without writing or authorizing Memory
  */
 public static MemoryWriteRequest contribute(RawJsonValue.ObjectValue b){return request(()->contributeValue(b));}
 private static MemoryWriteRequest contributeValue(RawJsonValue.ObjectValue b){
  JsonFields.exact(b,Set.of("memoryScope","kind","text","sources"),Set.of("expected","validFrom","validUntil"));
  return new MemoryWriteRequest(scope(b),JsonFields.optional(b,"expected").map(x->version(JsonFields.object(x))),MemoryWriteRequest.Kind.valueOf(text(b,"kind")),text(b,"text"),instant(b,"validFrom"),instant(b,"validUntil"),array(b,"sources").stream().map(x->source(JsonFields.object(x))).toList());
 }
 /**
  * Reads a source revocation request tied to an expected source revision.
  *
  * @param b closed object identifying the Memory scope, source and expected revision
  * @return the decoded revocation request
  */
 public static MemoryRevokeRequest revoke(RawJsonValue.ObjectValue b){return request(()->revokeValue(b));}
 private static MemoryRevokeRequest revokeValue(RawJsonValue.ObjectValue b){JsonFields.exact(b,Set.of("memoryScope","source","expectedSourceRevision"),Set.of());return new MemoryRevokeRequest(scope(b),source(obj(b,"source")),JsonFields.wideUInt(JsonFields.required(b,"expectedSourceRevision")));}
 /**
  * Reads the exact claim versions requested for use within one Memory scope.
  *
  * @param b closed object containing a Memory scope and claim versions
  * @return the use declaration; current usability is not decided here
  */
 public static MemoryUse use(RawJsonValue.ObjectValue b){return request(()->useValue(b));}
 private static MemoryUse useValue(RawJsonValue.ObjectValue b){JsonFields.exact(b,Set.of("memoryScope","claims"),Set.of());return new MemoryUse(scope(b),array(b,"claims").stream().map(x->version(JsonFields.object(x))).toList());}
 /**
  * Reads a claim's stable identity from its Memory scope and first contribution command.
  *
  * @param b closed claim-reference object
  * @return the original claim identity
  */
 public static MemoryClaimRef claimRef(RawJsonValue.ObjectValue b){JsonFields.exact(b,Set.of("memoryScope","firstContribution"),Set.of());return new MemoryClaimRef(scope(b),ChildWorkReader.command(obj(b,"firstContribution")));}
 /**
  * Reads a positive claim revision and material reference bound to the original claim identity.
  *
  * @param b closed version object
  * @return the declared claim version
  */
 public static MemoryClaimVersion version(RawJsonValue.ObjectValue b){JsonFields.exact(b,Set.of("claimRef","revision","materialRef"),Set.of());return new MemoryClaimVersion(claimRef(obj(b,"claimRef")),num(b,"revision"),text(b,"materialRef"));}
 /**
  * Reads one supported submission or output source reference with its complete Session or Turn ancestry.
  *
  * @param b closed source object discriminated by kind
  * @return the original source reference
  */
 public static MemorySourceRef source(RawJsonValue.ObjectValue b){return switch(text(b,"kind")){
  case "SUBMISSION"->{JsonFields.exact(b,Set.of("kind","sessionRef","submission"),Set.of());yield new MemorySourceRef.SubmissionSource(session(obj(b,"sessionRef")),ChildWorkReader.command(obj(b,"submission")));}
  case "OUTPUT"->{JsonFields.exact(b,Set.of("kind","turnRef","output"),Set.of());yield new MemorySourceRef.OutputSource(ObservationReader.turnRef(obj(b,"turnRef")),ObservationReader.output(obj(b,"output")));}
  default->throw JsonFields.invalid();};}
 /**
  * Reads a retained source binding, including its revision, origin and inherited claim versions.
  *
  * @param b closed source-binding object
  * @return the decoded binding declaration
  */
 public static MemorySourceBinding binding(RawJsonValue.ObjectValue b){JsonFields.exact(b,Set.of("source","materialRef","revision","origin","inheritedClaims"),Set.of());return new MemorySourceBinding(source(obj(b,"source")),text(b,"materialRef"),num(b,"revision"),MemorySourceBinding.Origin.valueOf(text(b,"origin")),array(b,"inheritedClaims").stream().map(x->version(JsonFields.object(x))).toList());}
 /**
  * Reads a versioned claim with its original contribution, source bindings and validity interval.
  *
  * @param b closed Memory-claim object
  * @return the decoded retained claim; no current use authority is granted
  */
 public static MemoryClaim claim(RawJsonValue.ObjectValue b){JsonFields.exact(b,Set.of("schema","claimRef","revision","materialRef","kind","text","recordedAt","contribution","sources"),Set.of("validFrom","validUntil"));if(!text(b,"schema").equals("cfa.memory-claim/1"))throw JsonFields.invalid();return new MemoryClaim(new MemoryClaimVersion(claimRef(obj(b,"claimRef")),num(b,"revision"),text(b,"materialRef")),MemoryWriteRequest.Kind.valueOf(text(b,"kind")),text(b,"text"),instant(b,"validFrom"),instant(b,"validUntil"),JsonFields.microInstant(JsonFields.required(b,"recordedAt")),ChildWorkReader.command(obj(b,"contribution")),array(b,"sources").stream().map(x->binding(JsonFields.object(x))).toList());}
 /**
  * Reads a bounded complete-for-scope Memory observation with claim and source states.
  * Completeness and usability are declarations at the supplied read cut, not permanent authorization.
  *
  * @param bytes UTF-8 observation bytes bounded by the Session observation codec
  * @return the decoded Memory-scope observation
  */
 public static MemoryScopeResponse read(byte[] bytes){
  var b=StrictJsonReader.read(bytes,SessionObservationCodec.MAX_BYTES).root();JsonFields.exact(b,Set.of("apiVersion","schema","sessionRef","memoryScope","readCut","coverage","claims","sources","closed"),Set.of());if(!text(b,"apiVersion").equals("1")||!text(b,"schema").equals("cfa.memory-scope/1")||!text(b,"coverage").equals("COMPLETE_FOR_SCOPE"))throw JsonFields.invalid();
  var claims=array(b,"claims").stream().map(x->{var o=JsonFields.object(x);JsonFields.exact(o,Set.of("claim","memoryRevision","current","usable"),Set.of("reasonCode"));return new MemoryScopeResponse.ClaimState(claim(obj(o,"claim")),num(o,"memoryRevision"),bool(o,"current"),bool(o,"usable"),JsonFields.optional(o,"reasonCode").map(JsonFields::string));}).toList();
  var sources=array(b,"sources").stream().map(x->{var o=JsonFields.object(x);JsonFields.exact(o,Set.of("source","materialRef","revision","memoryRevision","revoked"),Set.of("revocation"));return new MemoryScopeResponse.SourceState(source(obj(o,"source")),text(o,"materialRef"),num(o,"revision"),num(o,"memoryRevision"),bool(o,"revoked"),JsonFields.optional(o,"revocation").map(v->ChildWorkReader.command(JsonFields.object(v))));}).toList();
  return new MemoryScopeResponse(session(obj(b,"sessionRef")),scope(b),ObservationReader.cut(obj(b,"readCut")),claims,sources,bool(b,"closed"));
 }
 private static MemoryScopeRef scope(RawJsonValue.ObjectValue b){return new MemoryScopeRef(text(b,"memoryScope"));}
 private static SessionRef session(RawJsonValue.ObjectValue b){JsonFields.exact(b,Set.of("scope","sessionId"),Set.of());return SessionRef.of(text(b,"scope"),text(b,"sessionId"));}
 private static Optional<Instant> instant(RawJsonValue.ObjectValue b,String k){return JsonFields.optional(b,k).map(JsonFields::microInstant);}
 private static List<RawJsonValue> array(RawJsonValue.ObjectValue b,String k){return JsonFields.array(JsonFields.required(b,k)).elements();}
 private static RawJsonValue.ObjectValue obj(RawJsonValue.ObjectValue b,String k){return JsonFields.object(JsonFields.required(b,k));}
 private static String text(RawJsonValue.ObjectValue b,String k){return JsonFields.string(JsonFields.required(b,k));}
 private static long num(RawJsonValue.ObjectValue b,String k){return JsonFields.positiveCount(JsonFields.required(b,k));}
 private static boolean bool(RawJsonValue.ObjectValue b,String k){var v=JsonFields.required(b,k);if(v instanceof RawJsonValue.BooleanValue x)return x.value();throw JsonFields.invalid();}
}
