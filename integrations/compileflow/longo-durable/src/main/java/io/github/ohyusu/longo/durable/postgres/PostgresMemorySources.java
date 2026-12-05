package io.github.ohyusu.longo.durable.postgres;

import static io.github.ohyusu.longo.durable.postgres.PostgresSessionAuthority.*;

import io.github.ohyusu.longo.api.message.AgentMessage;
import io.github.ohyusu.longo.api.message.MessageRole;
import io.github.ohyusu.longo.api.profile.EffectiveProfile;
import io.github.ohyusu.longo.api.session.*;
import io.github.ohyusu.longo.api.wire.*;
import io.github.ohyusu.longo.api.wire.CommandIntentInput.*;
import io.github.ohyusu.longo.durable.evidence.*;
import io.github.ohyusu.longo.durable.protocol.DurableAgentFrame;
import io.github.ohyusu.longo.durable.session.SessionAuthorityException.Reason;
import io.github.ohyusu.longo.durable.session.SessionContractSettings;
import io.github.ohyusu.longo.durable.session.TrustedOwner;
import io.github.ohyusu.longo.protocol.decode.*;
import io.github.ohyusu.longo.protocol.json.StrictJsonReader;
import io.github.ohyusu.longo.protocol.runtime.AgentObservationCodec;
import java.sql.*;
import java.util.*;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

/**
 * Resolves immutable original source identity before the caller takes Context then Memory locks.
 * No Session lock, external I/O, command acceptance or independent evidence ledger exists here.
 */
final class PostgresMemorySources {
    private static final JsonMapper JSON = JsonMapper.builder().build();
    private final String scope;
    private final SessionContractSettings settings;
    private final PostgresSessionPublication publications;
    private final PostgresSessionObservations observations;
    private final PostgresContextAdoptions adoptions;

    PostgresMemorySources(String scope, SessionContractSettings settings, PostgresSessionPublication publications,
            PostgresSessionObservations observations, PostgresContextAdoptions adoptions) {
        this.scope = Objects.requireNonNull(scope); this.settings = Objects.requireNonNull(settings);
        this.publications = Objects.requireNonNull(publications); this.observations = Objects.requireNonNull(observations);
        this.adoptions = Objects.requireNonNull(adoptions);
    }

