package io.github.ohyusu.longo.durable.postgres;

import io.github.ohyusu.longo.durable.evidence.EvidenceDigests;
import io.github.ohyusu.longo.protocol.json.StrictJsonReader;
import io.github.ohyusu.longo.api.profile.EffectiveProfile;
import io.github.ohyusu.longo.api.session.CommandReceipt;
import io.github.ohyusu.longo.api.session.CommandRef;
import io.github.ohyusu.longo.api.session.IntentFingerprint;
import io.github.ohyusu.longo.api.session.InteractionRef;
import io.github.ohyusu.longo.api.session.PreparedCallView;
import io.github.ohyusu.longo.api.session.PreparedOperationView;
import io.github.ohyusu.longo.api.session.PreparedWorkspaceView;
import io.github.ohyusu.longo.api.session.PreparedBusinessView;
import io.github.ohyusu.longo.api.session.SessionRef;
import io.github.ohyusu.longo.api.session.TurnRef;
import io.github.ohyusu.longo.api.wire.CanonicalMaterial;
import io.github.ohyusu.longo.api.wire.CommandIntentCodec;
import io.github.ohyusu.longo.api.wire.CommandIntentInput;
import io.github.ohyusu.longo.api.wire.CommandReceiptCodec;
import io.github.ohyusu.longo.api.wire.PublicContentCodec;
import io.github.ohyusu.longo.api.wire.WireScalars;
import io.github.ohyusu.longo.durable.DurableAgentService;
import io.github.ohyusu.longo.durable.admission.DurableAgentInbox;
import io.github.ohyusu.longo.durable.admission.DurableToolApprovalDecision;
import io.github.ohyusu.longo.durable.evidence.DurableEvidenceStore;
import io.github.ohyusu.longo.durable.evidence.EvidenceDocuments;
import io.github.ohyusu.longo.durable.material.*;
import io.github.ohyusu.longo.durable.material.Blob;
import io.github.ohyusu.longo.durable.evidence.PostgresMaterialStorage;
import io.github.ohyusu.longo.durable.runtime.DurableAgentProcessActions.ApprovalObservation;
import io.github.ohyusu.longo.durable.session.*;
import io.github.ohyusu.longo.durable.session.SessionAuthorityException.Reason;
import io.github.ohyusu.longo.protocol.decode.CommandReadContext;
import io.github.ohyusu.longo.protocol.decode.CommandReceiptReader;
import io.github.ohyusu.longo.protocol.decode.SelectedCommandReader;
import io.github.ohyusu.longo.protocol.json.RawJsonDocument;
import com.alibaba.compileflow.durable.api.run.ProcessRunId;
import io.github.ohyusu.longo.durable.effect.DurableWaitObservation;
import com.alibaba.compileflow.durable.api.wait.WaitOutcome;
import com.alibaba.compileflow.durable.api.wait.WaitToken;
import com.alibaba.compileflow.durable.spi.outbox.DurableOutboxSink.OutboundEvent;
import java.sql.*;
import java.time.Instant;
import java.util.*;
import tools.jackson.databind.json.JsonMapper;

/**
 * Same Session / Inbox / command authority for exact approval; never schedules a new execution.
 */
final class PostgresSessionInteractions implements DurableAgentInbox {
    private static final JsonMapper JSON = JsonMapper.builder().build();
    private final PostgresDurableAgentApplication application;
    private final PostgresDurableAgentProtocol protocol;
    private final SessionContractSettings settings;
    private final PostgresManagedRuntime materials;

    PostgresSessionInteractions(PostgresDurableAgentApplication application, PostgresDurableAgentProtocol protocol,
            SessionContractSettings settings) {
        this.application = application;
        this.protocol = protocol;
        this.settings = settings;
        if (enabled()) {
            if (!(settings.interactionMaterials() instanceof PostgresManagedRuntime runtime)
                    || settings.sessionBindings() != runtime) {
                throw new IllegalArgumentException("Interactions require the original Managed material runtime");
            }
            this.materials = runtime;
        } else {
            this.materials = null;
        }
    }

    boolean enabled() {
        return settings.profile().value().execution().actions().contains(EffectiveProfile.Action.RESPOND);
    }

    @Override
    public void deliver(OutboundEvent event) {
        if (!"WAIT_COMMITTED".equals(event.eventType())) {
            protocol.transaction(c -> { application.inbox().persist(c, event); return null; });
            return;
        }
        if (PostgresSessionChildWakes.accepts(event)) {
            protocol.sessionAuthority().childWakes().receive(event); return;
        }
        if (PostgresSessionContextWakes.accepts(event)) {
            protocol.sessionAuthority().contextWakes().receive(event);
            return;
        }
        if (!enabled()) {
            throw fail(Reason.UNSUPPORTED);
        }
        protocol.transaction(c -> {
            if (!"WAIT_COMMITTED".equals(event.eventType())) {
                application.inbox().persist(c, event);
                return null;
            }
            if (!("durable-agent".equals(event.processCode())
                    || io.github.ohyusu.longo.durable.runtime.DurableManagedProcess.DEFINITION.code().equals(event.processCode())) || !"toolApproval"
                .equals(event.payload().get("elementId"))) {
                throw fail(Reason.UNSUPPORTED);
            }
            Row bound = one(c, "SELECT session_id,turn_id FROM cfa_durable_admission WHERE scope_id=? AND run_id=?",
                    protocol.scope(), UUID.fromString(event.runId().value()));
            Row head = head(c, bound.text("session_id"));
            Row turn = one(c,
                    "SELECT * FROM cfa_durable_submission WHERE scope_id=? AND session_id=? AND turn_id=? FOR UPDATE",
                    protocol.scope(), bound.text("session_id"), bound.text("turn_id"));
            Row old = optional(c, "SELECT * FROM cfa_durable_inbox WHERE tenant=? AND event_id=? FOR UPDATE",
                    namespace(), event.eventId());
            if (old != null) {
                if (old.text("interaction_id") == null) {
                    if(!Boolean.TRUE.equals(old.values().get("resolved"))||!expiredRequest(c,event))throw fail(Reason.INTEGRITY_FAILURE);
                    application.inbox().persist(c,event);return null;
                }
                // compare canonical source bytes, not Integer/Long carrier identity
                application.inbox().persist(c, event);
                verifySource(old, event);
                return null;
            }
            Map<String, Object> attributes = map(event.payload().get("attributes"));
            String request = ref(text(attributes, "requestRef")), prepared = ref(text(attributes, "preparedCallRef"));
            long ordinal = positive(text(attributes, "interactionOrdinal"));
            long sequence = number(event.payload().get("occurrenceSequence"));
            String waitId = text(event.payload(), "waitId");
            if (!event.occurrenceId().toString().equals(waitId)
                    || !event.runId().value().equals(text(event.payload(), "runId"))
                    || !event.runId().value().equals(text(attributes, "runId")) || sequence < 1
                    || !UUID.fromString(event.runId().value()).equals(turn.uuid("run_id"))) {
                throw fail(Reason.INTEGRITY_FAILURE);
            }
            PreparedOperation p = prepared(c, prepared);
            TurnRef target =
                    TurnRef.of(SessionRef.of(head.text("command_scope_ref"), bound.text("session_id")),
                            bound.text("turn_id"));
            verifyPrepared(c, p, head, turn, target, event.runId().value());
            verifyRequest(c,event.runId().value(),request,prepared);
            Instant deadline = Instant.parse(text(attributes, "deadline"));
            var requestFrame=readRuntime(c,request,io.github.ohyusu.longo.durable.protocol.DurableAgentFrame.class);
            if(!deadline.equals(Instant.parse(requestFrame.toolApprovalRequest().get("deadline").toString()))
                    ||ordinal!=requestFrame.interactionCreatedCount())throw fail(Reason.INTEGRITY_FAILURE);
            if(expiredRequest(c,event)) {
                application.inbox().persist(c,event);
                update(c,"UPDATE cfa_durable_inbox SET resolved=true WHERE tenant=? AND event_id=?",namespace(),event.eventId());
                return null;
            }
            if ("TERMINAL".equals(turn.text("state"))) throw fail(Reason.TARGET_TERMINAL);
            if (deadline.isAfter(p.source().expiresAt()) || ordinal > head.number("max_interactions_per_turn")
                    || ordinal != turn.number("interaction_created_count") + 1) {
                throw fail(Reason.CAPACITY_EXCEEDED);
            }
            if (p.source().sourceVisibilityRevision() != head.number("visibility_revision")) {
                throw fail(Reason.VIEW_CHANGED);
            }
            long revision = Math.addExact(head.number("revision"), 1);
            InteractionRef interaction = InteractionRef.of(target, UUID.randomUUID().toString());
            PreparedOperationView view = publicView(c, p, interaction, revision, deadline);
            String viewSchema = view instanceof PreparedBusinessView ? PreparedBusinessView.SCHEMA
                    : view instanceof PreparedWorkspaceView ? PreparedWorkspaceView.SCHEMA
                    : "compileflow-agent.prepared-call-view/v1";
            CanonicalMaterial viewBytes = PublicContentCodec.preparedCallView(view);
            Map<String, Object> source = new LinkedHashMap<>();
            source.put("schema", "cfa.interaction-source/1");
            source.put("eventId", event.eventId().toString());
            source.put("runId", event.runId().value());
            source.put("waitId", waitId);
            source.put("elementId", "toolApproval");
            source.put("occurrenceSequence", Long.toString(sequence));
            source.put("requestRef", request);
            source.put("preparedCallRef", prepared);
            source.put("interactionOrdinal", Long.toString(ordinal));
            String sourceRef = retain(c, head.text("command_scope_ref"), "INTERACTION", interaction.interactionId(),
                    "cfa.interaction-source/1", canonical(source));
            retain(c, head.text("command_scope_ref"), "INTERACTION", interaction.interactionId(), p.schema(), p.bytes());
            retain(c, head.text("command_scope_ref"), "INTERACTION", interaction.interactionId(),
                    viewSchema, viewBytes.bytes());
            attachEvidence(c, head.text("command_scope_ref"), interaction.interactionId(), request);
            update(c,
                    "INSERT INTO cfa_session_public_material(scope_ref,owner_binding_ref,tenant,digest,schema_"
                    + "id) VALUES(?,?,?,?,?) ON CONFLICT DO NOTHING", head.text("command_scope_ref"),
                    head.text("owner_binding_ref"), namespace(), hex(viewBytes.digest()),
                    viewSchema);
            application.inbox().persist(c, event);
            int inserted = update(c,
                    "UPDATE cfa_durable_inbox SET scope_id=?,session_id=?,turn_id=?,command_scope_ref=?,"
                    + "interaction_id=?,binding_run_id=?,interaction_kind='TOOL_APPROVAL',source_occurrence_ref=?"
                    + ",source_wait_id=?,source_element_id='toolApproval',source_occurrence_sequence=?,request_"
                    + "ref=?,prepared_call_ref=?,prepared_call_view_ref=?,interaction_ordinal=?,request_"
                    + "revision=?,source_visibility_revision=?,interaction_state='OPEN',revision=? WHERE tenant=?"
                    + " AND event_id=? AND scope_id IS NULL", protocol.scope(), target.sessionRef().sessionId(),
                    target.turnId(), target.sessionRef().scope(), interaction.interactionId(), turn.uuid("run_id"),
                    hex(sourceRef), UUID.fromString(waitId), sequence, hex(request), hex(prepared),
                    hex(viewBytes.digest()), ordinal, revision, head.number("visibility_revision"), revision,
                    namespace(), event.eventId());
            if (inserted != 1) {
                throw fail(Reason.INTEGRITY_FAILURE);
            }
            update(c,
                    "UPDATE cfa_durable_submission SET interaction_created_count=interaction_created_count+1 "
                    + "WHERE scope_id=? AND session_id=? AND turn_id=?", protocol.scope(),
                    target.sessionRef().sessionId(), target.turnId());
            event(c, head, interaction, revision, "INTERACTION_REGISTERED", sourceRef);
            return null;
        });
    }

