package io.github.ohyusu.longo.durable.postgres;

import io.github.ohyusu.longo.core.diagnostics.DiagnosticValues;
import io.github.ohyusu.longo.core.model.ModelAttemptUsage;
import io.github.ohyusu.longo.durable.runtime.DurableAgentManagedRuntime;
import io.github.ohyusu.longo.harness.session.ContextOptions;
import io.github.ohyusu.longo.protocol.runtime.AgentObservationCodec;
import static io.github.ohyusu.longo.durable.postgres.PostgresSessionAuthority.*;
import io.github.ohyusu.longo.api.session.*;
import io.github.ohyusu.longo.api.wire.WireScalars;
import io.github.ohyusu.longo.api.wire.CanonicalMaterial;
import io.github.ohyusu.longo.api.wire.InternalMaterialCodec;
import io.github.ohyusu.longo.api.wire.ContextWorkCodec;
import io.github.ohyusu.longo.api.model.*;
import io.github.ohyusu.longo.durable.evidence.EvidenceDocuments;
import io.github.ohyusu.longo.durable.session.MaterialView;
import io.github.ohyusu.longo.durable.session.SessionContractSettings;
import io.github.ohyusu.longo.durable.session.SessionAuthorityException;
import io.github.ohyusu.longo.durable.session.SessionAuthorityException.Reason;
import io.github.ohyusu.longo.harness.context.*;
import java.sql.*;
import java.time.Instant;
import java.util.*;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

/** Pure observations of original work. Reading neither dispatches nor adopts a candidate. */
final class PostgresSessionContextViews {
    private static final JsonMapper JSON = JsonMapper.builder().build();
    private final String scope;
    private final SessionContractSettings settings;
    private final PostgresContextRetrievalBindings bindings;
    private final Optional<PostgresContextSummaryBindings> summaries;
    private PostgresContextAdoptions sourceAdoptions;
    void sourceAdoptions(PostgresContextAdoptions original) {
        if (sourceAdoptions != null && sourceAdoptions != original) throw fail(Reason.INTEGRITY_FAILURE);
        sourceAdoptions = Objects.requireNonNull(original);
    }
    private PostgresContextAdoptions sourceAdoptions() {
        return sourceAdoptions == null ? new PostgresContextAdoptions(scope, settings, bindings, summaries) : sourceAdoptions;
    }

    PostgresSessionContextViews(String scope, SessionContractSettings settings, PostgresContextRetrievalBindings bindings) {
        this(scope,settings,bindings,Optional.empty());
    }
    PostgresSessionContextViews(String scope,SessionContractSettings settings,PostgresContextRetrievalBindings bindings,
            Optional<PostgresContextSummaryBindings> summaries){
        this.scope = scope; this.settings = settings; this.bindings = bindings;this.summaries=Objects.requireNonNull(summaries);
    }

    ContextWorkResponse work(Connection c, Row head, CommandReceipt original, ReadCut cut) throws SQLException {
        Row work = one(c, "SELECT * FROM cfa_durable_context_work WHERE scope_id=? AND session_id=? AND prepare_command_id=?",
                scope, head.text("session_id"), original.commandRef().commandId());
        PostgresContextWorkRequest request = request(c, head, work);
        var accepted = (CommandReceipt.ContextWorkAccepted) original.result();
        if (!accepted.originTurn().equals(request.turn()) || !accepted.originRunId().value().equals(request.origin().runId())
                || !original.acceptedAt().equals(work.instant("accepted_at"))) throw fail(Reason.INTEGRITY_FAILURE);
        String source = work.text("candidate_source_manifest_ref");
        if (source == null) source = work.text("source_manifest_ref");
        Optional<ContextWorkResponse.Candidate> candidate = Optional.empty();
        if ("SUCCEEDED".equals(work.text("execution"))) {
            Instant now = now(c);
            ContextWorkResponse.CandidateState state;
            if (work.value("cancel_command_id") != null) state = ContextWorkResponse.CandidateState.INVALIDATED;
            else if (!now.isBefore(work.instant("candidate_expires_at"))) state = ContextWorkResponse.CandidateState.EXPIRED;
            else if (!current(c, head, work, request, now)) state = ContextWorkResponse.CandidateState.INVALIDATED;
            else state = head.number("context_revision") == work.number("expected_context_revision")
                    ? ContextWorkResponse.CandidateState.AVAILABLE : ContextWorkResponse.CandidateState.SUPERSEDED;
            candidate = Optional.of(new ContextWorkResponse.Candidate("sha256:" + work.text("candidate_ref"),
                    "sha256:" + source, work.number("expected_context_revision"), work.instant("candidate_expires_at"), state));
        }
        List<ContextWorkResponse.ModelAttempt> attempts=request instanceof PostgresContextSummaryRequest summary?attempts(c,summary):List.of();
        Optional<ContextWorkResponse.AttemptObservation> observation=request instanceof PostgresContextSummaryRequest
                ?Optional.of(new ContextWorkResponse.AttemptObservation(ContextWorkCodec.attemptStateRef(accepted,attempts),now(c))):Optional.empty();
        return new ContextWorkResponse(cut, original, request.request(), work.number("revision"), work.instant("deadline"),
                ContextWorkResponse.Execution.valueOf(work.text("execution")), Optional.of("sha256:" + source), candidate,
                attempts, observation, PostgresContextAdoptions.observations(c, scope, request.session(), request.commandId()), Optional.ofNullable(work.text("failure_code")));
    }

