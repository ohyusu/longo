package example.memory;

import java.util.stream.Collectors;
import static example.memory.MemoryFixture.*;
import io.github.ohyusu.longo.api.Agent;
import io.github.ohyusu.longo.api.session.*;
import io.github.ohyusu.longo.api.wire.*;
import io.github.ohyusu.longo.client.AgentClient;
import io.github.ohyusu.longo.client.ClientOptions;
import io.github.ohyusu.longo.harness.AgentHarness;
import io.github.ohyusu.longo.harness.HarnessAgent;
import io.github.ohyusu.longo.harness.session.MemoryOptions;
import io.github.ohyusu.longo.http.SessionPrincipal;
import io.github.ohyusu.longo.http.SessionHttpServer;
import java.nio.file.*;
import java.time.Duration;
import java.time.Instant;
import java.util.*;
import java.util.concurrent.atomic.*;
import tools.jackson.databind.JsonNode;

/** One external application, the same public operations through direct and HTTP access. */
public final class MemoryMain {
    private static final CommandIntentInput.IntentActor ACTOR = new CommandIntentInput.IntentActor("memory-consumer", "operator", CommandIntentInput.ActorKind.SERVICE);
    private MemoryMain() {}
    public static void main(String[] args) {
        try { require(args.length==2,"CONFIG_AND_RESULT_REQUIRED");run(JSON.readTree(read(Path.of(args[0]),65536)),Path.of(args[1])); }
        catch(Exception e){System.err.println("MEMORY_CONSUMER_FAILED:"+e.getClass().getSimpleName()+":"+e.getMessage());System.exit(1);}
    }
    private static void run(JsonNode config,Path resultFile)throws Exception {
        fields(config,Set.of("schema","driver","endpointUri","credentialFile","controlDirectory"));
        require(text(config,"schema").equals("example.memory-consumer/v1"),"CONFIG_SCHEMA");
        String mode=text(config,"driver");require(Set.of("direct","http").contains(mode),"EXACT_DRIVER");
        Path control=Path.of(text(config,"controlDirectory")), evidence=resultFile.resolveSibling("evidence");
        List<Map<String,Object>> steps=Collections.synchronizedList(new ArrayList<>()),reads=Collections.synchronizedList(new ArrayList<>()),turns=new ArrayList<>();
        AtomicInteger readCount=new AtomicInteger(),forbidden=new AtomicInteger();Map<String,Object> result=new LinkedHashMap<>();
        try(var model=model(config)) {
            var definition=Agent.builder().id("memory-agent").version("1").instructions(SYSTEM).model(model).tools(List.of(readRecord(readCount,forbidden,reads))).build();
            normal(mode,definition,steps,control,evidence,turns,result);
            for(String kind:List.of("tool","final")) inFlight(mode,kind,definition,steps,control,evidence,turns,result);
        } finally { write(evidence.resolve("runtime-progress.json"),Map.of("steps",steps,"reads",reads,"turns",turns)); }
        result.put("schema","example.memory-result/v1");result.put("driver",mode);result.put("steps",steps);result.put("turns",turns);
        result.put("actualReadTools",readCount.get());result.put("forbiddenReadTools",forbidden.get());result.put("reads",reads);
        write(resultFile,result);
    }
    private static HarnessAgent owner(Agent definition,List<Map<String,Object>> steps) {
        return HarnessAgent.builder(definition, AgentHarness.builder().stepAdmissionGate(gate(steps)).build())
                .maxSessionUpdates(8)
                .maxSessionPauseCauses(8)
                .memory(MemoryOptions.enabled())
                .build();
    }
    private static void normal(String mode,Agent definition,List<Map<String,Object>> steps,Path control,Path evidence,
            List<Map<String,Object>> turns,Map<String,Object> result)throws Exception {
        try(var owner=owner(definition,steps);var connection=new Connection(mode,owner);var s1=create(connection.access,"source-session");var s2=create(connection.access,"consumer-session")) {
            var memory=await(s1.memory());var otherMemory=await(s2.memory());var scope=memory.scope();require(memory.sessionRef().equals(s1.ref())&&otherMemory.sessionRef().equals(s2.ref())&&scope.equals(otherMemory.scope()),"TWO_SESSIONS_MUST_SHARE_EXPLICIT_OWNER_SCOPE");
            var pref=submit(s1,"source-pref","source-preference",P1,Optional.empty());var prefDone=done(s1,pref,evidence,"source-pref",turns);
            var project=submit(s1,"source-project","source-project",PROJECT,Optional.empty());var projectDone=done(s1,project,evidence,"source-project",turns);
            MemorySourceRef prefSource=source(s1,pref),projectSource=source(s1,project);
            var p=contribute(s1,"preference-original",new MemoryWriteRequest(scope,Optional.empty(),MemoryWriteRequest.Kind.PREFERENCE,P1,
                    Optional.empty(),Optional.empty(),List.of(prefSource)),evidence);
            var f=contribute(s1,"project-original",new MemoryWriteRequest(scope,Optional.empty(),MemoryWriteRequest.Kind.FACT_ASSERTION,PROJECT,
                    Optional.of(Instant.parse("2026-01-01T00:00:00Z")),Optional.of(Instant.parse("2031-01-01T00:00:00Z")),List.of(projectSource)),evidence);
            require(p.sources().size()==1&&p.sources().get(0).origin()==MemorySourceBinding.Origin.USER_INPUT&&p.sources().get(0).inheritedClaims().isEmpty(),"ORIGINAL_USER_SOURCE_KIND");
            var baseline=submit(s2,"baseline-none","baseline-none",INDEPENDENT,Optional.empty());done(s2,baseline,evidence,"baseline-none",turns);
            pin(control,"use-r1",p,f);
            var selected=submit(s2,"use-r1","use-r1",INDEPENDENT,Optional.of(new MemoryUse(scope,List.of(p.version(),f.version()))));
            var a=done(s2,selected,evidence,"use-r1",turns);require(a.texts().contains(A),"EXACT_FIRST_MEMORY_OUTPUT");
            result.put("twoSessionRecall",true);
            var none=submit(s2,"none-derived","none-derived","Keep the independent user constraint.",Optional.empty());
            var b=done(s2,none,evidence,"none-derived",turns);require(b.texts().contains(B),"EXACT_NONE_DERIVED_OUTPUT");
            var bSource=new MemorySourceRef.OutputSource(none.result().turnRef(),b.message());
            var m=contribute(s2,"derived-memory",new MemoryWriteRequest(scope,Optional.empty(),MemoryWriteRequest.Kind.INFERENCE,B,
                    Optional.empty(),Optional.empty(),List.of(bSource)),evidence);
            var inherited=m.sources().stream().flatMap(x->x.inheritedClaims().stream()).toList();
            require(inherited.contains(p.version())&&inherited.contains(f.version())&&m.sources().get(0).origin()==MemorySourceBinding.Origin.ASSISTANT_OUTPUT,"NONE_HISTORY_LINEAGE_WASHED");
            result.put("nonePreservesLineage",true);result.put("derivedContributionRetainsLineage",true);
            writeMemory(s1,evidence,"before-revocation");
            require(state(await(s1.memory()),m.version()).usable(),"DERIVED_MUST_BE_USABLE_IMMEDIATELY_BEFORE_REVOKE");
            var revoked=revoke(s1,"revoke-original-source",scope,prefSource,evidence,"source-revocation");
            var after=await(s1.memory());require(after.sources().stream().filter(x->x.source().equals(prefSource)).findFirst().orElseThrow().revoked(),"SOURCE_NOT_REVOKED");
            require(!state(after,m.version()).usable()&&state(after,f.version()).usable(),"REVOCATION_DEPENDENCY_OR_INDEPENDENT_SUPPORT");
            writeMemory(s1,evidence,"after-revocation");
            result.put("revocationInvalidatesDerived",true);
            var late=await(s2.contributeMemory(new MemoryWriteRequest(scope,Optional.empty(),MemoryWriteRequest.Kind.INFERENCE,"LATE_DERIVED_COPY",
                    Optional.empty(),Optional.empty(),List.of(bSource)),CommandKey.of("late-derived")));
            rejected(late,"LATE_DERIVED_MUST_NOT_PROMOTE");var lateError=((CommandReply.Rejected<?>)late).error();require(lateError.code().equals("PRECONDITION_FAILED")&&lateError.phase().name().equals("ADMIT")&&lateError.admissionKnowledge().name().equals("NOT_ACCEPTED_THIS_ATTEMPT"),"LATE_DERIVED_REJECTED_FOR_WRONG_REASON");
            require(await(s2.command(late.lookupRef().key())).status()==CommandLookup.Status.ABSENT_AT_READ,"LATE_DERIVED_COMMAND_WAS_ADMITTED");
            write(evidence.resolve("late-derived-rejection.json"),replyEvidence(late));result.put("lateContributionRejected",true);

            var correction=submit(s1,"source-correction","source-correction",P2,Optional.empty());done(s1,correction,evidence,"source-correction",turns);
            var p2=contribute(s1,"preference-correction",new MemoryWriteRequest(scope,Optional.of(p.version()),MemoryWriteRequest.Kind.PREFERENCE,P2,
                    Optional.empty(),Optional.empty(),List.of(source(s1,correction))),evidence);
            require(p2.version().claim().equals(p.version().claim())&&p2.version().revision()==p.version().revision()+1,"CORRECTION_IDENTITY_OR_REVISION");
            rejected(await(s1.contributeMemory(new MemoryWriteRequest(scope,Optional.of(p.version()),MemoryWriteRequest.Kind.PREFERENCE,"STALE_CORRECTION",
                    Optional.empty(),Optional.empty(),List.of(prefSource)),CommandKey.of("stale-correction"))),"STALE_EXPECTED_REVISION");
            var afterCorrection=await(s1.memory());require(!state(afterCorrection,m.version()).usable(),"DERIVED_OLD_REVISION_STILL_USABLE");
            pin(control,"use-r2",p2,f);
            var corrected=submit(s2,"use-r2","use-r2","Use only the current correction.",Optional.of(new MemoryUse(scope,List.of(p2.version(),f.version()))));
            var c=done(s2,corrected,evidence,"use-r2",turns);require(c.texts().contains(C),"CORRECTED_GENERATION_REQUIRED");result.put("correctedRevisionUsed",true);
            currentPermissions(connection,s1,s2,p2,source(s1,correction),evidence);result.put("currentPermissionsChecked",true);
            var afterTurn=submit(s2,"after-revoke","after-revoke","Keep the independent original user input.",Optional.empty());done(s2,afterTurn,evidence,"after-revoke",turns);
            var conversation=submit(s1,"source-conversation-retained","conversation-source","Show that original USER inputs remain conversation facts.",Optional.empty());done(s1,conversation,evidence,"conversation-source",turns);
            unchanged(s1,prefDone);unchanged(s1,projectDone);unchanged(s2,a);unchanged(s2,b);unchanged(s2,c);
            result.put("originalOutputsUnchanged",true);result.put("originalReceiptsStable",true);writeMemory(s1,evidence,"final-memory");
            try(var other=owner(definition,steps);var foreignConnection=new Connection(mode,other);var s3=create(foreignConnection.access,"isolated-session")) {
                require(!await(s3.memory()).scope().equals(scope),"OWNER_SCOPE_COLLISION");
                denied(await(s3.submit(SubmitRequest.text("MUST_NOT_REACH_MODEL").withMemory(new MemoryUse(scope,List.of(p2.version()))),CommandKey.of("cross-owner-use"))),"CROSS_OWNER_USE");
                var isolated=submit(s3,"isolation-none","isolation-none","",Optional.empty());done(s3,isolated,evidence,"isolation-none",turns);result.put("ownerIsolation",true);
            }
        }
    }
    private static void currentPermissions(Connection connection,SessionHandle source,SessionHandle consumer,MemoryClaim current,
            MemorySourceRef currentSource,Path evidence)throws Exception {
        long before=await(source.memory()).readCut().revision();
        connection.denied.set("CONTRIBUTE_MEMORY");
        var deniedWrite=await(source.contributeMemory(new MemoryWriteRequest(current.version().claim().scope(),Optional.empty(),MemoryWriteRequest.Kind.PREFERENCE,"DENIED_WRITE",
                Optional.empty(),Optional.empty(),List.of(currentSource)),CommandKey.of("denied-write")));
        connection.denied.set("");denied(deniedWrite,"CONTRIBUTE_MEMORY");require(await(source.command(deniedWrite.lookupRef().key())).status()!=CommandLookup.Status.FOUND,"DENIED_WRITE_WAS_ADMITTED");
        connection.denied.set("REVOKE_MEMORY_SOURCE");
        long revision=awaitSourceRevisionWithoutRead(source,currentSource,current);
        var deniedRevoke=await(source.revokeMemorySource(new MemoryRevokeRequest(current.version().claim().scope(),currentSource,revision),CommandKey.of("denied-revoke")));
        connection.denied.set("");denied(deniedRevoke,"REVOKE_MEMORY_SOURCE");require(await(source.command(deniedRevoke.lookupRef().key())).status()!=CommandLookup.Status.FOUND,"DENIED_REVOKE_WAS_ADMITTED");
        connection.denied.set("USE_MEMORY");
        var deniedUse=await(consumer.submit(SubmitRequest.text("MUST_NOT_REACH_MODEL").withMemory(new MemoryUse(current.version().claim().scope(),List.of(current.version()))),CommandKey.of("denied-use")));
        connection.denied.set("");denied(deniedUse,"USE_MEMORY");require(await(consumer.command(deniedUse.lookupRef().key())).status()!=CommandLookup.Status.FOUND,"DENIED_USE_WAS_ADMITTED");
        require(await(source.memory()).readCut().revision()==before,"DENIED_OPERATION_MUTATED_MEMORY");
        write(evidence.resolve("permission-oracle.json"),Map.of("separatePermissions",List.of("CONTRIBUTE_MEMORY","REVOKE_MEMORY_SOURCE","USE_MEMORY"),"replies",List.of(replyEvidence(deniedWrite),replyEvidence(deniedRevoke),replyEvidence(deniedUse)),"originalKeysAbsentAtRead",true,"memoryRevision",Long.toString(before)));
    }
    private static long awaitSourceRevisionWithoutRead(SessionHandle ignored,MemorySourceRef source,MemoryClaim current) {
        return current.sources().stream().filter(x->x.source().equals(source)).findFirst().orElseThrow().revision();
    }
    private static void inFlight(String mode,String kind,Agent definition,List<Map<String,Object>> steps,Path control,Path evidence,
            List<Map<String,Object>> turns,Map<String,Object> result)throws Exception {
        String name="a31-"+kind;
        try(var owner=owner(definition,steps);var connection=new Connection(mode,owner);var s1=create(connection.access,name+"-source");var s2=create(connection.access,name+"-consumer")) {
            var source=submit(s1,name+"-seed","source-"+name,P1,Optional.empty());done(s1,source,evidence,name+"-seed",turns);
            var scope=await(s1.memory()).scope();var ref=source(s1,source);
            var claim=contribute(s1,name+"-claim",new MemoryWriteRequest(scope,Optional.empty(),MemoryWriteRequest.Kind.PREFERENCE,P1,Optional.empty(),Optional.empty(),List.of(ref)),evidence);
            pin(control,name,claim);
            var old=submit(s2,name+"-original",name,"Return the requested result.",Optional.of(new MemoryUse(scope,List.of(claim.version()))));
            try {
                waitFile(control.resolve(name+"-entered.json"));
                var revoked=revoke(s1,name+"-revoke",scope,ref,evidence,name+"-revocation");
                Files.write(control.resolve(name+"-revoked.json"),CommandReceiptCodec.encode(revoked.receipt()).bytes(),StandardOpenOption.CREATE_NEW);
                Files.createFile(control.resolve(name+"-release"));
                var failed=terminal(s2,old.result().turnRef(),evidence,name+"-original");turns.add(failed.evidence());
                require(failed.reason().equals("FAILED")&&failed.outputs().isEmpty(),"A31_OLD_RESPONSE_NOT_STOPPED:"+name);
                require(failed.state().turn().progress().termination().orElseThrow().code().orElse("").equals("memory.source-invalidated"),"A31_NOT_MEMORY_FAILURE");
                result.put(kind.equals("tool")?"a31ToolStopped":"a31FinalStopped",true);
                var correction=submit(s1,name+"-correction","source-"+name+"-correction",P2,Optional.empty());done(s1,correction,evidence,name+"-correction",turns);
                var revised=contribute(s1,name+"-revised-claim",new MemoryWriteRequest(scope,Optional.of(claim.version()),MemoryWriteRequest.Kind.PREFERENCE,P2,
                        Optional.empty(),Optional.empty(),List.of(source(s1,correction))),evidence);
                pin(control,name+"-regenerated",revised);
                var fresh=submit(s2,name+"-regenerate",name+"-regenerated","Regenerate from the explicit current revision.",Optional.of(new MemoryUse(scope,List.of(revised.version()))));
                var regenerated=done(s2,fresh,evidence,name+"-regenerated",turns);
                require(regenerated.texts().contains("VALID_REGENERATED:"+name+"-regenerated")&&!fresh.result().turnRef().equals(old.result().turnRef()),"EXPLICIT_NEW_VALID_TURN_REQUIRED");
                require(await(s2.turn(old.result().turnRef())).turn().progress().termination().orElseThrow().code().orElse("").equals("memory.source-invalidated"),"ORIGINAL_FAILED_TURN_REOPENED");
                result.put(kind.equals("tool")?"a31ToolRegenerated":"a31FinalRegenerated",true);
            } finally { if(!Files.exists(control.resolve(name+"-release")))Files.createFile(control.resolve(name+"-release")); }
        }
    }
    private static void pin(Path control,String name,MemoryClaim... claims)throws Exception { write(control.resolve(name+"-claims.json"),Arrays.stream(claims).map(MemoryCodec::claim).toList()); }
    private static MemoryClaim contribute(SessionHandle session,String key,MemoryWriteRequest request,Path evidence)throws Exception {
        var first=accepted(await(session.contributeMemory(request,CommandKey.of(key))));
        sameReceipt(first,accepted(await(session.contributeMemory(request,CommandKey.of(key)))));
        var found=await(session.command(first.lookupRef().key()));require(found.status()==CommandLookup.Status.FOUND&&Arrays.equals(CommandReceiptCodec.encode(found.commandView().orElseThrow().receipt()).bytes(),CommandReceiptCodec.encode(first.receipt()).bytes()),"MEMORY_COMMAND_LOOKUP_CHANGED");
        Files.write(evidence.resolve(key+"-receipt.json"),CommandReceiptCodec.encode(first.receipt()).bytes(),StandardOpenOption.CREATE_NEW);
        return first.result().claim();
    }
    private static CommandReply.Accepted<CommandReceipt.MemorySourceRevoked> revoke(SessionHandle session,String key,MemoryScopeRef scope,MemorySourceRef source,Path evidence,String label)throws Exception {
        var view=await(session.memory());long revision=view.sources().stream().filter(x->x.source().equals(source)).findFirst().orElseThrow().revision();
        var request=new MemoryRevokeRequest(scope,source,revision);var original=accepted(await(session.revokeMemorySource(request,CommandKey.of(key))));
        sameReceipt(original,accepted(await(session.revokeMemorySource(request,CommandKey.of(key)))));
        Files.write(evidence.resolve(label+"-receipt.json"),CommandReceiptCodec.encode(original.receipt()).bytes(),StandardOpenOption.CREATE_NEW);return original;
    }
    private static MemoryScopeResponse.ClaimState state(MemoryScopeResponse response,MemoryClaimVersion version) { return response.claims().stream().filter(x->x.claim().version().equals(version)).findFirst().orElseThrow(); }
    private static void writeMemory(SessionHandle handle,Path evidence,String label)throws Exception { Files.write(evidence.resolve(label+".json"),MemoryCodec.encode(await(handle.memory())).bytes(),StandardOpenOption.CREATE_NEW); }
    private static Done done(SessionHandle handle,CommandReply.Accepted<CommandReceipt.TurnAccepted> submit,Path evidence,String label,List<Map<String,Object>> turns)throws Exception { var d=terminal(handle,submit.result().turnRef(),evidence,label);require(d.reason().equals("COMPLETED"),"NORMAL_TURN_FAILED:"+label);turns.add(d.evidence());return d; }
    private static Map<String,Object> replyEvidence(CommandReply<?> reply) {
        var value=new LinkedHashMap<String,Object>();value.put("lookup",Map.of("scope",reply.lookupRef().scope(),"key",reply.lookupRef().key().value()));
        if(reply instanceof CommandReply.Rejected<?> r){value.put("branch","REJECTED");value.put("code",r.error().code());value.put("phase",r.error().phase().name());value.put("admissionKnowledge",r.error().admissionKnowledge().name());}
        else if(reply instanceof CommandReply.AcceptanceUnconfirmed<?> u){value.put("branch","ACCEPTANCE_UNCONFIRMED");value.put("reason",u.reason().name());u.errorDeclaration().ifPresent(e->value.put("code",e.code()));}
        else throw new IllegalStateException("NEGATIVE_REPLY_REQUIRED");return value;
    }
    private static void denied(CommandReply<?> reply,String label) {
        require(!(reply instanceof CommandReply.Accepted<?>),"DENIED_COMMAND_ACCEPTED:"+label);
        String code;
        if(reply instanceof CommandReply.AcceptanceUnconfirmed<?> u) {
            require(u.reason()==CommandReply.AcceptanceUnconfirmed.Reason.AUTHORITY_UNDISCLOSED,"DENIAL_NOT_AUTHORITY_BOUNDARY:"+label);
            code=u.errorDeclaration().orElseThrow().code();
        } else code=((CommandReply.Rejected<?>)reply).error().code();
        if(Set.of("CONTRIBUTE_MEMORY","REVOKE_MEMORY_SOURCE","USE_MEMORY").contains(label))require(code.equals("FORBIDDEN"),"WRONG_CURRENT_PERMISSION_FAILURE:"+label);
    }
    private static SessionHandle create(SessionAccess access,String key)throws Exception { var scope=ParentScopeRef.of(await(access.creationScope()).scope());return access.session(accepted(await(access.createSession(scope,CreateSessionRequest.defaults(),CommandKey.of(key)))).result().sessionRef()); }
    private static final class Connection implements AutoCloseable {
        final SessionAccess access;
        final AtomicReference<String> denied = new AtomicReference<>("");
        private final SessionHttpServer server;
        private final AgentClient client;