    /**
     * Native Kernel expiry is the only timeout authority; the old autocommit writer is disabled.
     */
    @Override
    public void expireDue(DurableAgentService agents) {}

    CommandReceipt respond(TrustedInteractionActor principal, String key, RawJsonDocument raw,
            CommandReadContext.Respond context) {
        WireScalars.opaqueRef(key, "commandKey");
        if (!principal.actor().equals(context.actor())) {
            throw fail(Reason.UNAUTHORIZED);
        }
        return protocol.transaction(c -> {
            Row head = head(c, context.target().turnRef().sessionRef());
            authorize(principal, context.target(), InteractionAction.RESPOND);
            PostgresSessionAuthority.requireRetainedCommandScope(c, protocol.scope(),
                    head.text("command_scope_ref"), head.values());
            Row old = optional(c, "SELECT * FROM cfa_durable_command WHERE scope_ref=? AND command_key=?",
                    head.text("command_scope_ref"), key);
            if (old != null) {
                requireResponseActor(old, principal.actor(), context.target());
                var original = SelectedCommandReader.forVersion(old.text("intent_schema")).read(raw, context);
                if (!Arrays.equals(original.canonicalIntent().bytes(), old.bytes("intent_bytes"))) {
                    throw fail(Reason.INTENT_CONFLICT);
                }
                return receipt(old);
            }
            EffectiveProfile profile = profile(c, head);
            if (!profile.value().execution().actions().contains(EffectiveProfile.Action.RESPOND)) {
                throw fail(Reason.UNSUPPORTED);
            }
            if ("SEALED".equals(head.text("lifecycle"))) {
                throw fail(Reason.COMMANDS_SEALED);
            }
            var decoded = SelectedCommandReader.forVersion(CommandIntentCodec.INTENT_VERSION).read(raw, context);
            CommandIntentInput.Respond input = (CommandIntentInput.Respond) decoded.input();
            if (input.delegation().isPresent()) {
                throw fail(Reason.UNSUPPORTED);
            }
            Row turn = one(c,
                    "SELECT * FROM cfa_durable_submission WHERE scope_id=? AND session_id=? AND turn_id=? FOR UPDATE",
                    protocol.scope(), context.target().turnRef().sessionRef().sessionId(),
                    context.target().turnRef().turnId());
            Row inbox = interaction(c, context.target(), true);
            if (inbox.text("decided_response_command_id") != null) {
                throw fail(Reason.INTERACTION_ALREADY_DECIDED);
            }
            if (!"OPEN".equals(inbox.text("interaction_state")) || "TERMINAL".equals(turn.text("state"))) {
                throw fail(Reason.TARGET_TERMINAL);
            }
            if (input.request().expectedRevision() != inbox.number("request_revision")) {
                throw fail(Reason.INTERACTION_REVISION_CONFLICT);
            }
            Instant now = PostgresSessionAuthority.now(c);
            if (!now.isBefore(inbox.instant("approval_deadline"))) {
                throw fail(Reason.DEADLINE_EXCEEDED);
            }
            if (!turn.uuid("run_id").equals(inbox.uuid("binding_run_id"))) {
                throw fail(Reason.INTEGRITY_FAILURE);
            }
            PreparedOperation p = prepared(c, "sha256:" + inbox.text("prepared_call_ref"));
            if (head.number("visibility_revision") != inbox.number("source_visibility_revision")
                    || p.source().sourceVisibilityRevision() != inbox.number("source_visibility_revision")) {
                throw fail(Reason.VIEW_CHANGED);
            }
            if (input.request().decision() instanceof CommandIntentInput.Approve a
                    && !a.preparedCallRef().equals(p.digest())) {
                throw fail(Reason.INTERACTION_PREPARED_CALL_MISMATCH);
            }
            verifyPrepared(c, p, head, turn, context.target().turnRef(), inbox.uuid("binding_run_id").toString());
            if (head.number("accepted_command_count") >= head.number("max_logical_commands")) {
                throw fail(Reason.CAPACITY_EXCEEDED);
            }
            long revision = Math.addExact(head.number("revision"), 1);
            CommandRef command = CommandRef.of(head.text("command_scope_ref"), UUID.randomUUID().toString());
            CommandTrust submitTrust = submitTrust(c, p);
            ActorRef actor = actor(principal.actor());
            CommandTrust approver = new CommandTrust(command.scope(), submitTrust.scopeContext(), command, actor, actor,
                    submitTrust.securityAuthority(), now);
            CanonicalMaterial intent = decoded.canonicalIntent();
            byte[] requestBytes = CommandIntentCodec.encodeRequest(input).bytes();
            String requestRef =
                    retain(c, command.scope(), "COMMAND", command.commandId(), "opaque-bytes/v1", requestBytes);
            CommandMaterial material = new CommandMaterial(command, CommandMaterial.Kind.RESPOND, intent.digest(),
                    approver.digest(), p.source().sessionBindingRef(),
                    new SchemaContent("cfa.respond-request/1", 1, responseCodec(c, p, context.target().turnRef()),
                            new Blob(requestRef, requestBytes.length, "application/json")), now,
                    p.source().sourceVisibilityRevision());
            String trustRef =
                    retain(c, command.scope(), "COMMAND", command.commandId(), approver.schema(), approver.bytes());
            String materialRef =
                    retain(c, command.scope(), "COMMAND", command.commandId(), material.schema(), material.bytes());
            Map<String, Object> decision = new LinkedHashMap<>();
            decision.put("schema", "cfa.interaction-response/1");
            decision.put("interactionRef", interactionRef(context.target()));
            decision.put("expectedRevision", Long.toString(input.request().expectedRevision()));
            decision.put("requestRef", "sha256:" + inbox.text("request_ref"));
            decision.put("decision", decisionValue(input.request().decision()));
            decision.put("responseCommandMaterialRef", materialRef);
            decision.put("approverTrustRef", trustRef);
            decision.put("nativeResult",
                    nativeDecision(principal.actor(), input.request().decision()).processVariables());
            String decisionRef = retain(c, command.scope(), "COMMAND", command.commandId(), "cfa.interaction-response/1",
                    canonical(decision));
            CommandReceipt receipt = CommandReceipt.of(command, CommandReceipt.Kind.RESPOND,
                    IntentFingerprint.of(CommandIntentCodec.INTENT_VERSION, intent.digest()), revision, now, profile,
                    CommandReceipt.InteractionTargeted.of(context.target()));
            CanonicalMaterial receiptBytes = CommandReceiptCodec.encode(receipt);
            retain(c, command.scope(), "COMMAND", command.commandId(), CommandIntentCodec.INTENT_VERSION, intent.bytes());
            retain(c, command.scope(), "COMMAND", command.commandId(), "cfa.command-receipt/1", receiptBytes.bytes());
            update(c,
                    "INSERT INTO cfa_durable_command(command_id,scope_id,scope_ref,scope_kind,command_key,kind,"
                    + "owner_session_id,target_turn_id,target_interaction_id,expected_interaction_revision,"
                    + "decision_ref,intent_schema,intent_bytes,intent_digest,trusted_context_ref,receipt_schema,"
                    + "receipt_bytes,receipt_digest,profile_ref,accepted_at,admitted_revision,application,"
                    + "disposition_code,disposition_revision,claim_closed,delivery_run_id,next_delivery_at,"
                    + "accepted_visibility_revision) VALUES(?,?,?,'SESSION',?,'RESPOND',?,?,?,?,?,?,?,?,?,'cfa."
                    + "command-receipt/1',?,?,?,?,?,'PENDING','DELIVERY_PENDING',?,false,?,?,?)", command.commandId(),
                    protocol.scope(), command.scope(), key, context.target().turnRef().sessionRef().sessionId(),
                    context.target().turnRef().turnId(), context.target().interactionId(),
                    input.request().expectedRevision(), hex(decisionRef), CommandIntentCodec.INTENT_VERSION,
                    intent.bytes(), hex(intent.digest()), hex(trustRef), receiptBytes.bytes(),
                    hex(receiptBytes.digest()), hex(profile.digest()), now, revision, revision,
                    inbox.uuid("binding_run_id"), now, head.number("visibility_revision"));
            if (update(c,
                    "UPDATE cfa_durable_inbox SET interaction_state='RESPONDING',decided_response_command_id=?,"
                    + "decision_ref=?,revision=? WHERE tenant=? AND event_id=? AND interaction_state='OPEN' AND "
                    + "decided_response_command_id IS NULL", command.commandId(), hex(decisionRef), revision,
                    namespace(), inbox.uuid("event_id")) != 1) {
                throw fail(Reason.INTEGRITY_FAILURE);
            }
            update(c,
                    "UPDATE cfa_durable_session_head SET accepted_command_count=accepted_command_count+1 WHERE scope_id=? AND session_id=?",
                    protocol.scope(), head.text("session_id"));
            event(c, head, context.target(), revision, "RESPONSE_SELECTED", decisionRef);
            return receipt;
        });
    }