    /** Only original public Context materials are reachable; knowing a private evidence digest grants nothing. */
    Optional<MaterialView> material(Connection c, Row head, String contentRef) throws SQLException {
        String digest = WireScalars.digest(contentRef, "contentRef").substring(7);
        for (Row work : rows(c, "SELECT * FROM cfa_durable_context_work WHERE scope_id=? AND session_id=? ORDER BY prepare_command_id",
                scope, head.text("session_id"))) {
            boolean summary="SUMMARY".equals(work.text("kind"));
            String schema = null;
            if (digest.equals(work.text("source_manifest_ref"))) schema = summary?"cfa.context-source/1":"cfa.context-origin/1";
            if (digest.equals(work.text("candidate_ref"))) schema = summary?"cfa.context-summary/1":"cfa.retrieved-context/1";
            if (digest.equals(work.text("candidate_source_manifest_ref"))) schema = summary?"cfa.context-source/1":"cfa.context-retrieval-source/1";
            if (schema == null && !summary && work.text("candidate_source_manifest_ref") != null) {
                JsonNode combined = JSON.readTree(PostgresSessionMaterials.read(c, settings,
                        "sha256:" + work.text("candidate_source_manifest_ref"), "cfa.context-retrieval-source/1"));
                if (contentRef.equals(combined.get("retrievalManifestRef").asString())) schema = "cfa.retrieval-manifest/1";
            }
            if (schema != null) {
                PostgresContextWorkRequest request = request(c, head, work);
                if (!(request instanceof PostgresContextSummaryRequest value?disclosed(c,head,value,now(c)):current(c, head, work, request, now(c)))) throw fail(Reason.NOT_FOUND);
                return Optional.of(new MaterialView(schema, contentRef, PostgresSessionMaterials.read(c, settings, contentRef, schema)));
            }
            if(summary){
                var request=(PostgresContextSummaryRequest)request(c,head,work);
                for(var fact:summaryBindings().physicalAttempts(c,request)){
                    if(fact.attempt().response().isPresent()){
                        CanonicalMaterial response=responseMaterial(fact.attempt().response().orElseThrow());
                        if(contentRef.equals(response.digest())){
                            if(!disclosed(c,head,request,now(c)))throw fail(Reason.NOT_FOUND);
                            return Optional.of(new MaterialView("cfa.context-model-response/1",contentRef,response.bytes()));
                        }
                    }
                }
            }
        }
        return Optional.empty();
    }

    PostgresContextWorkRequest request(Connection c, Row head, Row work) throws SQLException {
        var documents = new EvidenceDocuments(new PostgresContextEvidence(c, settings, head.text("command_scope_ref"),
                "COMMAND", work.text("prepare_command_id")));
        PostgresContextWorkRequest request = PostgresSessionContextOperations.readRequest(documents,work);
        if (!request.commandId().equals(work.text("prepare_command_id")) || !request.sessionId().equals(head.text("session_id"))
                || !request.commandScope().equals(head.text("command_scope_ref"))
                || !request.origin().runId().equals(work.text("origin_run_id"))
                || !request.ownerBindingRef().equals(head.text("owner_binding_ref"))) throw fail(Reason.INTEGRITY_FAILURE);
        return request;
    }

