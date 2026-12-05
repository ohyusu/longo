package example.cutover;
import io.github.ohyusu.longo.api.content.MessageContent;
import io.github.ohyusu.longo.api.management.*;
import io.github.ohyusu.longo.api.session.*;
import io.github.ohyusu.longo.api.wire.*;
import io.github.ohyusu.longo.api.wire.CommandIntentInput.IntentActor;
import io.github.ohyusu.longo.api.wire.CommandIntentInput.ActorKind;
import io.github.ohyusu.longo.client.*;
import io.github.ohyusu.longo.protocol.decode.*;
import io.github.ohyusu.longo.protocol.management.ManagementCodec;
import java.net.URI;
import java.nio.file.*;
import java.time.Duration;
import java.util.*;
import java.util.concurrent.*;

/** Public HTTP only: no JDBC, service, provider credential, Release authoring or qualification. */
public final class BinaryCutoverClient {
 private static Path state;
 private static void require(boolean b,String code){if(!b)throw new IllegalStateException(code);}
 private static <T>T await(CompletionStage<T> s)throws Exception{return s.toCompletableFuture().get(25,TimeUnit.SECONDS);}
 private static void save(String n,byte[] b)throws Exception{Files.write(state.resolve(n+".json"),b,StandardOpenOption.CREATE_NEW);}
 private static byte[] read(String n)throws Exception{return Files.readAllBytes(state.resolve(n+".json"));}
 private static String key(String label,String kind){return "binary-"+label+"-"+kind;}
 private static CommandReceipt receipt(String n)throws Exception{return CommandReceiptReader.read(read(n));}
 private static CommandReceipt accepted(CommandReply<?> r){require(r instanceof CommandReply.Accepted<?>,"ACCEPTANCE_NOT_CONFIRMED_ORIGINAL_KEY_RETAINED");return ((CommandReply.Accepted<?>)r).receipt();}
 private static CommandReceipt found(CommandLookup r){require(r.status()==CommandLookup.Status.FOUND,"ORIGINAL_COMMAND_NOT_FOUND");return r.commandView().orElseThrow().receipt();}
 private static void same(String n,CommandReceipt r)throws Exception{require(Arrays.equals(read(n),CommandReceiptCodec.encode(r).bytes()),"ORIGINAL_RECEIPT_CHANGED");}
 public static void main(String[] args){
  try{
   require(args.length==6,"ARGUMENTS");state=Path.of(args[2]);Files.createDirectories(state);
   var uri=URI.create(args[1]);String mode=args[0],label=args[3],expected=args[4],target=args[5];
   try(var client=AgentClient.open(ClientOptions.of(uri,()->System.getenv("LONGO_BINARY_USER"),"research-auth","reader",ClientOptions.ActorKind.HUMAN,Duration.ofSeconds(20),4_194_304,16_777_216));
       var management=ManagementClient.open(new ManagementClient.Options(uri,()->System.getenv("LONGO_BINARY_ADMIN"),"research-application-proof",new IntentActor("research-auth","reader",ActorKind.HUMAN),Duration.ofSeconds(20),ManagementCodec.MAX_BYTES))){
    if(mode.equals("replay-policy")){
     var request=ManagementCodec.readUpdate(read(label+"-policy-request"));var bytes=read(label+"-policy-receipt");var before=await(management.policy());
     var lookup=await(management.command(management.policyLookup(request,key(label,"policy"))));require(lookup instanceof ManagementClient.Found,"ORIGINAL_POLICY_NOT_FOUND_AFTER_RESTART");
     require(Arrays.equals(bytes,ManagementCodec.receipt((ManagementCommandReceipt)((ManagementClient.Found)lookup).receipt()).bytes()),"ORIGINAL_POLICY_LOOKUP_CHANGED_AFTER_RESTART");
     var reply=await(management.replacePolicy(request,key(label,"policy")));require(reply instanceof ManagementClient.Accepted<?>,"ORIGINAL_POLICY_REPLAY_UNCONFIRMED_AFTER_RESTART");require(Arrays.equals(bytes,ManagementCodec.receipt((ManagementCommandReceipt)((ManagementClient.Accepted<?>)reply).receipt()).bytes()),"ORIGINAL_POLICY_REPLAY_CHANGED_AFTER_RESTART");
     var after=await(management.policy());require(before.revision()==after.revision()&&before.defaultReleaseRef().equals(after.defaultReleaseRef())&&before.admittedReleaseRefs().equals(after.admittedReleaseRefs()),"HISTORICAL_REPLAY_CHANGED_CURRENT_POLICY");save(label+"-replayed-after-restart",bytes);
    }else if(mode.equals("policy")){
     var before=await(management.policy());require(before.defaultReleaseRef().equals(expected)&&before.admittedReleaseRefs().equals(List.of(expected)),"ORIGINAL_POLICY_REQUIRED");
     save(label+"-before-policy",ManagementCodec.policy(before).bytes());
     var request=new ReleaseAdmissionPolicyUpdate(before.revision(),target,List.of(target));save(label+"-policy-request",ManagementCodec.update(request).bytes());
     var reply=await(management.replacePolicy(request,key(label,"policy")));require(reply instanceof ManagementClient.Accepted<?>,"POLICY_NOT_CONFIRMED_KEEP_ORIGINAL_KEY");
     var original=(ManagementCommandReceipt)((ManagementClient.Accepted<?>)reply).receipt();var bytes=ManagementCodec.receipt(original).bytes();save(label+"-policy-receipt",bytes);
     var lookup=await(management.command(management.policyLookup(request,key(label,"policy"))));require(lookup instanceof ManagementClient.Found,"ORIGINAL_POLICY_NOT_FOUND");
     require(Arrays.equals(bytes,ManagementCodec.receipt((ManagementCommandReceipt)((ManagementClient.Found)lookup).receipt()).bytes()),"ORIGINAL_POLICY_LOOKUP_CHANGED");
     var replay=await(management.replacePolicy(request,key(label,"policy")));require(replay instanceof ManagementClient.Accepted<?>,"POLICY_REPLAY_NOT_CONFIRMED");
     require(Arrays.equals(bytes,ManagementCodec.receipt((ManagementCommandReceipt)((ManagementClient.Accepted<?>)replay).receipt()).bytes()),"ORIGINAL_POLICY_REPLAY_CHANGED");
     var after=await(management.policy());require(after.revision()==before.revision()+1&&after.defaultReleaseRef().equals(target)&&after.admittedReleaseRefs().equals(List.of(target)),"EXACT_POLICY_CAS_REQUIRED");save(label+"-after-policy",ManagementCodec.policy(after).bytes());
    }else if((mode.equals("create")||mode.equals("create-only"))){
     var policy=await(management.policy());require(policy.defaultReleaseRef().equals(expected)&&policy.admittedReleaseRefs().equals(List.of(expected)),"NEW_ADMISSION_POLICY_REQUIRED");save(label+"-creation-policy",ManagementCodec.policy(policy).bytes());
     var scope=ParentScopeRef.of(await(client.creationScope()).scope());var create=accepted(await(client.createSession(scope,CreateSessionRequest.defaults(),CommandKey.of(key(label,"create")))));save(label+"-create",CommandReceiptCodec.encode(create).bytes());
     var session=((CommandReceipt.SessionCreated)create.result()).sessionRef();if(mode.equals("create"))try(var handle=client.session(session)){save(label+"-submit",CommandReceiptCodec.encode(accepted(await(handle.submit(SubmitRequest.text("Find the retention period and cite the published source."),CommandKey.of(key(label,"submit")))))).bytes());}
    }else{
     boolean nativeReleased=mode.equals("finish-native-released");
     String createName=nativeReleased?"create.receipt":label+"-create",submitName=nativeReleased?"submit.receipt":label+"-submit";
     var create=receipt(createName);var submit=receipt(submitName);var session=((CommandReceipt.SessionCreated)create.result()).sessionRef();var turn=((CommandReceipt.TurnAccepted)submit.result()).turnRef();require(turn.sessionRef().equals(session),"ORIGINAL_SESSION_TURN");
     same(createName,found(await(client.creationCommand(client.creationLookup(ParentScopeRef.of(create.commandRef().scope()),CommandKey.of(nativeReleased?"research-pause-create":key(label,"create")))))));
     try(var handle=client.session(session)){
      same(submitName,found(await(handle.command(CommandKey.of(nativeReleased?"research-pause-submit":key(label,"submit"))))));
      if(nativeReleased){
       // Independent native operator RELEASE already consumed each cause's sole release slot.
       // This mode only observes the original receipts and execution; never submits Longo RESUME.
       same("pause-a.receipt",found(await(handle.command(CommandKey.of("research-pause-a")))));
       same("pause-b.receipt",found(await(handle.command(CommandKey.of("research-pause-b")))));
       var gate=await(handle.pauseState(turn));
       require(gate.activeCauses().isEmpty()&&!gate.systemBlocked()&&(gate.gate()==TurnPauseResponse.Gate.OPEN||gate.gate()==TurnPauseResponse.Gate.TERMINAL),"NATIVE_RELEASE_NOT_PUBLICLY_OBSERVED");
       save(label+"-native-release-gate",SessionObservationCodec.encode(gate).bytes());
      }
      var value=await(handle.turn(turn));
      if(mode.equals("finish")||nativeReleased){
       long end=System.nanoTime()+TimeUnit.SECONDS.toNanos(90);while(value.turn().progress().state()!=TurnView.Progress.State.TERMINAL){require(System.nanoTime()<end,"ORIGINAL_TURN_NOT_TERMINAL");Thread.sleep(100);value=await(handle.turn(turn));}
       require(value.turn().progress().termination().orElseThrow().reason().name().equals("COMPLETED"),"ORIGINAL_TURN_NOT_COMPLETED");
       require(value.turn().effects().knownApplied()==2&&value.turn().effects().unknown()==0,"EXACT_TWO_READ_EFFECTS");
       Optional<OutputCursor> cursor=Optional.of(OutputCursor.first(value));var messages=new ArrayList<String>();int tools=0,pages=0;
       while(cursor.isPresent()){require(++pages<=16,"PAGE_BOUND");var current=cursor.orElseThrow();var page=await(handle.outputs(current,PageReadLimits.maximum()));
        for(var output:page.items()){var content=await(handle.content(PublicMaterialRef.from(output),ContentReadOptions.of(16_777_216)));if(content instanceof PublicContent.ToolResult)tools++;if(content instanceof PublicContent.Message message)for(var part:message.content())if(part instanceof MessageContent.Text text)messages.add(text.value());}cursor=current.next(page);}
       require(tools==2&&messages.contains("The retention period is 30 days. [policy](https://example.org/policy)"),"ACTUAL_PROVIDER_TOOL_RESULT_CONSUMPTION");
      }else if(mode.equals("held")){require(value.turn().progress().state()==TurnView.Progress.State.RUNNING,"ORIGINAL_HELD_RUNNING");}
      else if(mode.equals("restored")){var prior=ObservationReader.turn(read(label+"-held-turn"));require(value.turn().binding().equals(prior.turn().binding()),"ORIGINAL_TURN_BINDING_CHANGED");}
      else throw new IllegalStateException("MODE");
      save(label+"-"+mode+"-turn",SessionObservationCodec.encode(value).bytes());
     }
    }
   }
   System.out.println("PUBLIC_CLIENT_PASSED "+args[0]+" "+args[3]);
  }catch(Exception e){System.err.println("CLIENT_FAILURE "+e.getClass().getName());for(var f:Arrays.stream(e.getStackTrace()).limit(12).toList())System.err.println("CLIENT_FAILURE_AT "+f);System.exit(1);}
 }
}
