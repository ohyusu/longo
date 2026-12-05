package example.managedchild;
import io.github.ohyusu.longo.api.session.*;
import io.github.ohyusu.longo.api.wire.*;
import io.github.ohyusu.longo.client.*;
import java.net.URI;
import java.nio.file.*;
import java.time.Duration;
import java.util.*;
import java.util.concurrent.*;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;
public final class BranchClient {
 static final JsonMapper JSON=JsonMapper.builder().build();
 public static void main(String[] args)throws Exception {
  var config=JSON.readTree(Files.readAllBytes(Path.of(args[1])));var original=JSON.readTree(Files.readAllBytes(Path.of(args[2]).resolve("original.json")));
  var options=ClientOptions.of(URI.create(config.get("sessionBaseUri").stringValue()),()->{try{return Files.readString(Path.of(config.get("credentialFile").stringValue())).strip();}catch(Exception e){throw new IllegalStateException(e);}},config.get("issuerId").stringValue(),config.get("subjectId").stringValue(),ClientOptions.ActorKind.SERVICE,Duration.ofSeconds(20),4194304,1048576);
  try(var client=AgentClient.open(options)) {
   if(args[0].equals("exercise"))exercise(client,original,Path.of(args[3]));
   else verify(client,original,Path.of(args[3]),Path.of(args[4]));
  }
 }
 static void exercise(AgentClient client,JsonNode original,Path out)throws Exception {
  Files.createDirectory(out);var parent=ParentScopeRef.of(original.get("parentScope").stringValue());var source=SessionRef.of(original.get("sessionScope").stringValue(),original.get("sessionId").stringValue());
  try(var handle=client.session(source)) {
   var snapshot=await(handle.snapshot());save(out.resolve("source-snapshot.json"),SessionObservationCodec.encode(snapshot).bytes());
   var request=new ForkSessionRequest(source,new ForkSessionRequest.Prefix(snapshot.historyHead()),CreateSessionRequest.defaults());var key=CommandKey.of("branch-original-prefix");
   var concurrent=new ArrayList<CompletableFuture<CommandReply<CommandReceipt.SessionForked>>>();for(int i=0;i<8;i++)concurrent.add(client.forkSession(parent,request,key).toCompletableFuture());
   CompletableFuture.allOf(concurrent.toArray(CompletableFuture[]::new)).get(30,TimeUnit.SECONDS);
   var first=accepted(concurrent.get(0).join());for(var response:concurrent)require(accepted(response.join()).receipt().equals(first.receipt()),"CONCURRENT_ORIGINAL_WINNER");
   save(out.resolve("fork-receipt.json"),CommandReceiptCodec.encode(first.receipt()).bytes());var target=first.result().sessionRef();require(first.result().targetInitialHistoryHead()==1,"ONE_GENESIS_HEAD");
   try(var fork=client.session(target)) {
    require(await(fork.snapshot()).historyHead()==1,"NO_COPIED_FACTS");
    var second=accepted(await(client.forkSession(parent,new ForkSessionRequest(target,new ForkSessionRequest.Prefix(1),CreateSessionRequest.defaults()),CommandKey.of("branch-inherited-prefix"))));save(out.resolve("fork-of-fork-receipt.json"),CommandReceiptCodec.encode(second.receipt()).bytes());
    var suffix=accepted(await(handle.submit(SubmitRequest.text("BRANCH SOURCE_SUFFIX"),CommandKey.of("source-new-suffix"))));save(out.resolve("source-suffix-receipt.json"),CommandReceiptCodec.encode(suffix.receipt()).bytes());terminal(handle,suffix.result().turnRef());
    require(accepted(await(client.forkSession(parent,request,key))).receipt().equals(first.receipt()),"REPLAY_AFTER_SOURCE_ADVANCE");
    var next=accepted(await(fork.submit(SubmitRequest.text("BRANCH FOLLOWUP"),CommandKey.of("branch-next-step"))));save(out.resolve("branch-submit-receipt.json"),CommandReceiptCodec.encode(next.receipt()).bytes());var ended=terminal(fork,next.result().turnRef());save(out.resolve("branch-terminal.json"),SessionObservationCodec.encode(ended).bytes());
    require(!ended.turn().binding().executionRef().orElseThrow().id().equals(original.get("runId").stringValue()),"NEW_RUN_IDENTITY");
    var old=await(handle.snapshot());require(old.historyHead()>snapshot.historyHead(),"SOURCE_ADVANCED");
    json(out.resolve("original.json"),Map.of("sourceScope",source.scope(),"sourceSession",source.sessionId(),"sourceHead",snapshot.historyHead(),"parentScope",parent.value(),"targetScope",target.scope(),"targetSession",target.sessionId(),"targetTurn",next.result().turnRef().turnId(),"targetRun",ended.turn().binding().executionRef().orElseThrow().id(),"secondTarget",second.result().sessionRef().sessionId()));
    json(out.resolve("result.json"),Map.of("passed",true,"concurrentSameKey",8,"forks",2,"sourceAdvancedAfterFork",true,"newStepCompleted",true,"schema","branch.pg-diagnostic/1"));
   }
  }
 }
 static void verify(AgentClient client,JsonNode child,Path out,Path result)throws Exception {
  var original=JSON.readTree(Files.readAllBytes(out.resolve("original.json")));var parent=ParentScopeRef.of(original.get("parentScope").stringValue());var source=SessionRef.of(original.get("sourceScope").stringValue(),original.get("sourceSession").stringValue());
  var request=new ForkSessionRequest(source,new ForkSessionRequest.Prefix(original.get("sourceHead").longValue()),CreateSessionRequest.defaults());
  require(Arrays.equals(Files.readAllBytes(out.resolve("fork-receipt.json")),CommandReceiptCodec.encode(accepted(await(client.forkSession(parent,request,CommandKey.of("branch-original-prefix")))).receipt()).bytes()),"RESTART_ORIGINAL_RECEIPT");
  require(Arrays.equals(Files.readAllBytes(out.resolve("fork-receipt.json")),CommandReceiptCodec.encode(await(client.creationCommand(CommandLookupRef.of(parent.value(),CommandKey.of("branch-original-prefix")))).commandView().orElseThrow().receipt()).bytes()),"RESTART_ORIGINAL_LOOKUP");
  var target=SessionRef.of(original.get("targetScope").stringValue(),original.get("targetSession").stringValue());try(var handle=client.session(target)) {
   var ended=await(handle.turn(TurnRef.of(target,original.get("targetTurn").stringValue())));require(ended.turn().progress().termination().orElseThrow().reason()==TurnView.Termination.Reason.COMPLETED,"RESTART_COMPLETED");require(ended.turn().binding().executionRef().orElseThrow().id().equals(original.get("targetRun").stringValue()),"RESTART_ORIGINAL_RUN");
   require(Arrays.equals(Files.readAllBytes(out.resolve("branch-submit-receipt.json")),CommandReceiptCodec.encode(await(handle.command(CommandKey.of("branch-next-step"))).commandView().orElseThrow().receipt()).bytes()),"RESTART_ORIGINAL_SUBMIT");
  }
  try(var sourceHandle=client.session(source)){for(String label:List.of("one","two")){var ref=child.get(label);var work=await(sourceHandle.childWork(CommandRef.of(ref.get("scope").stringValue(),ref.get("commandId").stringValue())));require(work.adoption().orElseThrow().runId().equals(child.get("runId").stringValue()),"CHILD_ADOPTION_NOT_TRANSFERRED");}}
  json(result,Map.of("passed",true,"originalReceipt",true,"originalRun",true,"originalChildAdoption",true,"schema","branch.pg-restart/1"));
 }
 static TurnResponse terminal(SessionHandle handle,TurnRef turn)throws Exception {long end=System.nanoTime()+TimeUnit.SECONDS.toNanos(50);while(System.nanoTime()<end){var result=await(handle.turn(turn));if(result.turn().progress().state()==TurnView.Progress.State.TERMINAL){require(result.turn().progress().termination().orElseThrow().reason()==TurnView.Termination.Reason.COMPLETED,"COMPLETED_TURN:"+result.turn().progress().termination());return result;}Thread.sleep(20);}throw new IllegalStateException("TURN_TIMEOUT");}
 @SuppressWarnings("unchecked") static <T extends CommandReceipt.Result> CommandReply.Accepted<T> accepted(CommandReply<T> value){if(!(value instanceof CommandReply.Accepted<?>))throw new IllegalStateException("NOT_ACCEPTED:"+(value instanceof CommandReply.AcceptanceUnconfirmed<?> u ? u.reason()+":"+u.errorDeclaration().map(e->e.code()+":"+e.admissionKnowledge()).orElse("none") : value));return (CommandReply.Accepted<T>)value;}
 static <T>T await(CompletionStage<T> value)throws Exception{return value.toCompletableFuture().get(20,TimeUnit.SECONDS);}
 static void require(boolean value,String reason){if(!value)throw new IllegalStateException(reason);}
 static void save(Path path,byte[] value)throws Exception {Files.write(path,value,StandardOpenOption.CREATE_NEW);}
 static void json(Path path,Object value)throws Exception {save(path,JSON.writeValueAsBytes(value));}
}