    ObservationDocument view(TrustedInteractionActor principal, InteractionRef target) {
        return protocol.transaction(c -> {
            Row head = head(c, target.turnRef().sessionRef());
            authorize(principal, target, InteractionAction.READ);
            Row row = interaction(c, target, false);
            return document(c, head, principal.actor(), row);
        });
    }

    Object viewValue(Connection c, InteractionRef target) throws SQLException {
        return viewValue(interaction(c, target, false));
    }

    record TurnInteractions(long revision, List<InteractionRef> pending) {
        TurnInteractions {
            pending = List.copyOf(pending);
        }
    }

    /**
     * Reads the same committed Inbox projection while the caller holds this Session's authority lock.
     */
    TurnInteractions forTurn(Connection c, TurnRef target, UUID runId) throws SQLException {
        List<InteractionRef> pending = new ArrayList<>();
        long revision = 0;
        int count = 0;
        try (var query = c.prepareStatement(
                "SELECT interaction_id,interaction_state,revision,request_revision,"
                + "binding_run_id FROM cfa_durable_inbox WHERE tenant=? AND scope_id=? AND command_scope_ref=? "
                + "AND session_id=? AND turn_id=? AND interaction_id IS NOT NULL ORDER BY interaction_ordinal LIMIT 257")) {
            query.setString(1, namespace());
            query.setString(2, protocol.scope());
            query.setString(3, target.sessionRef().scope());
            query.setString(4, target.sessionRef().sessionId());
            query.setString(5, target.turnId());
            try (var rows = query.executeQuery()) {
                while (rows.next()) {
                    // Match the public Progress bound; never truncate a required interaction silently.
                    if (++count > 256) {
                        throw fail(Reason.CAPACITY_EXCEEDED);
                    }
                    long current = rows.getLong("revision"), request = rows.getLong("request_revision");
                    if (runId == null || !runId.equals(rows.getObject("binding_run_id", UUID.class)) || request < 1
                            || current < request) {
                        throw fail(Reason.INTEGRITY_FAILURE);
                    }
                    revision = Math.max(revision, current);
                    switch (rows.getString("interaction_state")) {
                        case "OPEN", "RESPONDING" -> pending.add(InteractionRef.of(target,
                                rows.getString("interaction_id")));
                        case "CLOSED" -> {
                        }
                        default -> throw fail(Reason.INTEGRITY_FAILURE);
                    }
                }
            }
        }
        return new TurnInteractions(revision, pending);
    }

    ObservationDocument ownerView(Connection c, InteractionRef target, ReadCut cut) throws SQLException {
        return new ObservationDocument(SessionViewCodec.encode(Map.of("apiVersion", "1", "readCut",
                SessionViewCodec.cut(cut), "interaction", viewValue(c, target))));
    }

    private ObservationDocument document(Connection c, Row head, CommandIntentInput.IntentActor actor, Row row)
            throws SQLException {
        ReadCut cut = cut(c, head, actor);
        return new ObservationDocument(SessionViewCodec.encode(Map.of("apiVersion", "1", "readCut",
                SessionViewCodec.cut(cut), "interaction", viewValue(row))));
    }

    private Object viewValue(Row row) {
        String state = switch (row.text("interaction_state")) {
            case "OPEN", "RESPONDING" -> "PENDING";
            case "CLOSED" -> "ADOPTED".equals(row.text("close_basis"))
                    ? selectedDecision(row).outcome() == DurableToolApprovalDecision.Outcome.APPROVED
                    ? "APPROVED"
                    : "REJECTED"
                    : "EXPIRED_WITH_PROOF".equals(row.text("close_basis")) ? "EXPIRED" : "SUPERSEDED";
            default -> throw fail(Reason.INTEGRITY_FAILURE);
        };
        Map<String, Object> view = new LinkedHashMap<>();
        view.put("interactionRef", interactionRef(target(row)));
        view.put("revision", Long.toString(row.number("revision")));
        view.put("preparedCallRef", "sha256:" + row.text("prepared_call_ref"));
        view.put("preparedCallViewRef", "sha256:" + row.text("prepared_call_view_ref"));
        view.put("deadline", WireScalars.microInstant(row.instant("approval_deadline")));
        view.put("state", state);
        if (row.text("decided_response_command_id") != null) {
            view.put("responseCommandRef",
                    SessionViewCodec.ref(CommandRef.of(row.text("command_scope_ref"),
                            row.text("decided_response_command_id"))));
        }
        return view;
    }

    MaterialView material(TrustedInteractionActor principal, String scope, String contentRef) {
        WireScalars.opaqueRef(scope, "scope");
        String digest = hex(contentRef);
        return protocol.transaction(c -> {
            Row found = one(c,
                    "SELECT session_id,turn_id,interaction_id FROM cfa_durable_inbox WHERE scope_id=? AND "
                    + "command_scope_ref=? AND prepared_call_view_ref=?", protocol.scope(), scope, digest);
            InteractionRef target = InteractionRef.of(TurnRef.of(SessionRef.of(scope, found.text("session_id")),
                            found.text("turn_id")), found.text("interaction_id"));
            Row head = head(c, target.turnRef().sessionRef());
            authorize(principal, target, InteractionAction.READ);
            Row inbox = interaction(c, target, false);
            Row material = one(c,
                    "SELECT schema_id,tenant FROM cfa_session_public_material "
                    + "WHERE scope_ref=? AND owner_binding_ref=? AND digest=?",
                    scope, head.text("owner_binding_ref"), digest);
            String schema = material.text("schema_id");
            if (!namespace().equals(material.text("tenant"))
                    || !("compileflow-agent.prepared-call-view/v1".equals(schema)
                            || PreparedWorkspaceView.SCHEMA.equals(schema) || PreparedBusinessView.SCHEMA.equals(schema))) {
                throw fail(Reason.INTEGRITY_FAILURE);
            }
            PreparedOperation original = null;
            String permissionView = null;
            if (PreparedBusinessView.SCHEMA.equals(schema)) {
                original = prepared(c, "sha256:" + inbox.text("prepared_call_ref"));
                Row turn = one(c, "SELECT * FROM cfa_durable_submission WHERE scope_id=? AND session_id=? AND turn_id=?",
                        protocol.scope(), target.turnRef().sessionRef().sessionId(), target.turnRef().turnId());
                verifyPrepared(c, original, head, turn, target.turnRef(), inbox.uuid("binding_run_id").toString());
                permissionView = WireScalars.digest(settings.interactionMaterials().operationViewRef(principal, original),
                        "business approval permission view");
                if (!settings.interactionMaterials().permitsOperationView(principal, original)) throw fail(Reason.UNAUTHORIZED);
            }
            byte[] bytes = load(c, contentRef, schema);
            authorize(principal, target, InteractionAction.READ);
            if (original != null && (!settings.interactionMaterials().permitsOperationView(principal, original)
                    || !permissionView.equals(settings.interactionMaterials().operationViewRef(principal, original))))
                throw fail(Reason.VIEW_CHANGED);
            return new MaterialView(schema, contentRef, bytes);
        });
    }