        Connection(String mode, HarnessAgent owner) throws Exception {
            if (mode.equals("direct")) {
                access = owner.sessionAccess(ACTOR, "memory-owner", p -> !p.name().equals(denied.get()));
                server = null;
                client = null;
                return;
            }
            String token = UUID.randomUUID().toString();
            SessionHttpServer acquiredServer = SessionHttpServer.localV1(owner,
                    supplied -> supplied.equals(token) ? Optional.of(new SessionPrincipal(
                            "memory-tenant", "memory-app", ACTOR, "sha256:" + "b".repeat(64),
                            EnumSet.allOf(SessionPrincipal.Permission.class).stream()
                                    .filter(p -> !p.name().equals(denied.get()))
                                    .collect(Collectors.toUnmodifiableSet()))) : Optional.empty(),
                    "memory-tenant", "memory-app", 0, 8, 32);
            try {
                client = AgentClient.open(ClientOptions.of(acquiredServer.uri(), () -> token,
                        ACTOR.issuerId(), ACTOR.subjectId(), ClientOptions.ActorKind.SERVICE,
                        Duration.ofSeconds(20), 4194304, 1048576));
            } catch (Exception | Error failure) {
                try {
                    acquiredServer.close();
                } catch (Exception | Error cleanupFailure) {
                    if (cleanupFailure != failure) {
                        failure.addSuppressed(cleanupFailure);
                    }
                }
                throw failure;
            }
            access = client;
            server = acquiredServer;
        }

        @Override
        public void close() {
            Throwable primaryFailure = null;
            try {
                if (client != null) {
                    client.close();
                }
            } catch (RuntimeException | Error failure) {
                primaryFailure = failure;
                throw failure;
            } finally {
                if (server != null) {
                    try {
                        server.close();
                    } catch (RuntimeException | Error cleanupFailure) {
                        if (primaryFailure == null) {
                            throw cleanupFailure;
                        }
                        if (cleanupFailure != primaryFailure) {
                            primaryFailure.addSuppressed(cleanupFailure);
                        }
                    }
                }
            }
        }
    }
}