    PostgresMemorySource resolve(Connection c, TrustedOwner owner, MemorySourceRef source) throws SQLException {
        if (c.getAutoCommit()) throw new IllegalArgumentException("Memory source resolution requires the caller transaction");
        owner.require(TrustedOwner.Action.READ);
        Objects.requireNonNull(source);
        SessionRef session = source instanceof MemorySourceRef.SubmissionSource input
                ? input.session() : ((MemorySourceRef.OutputSource) source).turn().sessionRef();
        var retained = new LinkedHashMap<String, PostgresMemorySource.Material>();
        Row head = originalSession(c, owner, session, retained);
        if (source instanceof MemorySourceRef.SubmissionSource input) {
            Row command = command(c, input.submission().commandId());
            OriginalSubmit original = originalSubmit(c, owner, session, head, command, retained);
            if (!input.submission().equals(original.receipt().commandRef())) throw fail(Reason.NOT_FOUND);
            return new PostgresMemorySource(source, "sha256:" + command.text("intent_digest"),
                    CommandIntentCodec.INTENT_VERSION, MemorySourceBinding.Origin.USER_INPUT, List.of(), List.of(),
                    List.copyOf(retained.values()));
        }
        var output = (MemorySourceRef.OutputSource) source;
        Row turn = one(c, "SELECT t.*,h.revision AS memory_observed_revision FROM cfa_durable_submission t "
                + "JOIN cfa_durable_session_head h USING(scope_id,session_id) WHERE t.scope_id=? AND t.session_id=? AND t.turn_id=?",
                scope, session.sessionId(), output.turn().turnId());
        OriginalSubmit submit = originalSubmit(c, owner, session, head, command(c, turn.text("submit_command_id")), retained);
        if (!submit.turn().text("turn_id").equals(output.turn().turnId())) throw fail(Reason.INTEGRITY_FAILURE);
        Success cut = successful(c, turn, output.turn(), retained);
        var original = observations.originalMemoryOutput(c, owner, output.turn(), output.output());
        if (!original.runId().equals(turn.text("run_id")) || original.position() > cut.historyHead()
                || original.emissionSequence() > cut.sequence()) throw fail(Reason.INTEGRITY_FAILURE);
        EvidenceReader reader = new EvidenceReader(c, retained);
        DurableAgentFrame frame = new EvidenceDocuments(reader).read(original.sourceFrameRef(), DurableAgentFrame.class);
        if (!frame.agentRunId().equals(original.runId()) || !frame.bindingDigest().equals(head.text("definition_digest"))
                || frame.invocationHistory() == null || !frame.invocationHistory().sessionId().equals(session.sessionId())
                || frame.invocationHistory().snapshotHead() != turn.number("applied_history_head")
                || frame.acceptedAt() == null || !java.time.Instant.parse(frame.acceptedAt()).equals(turn.instant("accepted_at")))
            throw fail(Reason.INTEGRITY_FAILURE);
        List<AgentMessage> messages = AgentObservationCodec.decodeMessages(frame.agentState().get("messages"));
        if (original.messageIndex() < 0 || original.messageIndex() >= messages.size()
                || !sameMessage(messages.get(Math.toIntExact(original.messageIndex())), original.message()))
            throw fail(Reason.INTEGRITY_FAILURE);
        add(retained, new PostgresMemorySource.Material(output.output().contentRef(), original.schema()));
        var lineage = adoptions.memoryLineage(c, session, frame, original.message());
        for (var material : lineage.retainedMaterials()) add(retained, material);
        MemorySourceBinding.Origin origin = original.message().role() == MessageRole.TOOL
                ? MemorySourceBinding.Origin.TOOL_RESULT : MemorySourceBinding.Origin.ASSISTANT_OUTPUT;
        return new PostgresMemorySource(source, output.output().contentRef(), original.schema(), origin,
                lineage.claims(), lineage.operations(), List.copyOf(retained.values()));
    }

    private Row originalSession(Connection c, TrustedOwner owner, SessionRef session,
            Map<String, PostgresMemorySource.Material> retained) throws SQLException {
        Row head = one(c, "SELECT * FROM cfa_durable_session_head WHERE scope_id=? AND session_id=? AND command_scope_ref=?",
                scope, session.sessionId(), session.scope());
        if (!owner.ownerBindingRef().equals("sha256:" + head.text("owner_binding_ref"))) throw fail(Reason.NOT_FOUND);
        Row create = command(c, head.text("create_command_id"));
        if (!"PARENT".equals(create.text("scope_kind")) || !Set.of("CREATE_SESSION","FORK_SESSION").contains(create.text("kind"))
                || !session.sessionId().equals(create.text("created_session_id"))
                || !head.text("parent_scope_ref").equals(create.text("scope_ref"))) throw fail(Reason.INTEGRITY_FAILURE);
        checkCommandOwner(owner, create);
        var decoded = decode(create, "FORK_SESSION".equals(create.text("kind"))
                ? new CommandReadContext.Fork(head.text("parent_scope_ref"),owner.actor(),Optional.empty())
                : new CommandReadContext.Create(head.text("parent_scope_ref"), owner.actor(), Optional.empty()));
        CreateRequest creation=decoded.input() instanceof CreateSession value?value.request()
                :decoded.input() instanceof ForkSession value?PostgresSessionAuthority.createRequest(value.request().target()):null;
        if(creation==null)throw fail(Reason.INTEGRITY_FAILURE);
        CommandReceipt receipt = retainedCommand(c, create, retained);
        SessionRef created=receipt.result() instanceof CommandReceipt.SessionCreated value?value.sessionRef()
                :receipt.result() instanceof CommandReceipt.SessionForked value?value.sessionRef():null;
        if (!session.equals(created)
                || !receipt.acceptedAt().equals(head.instant("created_at"))
                || !receipt.effectiveProfile().digest().equals("sha256:" + head.text("profile_ref"))
                || !(receipt.effectiveProfile().value().execution() instanceof EffectiveProfile.PgExecution pg)
                || !(settings.profile().value().execution() instanceof EffectiveProfile.PgExecution current)
                || !pg.transactionDomainRef().equals(current.transactionDomainRef())) throw fail(Reason.INTEGRITY_FAILURE);
        creation.releaseRef().ifPresent(value -> {
            if (!value.equals("sha256:" + head.text("release_ref"))) throw fail(Reason.INTEGRITY_FAILURE);
        });
        PostgresSessionBindings.verifyCreationPolicy(c, settings, scope, session);
        if (head.text("creation_policy_ref") != null) {
            String policy = "sha256:" + head.text("creation_policy_ref");
            root(c, session.scope(), "SESSION", session.sessionId(), policy, "compileflow-agent.release-admission-policy/v1",
                    PostgresSessionMaterials.read(c, settings, policy, "compileflow-agent.release-admission-policy/v1"), retained);
        }
        return head;
    }

