package io.github.ohyusu.longo.diagnostics;

import io.github.ohyusu.longo.api.runtime.RunTermination;
import io.github.ohyusu.longo.api.Agent;
import io.github.ohyusu.longo.api.RunLimits;
import io.github.ohyusu.longo.api.identity.RunId;
import io.github.ohyusu.longo.api.identity.TurnId;
import io.github.ohyusu.longo.api.message.AgentMessage;
import io.github.ohyusu.longo.api.model.*;
import io.github.ohyusu.longo.core.OfflineJsonSchemaValidator;
import io.github.ohyusu.longo.core.causal.*;
import io.github.ohyusu.longo.core.diagnostics.AgentDiagnostics;
import io.github.ohyusu.longo.core.diagnostics.DiagnosticValues;
import io.github.ohyusu.longo.protocol.runtime.AgentObservationCodec;
import java.io.IOException;
import java.time.Instant;
import java.util.*;
import java.util.concurrent.CompletionStage;
import java.util.function.Consumer;

/**
 * Offline verification of recorded pure provider reductions. Never starts a Runner, opens an
 * application, resolves a resource, calls a model/tool, or infers historical authorization.
 */
public final class OfflineProviderReplay {
    private OfflineProviderReplay() {}
    /**
     * Fixed report for this verification, not an execution receipt or provenance certificate.
     * @param bundleDigest verified bundle digest
     * @param observations number of checked provider observations
     * @param rejected number of original rejected transitions
     * @param toolBatches number of original tool-batch transitions
     * @param finalCandidates number of original final-candidate transitions
     */
    public record ReplayReport(String bundleDigest, int observations, int rejected, int toolBatches, int finalCandidates) {}

    /**
     * Verifies installed original runtime bytes before reducing the exact captured observations.
     * expectedDigest must come from the host's separately retained export receipt; it is integrity,
     * not an authenticated historical authority. Runtime files are measured, never downloaded.
     * @param bytes original canonical sensitive bundle
     * @param expectedDigest separately retained integrity receipt
     * @return checked provider-reduction segment counts
     * @throws IOException if the installed runtime identity is unavailable or differs
     * @throws IllegalArgumentException if the bundle or its digest is invalid
     */
    public static ReplayReport verify(byte[] bytes, String expectedDigest) throws IOException {
        Objects.requireNonNull(bytes);
        if (!DiagnosticValues.digest(bytes).equals(DiagnosticValues.ref(expectedDigest))) throw DiagnosticValues.invalid();
        Map<String,Object> root=DiagnosticValues.read(bytes);
        Map<String,Object> current;
        try { current=ReplayRuntimeIdentity.measure(); }
        catch(Exception missing) { throw new IOException("REPLAY_IDENTITY_UNAVAILABLE"); }
        if(!current.equals(root.get("runtimeIdentity")))throw new IOException("REPLAY_RUNTIME_MISMATCH");
        return reduceRecorded(root,expectedDigest);
    }

