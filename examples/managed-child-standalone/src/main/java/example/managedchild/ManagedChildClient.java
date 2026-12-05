package example.managedchild;

import io.github.ohyusu.longo.api.content.MessageContent;
import io.github.ohyusu.longo.api.profile.EffectiveProfile;
import io.github.ohyusu.longo.api.session.*;
import io.github.ohyusu.longo.api.wire.*;
import io.github.ohyusu.longo.client.AgentClient;
import io.github.ohyusu.longo.client.ClientOptions;
import io.github.ohyusu.longo.protocol.json.StrictJsonReader;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.nio.file.*;
import java.security.MessageDigest;
import java.time.Duration;
import java.util.*;
import java.util.concurrent.*;
import java.util.function.Predicate;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

/** Public HTTP-only original parent/child consumer; no database or execution authority. */
public final class ManagedChildClient {
    private static final JsonMapper JSON=JsonMapper.builder().build();
    private ManagedChildClient(){}
    public static void main(String[] args)throws Exception{
        require(args.length==3||args.length==4,"exercise CONFIG NEW_EVIDENCE | verify CONFIG ORIGINAL_EVIDENCE NEW_RESULT");
        var c=JSON.readTree(read(Path.of(args[1]),65536));
        require(c.propertyNames().equals(Set.of("schema","sessionBaseUri","credentialFile","issuerId","subjectId","commandPrefix","controlDirectory","targetStateFile","targetId"))&&text(c,"schema").equals("example.managed-child-http/1"),"EXACT_CONFIG");
        var token=new String(read(Path.of(text(c,"credentialFile")),16384),StandardCharsets.UTF_8).strip();
        var options=ClientOptions.of(URI.create(text(c,"sessionBaseUri")),()->token,text(c,"issuerId"),text(c,"subjectId"),ClientOptions.ActorKind.SERVICE,Duration.ofSeconds(20),4194304,1048576);
        try(var client=AgentClient.open(options)){
            if(args[0].equals("exercise")&&args.length==3)exercise(client,c,Path.of(args[2]));
            else if(args[0].equals("verify")&&args.length==4)verify(client,c,Path.of(args[2]),Path.of(args[3]));
            else throw new IllegalArgumentException("EXACT_MODE_ARGUMENTS");
        }
    }
    private static void exercise(AgentClient client,JsonNode c,Path out)throws Exception{
        Files.createDirectory(out);Path controls=Path.of(text(c,"controlDirectory"));String prefix=text(c,"commandPrefix");
        byte[] targetState=read(Path.of(text(c,"targetStateFile")),1048576);
        var target=target(targetState,text(c,"targetId"));
        save(out,"target-state.json",targetState);
        var parent=await(client.creationScope());save(out,"parent.json",SessionObservationCodec.encode(parent).bytes());
        var created=accepted(await(client.createSession(ParentScopeRef.of(parent.scope()),CreateSessionRequest.defaults(),key(prefix,"create-parent"))));receipt(out,"create-parent",created.receipt());
        var profile=created.receipt().effectiveProfile().value();
        require(profile.execution() instanceof io.github.ohyusu.longo.api.profile.EffectiveProfile.PgExecution
                && profile.limits().session().maxChildSessions()>0 && profile.limits().session().maxChildGoals()>0
                && profile.execution().actions().containsAll(List.of(
                        io.github.ohyusu.longo.api.profile.EffectiveProfile.Action.SUBMIT_CHILD,
                        io.github.ohyusu.longo.api.profile.EffectiveProfile.Action.SETTLE_CHILD_WORK))
                && profile.guarantees().containsAll(List.of(
                        io.github.ohyusu.longo.api.profile.GuaranteeRef.of("cfa.child.same-session-follow-up",1),
                        io.github.ohyusu.longo.api.profile.GuaranteeRef.of("cfa.child.exact-source-adoption",1),
                        io.github.ohyusu.longo.api.profile.GuaranteeRef.of("cfa.child.required-work-barrier",1))),
                "EXPLICIT_PG_CHILD_CAPABILITIES");
        var session=created.result().sessionRef();
        try(var s=client.session(session)){
            var submitted=accepted(await(s.submit(SubmitRequest.text("MANAGED_CHILD parent ORIGINAL_PARENT"),key(prefix,"parent"))));receipt(out,"parent",submitted.receipt());
            require(submitted.receipt().equals(accepted(await(s.submit(SubmitRequest.text("MANAGED_CHILD parent ORIGINAL_PARENT"),key(prefix,"parent")))).receipt()),"PARENT_REPLAY_CHANGED");
            var turn=submitted.result().turnRef();var pending=marker(controls,"parent-request-1-pending.json");
            var busy=await(s.turn(turn));require(busy.turn().progress().state()!=TurnView.Progress.State.TERMINAL,"ORIGINAL_PARENT_BUSY");
            String run=busy.turn().binding().executionRef().orElseThrow().id();require(run.equals(text(pending,"runId")),"PARENT_ORIGINAL_RUN");
            save(out,"parent-busy.json",SessionObservationCodec.encode(busy).bytes());
            var oneIntent=new ChildSubmitRequest(new ChildDestination.NewSession(target),SubmitRequest.text("MANAGED_CHILD goal ONE"));
            var one=accepted(await(s.submitChild(turn,oneIntent,key(prefix,"child-one"))));receipt(out,"child-one",one.receipt());
            require(one.result().goalRevision()==1&&one.result().linkCommand().equals(one.receipt().commandRef()),"FIRST_WORK_IS_ORIGINAL_LINK");
            require(one.receipt().equals(accepted(await(s.submitChild(turn,oneIntent,key(prefix,"child-one")))).receipt()),"ORIGINAL_CHILD_REPLAY_CHANGED");
            json(controls.resolve("work-one-accepted.json"),Map.of("schema","example.managed-child-work-marker/1","runId",run,"workCommand",ChildWorkCodec.command(one.receipt().commandRef()),"linkCommand",ChildWorkCodec.command(one.result().linkCommand()),"goalRevision","1"));
            marker(controls,"parent-request-2-pending.json");
            var first=work(s,one.receipt().commandRef(),v->v.adoption().isPresent());validate(first,run,1,"CHILD_RESULT_ONE");save(out,"child-one-before-followup.json",ChildWorkCodec.encode(first).bytes());
            require(await(s.turn(turn)).turn().progress().state()!=TurnView.Progress.State.TERMINAL,"FOLLOWUP_ORIGINAL_PARENT_BUSY");
            var followIntent=new ChildSubmitRequest(new ChildDestination.FollowUp(first.linkCommand(),first.goalRevision()),SubmitRequest.text("MANAGED_CHILD goal TWO"));
            var two=accepted(await(s.submitChild(turn,followIntent,key(prefix,"child-two"))));receipt(out,"child-two",two.receipt());
            require(two.result().goalRevision()==2&&two.result().linkCommand().equals(one.result().linkCommand())&&!two.receipt().commandRef().equals(one.receipt().commandRef()),"FOLLOWUP_ORIGINAL_LINK_CAS");
            require(two.receipt().equals(accepted(await(s.submitChild(turn,followIntent,key(prefix,"child-two")))).receipt()),"FOLLOWUP_REPLAY_CHANGED");
            json(controls.resolve("work-two-accepted.json"),Map.of("schema","example.managed-child-work-marker/1","runId",run,"workCommand",ChildWorkCodec.command(two.receipt().commandRef()),"linkCommand",ChildWorkCodec.command(two.result().linkCommand()),"goalRevision","2"));
            var ended=terminal(s,turn);require(ended.turn().progress().termination().orElseThrow().reason()==TurnView.Termination.Reason.COMPLETED&&ended.turn().binding().executionRef().orElseThrow().id().equals(run),"ORIGINAL_PARENT_COMPLETED");save(out,"parent-final.json",SessionObservationCodec.encode(ended).bytes());
            var firstFinal=await(s.childWork(one.receipt().commandRef()));var second=work(s,two.receipt().commandRef(),v->v.adoption().isPresent());validate(firstFinal,run,1,"CHILD_RESULT_ONE");validate(second,run,2,"CHILD_RESULT_TWO");
            require(firstFinal.creation().orElseThrow().equals(second.creation().orElseThrow())&&firstFinal.configuration().orElseThrow().equals(second.configuration().orElseThrow()),"FOLLOWUP_REUSED_EXACT_SESSION_CONFIGURATION");
            require(!firstFinal.submission().orElseThrow().commandRef().equals(second.submission().orElseThrow().commandRef()),"TWO_EXACT_CHILD_SUBMISSIONS");
            require(!firstFinal.adoption().orElseThrow().callId().equals(second.adoption().orElseThrow().callId())&&!firstFinal.adoption().orElseThrow().stepRef().equals(second.adoption().orElseThrow().stepRef()),"TWO_ORIGINAL_COLLECT_OCCURRENCES");
            save(out,"child-one.json",ChildWorkCodec.encode(firstFinal).bytes());save(out,"child-two.json",ChildWorkCodec.encode(second).bytes());
            originalChildKeys(client,firstFinal,out,"one");originalChildKeys(client,second,out,"two");
            var texts=outputs(s,ended,out);require(texts.contains("PARENT_DONE")&&texts.contains("CHILD_RESULT_ONE")&&texts.contains("CHILD_RESULT_TWO"),"PARENT_OUTPUTS_CONTAIN_BOTH_ORIGINAL_COLLECTIONS");
            json(out.resolve("original.json"),Map.of("schema","example.managed-child-original/1","parentScope",parent.scope(),"sessionScope",session.scope(),"sessionId",session.sessionId(),"runId",run,"commandPrefix",prefix,"one",ChildWorkCodec.command(one.receipt().commandRef()),"two",ChildWorkCodec.command(two.receipt().commandRef())));
            var providers=providerSnapshot(controls);require(providers.size()==10,"FIVE_ACTUAL_PROVIDER_REQUEST_RESPONSE_PAIRS");
            json(out.resolve("result.json"),Map.of("schema","example.managed-child-result/1","passed",true,"providerRequests",5,"parentRunId",run,"goalRevisions",List.of(1,2),"configurationRevision",firstFinal.configuration().orElseThrow().revision(),"providerFiles",providers,"fullChildQualification",false));
        }
    }
    private static void verify(AgentClient client,JsonNode c,Path original,Path result)throws Exception{
        var saved=JSON.readTree(read(original.resolve("original.json"),65536));var old=JSON.readTree(read(original.resolve("result.json"),1048576));String prefix=text(saved,"commandPrefix");require(prefix.equals(text(c,"commandPrefix")),"ORIGINAL_KEYS_REQUIRED");Path controls=Path.of(text(c,"controlDirectory"));var before=providerSnapshot(controls);require(JSON.valueToTree(before).equals(old.get("providerFiles")),"ORIGINAL_PROVIDER_FILES_CHANGED");
        same(await(client.creationCommand(CommandLookupRef.of(text(saved,"parentScope"),key(prefix,"create-parent")))),original.resolve("create-parent-receipt.json"));
        var ref=SessionRef.of(text(saved,"sessionScope"),text(saved,"sessionId"));
        try(var s=client.session(ref)){
            for(String k:List.of("parent","child-one","child-two"))same(await(s.command(key(prefix,k))),original.resolve(k+"-receipt.json"));
            for(String label:List.of("one","two")){
                var field=saved.get(label);var w=await(s.childWork(CommandRef.of(text(field,"scope"),text(field,"commandId"))));validate(w,text(saved,"runId"),label.equals("one")?1:2,label.equals("one")?"CHILD_RESULT_ONE":"CHILD_RESULT_TWO");
                var prior=JSON.readTree(read(original.resolve("child-"+label+".json"),1048576));var current=JSON.readTree(ChildWorkCodec.encode(w).bytes());
                for(String name:List.of("workCommand","linkCommand","goalRevision","target","deadline","createLookup","creation","submitLookup","submission","configuration","configurationRef","delivery","adoption"))require(Objects.equals(prior.get(name),current.get(name)),"ORIGINAL_CHILD_FACT_CHANGED:"+name);
                originalChildKeys(client,w,null,label);
            }
            var receipt=await(s.command(key(prefix,"parent"))).commandView().orElseThrow().receipt();var turn=((CommandReceipt.TurnAccepted)receipt.result()).turnRef();var ended=await(s.turn(turn));require(ended.turn().progress().state()==TurnView.Progress.State.TERMINAL&&ended.turn().progress().termination().orElseThrow().reason()==TurnView.Termination.Reason.COMPLETED&&ended.turn().binding().executionRef().orElseThrow().id().equals(text(saved,"runId")),"ORIGINAL_RUN_RECOVERY");
            var texts=outputs(s,ended,null);require(texts.contains("PARENT_DONE")&&texts.contains("CHILD_RESULT_ONE")&&texts.contains("CHILD_RESULT_TWO"),"ORIGINAL_OUTPUTS_RECOVERY");
            require(before.equals(providerSnapshot(controls)),"RESTART_DISPATCHED_PROVIDER");json(result,Map.of("schema","example.managed-child-recovery/1","passed",true,"originalParentCommands",4,"originalChildCreation",1,"originalChildSubmissions",2,"originalConfigurationRevision",old.get("configurationRevision").longValue(),"newCommands",0,"newProviderRequests",0,"runId",text(saved,"runId")));
        }
    }
    private static ChildTargetRef target(byte[] original,String targetId) {
        StrictJsonReader.read(original,1048576); // Reject duplicate JSON keys before selecting the closed entry.
        var state=JSON.readTree(original);
        require(state.propertyNames().equals(Set.of("schema","targets"))&&text(state,"schema").equals("cfa.managed-child-target-state/1")
                &&state.get("targets").isArray()&&state.get("targets").size()>0&&state.get("targets").size()<=64,"ORIGINAL_TARGET_STATE_REQUIRED");
        var seen=new HashSet<String>();ChildTargetRef selected=null;
        for(var entry:state.get("targets")) {
            require(entry.propertyNames().equals(Set.of("targetId","bindingRef","descriptor")),"EXACT_TARGET_ENTRY");
            var ref=new ChildTargetRef(text(entry,"targetId"),text(entry,"bindingRef"));
            require(seen.add(ref.targetId())&&entry.get("descriptor").isObject()
                    &&text(entry.get("descriptor"),"schema").equals("cfa.pg-child-target/1")
                    &&text(entry.get("descriptor"),"targetId").equals(ref.targetId()),"ORIGINAL_TARGET_DESCRIPTOR");
            if(ref.targetId().equals(targetId))selected=ref;
        }
        require(selected!=null,"REGISTERED_TARGET_REQUIRED");return selected;
    }
    private static void validate(ChildWorkResponse w,String run,long goal,String text){
        require(w.goalRevision()==goal&&w.failureCode().isEmpty()&&w.settlement().isEmpty()&&w.creation().isPresent()&&w.submission().isPresent()&&w.delivery().isPresent()&&w.adoption().isPresent(),"EXACT_DELIVERED_ADOPTED_WORK");
        var d=w.delivery().orElseThrow();require(d.source().turn().progress().state()==TurnView.Progress.State.TERMINAL&&d.source().turn().progress().termination().orElseThrow().reason()==TurnView.Termination.Reason.COMPLETED&&d.text().contains(text),"EXACT_TERMINAL_CHILD_DELIVERY");
        require(w.adoption().orElseThrow().historyPosition() instanceof ChildWorkResponse.RunTranscript position && position.messageIndex()>0,"EXPLICIT_ORIGINAL_RUN_TRANSCRIPT_POSITION");
        require(w.adoption().orElseThrow().runId().equals(run)&&w.configuration().orElseThrow().revision()>0&&w.configuration().orElseThrow().commandRef().isPresent(),"ORIGINAL_PARENT_ADOPTION_AND_CHILD_UPDATE");
    }
    private static void originalChildKeys(AgentClient client,ChildWorkResponse w,Path out,String label)throws Exception{
        var created=await(client.creationCommand(w.createLookup()));require(created.status()==CommandLookup.Status.FOUND&&created.commandView().orElseThrow().receipt().equals(w.creation().orElseThrow()),"ORIGINAL_CHILD_CREATE_KEY");
        var targetProfile=w.creation().orElseThrow().effectiveProfile().value();
        require(targetProfile.capabilities().equals(List.of(EffectiveProfile.Capability.SESSION_UPDATES,
                EffectiveProfile.Capability.TURN_PUBLICATION))
                &&targetProfile.limits().session().maxSessionUpdates()==1
                &&targetProfile.limits().session().maxSessionPauseCauses()==0
                &&w.configuration().orElseThrow().revision()==1,"EXACT_TARGET_ORIGINAL_CONFIGURATION_CONTRACT");
        var child=((CommandReceipt.SessionCreated)w.creation().orElseThrow().result()).sessionRef();try(var s=client.session(child)){
            var submitted=await(s.command(w.submitLookup().orElseThrow().key()));require(submitted.status()==CommandLookup.Status.FOUND&&submitted.commandView().orElseThrow().receipt().equals(w.submission().orElseThrow()),"ORIGINAL_CHILD_SUBMIT_KEY");
            var configuration=await(s.configuration());require(configuration.configuration().equals(w.configuration().orElseThrow()),"ORIGINAL_CHILD_CONFIGURATION_CURRENT");
            if(out!=null){save(out,"child-"+label+"-create-receipt.json",CommandReceiptCodec.encode(created.commandView().orElseThrow().receipt()).bytes());save(out,"child-"+label+"-submit-receipt.json",CommandReceiptCodec.encode(submitted.commandView().orElseThrow().receipt()).bytes());save(out,"child-"+label+"-configuration.json",w.configuration().orElseThrow().bytes());}
        }
    }
    private static List<String> outputs(SessionHandle s,TurnResponse turn,Path out)throws Exception{
        var texts=new ArrayList<String>();var cursor=Optional.of(OutputCursor.first(turn));long count=0;
        for(int page=0;cursor.isPresent();page++){require(page<16,"OUTPUT_BOUND");var p=await(s.outputs(cursor.orElseThrow(),PageReadLimits.maximum()));if(out!=null)save(out,"outputs-"+page+".json",SessionObservationCodec.encode(p).bytes());
            for(var item:p.items()){var material=await(s.content(PublicMaterialRef.from(item),ContentReadOptions.of(1048576)));if(material instanceof PublicContent.Message m){for(var part:m.content())if(part instanceof MessageContent.Text t)texts.add(t.value());}else if(material instanceof PublicContent.ToolResult t){texts.add(t.payload().requireTextOnly());}else throw new IllegalStateException("EXACT_PUBLIC_CHILD_OUTPUT_KIND");count++;}
            cursor=cursor.orElseThrow().next(p);}
        require(count==turn.turn().outputs().count(),"EXACT_OUTPUT_COUNT");if(out!=null)json(out.resolve("output-texts.json"),texts);return List.copyOf(texts);
    }
    private static ChildWorkResponse work(SessionHandle s,CommandRef ref,Predicate<ChildWorkResponse> ready)throws Exception{long end=System.nanoTime()+TimeUnit.SECONDS.toNanos(45);do{var v=await(s.childWork(ref));if(ready.test(v))return v;require(v.failureCode().isEmpty(),"CHILD_WORK_FAILED");Thread.sleep(20);}while(System.nanoTime()<end);throw new IllegalStateException("ORIGINAL_CHILD_WORK_PENDING");}
    private static TurnResponse terminal(SessionHandle s,TurnRef ref)throws Exception{long end=System.nanoTime()+TimeUnit.SECONDS.toNanos(45);do{var v=await(s.turn(ref));if(v.turn().progress().state()==TurnView.Progress.State.TERMINAL)return v;Thread.sleep(20);}while(System.nanoTime()<end);throw new IllegalStateException("ORIGINAL_PARENT_NOT_TERMINAL");}
    private static JsonNode marker(Path c,String name)throws Exception{long end=System.nanoTime()+TimeUnit.SECONDS.toNanos(30);while(!Files.isRegularFile(c.resolve(name),LinkOption.NOFOLLOW_LINKS)&&System.nanoTime()<end)Thread.sleep(10);return JSON.readTree(read(c.resolve(name),65536));}
    private static Map<String,String> providerSnapshot(Path controls)throws Exception{var result=new TreeMap<String,String>();try(var paths=Files.list(controls.resolve("provider-entries"))){for(var p:paths.filter(v->v.getFileName().toString().matches("(?:request|response)-[0-9]{6}\\.json")).toList())result.put(p.getFileName().toString(),HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(Files.readAllBytes(p))));}return result;}
    private static void same(CommandLookup lookup,Path original)throws Exception{require(lookup.status()==CommandLookup.Status.FOUND&&Arrays.equals(CommandReceiptCodec.encode(lookup.commandView().orElseThrow().receipt()).bytes(),read(original,1048576)),"ORIGINAL_RECEIPT_CHANGED");}
    private static void receipt(Path out,String name,CommandReceipt r)throws Exception{save(out,name+"-receipt.json",CommandReceiptCodec.encode(r).bytes());}
    private static CommandKey key(String prefix,String name){return CommandKey.of(prefix+"-"+name);}
    @SuppressWarnings("unchecked") private static <T extends CommandReceipt.Result>CommandReply.Accepted<T> accepted(CommandReply<T> r){require(r instanceof CommandReply.Accepted<?>,"COMMAND_NOT_ACCEPTED");return(CommandReply.Accepted<T>)r;}
    private static <T>T await(CompletionStage<T> s)throws Exception{return s.toCompletableFuture().get(20,TimeUnit.SECONDS);}
    private static String text(JsonNode n,String key){var v=n.get(key);require(v!=null&&v.isString()&&!v.stringValue().isBlank(),"TEXT_REQUIRED:"+key);return v.stringValue();}
    private static byte[] read(Path p,int max)throws Exception{require(Files.isRegularFile(p,LinkOption.NOFOLLOW_LINKS),"REGULAR_ORIGINAL_FILE");try(var in=Files.newInputStream(p,LinkOption.NOFOLLOW_LINKS)){var b=in.readNBytes(max+1);require(b.length<=max,"ORIGINAL_FILE_BOUND");return b;}}
    private static void json(Path p,Object v)throws Exception {
        byte[] bytes=JSON.writeValueAsBytes(v);
        Path pending=Files.createTempFile(p.toAbsolutePath().getParent(),".child-control-",".tmp");
        try {
            Files.write(pending,bytes,StandardOpenOption.WRITE,StandardOpenOption.TRUNCATE_EXISTING);
            Files.createLink(p,pending); // Publish complete bytes without replacing an original marker.
        } finally {Files.deleteIfExists(pending);}
    }
    private static void save(Path p,String name,byte[] bytes)throws Exception{Files.write(p.resolve(name),bytes,StandardOpenOption.CREATE_NEW);}
    private static void require(boolean ok,String code){if(!ok)throw new IllegalStateException(code);}
}