    private record OriginalSubmit(CommandReceipt receipt, Row turn) {}
    private OriginalSubmit originalSubmit(Connection c, TrustedOwner owner, SessionRef session, Row head, Row command,
            Map<String, PostgresMemorySource.Material> retained) throws SQLException {
        if (!"SUBMIT".equals(command.text("kind")) || !"SESSION".equals(command.text("scope_kind"))
                || !session.sessionId().equals(command.text("owner_session_id"))
                || !session.scope().equals(command.text("scope_ref"))) throw fail(Reason.NOT_FOUND);
        checkCommandOwner(owner, command);
        var decoded = decode(command, new CommandReadContext.Submit(session, owner.actor(), Optional.empty()));
        if (!(decoded.input() instanceof Submit submit)) throw fail(Reason.INTEGRITY_FAILURE);
        CommandReceipt receipt = retainedCommand(c, command, retained);
        if (!(receipt.result() instanceof CommandReceipt.TurnAccepted accepted)
                || !accepted.turnRef().sessionRef().equals(session)
                || !receipt.effectiveProfile().digest().equals("sha256:" + head.text("profile_ref"))) throw fail(Reason.INTEGRITY_FAILURE);
        Row turn = one(c, "SELECT * FROM cfa_durable_submission WHERE scope_id=? AND session_id=? AND turn_id=?",
                scope, session.sessionId(), accepted.turnRef().turnId());
        CanonicalMaterial input = CommandIntentCodec.encodeUserInput(submit.request().input());
        if (!command.text("command_id").equals(turn.text("submit_command_id"))
                || !command.text("command_id").equals(turn.text("request_id"))
                || !receipt.acceptedAt().equals(turn.instant("accepted_at"))
                || !head.text("release_ref").equals(turn.text("release_ref"))
                || !head.text("definition_digest").equals(turn.text("definition_id"))
                || !"cfa.user-input/1".equals(turn.text("input_schema"))
                || !input.digest().equals("sha256:" + turn.text("input_digest"))
                || input.byteLength() != turn.number("input_byte_length")
                || !Arrays.equals(input.bytes(), turn.bytes("input_bytes"))) throw fail(Reason.INTEGRITY_FAILURE);
        return new OriginalSubmit(receipt, turn);
    }