    // Pure validation/reduction seam used by package tests; not a public bypass of runtime verification.
    static ReplayReport reduceRecorded(Map<String,Object> root,String digest) {
        DiagnosticValues.exact(root,"schema","sensitivity","runId","runtimeIdentity","observations","terminal","blocks");
        if(!AgentDiagnostics.REPLAY_SCHEMA.equals(root.get("schema")) || !"LOCAL_SENSITIVE".equals(root.get("sensitivity")))throw DiagnosticValues.invalid();
        String runId=RunId.of(DiagnosticValues.text(root,"runId")).value();
        Reader reader=new Reader(DiagnosticValues.map(root.get("blocks")));
        List<?> observations=DiagnosticValues.list(root.get("observations"));
        if(observations.isEmpty() || observations.size()>4096)throw DiagnosticValues.invalid();
        OfflineJsonSchemaValidator schemas=new OfflineJsonSchemaValidator();
        Set<String> turns=new HashSet<>();int rejected=0,batches=0,finals=0;
        for(int n=0;n<observations.size();n++) {
            Map<String,Object> observation=DiagnosticValues.exact(observations.get(n),"ordinal","runId","turnId","beforeRef","responseRef","limitsRef","preparedRef","decisionRef");
            if(!runId.equals(observation.get("runId")) || DiagnosticValues.integer(observation.get("ordinal"))!=n+1
                    || !turns.add(TurnId.of(DiagnosticValues.text(observation,"turnId")).value()))throw DiagnosticValues.invalid();
            AgentLoopState before=DiagnosticValues.state(reader.value(observation.get("beforeRef"),"STATE"),reader::message);
            if(before.phase()!=AgentLoopState.Phase.PROVIDER_PENDING || before.providerTurns()!=n+1)throw DiagnosticValues.invalid();
            ModelResponse response=DiagnosticValues.response(reader.value(observation.get("responseRef"),"RESPONSE"));
            RunLimits limits=DiagnosticValues.limits(reader.value(observation.get("limitsRef"),"LIMITS"));
            Map<String,Object> prepared=reader.value(observation.get("preparedRef"),"PREPARED_REQUEST");
            Set<String> names=prepared.containsKey("promptCacheScope") ? Set.of("snapshotIdentity","modelId","agentId","request","promptCacheScope") : Set.of("snapshotIdentity","modelId","agentId","request");
            if(!prepared.keySet().equals(names))throw DiagnosticValues.invalid();
            bounded(DiagnosticValues.text(prepared,"snapshotIdentity"),512);bounded(DiagnosticValues.text(prepared,"modelId"),256);
            bounded(DiagnosticValues.text(prepared,"agentId"),256);
            if(prepared.containsKey("promptCacheScope"))bounded(DiagnosticValues.text(prepared,"promptCacheScope"),65536);
            ModelRequest request=DiagnosticValues.request(prepared.get("request"),reader::message);
            // Strict typed roundtrip rejects alternate numeric spellings and malformed options/carriers.
            if(!DiagnosticValues.request(request,reader::messageRef).equals(prepared.get("request")))throw DiagnosticValues.invalid();
            if(!DiagnosticValues.response(response).equals(reader.value(observation.get("responseRef"),"RESPONSE"))
                    || !DiagnosticValues.limits(limits).equals(reader.value(observation.get("limitsRef"),"LIMITS")))throw DiagnosticValues.invalid();
            Agent.Builder definition=Agent.builder().id("offline-provider-replay").version("1")
                    .instructions("Only recorded provider reduction; no execution.").model(NO_DISPATCH);
            request.outputSchema().ifPresent(definition::outputSchema);
            AgentCausalReducer.ProviderTransition actual=AgentCausalReducer.reduce(definition.build(),before,response,limits,schemas);
            Map<String,Object> expected=reader.value(observation.get("decisionRef"),"DECISION");
            Map<String,Object> actualValue=DiagnosticValues.decision(actual,reader::messageRef);
            if(!actualValue.equals(expected))throw new IllegalArgumentException("REPLAY_DECISION_MISMATCH");
            if(actual instanceof AgentCausalReducer.Rejected)rejected++;
            else if(actual instanceof AgentCausalReducer.ToolBatch)batches++;else finals++;
        }
        Map<String,Object> terminal=DiagnosticValues.exact(root.get("terminal"),"runId","termination","reasonCode","commitOutcomeUnknown","usage","stateRef","startedAt","finishedAt");
        if(!runId.equals(terminal.get("runId")))throw DiagnosticValues.invalid();
        RunTermination.valueOf(DiagnosticValues.text(terminal,"termination"));
        bounded(DiagnosticValues.text(terminal,"reasonCode"),512);
        if(!(terminal.get("commitOutcomeUnknown") instanceof Boolean))throw DiagnosticValues.invalid();
        DiagnosticValues.usage(terminal.get("usage"));
        Instant start=Instant.parse(DiagnosticValues.text(terminal,"startedAt")),finish=Instant.parse(DiagnosticValues.text(terminal,"finishedAt"));
        if(finish.isBefore(start))throw DiagnosticValues.invalid();
        DiagnosticValues.state(reader.value(terminal.get("stateRef"),"STATE"),reader::message);
        if(!reader.used.equals(reader.blocks.keySet()))throw new IllegalArgumentException("REPLAY_UNCLOSED_MATERIAL");
        return new ReplayReport(digest,observations.size(),rejected,batches,finals);
    }
    private static void bounded(String s,int bound) {if(s.isBlank() || s.length()>bound)throw DiagnosticValues.invalid();}
    private static final AgentModel NO_DISPATCH=new AgentModel() {
        public String id(){return "offline-no-dispatch";}
        public ModelCapabilities capabilities(){return ModelCapabilities.toolCallingAndStructuredOutputModel();}
        public CompletionStage<ModelResponse> generate(ModelRequest request,ModelCallContext context,Consumer<ModelStreamEvent> sink){
            throw new AssertionError("Offline replay must never dispatch a model");
        }
    };
    private static final class Reader {
        private final Map<String,Object> blocks;
        private final Set<String> used=new HashSet<>();
        Reader(Map<String,Object> blocks) {
            if(blocks.isEmpty() || blocks.size()>65536)throw DiagnosticValues.invalid();this.blocks=blocks;
            for(var entry:blocks.entrySet()) {
                DiagnosticValues.ref(entry.getKey());Map<String,Object> block=DiagnosticValues.exact(entry.getValue(),"kind","value");
                if(!Set.of("MESSAGE","STATE","RESPONSE","LIMITS","PREPARED_REQUEST","DECISION").contains(block.get("kind"))
                        || !DiagnosticValues.digest(DiagnosticValues.encode(block)).equals(entry.getKey()))throw DiagnosticValues.invalid();
                DiagnosticValues.map(block.get("value"));
            }
        }
        Map<String,Object> value(Object reference,String kind) {
            String ref=DiagnosticValues.ref(reference);Object raw=blocks.get(ref);
            if(raw==null)throw new IllegalArgumentException("REPLAY_MATERIAL_MISSING");
            Map<String,Object> block=DiagnosticValues.exact(raw,"kind","value");
            if(!kind.equals(block.get("kind")))throw DiagnosticValues.invalid();used.add(ref);return DiagnosticValues.map(block.get("value"));
        }
        AgentMessage message(String ref) {
            Map<String,Object> raw=value(ref,"MESSAGE");AgentMessage message=AgentObservationCodec.decodeMessage(raw);
            if(!AgentObservationCodec.encodeMessage(message).equals(raw))throw DiagnosticValues.invalid();return message;
        }
        String messageRef(AgentMessage message) {
            String ref=DiagnosticValues.digest(DiagnosticValues.encode(Map.of("kind","MESSAGE","value",AgentObservationCodec.encodeMessage(message))));
            message(ref);return ref;
        }
    }
}
