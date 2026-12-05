package io.github.ohyusu.longo.protocol.decode;
import io.github.ohyusu.longo.api.session.*;
import io.github.ohyusu.longo.api.wire.*;
import io.github.ohyusu.longo.protocol.json.*;
import java.nio.charset.StandardCharsets;
import java.util.*;
/** Closed shared reader for child commands, tool arguments and observations. @hidden */
public final class ChildWorkReader {
 private ChildWorkReader(){}
 /**
  * Reads the closed child destination and full submission request.
  * Optional history, Memory and Context declarations remain part of the original intent.
  *
  * @param b child request object with destination and submission fields
  * @return decoded child submission; no child work is admitted
  */
 public static ChildSubmitRequest submit(RawJsonValue.ObjectValue b){
  JsonFields.exact(b,Set.of("destination","submission"),Set.of());var input=obj(b,"submission");
  if(!RequestReaderV1.validateSubmit(input))throw JsonFields.invalid();var s=RequestReaderV1.readSubmit(input);
  Optional<SubmitRequest.History> h=s.history().map(x->x instanceof CommandIntentInput.ExactCommittedHead e?SubmitRequest.History.exactCommittedHead(e.head()):SubmitRequest.History.serialCommittedAtStart());
  var submission=SubmitRequest.of(s.input().content(),s.input().metadata(),h,s.expectedConfigRevision(),s.deadline());if(s.memory().isPresent())submission=submission.withMemory(s.memory().get());if(s.context().isPresent())submission=submission.withContext(s.context().get());return new ChildSubmitRequest(destination(obj(b,"destination")),submission);
 }
 /**
  * Reads an expected work revision and at most 1,024 child settlement items.
  * Settlement declarations do not themselves adopt or stop child work.
  *
  * @param b closed settlement request object
  * @return decoded revision-bound settlement request
  */
 public static ChildSettlementRequest settlement(RawJsonValue.ObjectValue b){
  JsonFields.exact(b,Set.of("expectedWorkRevision","items"),Set.of());var values=JsonFields.array(JsonFields.required(b,"items")).elements();if(values.size()>1024)throw JsonFields.invalid();
  return new ChildSettlementRequest(number(b,"expectedWorkRevision"),values.stream().map(x->{var o=JsonFields.object(x);JsonFields.exact(o,Set.of("workCommand","disposition","reasonCode"),Set.of("deliveryRef"));return new ChildSettlementRequest.Item(command(obj(o,"workCommand")),optText(o,"deliveryRef"),ChildSettlementRequest.Disposition.valueOf(text(o,"disposition")),text(o,"reasonCode"));}).toList());
 }
 /**
  * Reads the child tool's closed destination and text input arguments.
  *
  * @param raw UTF-8 JSON arguments bounded by the command-intent byte limit
  * @return a child destination with a text-only submission
  */
 public static ChildSubmitRequest toolSubmit(String raw){var b=root(raw);JsonFields.exact(b,Set.of("destination","input"),Set.of());return new ChildSubmitRequest(destination(obj(b,"destination")),SubmitRequest.text(text(b,"input")));}
 /**
  * Carries the original parent-side child-work command and requested goal revision.
  *
  * @param workCommand original child-work command to collect
  * @param goalRevision goal revision named by the collection request
  */
 public record Collection(CommandRef workCommand,long goalRevision){}
 /**
  * Reads closed collection tool arguments without collecting or adopting a result.
  *
  * @param raw UTF-8 JSON object containing workCommand and a positive goalRevision
  * @return the original work identity and requested goal revision
  */
 public static Collection toolCollect(String raw){var b=root(raw);JsonFields.exact(b,Set.of("workCommand","goalRevision"),Set.of());return new Collection(command(obj(b,"workCommand")),number(b,"goalRevision"));}
 static ChildDestination destination(RawJsonValue.ObjectValue b){
  return switch(text(b,"kind")){
   case "NEW_SESSION"->{JsonFields.exact(b,Set.of("kind","target"),Set.of());yield new ChildDestination.NewSession(target(obj(b,"target")));}
   case "FOLLOW_UP"->{JsonFields.exact(b,Set.of("kind","linkCommand","expectedGoalRevision"),Set.of());yield new ChildDestination.FollowUp(command(obj(b,"linkCommand")),number(b,"expectedGoalRevision"));}
   default->throw JsonFields.invalid();};
 }
 /**
  * Reads a bounded child-work observation and its retained command identities.
  * Any included delivery is checked against its canonical material digest; parsing does not authorize disclosure.
  *
  * @param bytes JSON observation bounded by the Session observation byte limit
  * @return the structurally validated child-work observation
  */
 public static ChildWorkResponse read(byte[] bytes){
  var b=StrictJsonReader.read(bytes,SessionObservationCodec.MAX_BYTES).root();
  JsonFields.exact(b,Set.of("apiVersion","schema","readCut","parentTurn","workCommand","linkCommand","goalRevision","workRevision","target","deadline","createLookup","admissionClosed"),Set.of("creation","submitLookup","submission","configuration","configurationRef","delivery","settlement","adoption","failureCode"));
  if(!text(b,"apiVersion").equals("1")||!text(b,"schema").equals("cfa.child-work/1"))throw JsonFields.invalid();
  var config=JsonFields.optional(b,"configuration").map(x->SessionConfigurationReader.configuration(JsonFields.object(x),text(b,"configurationRef")));
  if(config.isPresent()!=b.members().containsKey("configurationRef"))throw JsonFields.invalid();
  return new ChildWorkResponse(ObservationReader.cut(obj(b,"readCut")),ObservationReader.turnRef(obj(b,"parentTurn")),command(obj(b,"workCommand")),command(obj(b,"linkCommand")),number(b,"goalRevision"),number(b,"workRevision"),target(obj(b,"target")),JsonFields.microInstant(JsonFields.required(b,"deadline")),lookup(obj(b,"createLookup")),JsonFields.optional(b,"creation").map(x->CommandReceiptReader.read(JsonFields.object(x))),JsonFields.optional(b,"submitLookup").map(x->lookup(JsonFields.object(x))),JsonFields.optional(b,"submission").map(x->CommandReceiptReader.read(JsonFields.object(x))),config,JsonFields.optional(b,"delivery").map(x->delivery(JsonFields.object(x))),JsonFields.optional(b,"settlement").map(x->settled(JsonFields.object(x))),JsonFields.optional(b,"adoption").map(x->adoption(JsonFields.object(x))),optText(b,"failureCode"),bool(b,"admissionClosed"));
 }
 private static ChildWorkResponse.Delivery delivery(RawJsonValue.ObjectValue b){
  JsonFields.exact(b,Set.of("schema","source","outputs","effects","outputText","deliveryRef"),Set.of());if(!text(b,"schema").equals("cfa.child-delivery/1"))throw JsonFields.invalid();
  var source=obj(b,"source");JsonFields.exact(source,Set.of("apiVersion","readCut","turn"),Set.of());if(!text(source,"apiVersion").equals("1"))throw JsonFields.invalid();
  var turn=TurnResponse.of(ObservationReader.cut(obj(source,"readCut")),ObservationReader.turnValue(obj(source,"turn")));
  var outputs=JsonFields.array(JsonFields.required(b,"outputs")).elements().stream().map(x->ObservationReader.output(JsonFields.object(x))).toList();
  var effects=JsonFields.array(JsonFields.required(b,"effects")).elements().stream().map(x->ObservationReader.effect(JsonFields.object(x))).toList();
  var value=new ChildWorkResponse.Delivery(turn,outputs,effects,text(b,"outputText"),text(b,"deliveryRef"));if(!ChildWorkCodec.deliveryMaterial(turn,outputs,effects,value.text()).digest().equals(value.deliveryRef()))throw JsonFields.invalid();return value;
 }
 private static ChildWorkResponse.Settlement settled(RawJsonValue.ObjectValue b){JsonFields.exact(b,Set.of("command","disposition","reasonCode","at"),Set.of());return new ChildWorkResponse.Settlement(command(obj(b,"command")),ChildSettlementRequest.Disposition.valueOf(text(b,"disposition")),text(b,"reasonCode"),JsonFields.microInstant(JsonFields.required(b,"at")));}
 static ChildWorkResponse.Adoption adoption(RawJsonValue.ObjectValue b){
  JsonFields.exact(b,Set.of("schema","runId","callId","messageId","historyPosition","stepRef","at"),Set.of());
  if(!text(b,"schema").equals("cfa.child-adoption/1"))throw JsonFields.invalid();
  var position=obj(b,"historyPosition");
  ChildWorkResponse.HistoryPosition coordinate=switch(text(position,"kind")){
   case "SESSION_ENTRY" -> {
    JsonFields.exact(position,Set.of("kind","sequence"),Set.of());
    yield new ChildWorkResponse.SessionEntry(number(position,"sequence"));
   }
   case "RUN_TRANSCRIPT" -> {
    JsonFields.exact(position,Set.of("kind","messageIndex"),Set.of());
    yield new ChildWorkResponse.RunTranscript(number(position,"messageIndex"));
   }
   default -> throw JsonFields.invalid();
  };
  return new ChildWorkResponse.Adoption(text(b,"runId"),text(b,"callId"),text(b,"messageId"),coordinate,text(b,"stepRef"),JsonFields.microInstant(JsonFields.required(b,"at")));
 }

