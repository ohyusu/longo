package example.context;

import io.github.ohyusu.longo.api.RunLimits;
import java.util.stream.Collectors;
import static example.context.ContextFixture.*;
import io.github.ohyusu.longo.api.Agent;
import io.github.ohyusu.longo.api.session.*;
import io.github.ohyusu.longo.api.wire.*;
import io.github.ohyusu.longo.client.AgentClient;
import io.github.ohyusu.longo.client.ClientOptions;
import io.github.ohyusu.longo.harness.AgentHarness;
import io.github.ohyusu.longo.harness.HarnessAgent;
import io.github.ohyusu.longo.harness.context.ToolTextPreviewProjector;
import io.github.ohyusu.longo.harness.session.MemoryOptions;
import io.github.ohyusu.longo.http.SessionPrincipal;
import io.github.ohyusu.longo.http.SessionHttpServer;
import java.nio.charset.StandardCharsets;
import java.nio.file.*;
import java.time.Duration;
import java.util.*;
import java.util.concurrent.*;
import java.util.concurrent.atomic.*;
import tools.jackson.databind.JsonNode;

/** Same tasks and budgets through either public entry point; only Host preview registration differs. */
public final class ContextMain {
    private static final CommandIntentInput.IntentActor ACTOR=new CommandIntentInput.IntentActor("context-consumer","operator",CommandIntentInput.ActorKind.SERVICE);
    private static final long MAX_REQUEST_BYTES=262144;
    private ContextMain(){}
    public static void main(String[] args){try{require(args.length==2,"CONFIG_AND_RESULT_REQUIRED");run(JSON.readTree(read(Path.of(args[0]),65536)),Path.of(args[1]));}catch(Exception e){System.err.println("CONTEXT_CONSUMER_FAILED:"+e.getClass().getSimpleName()+":"+e.getMessage());System.exit(1);}}
    private static void run(JsonNode config,Path resultFile)throws Exception{
        fields(config,Set.of("schema","driver","preview","endpointUri","credentialFile"));require(text(config,"schema").equals("example.context-preview/v1"),"CONFIG_SCHEMA");
        String mode=text(config,"driver");require(Set.of("direct","http").contains(mode),"EXACT_DRIVER");require(config.get("preview").isBoolean(),"HOST_PREVIEW_BOOLEAN");boolean preview=config.get("preview").booleanValue();
        Path evidence=resultFile.resolveSibling("evidence");List<Map<String,Object>> steps=Collections.synchronizedList(new ArrayList<>()),reads=Collections.synchronizedList(new ArrayList<>()),usage=Collections.synchronizedList(new ArrayList<>()),turns=new ArrayList<>();AtomicInteger count=new AtomicInteger();
        var results=new LinkedHashMap<String,Object>();
        try(var adapter=model(config)){
            var definition=Agent.builder().id("context-preview-agent").version("1").instructions(SYSTEM).model(measured(adapter,usage)).tools(List.of(readDocument(count,reads))).build();
            var builder=AgentHarness.builder().maxRequestBytes(MAX_REQUEST_BYTES).stepAdmissionGate(gate(steps,evidence));if(preview)builder.contextProjector(ToolTextPreviewProjector.of(1024,0));
            try(var owner=HarnessAgent.builder(definition, builder.build())
                .memory(MemoryOptions.enabled())
                .build();var connection=new Connection(mode,owner);var source=create(connection.access,"source");var session=create(connection.access,"consumer")){
                var seed=submit(source,"seed","source",P,Optional.empty());var sourceDone=done(source,seed,evidence,"source",turns);
                var scope=await(source.memory()).scope();var origin=source(source,seed);
                var claimReply=accepted(await(source.contributeMemory(new MemoryWriteRequest(scope,Optional.empty(),MemoryWriteRequest.Kind.PREFERENCE,P,Optional.empty(),Optional.empty(),List.of(origin)),CommandKey.of("claim"))));
                var claim=claimReply.result().claim();Files.write(evidence.resolve("claim-receipt.json"),CommandReceiptCodec.encode(claimReply.receipt()).bytes(),StandardOpenOption.CREATE_NEW);
                var load=submit(session,"load","load","Read the fixed document. Acknowledge it; do not answer any value yet.",Optional.of(new MemoryUse(scope,List.of(claim.version()))));var loaded=done(session,load,evidence,"load",turns);require(loaded.texts().contains("DOCUMENT_RECORDED"),"DOCUMENT_LOAD_ACK");
                var original=loaded.outputs().stream().filter(x->x.kind()==OutputRef.Kind.TOOL_RESULT).findFirst().orElseThrow();
                var originalContent=await(session.content(PublicMaterialRef.from(original),ContentReadOptions.of(262144)));require(originalContent instanceof PublicContent.ToolResult,"ORIGINAL_TOOL_MATERIAL");
                String originalText=((PublicContent.ToolResult)originalContent).payload().requireTextOnly();require(originalText.equals(DOCUMENT),"ORIGINAL_DOCUMENT_CHANGED");byte[] originalBytes=materialBytes(originalContent);Files.write(evidence.resolve("original-tool-payload.json"),originalBytes,StandardOpenOption.CREATE_NEW);
                var edge=submit(session,"edge","edge","What are HEAD_VALUE and TAIL_VALUE? Use only available evidence.",Optional.empty());var edged=done(session,edge,evidence,"edge",turns);require(edged.texts().contains("EDGE:edge-amber-7|tail-olive-3"),"EDGE_TASK_MUST_SUCCEED");
                var middle=submit(session,"middle","middle","What is MIDDLE_VALUE? Report MISSING_MIDDLE if it is not in the available evidence.",Optional.empty());var middled=done(session,middle,evidence,"middle",turns);String middleAnswer=preview?"MISSING_MIDDLE":"MIDDLE:mid-cobalt-29";require(middled.texts().contains(middleAnswer),"HONEST_MIDDLE_TASK_OUTCOME");
                // This is application inspection through current READ authority, not a model context_read tool.
                var recovered=await(session.content(PublicMaterialRef.from(original),ContentReadOptions.of(262144)));require(Arrays.equals(materialBytes(recovered),originalBytes)&&((PublicContent.ToolResult)recovered).payload().requireTextOnly().contains("MIDDLE_VALUE: mid-cobalt-29"),"AUTHORIZED_ORIGINAL_MIDDLE_READBACK");
                connection.denied.set("READ");boolean denied=false;Map<String,Object> denial=new LinkedHashMap<>();
                try{await(session.content(PublicMaterialRef.from(original),ContentReadOptions.of(262144)));}catch(ExecutionException failure){require(failure.getCause() instanceof ReadFailure,"EXACT_READ_AUTHORITY_FAILURE");var reason=(ReadFailure)failure.getCause();require(reason.reason()==ReadFailure.Reason.AUTHORITY_ERROR&&reason.errorDeclaration().orElseThrow().code().equals("FORBIDDEN"),"CURRENT_READ_FORBIDDEN");denied=true;denial.put("reason",reason.reason().name());denial.put("code",reason.errorDeclaration().orElseThrow().code());}finally{connection.denied.set("");}
                require(denied,"OLD_PREVIEW_OR_REF_GRANTED_READ");require(Arrays.equals(materialBytes(await(session.content(PublicMaterialRef.from(original),ContentReadOptions.of(262144)))),originalBytes),"RESTORED_READ_CHANGED_MATERIAL");write(evidence.resolve("readback-oracle.json"),Map.of("source",MemoryCodec.source(new MemorySourceRef.OutputSource(load.result().turnRef(),original)),"rawMaterialSha256",sha(originalBytes),"textSha256",sha(originalText.getBytes(StandardCharsets.UTF_8)),"textUtf8Bytes",originalText.getBytes(StandardCharsets.UTF_8).length,"middleReadback",true,"denial",denial));
                // A preview is a projection, not an independent source that can discard the consumed Memory ancestry.
                var derivedSource=new MemorySourceRef.OutputSource(edge.result().turnRef(),edged.message());var derived=accepted(await(session.contributeMemory(new MemoryWriteRequest(scope,Optional.empty(),MemoryWriteRequest.Kind.INFERENCE,"Derived edge answer.",Optional.empty(),Optional.empty(),List.of(derivedSource)),CommandKey.of("derived"))));
                require(derived.result().claim().sources().get(0).inheritedClaims().equals(List.of(claim.version())),"PREVIEW_WASHED_TYPED_MEMORY_ANCESTRY");Files.write(evidence.resolve("derived-receipt.json"),CommandReceiptCodec.encode(derived.receipt()).bytes(),StandardOpenOption.CREATE_NEW);
                var before=await(source.memory());require(before.claims().stream().anyMatch(x->x.claim().version().equals(derived.result().claim().version())&&x.usable()),"DERIVED_BEFORE_REVOKE_USABLE");Files.write(evidence.resolve("memory-before.json"),MemoryCodec.encode(before).bytes(),StandardOpenOption.CREATE_NEW);
                long revision=before.sources().stream().filter(x->x.source().equals(origin)).findFirst().orElseThrow().revision();var revoked=accepted(await(source.revokeMemorySource(new MemoryRevokeRequest(scope,origin,revision),CommandKey.of("revoke"))));Files.write(evidence.resolve("revoke-receipt.json"),CommandReceiptCodec.encode(revoked.receipt()).bytes(),StandardOpenOption.CREATE_NEW);
                var after=await(source.memory());require(after.claims().stream().anyMatch(x->x.claim().version().equals(derived.result().claim().version())&&!x.usable())&&after.readCut().revision()==before.readCut().revision()+1,"PREVIEW_DERIVED_REVOCATION_PROPAGATES");Files.write(evidence.resolve("memory-after.json"),MemoryCodec.encode(after).bytes(),StandardOpenOption.CREATE_NEW);
                var late=await(session.contributeMemory(new MemoryWriteRequest(scope,Optional.empty(),MemoryWriteRequest.Kind.INFERENCE,"Late derived.",Optional.empty(),Optional.empty(),List.of(derivedSource)),CommandKey.of("late")));require(late instanceof CommandReply.Rejected<?> r&&r.error().code().equals("PRECONDITION_FAILED"),"LATE_PREVIEW_DERIVED_CONTRIBUTION_REFUSED");require(await(session.command(late.lookupRef().key())).status()==CommandLookup.Status.ABSENT_AT_READ,"LATE_DERIVED_KEY_ABSENT");
                var fresh=submit(session,"after-revoke","after-revoke","Only retain independent original user questions; do not use invalid derived answers.",Optional.empty());var finalTurn=done(session,fresh,evidence,"after-revoke",turns);require(finalTurn.texts().contains("INVALID_DERIVED_HISTORY_OMITTED"),"REVOKED_PREVIEW_HISTORY_RETAINED");
                unchanged(source,sourceDone);unchanged(session,loaded);unchanged(session,edged);unchanged(session,middled);require(count.get()==1,"ORIGINAL_READ_MUST_NOT_REEXECUTE");
                results.put("edgeTask","CORRECT_FROM_VISIBLE_EVIDENCE");results.put("middleTask",preview?"MISSING_FROM_PREVIEW":"CORRECT_FROM_FULL_TEXT");results.put("applicationReadback","EXACT_ORIGINAL_MIDDLE");results.put("currentReadDenied",true);results.put("originalOutputsUnchanged",true);results.put("typedMemoryLineageRetained",true);
            }
        }finally{write(evidence.resolve("runtime-progress.json"),Map.of("steps",steps,"reads",reads,"usage",usage,"turns",turns));}
        require(usage.size()==6&&usage.stream().allMatch(x->{var u=(Map<?,?>)x.get("usage");return Boolean.FALSE.equals(u.get("inputTokensReported"))&&Boolean.FALSE.equals(u.get("outputTokensReported"))&&Boolean.FALSE.equals(u.get("costReported"));}),"UNREPORTED_USAGE_MUST_STAY_UNKNOWN");
        results.put("schema","example.context-preview-result/v1");results.put("driver",mode);results.put("preview",preview);results.put("previewTextBytes",1024);results.put("keepRecentResults",0);results.put("maxCanonicalRequestBytes",MAX_REQUEST_BYTES);results.put("runLimits",Map.of("basis","RunLimits.defaults()","maxProviderTurns",RunLimits.defaults().maxProviderTurns(),"maxToolCalls",RunLimits.defaults().maxToolCalls(),"maxInputTokens",RunLimits.defaults().maxInputTokens(),"maxOutputTokens",RunLimits.defaults().maxOutputTokens(),"maxDuration",RunLimits.defaults().maxDuration().toString(),"usageEvidencePolicy",RunLimits.defaults().usageEvidencePolicy().name()));results.put("steps",steps);results.put("turns",turns);results.put("usage",usage);results.put("actualReadTools",count.get());results.put("reads",reads);results.put("providerTokens","UNKNOWN");results.put("providerCost","UNKNOWN");write(resultFile,results);
    }
    private static Done done(SessionHandle s,CommandReply.Accepted<CommandReceipt.TurnAccepted> receipt,Path evidence,String label,List<Map<String,Object>> turns)throws Exception{var d=terminal(s,receipt.result().turnRef(),evidence,label);require(d.reason().equals("COMPLETED"),"NORMAL_TURN_FAILED:"+label);var map=new LinkedHashMap<String,Object>(d.evidence());map.put("case",label);turns.add(map);return d;}
    private static SessionHandle create(SessionAccess access,String key)throws Exception{var scope=ParentScopeRef.of(await(access.creationScope()).scope());return access.session(accepted(await(access.createSession(scope,CreateSessionRequest.defaults(),CommandKey.of(key)))).result().sessionRef());}
    private static final class Connection implements AutoCloseable {
        final SessionAccess access;
        final AtomicReference<String> denied = new AtomicReference<>("");
        private final SessionHttpServer server;
        private final AgentClient client;

        Connection(String mode, HarnessAgent owner) throws Exception {
            if (mode.equals("direct")) {
                access = owner.sessionAccess(ACTOR, "context-owner", p -> !p.name().equals(denied.get()));
                server = null;
                client = null;
                return;
            }
            String token = UUID.randomUUID().toString();
            SessionHttpServer acquiredServer = SessionHttpServer.localV1(owner,
                    supplied -> supplied.equals(token) ? Optional.of(new SessionPrincipal(
                            "context-tenant", "context-app", ACTOR, "sha256:" + "c".repeat(64),
                            EnumSet.allOf(SessionPrincipal.Permission.class).stream()
                                    .filter(p -> !p.name().equals(denied.get()))
                                    .collect(Collectors.toUnmodifiableSet()))) : Optional.empty(),
                    "context-tenant", "context-app", 0, 8, 32);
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