    CommandLookup lookup(TrustedInteractionActor principal, SessionRef session, String key) {
        String scope = session.scope();
        WireScalars.opaqueRef(key, "commandKey");
        return protocol.transaction(c -> {
            Row found = one(c,
                    "SELECT owner_session_id,target_turn_id,target_interaction_id FROM cfa_durable_command "
                    + "WHERE scope_id=? AND scope_ref=? AND command_key=? AND kind='RESPOND'", protocol.scope(), scope,
                    key);
            if (!session.sessionId().equals(found.text("owner_session_id"))) {
                throw fail(Reason.NOT_FOUND);
            }
            InteractionRef target =
                    InteractionRef.of(TurnRef.of(session, found.text("target_turn_id")),
                            found.text("target_interaction_id"));
            Row head = head(c, target.turnRef().sessionRef());
            authorize(principal, target, InteractionAction.READ_RESPONSE);
            PostgresSessionAuthority.requireRetainedCommandScope(c, protocol.scope(), scope, head.values());
            Row command = one(c, "SELECT * FROM cfa_durable_command WHERE scope_ref=? AND command_key=?", scope, key);
            requireResponseActor(command, principal.actor(), target);
            ControlView control = new ControlView(ControlView.Application.valueOf(command.text("application")),
                    command.text("disposition_code"), command.number("disposition_revision"),
                    Optional.ofNullable(command.text("ack_basis")),
                    Optional.ofNullable(command.instant("claim_closed_at")),
                    Optional
                        .ofNullable(command.text("ack_evidence_ref"))
                        .map(v -> "sha256:" + v));
            return new CommandLookup(scope, head.number("revision"), Optional.of(receipt(command)), Optional.of(control),
                    cut(c, head, principal.actor()), "FULL");
        });
    }

    Optional<VerifiedAppliedApproval> observeApproval(String runId, String requestRef, String preparedRef,
            String effectId, String originalObservationRef) {
        String exactRequest = ref(requestRef), exactOriginal = ref(originalObservationRef);
        return protocol.transaction(c -> {
            Row discovered = one(c, "SELECT session_id,turn_id FROM cfa_durable_admission WHERE scope_id=? AND run_id=?",
                    protocol.scope(), UUID.fromString(runId));
            Row head = head(c, discovered.text("session_id"));
            Row receipt = one(c,
                    "SELECT request_digest,result_digest FROM cfa_durable_receipt WHERE tenant=? AND run_id=? "
                    + "AND effect_id=? AND operation='approval'", namespace(), runId, effectId);
            if (!hex(exactRequest).equals(receipt.text("request_digest"))
                    || !hex(exactOriginal).equals(receipt.text("result_digest"))) {
                throw fail(Reason.INTEGRITY_FAILURE);
            }
            ApprovalObservation observation = readObservation(c, exactOriginal);
            DurableWaitObservation metadata = observation.waitObservation();
            if (!hex(exactRequest).equals(metadata.requestId())
                    ||(metadata.outcome()==WaitOutcome.TIMED_OUT)!=(observation.decision().outcome()==DurableToolApprovalDecision.Outcome.EXPIRED))
                throw fail(Reason.INTEGRITY_FAILURE);
            Row preparedTurn=one(c,"SELECT * FROM cfa_durable_submission WHERE scope_id=? AND session_id=? AND turn_id=?",
                    protocol.scope(),discovered.text("session_id"),discovered.text("turn_id"));
            PreparedOperation preparedOperation=prepared(c, preparedRef);
            TurnRef preparedTarget=TurnRef.of(SessionRef.of(head.text("command_scope_ref"),discovered.text("session_id")),discovered.text("turn_id"));
            verifyPrepared(c,preparedOperation,head,preparedTurn,preparedTarget,runId);
            verifyRequest(c,runId,exactRequest,preparedRef);
            Row found = optional(c,
                    "SELECT turn_id,interaction_id,decided_response_command_id FROM cfa_durable_inbox WHERE "
                    + "scope_id=? AND binding_run_id=? AND request_ref=?",
                    protocol.scope(), UUID.fromString(runId), hex(exactRequest));
            // The fixed Process can time out before its notification is delivered. The raw
            // request-bound observation receipt is already durable; late delivery closes itself.
            if(found==null&&metadata.outcome()==WaitOutcome.TIMED_OUT)return Optional.empty();
            if(found==null)throw fail(Reason.INTEGRITY_FAILURE);
            InteractionRef target = InteractionRef.of(TurnRef.of(SessionRef.of(head.text("command_scope_ref"),
                                    head.text("session_id")), found.text("turn_id")), found.text("interaction_id"));
            if (found.text("decided_response_command_id") != null) {
                one(c, "SELECT command_id FROM cfa_durable_command WHERE command_id=? FOR UPDATE",
                        found.text("decided_response_command_id"));
            }
            Row inbox = interaction(c, target, true);
            if (!hex(exactRequest).equals(inbox.text("request_ref"))
                    || !hex(preparedRef).equals(inbox.text("prepared_call_ref"))) {
                throw fail(Reason.INTEGRITY_FAILURE);
            }
            OutboundEvent source = application.inbox().read(c, inbox.uuid("event_id"));
            verifySource(inbox, source);
            attachEvidence(c, target.turnRef().sessionRef().scope(), target.interactionId(), exactOriginal);
            Instant now = PostgresSessionAuthority.now(c);
            if (metadata.outcome() == WaitOutcome.TIMED_OUT) {
                expireObserved(c, head, inbox, exactOriginal, metadata, now);
                return Optional.empty();
            }
            if (inbox.text("decided_response_command_id") == null
                    || !selectedDecision(inbox).equals(observation.decision())) {
                throw fail(Reason.INTEGRITY_FAILURE);
            }
            Row command = one(c, "SELECT * FROM cfa_durable_command WHERE command_id=? FOR UPDATE",
                    inbox.text("decided_response_command_id"));
            if ("NOT_APPLIED".equals(command.text("application"))) {
                throw fail(Reason.INTEGRITY_FAILURE);
            }
            PreparedOperation p = prepared(c, preparedRef);
            Row boundTurn = one(c,
                    "SELECT * FROM cfa_durable_submission WHERE scope_id=? AND session_id=? AND turn_id=?",
                    protocol.scope(), target.turnRef().sessionRef().sessionId(), target.turnRef().turnId());
            verifyPrepared(c, p, head, boundTurn, target.turnRef(), runId);
            CommandTrust submit = submitTrust(c, p);
            Map<String, Object> selected = map(JSON.readValue(load(c, "sha256:" + inbox.text("decision_ref"),
                            "cfa.interaction-response/1"), Map.class));
            CommandTrust approver = CommandTrust.read(load(c, text(selected, "approverTrustRef"), CommandTrust.SCHEMA),
                    text(selected, "approverTrustRef"));
            CommandMaterial response = CommandMaterial.read(load(c, text(selected, "responseCommandMaterialRef"),
                            CommandMaterial.SCHEMA), text(selected, "responseCommandMaterialRef"));
            if (!response.commandRef().commandId().equals(command.text("command_id"))
                    || !response.trustRef().equals(approver.digest())
                    || !response.sessionBindingRef().equals(p.source().sessionBindingRef())
                    || !approver.actor().equals(actor(intentActor(command)))) {
                throw fail(Reason.INTEGRITY_FAILURE);
            }
            if (inbox.text("native_adoption_evidence_ref") != null) {
                NativeAdoptionEvidence prior = NativeAdoptionEvidence.read(
                        load(c, "sha256:" + inbox.text("native_adoption_evidence_ref"), NativeAdoptionEvidence.SCHEMA));
                if (!prior.originalObservationRef().equals(exactOriginal) || !prior.preparedCallRef().equals(p.digest())
                        || !prior.observedAt().equals(metadata.observedAt())) {
                    throw fail(Reason.INTEGRITY_FAILURE);
                }
                if (inbox.text("approval_fact_ref") == null) {
                    return Optional.empty();
                }
                ApprovalFact fact =
                        ApprovalFact.read(load(c, "sha256:" + inbox.text("approval_fact_ref"), ApprovalFact.SCHEMA));
                verifyApproval(c, fact, p, approver, response, command, inbox, prior);
                return Optional.of(new VerifiedAppliedApproval(p, fact, submit, approver, prior));
            }
            long revision = Math.addExact(head.number("revision"), 1);
            NativeAdoptionEvidence nativeEvidence = new NativeAdoptionEvidence(CommandRef.of(command.text("scope_ref"),
                            command.text("command_id")), target, p.source().occurrenceRef().runRef(),
                    "sha256:" + inbox.text("source_occurrence_ref"), exactRequest, p.digest(),
                    "sha256:" + inbox.text("decision_ref"), inbox.uuid("source_wait_id").toString(), inbox.number("source_occurrence_sequence"), exactOriginal,
                    metadata.observedAt(),
                    "sha256:" + sha(canonical(observation.decision().processVariables())),
                    command.number("delivery_seq"),
                    new AuthorityCut(target.turnRef().sessionRef().scope(), revision, now), now);
            String nativeRef = retain(c, target.turnRef().sessionRef().scope(), "INTERACTION", target.interactionId(),
                    nativeEvidence.schema(), nativeEvidence.bytes());
            ApprovalFact fact = null;
            if (observation.decision().outcome() == DurableToolApprovalDecision.Outcome.APPROVED) {
                fact = new ApprovalFact(target, inbox.number("request_revision"), p.digest(), response.commandRef(),
                        response.digest(), approver.digest(), new ApprovalDecision.Approve(p.digest()),
                        p.source().approvalPolicyRef(), nativeRef, revision, metadata.observedAt(), now, p.source().expiresAt(),
                        inbox.number("source_visibility_revision"));
                verifyApproval(c, fact, p, approver, response, command, inbox, nativeEvidence);
                retain(c, target.turnRef().sessionRef().scope(), "INTERACTION", target.interactionId(), fact.schema(),
                        fact.bytes());
            }
            if (!"APPLIED".equals(command.text("application"))) {
                update(c,
                        "UPDATE cfa_durable_command SET application='APPLIED',disposition_code='INTERACTION_"
                        + "ADOPTED',disposition_revision=?,claim_closed=true,claim_closed_at=COALESCE(claim_closed_"
                        + "at,?),claim_close_code=COALESCE(claim_close_code,'AUTHORITY_ACK'),next_delivery_at=NULL,"
                        + "ack_basis='INTERACTION_ADOPTED',ack_delivery_no=NULL,ack_evidence_ref=? WHERE command_id=?",
                        revision, now, hex(nativeRef), command.text("command_id"));
            }
            if (inbox.text("adoption_evidence_ref") == null) {
                update(c,
                        "UPDATE cfa_durable_inbox SET interaction_state='CLOSED',resolved=true,response_adoption_"
                        + "observed_at=?,adoption_evidence_ref=?,closed_at=COALESCE(closed_at,?),close_"
                        + "basis='ADOPTED',close_evidence_ref=?,revision=? WHERE tenant=? AND event_id=?", now,
                        hex(nativeRef), now, hex(nativeRef), revision, namespace(), inbox.uuid("event_id"));
            }
            update(c,
                    "UPDATE cfa_durable_inbox SET native_adoption_evidence_ref=?,approval_fact_ref=?,revision=?"
                    + " WHERE tenant=? AND event_id=?", hex(nativeRef), fact == null ? null : hex(fact.digest()),
                    revision, namespace(), inbox.uuid("event_id"));
            event(c, head, target, revision, "NATIVE_ADOPTION_OBSERVED", nativeRef);
            return fact == null
                    ? Optional.empty()
                    : Optional.of(new VerifiedAppliedApproval(p, fact, submit, approver, nativeEvidence));
        });
    }