    boolean current(Connection c, Row head, Row work, PostgresContextWorkRequest request, Instant now) throws SQLException {
        // Origin cancellation closes future use but does not rewrite the retained late Context fact.
        Row origin = one(c, "SELECT first_cancel_command_id FROM cfa_durable_submission WHERE scope_id=? AND session_id=? AND run_id=?",
                scope, head.text("session_id"), UUID.fromString(request.origin().runId()));
        if (work.value("cancel_command_id") != null || origin.value("first_cancel_command_id") != null) return false;
        if(request instanceof PostgresContextSummaryRequest summary)return disclosed(c,head,summary,now);
        PostgresContextRequest retrieval=(PostgresContextRequest)request;
        final ContextOptions.RetrievalPolicy policy;
        try { policy = bindings.requireCurrent(retrieval); }
        catch (SessionAuthorityException revoked) {
            if (revoked.reason() == Reason.UNAUTHORIZED || revoked.reason() == Reason.RELEASE_UNAVAILABLE) return false;
            throw revoked;
        }
        var query = new ContextRetrievalQuery(request.session(), request.command(), request.actor(), retrieval.query(),
                retrieval.maxItems(), request.deadline(), () -> work.value("cancel_command_id") != null);
        // Predicates are trusted, nonblocking checks. Never call reader/ranker from an observation.
        if (policy.sources().stream().anyMatch(source -> !source.queryAllowed().test(query))) return false;
        if (work.text("candidate_ref") == null) return true;
        byte[] bytes = PostgresSessionMaterials.read(c, settings, "sha256:" + work.text("candidate_ref"), "cfa.retrieved-context/1");
        return documentsCurrent(bytes, query, policy.sources(), now);
    }

    private PostgresContextSummaryBindings summaryBindings(){return summaries.orElseThrow(()->fail(Reason.UNSUPPORTED));}
    private boolean disclosed(Connection c,Row head,PostgresContextSummaryRequest request,Instant at)throws SQLException{
        try{
            summaryBindings().requireCurrent(request);
            sourceAdoptions().requireCurrentSources(c,head,request.sourceCut(),at);
            return true;
        }catch(SessionAuthorityException denied){
            if(denied.reason()==Reason.UNAUTHORIZED||denied.reason()==Reason.RELEASE_UNAVAILABLE)return false;
            throw denied;
        }catch(DurableAgentManagedRuntime.ExecutionRefused denied){return false;}
    }
    private List<ContextWorkResponse.ModelAttempt> attempts(Connection c,PostgresContextSummaryRequest request)throws SQLException{
        var facts=summaryBindings().physicalAttempts(c,request);
        if(facts.size()>request.limits().maxModelAttemptsPerPreparation())throw fail(Reason.INTEGRITY_FAILURE);
        return facts.stream().map(fact->{var attempt=fact.attempt();var id=attempt.reservation().identity();
            return new ContextWorkResponse.ModelAttempt(id.callId()+"_"+id.number(),"sha256:"+attempt.reservation().bindingDigest(),
                    attempt.response().map(value->responseMaterial(value).digest()),
                    ModelAttemptUsage.project(fact).usage());}).toList();
    }
    static CanonicalMaterial responseMaterial(ModelResponse response){
        var fields=new LinkedHashMap<String,Object>(AgentObservationCodec.encodeResponse(response));
        fields.put("usage",DiagnosticValues.usage(response.usage()));
        return InternalMaterialCodec.encode(Map.of("schema","cfa.context-model-response/1","response",fields),16_777_216);
    }

    static boolean documentsCurrent(byte[] bytes, ContextRetrievalQuery query, List<ContextRetrievalBinding> bindings, Instant now) {
        JsonNode body = JSON.readTree(bytes);
        if (!"cfa.retrieved-context/1".equals(body.get("schema").asString()) || !body.get("documents").isArray())
            throw fail(Reason.INTEGRITY_FAILURE);
        Set<String> identities = new HashSet<>();
        for (JsonNode selected : body.get("documents")) {
            String sourceId = selected.get("sourceId").asString(), generation = selected.get("sourceGeneration").asString();
            ContextRetrievalBinding binding = bindings.stream().filter(v -> v.id().equals(sourceId) && v.generation().equals(generation))
                    .findFirst().orElse(null);
            if (binding == null || !binding.queryAllowed().test(query)) return false;
            JsonNode value = selected.get("document");
            if (!"cfa.context-document/1".equals(value.get("schema").asString())) throw fail(Reason.INTEGRITY_FAILURE);
            var document = new ContextRetrievedDocument(value.get("id").asString(), value.get("revision").asString(),
                    value.get("text").asString(), Optional.ofNullable(value.get("expiresAt")).map(v -> Instant.parse(v.asString())));
            if (!identities.add(sourceId + ":" + document.materialRef())) throw fail(Reason.INTEGRITY_FAILURE);
            if (document.expiresAt().filter(at -> !now.isBefore(at)).isPresent()
                    || !binding.documentAllowed().test(query, document)) return false;
        }
        return true;
    }
}
