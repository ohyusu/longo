package io.github.ohyusu.longo.api.wire;
import io.github.ohyusu.longo.api.session.*;
import java.util.*;
/** Sole bounded writer of required-child intent and source/adoption observations. @hidden */
public final class ChildWorkCodec {
 private ChildWorkCodec(){}
 /**
  * Projects the complete original command reference into its wire fields.
  *
  * @param r original command scope and identity
  * @return scope and command identity fields
  */
 public static Map<String,Object> command(CommandRef r){return Map.of("scope",r.scope(),"commandId",r.commandId());}
 /**
  * Projects the declared child target and its binding reference.
  *
  * @param r declared child target binding
  * @return target identity and binding reference fields
  */
 public static Map<String,Object> target(ChildTargetRef r){return Map.of("targetId",r.targetId(),"bindingRef",r.bindingRef());}
 static RestrictedJcs.Value node(Object value){return InternalMaterialCodec.node(value,1,new int[1]);}
 static RestrictedJcs.Value requestNode(ChildSubmitRequest r){
  var s=r.submission();
  Optional<CommandIntentInput.History> history=s.history().map(h->h.kind()==SubmitRequest.History.Kind.SERIAL_COMMITTED_AT_START?new CommandIntentInput.SerialCommittedAtStart():new CommandIntentInput.ExactCommittedHead(h.head().orElseThrow()));
  var input=new CommandIntentInput.SubmitRequest(new CommandIntentInput.UserInput(s.content(),s.metadata()),history,s.expectedConfigRevision(),s.deadline(),s.memory(),s.context());
  return RestrictedJcs.object(Map.of("destination",node(destination(r.destination())),"submission",CommandIntentCodec.submitRequest(input)));
 }
 static RestrictedJcs.Value requestNode(ChildSettlementRequest r){return node(Map.of("expectedWorkRevision",Long.toString(r.expectedWorkRevision()),"items",r.items().stream().map(i->{var m=new LinkedHashMap<String,Object>();m.put("workCommand",command(i.workCommand()));m.put("disposition",i.disposition().name());m.put("reasonCode",i.reasonCode());i.deliveryRef().ifPresent(v->m.put("deliveryRef",v));return m;}).toList()));}
 /**
  * Projects a new child Session or an exact follow-up destination.
  *
  * @param d declared destination, including any original link command and Goal revision
  * @return discriminated destination fields without allocating or admitting work
  */
 public static Map<String,Object> destination(ChildDestination d){
  if(d instanceof ChildDestination.NewSession n)return Map.of("kind","NEW_SESSION","target",target(n.target()));
  var f=(ChildDestination.FollowUp)d;return Map.of("kind","FOLLOW_UP","linkCommand",command(f.linkCommand()),"expectedGoalRevision",Long.toString(f.expectedGoalRevision()));
 }
 /**
  * Encodes the supplied child-work observation at its declared read cut.
  *
  * @param v complete original child-work observation
  * @return bounded canonical observation bytes and their digest
  */
 public static CanonicalMaterial encode(ChildWorkResponse v){
  Map<String,Object> m=new LinkedHashMap<>();m.put("apiVersion","1");m.put("schema","cfa.child-work/1");m.put("readCut",SessionObservationCodec.cut(v.readCut()));m.put("parentTurn",SessionObservationCodec.turnRef(v.parentTurn()));m.put("workCommand",command(v.workCommand()));m.put("linkCommand",command(v.linkCommand()));m.put("goalRevision",Long.toString(v.goalRevision()));m.put("workRevision",Long.toString(v.workRevision()));m.put("target",target(v.target()));m.put("deadline",WireScalars.microInstant(v.deadline()));m.put("createLookup",lookup(v.createLookup()));m.put("admissionClosed",v.admissionClosed());v.failureCode().ifPresent(x->m.put("failureCode",x));
  v.creation().ifPresent(x->m.put("creation",CommandReceiptCodec.receiptNode(x)));v.submitLookup().ifPresent(x->m.put("submitLookup",lookup(x)));v.submission().ifPresent(x->m.put("submission",CommandReceiptCodec.receiptNode(x)));v.configuration().ifPresent(x->{m.put("configuration",SessionConfigurationCodec.value(x));m.put("configurationRef",x.digest());});
  v.delivery().ifPresent(x->m.put("delivery",delivery(x)));v.settlement().ifPresent(x->m.put("settlement",Map.of("command",command(x.command()),"disposition",x.disposition().name(),"reasonCode",x.reasonCode(),"at",WireScalars.microInstant(x.at()))));
  v.adoption().ifPresent(x->m.put("adoption",adoption(x)));
  return new CanonicalMaterial(RestrictedJcs.encode(mixed(m),SessionObservationCodec.MAX_BYTES));
 }
 /**
  * Projects the original adoption and its Session-history or Run-transcript coordinate.
  *
  * @param value declared adoption of the original child delivery
  * @return adoption identity, history coordinate and observation time fields
  */
 public static Map<String,Object> adoption(ChildWorkResponse.Adoption value){
  var m=new LinkedHashMap<String,Object>();
  m.put("schema","cfa.child-adoption/1");
  m.put("runId",value.runId());m.put("callId",value.callId());m.put("messageId",value.messageId());
  m.put("stepRef",value.stepRef());m.put("at",WireScalars.microInstant(value.at()));
  if(value.historyPosition() instanceof ChildWorkResponse.SessionEntry entry)
   m.put("historyPosition",Map.of("kind","SESSION_ENTRY","sequence",Long.toString(entry.sequence())));
  else if(value.historyPosition() instanceof ChildWorkResponse.RunTranscript transcript)
   m.put("historyPosition",Map.of("kind","RUN_TRANSCRIPT","messageIndex",Long.toString(transcript.messageIndex())));
  else throw new IllegalArgumentException("Unknown Child adoption coordinate");
  return m;
 }
 /**
  * Encodes a child-delivery preimage without embedding its own delivery reference.
  *
  * @param source source Turn observation with its declared read cut
  * @param outputs exact ordered output references included in the delivery
  * @param effects exact ordered effect observations included in the delivery
  * @param text supplied delivery text
  * @return bounded canonical delivery material used to compute its reference
  */
 public static CanonicalMaterial deliveryMaterial(TurnResponse source,List<OutputRef> outputs,List<EffectObservation> effects,String text){return new CanonicalMaterial(RestrictedJcs.encode(mixed(deliveryFields(source,outputs,effects,text)),SessionObservationCodec.MAX_BYTES));}
 /**
  * Projects the complete declared delivery together with its material reference.
  *
  * @param d original child delivery and its retained reference
  * @return delivery fields including the declared delivery reference
  */
 public static Map<String,Object> delivery(ChildWorkResponse.Delivery d){var m=deliveryFields(d.source(),d.outputs(),d.effects(),d.text());m.put("deliveryRef",d.deliveryRef());return m;}
 private static Map<String,Object> deliveryFields(TurnResponse source,List<OutputRef> outputs,List<EffectObservation> effects,String text){
  var m=new LinkedHashMap<String,Object>();m.put("schema","cfa.child-delivery/1");m.put("source",Map.of("apiVersion","1","readCut",SessionObservationCodec.cut(source.readCut()),"turn",SessionObservationCodec.turn(source.turn())));m.put("outputText",text);
  m.put("outputs",outputs.stream().map(o->Map.of("outputId",o.outputId(),"kind",o.kind().name(),"contentRef",o.contentRef(),"byteLength",Long.toString(o.byteLength()),"mediaType",o.mediaType())).toList());
  m.put("effects",effects.stream().map(e->Map.of("operationRef",Map.of("scope",e.operationRef().scope(),"operationId",e.operationRef().operationId()),"revision",Long.toString(e.revision()),"effectKind",e.effectKind().name(),"effectKnowledge",e.effectKnowledge().name(),"dispatchKnowledge",e.dispatchKnowledge().name(),"evidenceRefs",e.evidenceRefs())).toList());return m;
 }
 private static Map<String,Object> lookup(CommandLookupRef r){return Map.of("scope",r.scope(),"key",r.key().value());}
 // Existing receipt writer returns its restricted node; no second JSON writer or parse round-trip.
 private static RestrictedJcs.Value mixed(Object value){
  if(value instanceof RestrictedJcs.Value n)return n;
  if(value instanceof Map<?,?> m){var n=new LinkedHashMap<String,RestrictedJcs.Value>();m.forEach((k,v)->n.put((String)k,mixed(v)));return RestrictedJcs.object(n);}
  if(value instanceof List<?> l)return RestrictedJcs.array(l.stream().map(ChildWorkCodec::mixed).toList());
  return node(value);
 }
}