    ResponseDelivery delivery(Connection c, String commandId) throws SQLException {
        Row command = one(c, "SELECT * FROM cfa_durable_command WHERE scope_id=? AND command_id=? AND kind='RESPOND'",
                protocol.scope(), commandId);
        InteractionRef target = commandTarget(command);
        Row inbox = interaction(c, target, true);
        if (!commandId.equals(inbox.text("decided_response_command_id"))
                || !command.text("decision_ref").equals(inbox.text("decision_ref"))
                || !command.uuid("delivery_run_id").equals(inbox.uuid("binding_run_id"))) {
            throw fail(Reason.INTEGRITY_FAILURE);
        }
        OutboundEvent source = application.inbox().read(c, inbox.uuid("event_id"));
        verifySource(inbox, source);
        return new ResponseDelivery(new ProcessRunId(inbox.uuid("binding_run_id").toString()),
                new WaitToken(text(source.payload(), "waitToken")), selectedDecision(inbox));
    }

    /**
     * A normal completeWait return proves adoption; it has no authoritative adoption timestamp.
     */
    void callAck(Connection c, String commandId, long sequence, ProcessRunId exactRun) throws SQLException {
        Row command =
                one(c, "SELECT * FROM cfa_durable_command WHERE scope_id=? AND command_id=?", protocol.scope(),
                        commandId);
        InteractionRef target = commandTarget(command);
        Row head = head(c, target.turnRef().sessionRef());
        Row inbox = interaction(c, target, true);
        if (!command.uuid("delivery_run_id").toString().equals(exactRun.value()) || sequence < 1
                || sequence > command.number("delivery_seq")) {
            throw fail(Reason.INTEGRITY_FAILURE);
        }
        if ("APPLIED".equals(command.text("application"))) {
            return;
        }
        if ("NOT_APPLIED".equals(command.text("application"))) {
            throw fail(Reason.INTEGRITY_FAILURE);
        }
        Instant now = PostgresSessionAuthority.now(c);
        long revision = head.number("revision") + 1;
        Map<String, Object> evidence = new LinkedHashMap<>();
        evidence.put("schema", "cfa.interaction-adoption/1");
        evidence.put("sourceKind", "CALL_ACK");
        evidence.put("commandRef", SessionViewCodec.ref(CommandRef.of(command.text("scope_ref"), commandId)));
        evidence.put("interactionRef", interactionRef(target));
        evidence.put("runId", exactRun.value());
        evidence.put("sourceRef", "sha256:" + inbox.text("source_occurrence_ref"));
        evidence.put("requestRef", "sha256:" + inbox.text("request_ref"));
        evidence.put("preparedCallRef", "sha256:" + inbox.text("prepared_call_ref"));
        evidence.put("decisionRef", "sha256:" + inbox.text("decision_ref"));
        evidence.put("deliveryNo", Long.toString(sequence));
        evidence.put("projectedAt", WireScalars.microInstant(now));
        String ref = retain(c, target.turnRef().sessionRef().scope(), "COMMAND", commandId, "cfa.interaction-adoption/1",
                canonical(evidence));
        update(c,
                "UPDATE cfa_durable_command SET application='APPLIED',disposition_code='INTERACTION_"
                + "ADOPTED',disposition_revision=?,claim_closed=true,claim_closed_at=COALESCE(claim_closed_"
                + "at,?),claim_close_code=COALESCE(claim_close_code,'AUTHORITY_ACK'),next_delivery_at=NULL,"
                + "ack_basis='INTERACTION_ADOPTED',ack_delivery_no=?,ack_evidence_ref=? WHERE command_id=?", revision,
                now, sequence, hex(ref), commandId);
        update(c,
                "UPDATE cfa_durable_inbox SET interaction_state='CLOSED',resolved=true,response_adoption_"
                + "observed_at=?,adoption_evidence_ref=?,closed_at=COALESCE(closed_at,?),close_"
                + "basis='ADOPTED',close_evidence_ref=?,revision=? WHERE tenant=? AND event_id=?", now, hex(ref), now,
                hex(ref), revision, namespace(), inbox.uuid("event_id"));
        event(c, head, target, revision, "INTERACTION_ADOPTED", ref);
    }

    private void expireObserved(Connection c, Row head, Row inbox, String original, DurableWaitObservation metadata,
            Instant now) throws SQLException {
        if ("CLOSED".equals(inbox.text("interaction_state"))) {
            if ("ADOPTED".equals(inbox.text("close_basis"))) {
                throw fail(Reason.INTEGRITY_FAILURE);
            }
            return;
        }
        InteractionRef target = target(inbox);
        long revision = head.number("revision") + 1;
        String ref = retain(c, target.turnRef().sessionRef().scope(), "INTERACTION", target.interactionId(),
                "cfa.interaction-preclusion/1",
                canonical(Map.of("schema", "cfa.interaction-preclusion/1", "sourceRef",
                        "sha256:" + inbox.text("source_occurrence_ref"), "originalObservationRef", original,
                        "resolution", "EXPIRED", "requestId", metadata.requestId(), "observedAt",
                        WireScalars.microInstant(metadata.observedAt()), "projectedAt", WireScalars.microInstant(now))));
        if (inbox.text("decided_response_command_id") != null) {
            Row command = one(c, "SELECT * FROM cfa_durable_command WHERE command_id=? FOR UPDATE",
                    inbox.text("decided_response_command_id"));
            if ("APPLIED".equals(command.text("application"))) {
                throw fail(Reason.INTEGRITY_FAILURE);
            }
            update(c,
                    "UPDATE cfa_durable_command SET application='NOT_APPLIED',disposition_code='INTERACTION_"
                    + "PRECLUDED',disposition_revision=?,claim_closed=true,claim_closed_at=COALESCE(claim_closed_"
                    + "at,?),claim_close_code=COALESCE(claim_close_code,'EXPIRED_WITH_PROOF'),next_delivery_"
                    + "at=NULL,ack_basis='INTERACTION_PRECLUDED',ack_delivery_no=NULL,ack_evidence_ref=? WHERE "
                    + "command_id=?", revision, now, hex(ref), command.text("command_id"));
        }
        update(c,
                "UPDATE cfa_durable_inbox SET interaction_state='CLOSED',resolved=true,closed_at=?,close_"
                + "basis='EXPIRED_WITH_PROOF',close_evidence_ref=?,revision=? WHERE tenant=? AND event_id=?", now,
                hex(ref), revision, namespace(), inbox.uuid("event_id"));
        event(c, head, target, revision, "INTERACTION_PRECLUDED", ref);
    }