    private record Success(long sequence, long historyHead) {}
    private Success successful(Connection c, Row turn, TurnRef ref,
            Map<String, PostgresMemorySource.Material> retained) throws SQLException {
        var publication = publications.view(c, turn, turn.number("memory_observed_revision"));
        if (publication.isPresent()) {
            if (!(publication.orElseThrow() instanceof TurnView.Publication.Sealed sealed)
                    || sealed.foregroundResult().reason() != TurnView.Publication.Reason.COMPLETED)
                throw PostgresSessionMemory.refused("memory.provenance-unavailable");
            root(c, ref.sessionRef().scope(), "TURN", ref.turnId(), sealed.evidenceRef(), PostgresSessionPublication.SCHEMA,
                    PostgresSessionMaterials.read(c, settings, sealed.evidenceRef(), PostgresSessionPublication.SCHEMA), retained);
            return new Success(sealed.sealedSequence(), sealed.historyHead());
        }
        if (!"TERMINAL".equals(turn.text("state")) || !"COMPLETED".equals(turn.text("rejection_reason"))
                || turn.value("run_id") == null || turn.instant("terminal_barrier_at") == null)
            throw PostgresSessionMemory.refused("memory.provenance-unavailable");
        byte[] outcome = turn.bytes("outcome_bytes");
        if (!"cfa.turn-termination/1".equals(turn.text("outcome_schema")) || !sha(outcome).equals(turn.text("outcome_digest")))
            throw fail(Reason.INTEGRITY_FAILURE);
        JsonNode status = JSON.readTree(outcome);
        if (!"cfa.turn-termination/1".equals(status.path("schema").asString())
                || !"COMPLETED".equals(status.path("termination").path("reason").asString())
                || !WireScalars.microInstant(turn.instant("terminal_barrier_at")).equals(status.path("termination").path("at").asString()))
            throw fail(Reason.INTEGRITY_FAILURE);
        String proof = "sha256:" + turn.text("barrier_evidence_ref");
        byte[] bytes = PostgresSessionMaterials.read(c, settings, proof, "cfa.turn-barrier/1");
        root(c, ref.sessionRef().scope(), "TURN", ref.turnId(), proof, "cfa.turn-barrier/1", bytes, retained);
        JsonNode barrier = JSON.readTree(bytes), target = barrier.path("turnRef");
        if (!"cfa.turn-barrier/1".equals(barrier.path("schema").asString())
                || !ref.turnId().equals(target.path("turnId").asString())
                || !ref.sessionRef().sessionId().equals(target.path("sessionRef").path("sessionId").asString())
                || !ref.sessionRef().scope().equals(target.path("sessionRef").path("scope").asString())
                || !barrier.path("termination").equals(status.path("termination"))
                || !turn.text("run_id").equals(barrier.path("execution").path("runRef").path("runId").asString()))
            throw fail(Reason.INTEGRITY_FAILURE);
        long sequence = WireScalars.parseWideUInt(barrier.path("adoptedFinalSequence").asString(), "adoptedFinalSequence");
        if (sequence != WireScalars.parseWideUInt(barrier.path("finalEmissionSequence").asString(), "finalEmissionSequence"))
            throw fail(Reason.INTEGRITY_FAILURE);
        return new Success(sequence, WireScalars.parseWideUInt(barrier.path("adoptedTranscriptHead").asString(), "adoptedTranscriptHead"));
    }