 static CommandRef command(RawJsonValue.ObjectValue b){JsonFields.exact(b,Set.of("scope","commandId"),Set.of());return CommandRef.of(text(b,"scope"),text(b,"commandId"));}
 private static ChildTargetRef target(RawJsonValue.ObjectValue b){JsonFields.exact(b,Set.of("targetId","bindingRef"),Set.of());return new ChildTargetRef(text(b,"targetId"),text(b,"bindingRef"));}
 private static CommandLookupRef lookup(RawJsonValue.ObjectValue b){JsonFields.exact(b,Set.of("scope","key"),Set.of());return CommandLookupRef.of(text(b,"scope"),CommandKey.of(text(b,"key")));}
 private static boolean bool(RawJsonValue.ObjectValue b,String k){var v=JsonFields.required(b,k);if(v instanceof RawJsonValue.BooleanValue x)return x.value();throw JsonFields.invalid();}
 private static RawJsonValue.ObjectValue root(String s){
  // Validate exact Java text before UTF-8 encoding can replace an unpaired surrogate.
  StrictJsonReader.validateValue(s,CommandIntentCodec.MAX_INTENT_BYTES);
  return StrictJsonReader.read(s.getBytes(StandardCharsets.UTF_8),CommandIntentCodec.MAX_INTENT_BYTES).root();
 }
 private static RawJsonValue.ObjectValue obj(RawJsonValue.ObjectValue b,String k){return JsonFields.object(JsonFields.required(b,k));}
 private static String text(RawJsonValue.ObjectValue b,String k){return JsonFields.string(JsonFields.required(b,k));}
 private static Optional<String> optText(RawJsonValue.ObjectValue b,String k){return JsonFields.optional(b,k).map(JsonFields::string);}
 private static long number(RawJsonValue.ObjectValue b,String k){return JsonFields.positiveCount(JsonFields.required(b,k));}
}