    /**
     * The original Run closure removes the need for a new choice; selected delivery knowledge stays unchanged.
     */
    WorkClosure closeForTerminal(Connection c, String session, String turn, String originalRun, Instant now,
            long revision, String closureRef) throws SQLException {
        List<String> closed = new ArrayList<>();
        try (var s = c.prepareStatement(
                "SELECT event_id,interaction_id,source_occurrence_ref FROM cfa_durable_inbox WHERE scope_"
                + "id=? AND session_id=? AND turn_id=? AND interaction_state<>'CLOSED' ORDER BY interaction_"
                + "id FOR UPDATE")) {
            bind(s, protocol.scope(), session, turn);
            try (var rows = s.executeQuery()) {
                while (rows.next()) {
                    String id = rows.getString("interaction_id");
                    Row original = one(c, "SELECT * FROM cfa_durable_inbox WHERE tenant=? AND event_id=?", namespace(),
                            rows.getObject("event_id", UUID.class));
                    if (!originalRun.equals(original.uuid("binding_run_id").toString())) {
                        throw fail(Reason.INTEGRITY_FAILURE);
                    }
                    verifySource(original, application.inbox().read(c, original.uuid("event_id")));
                    String ref = retain(c,
                            one(c,
                                    "SELECT command_scope_ref FROM cfa_durable_session_head WHERE scope_id=? AND session_id=?",
                                    protocol.scope(), session)
                                .text("command_scope_ref"), "INTERACTION", id, "cfa.interaction-terminal-closure/1",
                            canonical(Map.of("schema", "cfa.interaction-terminal-closure/1", "sourceRef",
                                    "sha256:" + rows.getString("source_occurrence_ref"), "executionClosureRef",
                                    closureRef, "observedAt", WireScalars.microInstant(now))));
                    update(c,
                            "UPDATE cfa_durable_inbox SET interaction_state='CLOSED',resolved=true,closed_at=?,close_"
                            + "basis='TARGET_CLOSED_KNOWLEDGE_UNKNOWN',close_evidence_ref=?,revision=? WHERE tenant=? "
                            + "AND event_id=?", now, hex(ref), revision, namespace(),
                            rows.getObject("event_id", UUID.class));
                    closed.add(ref);
                }
            }
        }
        List<String> required = new ArrayList<>();
        closed.clear();
        try (var s = c.prepareStatement(
                "SELECT source_occurrence_ref,interaction_state,close_evidence_ref FROM cfa_durable_inbox "
                + "WHERE scope_id=? AND session_id=? AND turn_id=? ORDER BY interaction_id")) {
            bind(s, protocol.scope(), session, turn);
            try (var rows = s.executeQuery()) {
                while (rows.next()) {
                    if (!"CLOSED".equals(rows.getString("interaction_state"))
                            || rows.getString("close_evidence_ref") == null) {
                        throw fail(Reason.NOT_QUIESCENT);
                    }
                    required.add("sha256:" + rows.getString("source_occurrence_ref"));
                    closed.add("sha256:" + rows.getString("close_evidence_ref"));
                }
            }
        }
        return new WorkClosure(List.copyOf(required), List.copyOf(closed));
    }

    record WorkClosure(List<String> required, List<String> closed) {}

    boolean permitted(CommandIntentInput.IntentActor actor, InteractionRef target, InteractionAction action) {
        return settings.interactions().permits(actor, target, action);
    }

    private void authorize(TrustedInteractionActor principal, InteractionRef target, InteractionAction action) {
        application.requireOpen();
        principal.require(action);
        if (!enabled() || !permitted(principal.actor(), target, action)) {
            throw fail(Reason.NOT_FOUND);
        }
    }

    private Row head(Connection c, SessionRef session) throws SQLException {
        Row head = head(c, session.sessionId());
        if (!session.scope().equals(head.text("command_scope_ref"))) {
            throw fail(Reason.NOT_FOUND);
        }
        return head;
    }

    private Row head(Connection c, String session) throws SQLException {
        return one(c, "SELECT * FROM cfa_durable_session_head WHERE scope_id=? AND session_id=? FOR NO KEY UPDATE",
                protocol.scope(), session);
    }

    private Row interaction(Connection c, InteractionRef target, boolean lock) throws SQLException {
        return one(c,
                "SELECT i.*,c.intent_bytes,c.intent_digest,c.intent_schema FROM cfa_durable_inbox i LEFT JOIN cfa_durable_command c ON c.command_id=i.decided_response_command_id WHERE i.scope_id=? AND i.session_id=? AND i.turn_id=? AND i.interaction_id=?"
                + (lock ? " FOR UPDATE OF i" : ""), protocol.scope(), target.turnRef().sessionRef().sessionId(),
                target.turnRef().turnId(), target.interactionId());
    }

    private EffectiveProfile profile(Connection c, Row head) throws SQLException {
        EffectiveProfile p = receipt(
                one(c, "SELECT * FROM cfa_durable_command WHERE command_id=?", head.text("create_command_id")))
            .effectiveProfile();
        if (!hex(p.digest()).equals(head.text("profile_ref"))) {
            throw fail(Reason.INTEGRITY_FAILURE);
        }
        return p;
    }

    private PreparedOperation prepared(Connection connection, String ref) throws SQLException {
        if (materials == null) throw fail(Reason.UNSUPPORTED);
        PreparedOperation p = materials.preparedOperation(connection, ref);
        if (!p.digest().equals(ref)) {
            throw fail(Reason.INTEGRITY_FAILURE);
        }
        return p;
    }

    private CommandTrust submitTrust(Connection connection, PreparedOperation p) throws SQLException {
        if (materials == null) throw fail(Reason.UNSUPPORTED);
        CommandTrust trust = materials.commandTrust(connection, p.source().commandTrustRef());
        if (!trust.digest().equals(p.source().commandTrustRef()) || !trust.commandRef().equals(p.source().submitCommandRef())
                || !trust.scopeRef().equals(p.source().turnRef().sessionRef().scope())) {
            throw fail(Reason.INTEGRITY_FAILURE);
        }
        return trust;
    }

    private void verifyPrepared(Connection c, PreparedOperation p, Row head, Row turn, TurnRef target, String run)
            throws SQLException {
        if (!p.source().turnRef().equals(target) || !p.source().occurrenceRef().runRef().runId().equals(run)
                || !p.source().submitCommandRef().commandId().equals(turn.text("submit_command_id"))
                || !hex(p.source().releaseRef()).equals(head.text("release_ref"))
                || !p.source().occurrenceRef()
            .runRef()
            .transactionDomainRef()
            .equals(((EffectiveProfile.PgExecution) profile(c, head).value().execution()).transactionDomainRef())) {
            throw fail(Reason.INTEGRITY_FAILURE);
        }
        CommandTrust trust = submitTrust(c, p);
        Row submit = one(c, "SELECT * FROM cfa_durable_command WHERE command_id=?", turn.text("submit_command_id"));
        if (!trust.actor().equals(actor(intentActor(submit)))
                || !trust.acceptedAt().equals(submit.instant("accepted_at"))) {
            throw fail(Reason.INTEGRITY_FAILURE);
        }
        StepMaterial step = StepMaterial.read(load(c, p.source().stepMaterialRef(), StepMaterial.SCHEMA), p.source().stepMaterialRef());
        CommandMaterial original =
                CommandMaterial.read(load(c, step.commandMaterialRef(), CommandMaterial.SCHEMA),
                        step.commandMaterialRef());
        if (!step.turnRef().equals(target) || !step.submitCommandRef().equals(p.source().submitCommandRef())
                || !step.trustRef().equals(p.source().commandTrustRef())
                || !step.sessionBindingRef().equals(p.source().sessionBindingRef()) || !step.releaseRef()
            .equals(p.source().releaseRef()) || !step.stepRef().runRef().equals(p.source().occurrenceRef().runRef())
                || !step.visibleToolBindingIds().contains(p.source().toolBindingId())
                || original.kind() != CommandMaterial.Kind.SUBMIT || !original
            .commandRef()
            .equals(p.source().submitCommandRef())
                || !original.requestIntentRef().equals("sha256:" + submit.text("intent_digest"))
                || !original.trustRef().equals(p.source().commandTrustRef())
                || !original.sessionBindingRef().equals(p.source().sessionBindingRef())
                || !original.acceptedAt().equals(submit.instant("accepted_at"))) {
            throw fail(Reason.INTEGRITY_FAILURE);
        }
        byte[] originalRequest = JSON.writeValueAsBytes(JSON.readTree(submit.bytes("intent_bytes")).get("request"));
        var decoded = SelectedCommandReader
            .forVersion(submit.text("intent_schema"))
            .read(StrictJsonReader.read(originalRequest, 1_048_576),
                    new CommandReadContext.Submit(target.sessionRef(), intentActor(submit), Optional.empty()));
        if (!Arrays.equals(decoded.canonicalIntent().bytes(), submit.bytes("intent_bytes"))) {
            throw fail(Reason.INTEGRITY_FAILURE);
        }
        CommandIntentInput.Submit submitted = (CommandIntentInput.Submit) decoded.input();
        byte[] actualRequest = CommandIntentCodec.encodeRequest(submitted).bytes();
        if (!original.requestContent().content().digest().equals("sha256:" + sha(actualRequest))
                || original.requestContent().content().byteLength() != actualRequest.length
                || !Arrays.equals(load(c, original.requestContent().content().digest(), "opaque-bytes/v1"),
                        actualRequest)) {
            throw fail(Reason.INTEGRITY_FAILURE);
        }
        SessionBinding binding =
                SessionBinding.read(load(c, p.source().sessionBindingRef(), SessionBinding.SCHEMA), p.source().sessionBindingRef());
        ReleaseManifest release = PostgresReleaseMaterials.readTurn(c, settings, target, p.source().releaseRef());
        ApprovalPolicyMaterial policy = ApprovalPolicyMaterial.read(load(c, p.source().approvalPolicyRef(),
                        ApprovalPolicyMaterial.SCHEMA), p.source().approvalPolicyRef());
        if (p instanceof PreparedCall refund) {
            RefundIntent businessIntent = RefundIntent.read(load(c, refund.operation().intentRef(), RefundIntent.SCHEMA),
                    refund.operation().intentRef());
            MaterialJoins.prepared(refund, step, original, trust, binding, release, businessIntent, submitted,
                    profile(c, head), policy);
        } else if (p instanceof PreparedBusinessOperation business) {
            MaterialJoins.preparedBusiness(business, step, original, trust, binding, release, submitted,
                    profile(c, head), policy);
        } else {
            if (!io.github.ohyusu.longo.durable.session.ManagedProfileCapabilities.workspaceOperations(profile(c, head))) {
                throw fail(Reason.PROFILE_UNAVAILABLE);
            }
            WorkspaceTarget originalTarget = settings.interactionMaterials()
                    .originalWorkspaceTarget(p.source(), p.source().resourceBindingId());
            MaterialJoins.preparedWorkspace(p, step, original, trust, binding, release, submitted, profile(c, head),
                    policy, originalTarget);
        }
        retain(c, target.sessionRef().scope(), "TURN", target.turnId(), trust.schema(), trust.bytes());
    }