    private Row command(Connection c, String commandId) throws SQLException {
        return one(c, "SELECT * FROM cfa_durable_command WHERE scope_id=? AND command_id=?", scope, commandId);
    }
    private static void checkCommandOwner(TrustedOwner owner, Row command) {
        if (!owner.ownerBindingRef().equals("sha256:" + command.text("trusted_context_ref"))) throw fail(Reason.NOT_FOUND);
        JsonNode intent = JSON.readTree(command.bytes("intent_bytes"));
        var actor = intent.path("actor");
        if (!owner.actor().issuerId().equals(actor.path("issuerId").asString())
                || !owner.actor().subjectId().equals(actor.path("subjectId").asString())
                || !owner.actor().kind().name().equals(actor.path("kind").asString())) throw fail(Reason.NOT_FOUND);
        if (intent.has("delegation")) throw PostgresSessionMemory.refused("memory.provenance-unavailable");
    }
    private static SelectedCommandReader.DecodedCommand decode(Row command, CommandReadContext context) {
        byte[] original = command.bytes("intent_bytes");
        if (!sha(original).equals(command.text("intent_digest"))) throw fail(Reason.INTEGRITY_FAILURE);
        var decoded = SelectedCommandReader.forVersion(command.text("intent_schema")).read(
                StrictJsonReader.read(JSON.writeValueAsBytes(JSON.readTree(original).get("request")), 1_048_576), context);
        if (!Arrays.equals(decoded.canonicalIntent().bytes(), original)) throw fail(Reason.INTEGRITY_FAILURE);
        return decoded;
    }
    private CommandReceipt retainedCommand(Connection c, Row command, Map<String, PostgresMemorySource.Material> retained)
            throws SQLException {
        CommandReceipt receipt = PostgresSessionCommands.receipt(command);
        if (!"cfa.command-receipt/1".equals(command.text("receipt_schema"))
                || !Arrays.equals(CommandReceiptCodec.encode(receipt).bytes(), command.bytes("receipt_bytes")))
            throw fail(Reason.INTEGRITY_FAILURE);
        root(c, command.text("scope_ref"), "COMMAND", command.text("command_id"), "sha256:" + command.text("intent_digest"),
                command.text("intent_schema"), command.bytes("intent_bytes"), retained);
        root(c, command.text("scope_ref"), "COMMAND", command.text("command_id"), "sha256:" + command.text("receipt_digest"),
                "cfa.command-receipt/1", command.bytes("receipt_bytes"), retained);
        var profile = ProfileCodec.encode(receipt.effectiveProfile().value());
        root(c, command.text("scope_ref"), "COMMAND", command.text("command_id"), profile.digest(),
                receipt.effectiveProfile().value().schemaVersion(), profile.bytes(), retained);
        return receipt;
    }
    private void root(Connection c, String commandScope, String ownerKind, String ownerId, String ref, String schema,
            byte[] expected, Map<String, PostgresMemorySource.Material> retained) throws SQLException {
        if (!ref.equals("sha256:" + sha(expected))) throw fail(Reason.INTEGRITY_FAILURE);
        var rows = rows(c, "SELECT digest FROM cfa_durable_material_root WHERE tenant=? AND scope_ref=? AND owner_kind=? "
                + "AND owner_id=? AND digest=? AND schema_id=?", settings.storageNamespaceRef(), commandScope,
                ownerKind, ownerId, ref.substring(7), schema);
        if (rows.size() != 1 || !Arrays.equals(expected, PostgresSessionMaterials.read(c, settings, ref, schema)))
            throw fail(Reason.INTEGRITY_FAILURE);
        add(retained, new PostgresMemorySource.Material(ref, schema));
    }
    private static boolean sameMessage(AgentMessage one, AgentMessage two) {
        return AgentObservationCodec.encodeMessages(List.of(one)).equals(AgentObservationCodec.encodeMessages(List.of(two)));
    }
    private static void add(Map<String, PostgresMemorySource.Material> materials, PostgresMemorySource.Material material) {
        var previous = materials.putIfAbsent(material.ref(), material);
        if (previous != null && !previous.equals(material)) throw fail(Reason.INTEGRITY_FAILURE);
        if (materials.size() > 8192) throw PostgresSessionMemory.refused("memory.source-closure-capacity");
    }
    private final class EvidenceReader implements DurableEvidenceStore {
        private final Connection c;
        private final Map<String, PostgresMemorySource.Material> retained;
        EvidenceReader(Connection c, Map<String, PostgresMemorySource.Material> retained) { this.c = c; this.retained = retained; }
        @Override public byte[] get(String digest) {
            try {
                String ref = "sha256:" + EvidenceDigests.require(digest);
                byte[] bytes = PostgresSessionMaterials.read(c, settings, ref, PostgresMaterialStorage.RUNTIME_SCHEMA);
                add(retained, new PostgresMemorySource.Material(ref, PostgresMaterialStorage.RUNTIME_SCHEMA));
                return bytes;
            } catch (SQLException failure) { throw new IllegalStateException("Original source frame unavailable", failure); }
        }
        @Override public void put(String digest, byte[] bytes) { throw new UnsupportedOperationException("Read-only source resolver"); }
        @Override public Optional<String> receipt(String run, String effect, String operation, String request) { throw new UnsupportedOperationException("Read-only source resolver"); }
        @Override public void confirm(String run, String effect, String operation, String request, String result) { throw new UnsupportedOperationException("Read-only source resolver"); }
    }
}