    private String responseCodec(Connection c, PreparedOperation p, TurnRef owner) throws SQLException {
        ReleaseManifest release = PostgresReleaseMaterials.readTurn(c, settings, owner, p.source().releaseRef());
        List<String> codecs = release
            .codecs()
            .entrySet()
            .stream()
            .filter(e -> e.getValue().schemaId().equals("cfa.respond-request/1") && e.getValue().schemaRevision() == 1)
            .map(Map.Entry::getKey)
            .toList();
        if (codecs.size() != 1) {
            throw fail(Reason.PROFILE_UNAVAILABLE);
        }
        return codecs.get(0);
    }

    private void verifyApproval(Connection c, ApprovalFact fact, PreparedOperation p, CommandTrust approver,
            CommandMaterial response, Row command, Row inbox, NativeAdoptionEvidence nativeEvidence) throws SQLException {
        byte[] requestBytes = JSON.writeValueAsBytes(JSON.readTree(command.bytes("intent_bytes")).get("request"));
        var decoded = SelectedCommandReader
            .forVersion(command.text("intent_schema"))
            .read(StrictJsonReader.read(requestBytes, 1_048_576),
                    new CommandReadContext.Respond(target(inbox), intentActor(command), Optional.empty()));
        if (!Arrays.equals(decoded.canonicalIntent().bytes(), command.bytes("intent_bytes"))) {
            throw fail(Reason.INTEGRITY_FAILURE);
        }
        CommandIntentInput.Respond original = (CommandIntentInput.Respond) decoded.input();
        if (!Arrays.equals(load(c, response.requestContent().content().digest(), "opaque-bytes/v1"),
                CommandIntentCodec.encodeRequest(original).bytes())) {
            throw fail(Reason.INTEGRITY_FAILURE);
        }
        ApprovalBinding selected = new ApprovalBinding(target(inbox), inbox.number("request_revision"),
                p.source().occurrenceRef().runRef(), "sha256:" + inbox.text("source_occurrence_ref"),
                "sha256:" + inbox.text("request_ref"), p.digest(), response.commandRef(),
                "sha256:" + inbox.text("decision_ref"), inbox.uuid("source_wait_id").toString(),
                inbox.number("source_occurrence_sequence"),
                "sha256:" + sha(canonical(selectedDecision(inbox).processVariables())));
        MaterialJoins.approval(fact, p, approver, response,
                SessionBinding.read(load(c, p.source().sessionBindingRef(), SessionBinding.SCHEMA), p.source().sessionBindingRef()),
                original, nativeEvidence, selected);
    }

    private PreparedOperationView publicView(Connection c, PreparedOperation p, InteractionRef interaction,
            long revision, Instant deadline) throws SQLException {
        if (!(p instanceof PreparedCall refund)) {
            ReleaseManifest release = PostgresReleaseMaterials.readTurn(c, settings, interaction.turnRef(), p.source().releaseRef());
            return p instanceof PreparedBusinessOperation business
                    ? PreparedOperationViews.business(business, release, interaction, revision, deadline)
                    : PreparedOperationViews.workspace(p, release, interaction, revision, deadline);
        }
        var implementation = settings.interactionMaterials().implementation(refund);
        if (!implementation.releaseRef().equals(p.source().releaseRef())
                || !implementation.toolBindingId().equals(p.source().toolBindingId())
                || !implementation.sqlTemplateRef().equals(refund.sqlTemplateRef())) {
            throw fail(Reason.INTEGRITY_FAILURE);
        }
        var r = refund.resource();
        var k = refund.operation().identity();
        var params = refund.finalParameters();
        return PreparedCallView.pgRefundExact(interaction, revision, p.digest(), implementation,
                PreparedCallView.TargetResource.of(r.targetAuthorityId(), r.tenantId(), r.applicationId(), r.accountId(),
                        r.namespace(), r.resourceId()),
                PreparedCallView.RefundParameters.of(params.orderId(), params.amountMinor(),
                        params.expectedOrderVersion()),
                PreparedCallView.Operation.of(PreparedCallView.BusinessKey.of(k.targetAuthorityId(), k.tenantId(),
                                k.applicationId(), k.namespace(), k.businessKey()), refund.operation().intentRef()),
                p.source().expiresAt(), deadline);
    }

    private void verifySource(Row inbox, OutboundEvent source) {
        if (!source.eventId().equals(inbox.uuid("event_id"))
                || !source.runId().value().equals(inbox.uuid("binding_run_id").toString())
                || !source.occurrenceId().equals(inbox.uuid("source_wait_id"))
                || !"WAIT_COMMITTED".equals(source.eventType())
                || !inbox.text("source_element_id").equals(source.payload().get("elementId"))
                || number(source.payload().get("occurrenceSequence")) != inbox.number("source_occurrence_sequence")
                || !hex(ref(text(map(source.payload().get("attributes")), "requestRef")))
            .equals(inbox.text("request_ref"))
                || !hex(ref(text(map(source.payload().get("attributes")), "preparedCallRef")))
            .equals(inbox.text("prepared_call_ref"))) {
            throw fail(Reason.INTEGRITY_FAILURE);
        }
    }

    private ApprovalObservation readObservation(Connection c,String ref) {return readRuntime(c,ref,ApprovalObservation.class);}

    private void verifyRequest(Connection c,String run,String requestRef,String preparedRef) {
        var frame=readRuntime(c,requestRef,io.github.ohyusu.longo.durable.protocol.DurableAgentFrame.class);
        if(!run.equals(frame.agentRunId())||frame.toolApprovalRequest().isEmpty()||frame.toolBatchAdmitted())throw fail(Reason.INTEGRITY_FAILURE);
        var call=io.github.ohyusu.longo.protocol.runtime.AgentObservationCodec.decodeToolCall(
                io.github.ohyusu.longo.protocol.runtime.AgentObservationCodec.map(frame.toolApprovalRequest().get("toolCall"),"toolCall"));
        if(!frame.preparedCall(call.id().value()).map(PostgresSessionInteractions::ref).filter(ref(preparedRef)::equals).isPresent())throw fail(Reason.INTEGRITY_FAILURE);
    }

    private boolean expiredRequest(Connection c,OutboundEvent event)throws SQLException {
        var attrs=map(event.payload().get("attributes"));String request=ref(text(attrs,"requestRef"));
        Row original=optional(c,"SELECT result_digest FROM cfa_durable_receipt WHERE tenant=? AND run_id=? AND operation='approval' AND request_digest=?",
                namespace(),event.runId().value(),hex(request));
        if(original==null)return false;
        var observation=readObservation(c,ref(original.text("result_digest")));
        if(!hex(request).equals(observation.waitObservation().requestId()))throw fail(Reason.INTEGRITY_FAILURE);
        if(observation.waitObservation().outcome()!=WaitOutcome.TIMED_OUT)return false;
        if(observation.decision().outcome()!=DurableToolApprovalDecision.Outcome.EXPIRED)throw fail(Reason.INTEGRITY_FAILURE);
        return true;
    }

    private <T> T readRuntime(Connection c, String ref,Class<T> type) {
        return new EvidenceDocuments(new DurableEvidenceStore() {
            public byte[] get(String digest) {
                try {
                    return load(c, "sha256:" + digest, PostgresMaterialStorage.RUNTIME_SCHEMA);
                } catch (SQLException e) {
                    throw fail(Reason.STORE_UNAVAILABLE);
                }
            }

            public void put(String digest, byte[] bytes) {
                throw new UnsupportedOperationException();
            }

            public Optional<String> receipt(String run, String effect, String operation, String request) {
                throw new UnsupportedOperationException();
            }

            public void confirm(String run, String effect, String operation, String request, String result) {
                throw new UnsupportedOperationException();
            }
        }).read(hex(ref), type);
    }

    private void attachEvidence(Connection c, String scope, String interaction, String root) throws SQLException {
        Set<String> seen = new HashSet<>();
        Deque<String> pending = new ArrayDeque<>();
        pending.add(root);
        long bytes = 0;
        while (!pending.isEmpty()) {
            String ref = pending.removeFirst();
            if (!seen.add(ref)) {
                continue;
            }
            byte[] body = load(c, ref, PostgresMaterialStorage.RUNTIME_SCHEMA);
            bytes += body.length;
            if (seen.size() > 200_000 || bytes > 128L * 1024 * 1024) {
                throw fail(Reason.CAPACITY_EXCEEDED);
            }
            retain(c, scope, "INTERACTION", interaction, PostgresMaterialStorage.RUNTIME_SCHEMA, body);
            var node = JSON.readTree(body);
            String kind = node.path("kind").asString();
            switch (kind) {
                case "value", "bytes" -> {
                }
                case "object" -> node
                    .path("fields")
                    .properties()
                    .forEach(e -> pending.add("sha256:" + e.getValue().asString()));
                case "array" -> node
                    .path("items")
                    .forEach(v -> pending.add("sha256:" + v.asString()));
                case "branch" -> node
                    .path("children")
                    .forEach(v -> pending.add("sha256:" + v.asString()));
                case "json-string" -> pending.add("sha256:" + node.path("chunks").asString());
                default -> throw fail(Reason.INTEGRITY_FAILURE);
            }
        }
    }

    private DurableToolApprovalDecision selectedDecision(Row row) {
        Map<String, Object> intent = map(JSON.readValue(row.bytes("intent_bytes"), Map.class));
        if (!sha(row.bytes("intent_bytes")).equals(row.text("intent_digest"))) {
            throw fail(Reason.INTEGRITY_FAILURE);
        }
        Map<String, Object> request = map(intent.get("request"));
        Map<String, Object> decision = map(request.get("decision"));
        CommandIntentInput.Decision value = "APPROVE".equals(decision.get("kind"))
                ? new CommandIntentInput.Approve(text(decision, "preparedCallRef"))
                : new CommandIntentInput.Reject(text(decision, "reasonCode"));
        return nativeDecision(intentActor(row), value);
    }

    private static DurableToolApprovalDecision nativeDecision(CommandIntentInput.IntentActor actor,
            CommandIntentInput.Decision value) {
        String token = "actor_"
                + sha(
                        canonical(Map.of("issuerId", actor.issuerId(), "subjectId", actor.subjectId(), "kind",
                                actor.kind().name())));
        return value instanceof CommandIntentInput.Approve
                ? DurableToolApprovalDecision.approve(token, "APPROVED")
                : DurableToolApprovalDecision.reject(token, ((CommandIntentInput.Reject) value).reasonCode());
    }

    private static Object decisionValue(CommandIntentInput.Decision value) {
        return value instanceof CommandIntentInput.Approve a
                ? Map.of("kind", "APPROVE", "preparedCallRef", a.preparedCallRef())
                : Map.of("kind", "REJECT", "reasonCode", ((CommandIntentInput.Reject) value).reasonCode());
    }

    private static CommandIntentInput.IntentActor intentActor(Row row) {
        if (!sha(row.bytes("intent_bytes")).equals(row.text("intent_digest"))) {
            throw fail(Reason.INTEGRITY_FAILURE);
        }
        Map<String, Object> intent = map(JSON.readValue(row.bytes("intent_bytes"), Map.class));
        Map<String, Object> actor = map(intent.get("actor"));
        return new CommandIntentInput.IntentActor(text(actor, "issuerId"), text(actor, "subjectId"),
                CommandIntentInput.ActorKind.valueOf(text(actor, "kind")));
    }

    private static ActorRef actor(CommandIntentInput.IntentActor actor) {
        return new ActorRef(actor.issuerId(), actor.subjectId(), ActorRef.Kind.valueOf(actor.kind().name()));
    }

    private void requireResponseActor(Row row, CommandIntentInput.IntentActor actor, InteractionRef target) {
        if (!"RESPOND".equals(row.text("kind")) || !intentActor(row).equals(actor) || !commandTarget(row)
            .equals(target)) {
            throw fail(Reason.NOT_FOUND);
        }
    }

    private static CommandReceipt receipt(Row row) {
        if (!sha(row.bytes("receipt_bytes")).equals(row.text("receipt_digest"))) {
            throw fail(Reason.INTEGRITY_FAILURE);
        }
        CommandReceipt receipt = CommandReceiptReader.read(row.bytes("receipt_bytes"));
        if (!receipt.commandRef().commandId().equals(row.text("command_id"))
                || !receipt.commandRef().scope().equals(row.text("scope_ref"))
                || !receipt.kind().name().equals(row.text("kind"))) {
            throw fail(Reason.INTEGRITY_FAILURE);
        }
        return receipt;
    }

    private ReadCut cut(Connection c, Row head, CommandIntentInput.IntentActor actor) throws SQLException {
        return new ReadCut(head.text("command_scope_ref"), head.number("revision"),
                "view_"
                + sha(
                        canonical(Map.of("actor",
                                Map.of("issuerId", actor.issuerId(), "subjectId", actor.subjectId(), "kind",
                                        actor.kind().name()), "scope", head.text("command_scope_ref"),
                                "visibilityRevision", Long.toString(head.number("visibility_revision"))))),
                PostgresSessionAuthority.now(c));
    }

    private void event(Connection c, Row head, InteractionRef interaction, long revision, String code, String evidence)
            throws SQLException {
        byte[] bytes =
                canonical(Map.of("interactionRef", interactionRef(interaction), "code", code, "evidenceRef", evidence));
        update(c, "UPDATE cfa_durable_session_head SET revision=? WHERE scope_id=? AND session_id=?", revision,
                protocol.scope(), head.text("session_id"));
        update(c,
                "INSERT INTO cfa_durable_session_revision_fact(scope_id,session_id,revision,kind,fact_"
                + "bytes,fact_digest) VALUES(?,?,?,'INTERACTION_OBSERVED',?,?)", protocol.scope(),
                head.text("session_id"), revision, bytes, sha(bytes));
    }

    private byte[] load(Connection c, String ref, String schema) throws SQLException {
        return PostgresSessionMaterials.read(c, settings, ref, schema);
    }

    private String retain(Connection c, String scope, String kind, String owner, String schema, byte[] bytes)
            throws SQLException {
        return PostgresSessionMaterials.retain(c, settings, scope, kind, owner, schema, bytes);
    }

    private String namespace() {
        return settings.storageNamespaceRef();
    }

    private static InteractionRef target(Row row) {
        return InteractionRef.of(TurnRef.of(SessionRef.of(row.text("command_scope_ref"), row.text("session_id")),
                        row.text("turn_id")), row.text("interaction_id"));
    }

    private static InteractionRef commandTarget(Row row) {
        return InteractionRef.of(TurnRef.of(SessionRef.of(row.text("scope_ref"), row.text("owner_session_id")),
                        row.text("target_turn_id")), row.text("target_interaction_id"));
    }

    private static Map<String, Object> interactionRef(InteractionRef target) {
        return Map.of("turnRef", SessionViewCodec.ref(target.turnRef()), "interactionId", target.interactionId());
    }

    private static byte[] canonical(Object value) {
        return PostgresSessionMaterials.canonical(value);
    }

    private static String sha(byte[] bytes) {
        return EvidenceDigests.sha256(bytes);
    }

    private static String ref(String ref) {
        return WireScalars.digest(ref.startsWith("sha256:") ? ref : "sha256:" + ref, "ref");
    }

    private static String hex(String ref) {
        return WireScalars.digest(ref, "ref").substring(7);
    }

    private static long positive(String value) {
        long result = Long.parseLong(value);
        if (result < 1 || !Long.toString(result).equals(value)) {
            throw fail(Reason.INTEGRITY_FAILURE);
        }
        return result;
    }

    private static long number(Object value) {
        if (!(value instanceof Number n)) {
            throw fail(Reason.INTEGRITY_FAILURE);
        }
        long exact = n.longValue();
        if (!n.toString().equals(Long.toString(exact))) {
            throw fail(Reason.INTEGRITY_FAILURE);
        }
        return exact;
    }

    @SuppressWarnings("unchecked")
    private static Map<String, Object> map(Object value) {
        if (!(value instanceof Map<?, ?> m)) {
            throw fail(Reason.INTEGRITY_FAILURE);
        }
        return (Map<String, Object>) m;
    }

    private static String text(Map<String, Object> map, String key) {
        if (!(map.get(key) instanceof String value)) {
            throw fail(Reason.INTEGRITY_FAILURE);
        }
        return value;
    }

    private static SessionAuthorityException fail(Reason reason) {
        return new SessionAuthorityException(reason);
    }

    private static Row one(Connection c, String sql, Object... args) throws SQLException {
        Row row = optional(c, sql, args);
        if (row == null) {
            throw fail(Reason.NOT_FOUND);
        }
        return row;
    }

    private static Row optional(Connection c, String sql, Object... args) throws SQLException {
        try (var s = c.prepareStatement(sql)) {
            bind(s, args);
            try (var r = s.executeQuery()) {
                if (!r.next()) {
                    return null;
                }
                Map<String, Object> values = new HashMap<>();
                for (int i = 1; i <= r.getMetaData().getColumnCount(); i++) {
                    values.put(r.getMetaData().getColumnLabel(i), r.getObject(i));
                }
                return new Row(values);
            }
        }
    }

    private static int update(Connection c, String sql, Object... args) throws SQLException {
        try (var s = c.prepareStatement(sql)) {
            bind(s, args);
            return s.executeUpdate();
        }
    }

    private static void bind(PreparedStatement s, Object... args) throws SQLException {
        for (int i = 0; i < args.length; i++) {
            Object v = args[i];
            if (v instanceof Instant t) {
                s.setTimestamp(i + 1, Timestamp.from(t));
            } else if (v instanceof byte[] b) {
                s.setBytes(i + 1, b);
            } else {
                s.setObject(i + 1, v);
            }
        }
    }

    record ResponseDelivery(ProcessRunId run, WaitToken token, DurableToolApprovalDecision decision) {
        @Override
        public String toString() {
            return "ResponseDelivery[redacted]";
        }
    }

    private record Row(Map<String, Object> values) {
        String text(String key) {
            return (String) values.get(key);
        }

        long number(String key) {
            return ((Number) values.get(key)).longValue();
        }

        UUID uuid(String key) {
            return (UUID) values.get(key);
        }

        byte[] bytes(String key) {
            return (byte[]) values.get(key);
        }

        Instant instant(String key) {
            Object value = values.get(key);
            return value == null ? null : ((Timestamp) value).toInstant();
        }
    }
}
