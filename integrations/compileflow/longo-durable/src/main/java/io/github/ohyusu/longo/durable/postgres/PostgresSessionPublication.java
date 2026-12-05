package io.github.ohyusu.longo.durable.postgres;

import java.util.Objects;
import static io.github.ohyusu.longo.durable.postgres.PostgresSessionAuthority.*;

import io.github.ohyusu.longo.durable.session.ManagedProfileCapabilities;
import com.alibaba.compileflow.durable.spi.store.DurableStore;
import io.github.ohyusu.longo.api.runtime.RunTermination;
import io.github.ohyusu.longo.api.session.TurnView.Publication;
import io.github.ohyusu.longo.api.wire.WireScalars;
import io.github.ohyusu.longo.durable.postgres.PostgresSessionAuthority.Row;
import io.github.ohyusu.longo.durable.protocol.DurableAgentOutcome;
import io.github.ohyusu.longo.durable.session.SessionAuthorityException.Reason;
import io.github.ohyusu.longo.durable.session.SessionContractSettings;
import com.alibaba.compileflow.durable.api.run.ProcessRunId;
import java.sql.Connection;
import java.sql.SQLException;
import java.time.Instant;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import tools.jackson.databind.json.JsonMapper;

/** Caller-owned publication transaction participant; native settlement remains independently owned. */
final class PostgresSessionPublication {
    static final String SCHEMA = "cfa.turn-publication/1";
    static final String VIEW_SCHEMA = "cfa.turn-publication-view/1";
    private static final JsonMapper JSON = JsonMapper.builder().build();
    private final PostgresDurableAgentProtocol protocol;
    private final SessionContractSettings settings;
    private final PostgresSessionAuthority authority;

    PostgresSessionPublication(PostgresDurableAgentProtocol protocol, SessionContractSettings settings,
            PostgresSessionAuthority authority) {
        this.protocol = protocol;
        this.settings = settings;
        this.authority = authority;
    }

    record Cut(long sequence, long historyHead, String frameRef, String evidenceRef, Instant publishedAt) {}

    Optional<Cut> cut(Connection c, ProcessRunId run) throws SQLException {
        Row row = one(c, "SELECT publication_seq,publication_history_head,publication_frame_ref,"
                + "publication_barrier_ref,publication_released_at FROM cfa_durable_admission WHERE scope_id=? AND run_id=?",
                protocol.scope(), UUID.fromString(run.value()));
        if (row.instant("publication_released_at") == null) return Optional.empty();
        Cut cut = new Cut(row.number("publication_seq"), row.number("publication_history_head"),
                row.text("publication_frame_ref"), row.text("publication_barrier_ref"),
                row.instant("publication_released_at"));
        var proof = JSON.readTree(PostgresSessionMaterials.read(c, settings,
                "sha256:" + cut.evidenceRef(), SCHEMA));
        if (!SCHEMA.equals(proof.path("schema").asString()) || !run.value().equals(proof.path("runId").asString())
                || !Long.toString(cut.sequence()).equals(proof.path("sealedSequence").asString())
                || !Long.toString(cut.historyHead()).equals(proof.path("historyHead").asString())
                || !WireScalars.microInstant(cut.publishedAt()).equals(proof.path("publishedAt").asString())
                || (cut.frameRef() == null ? proof.has("sourceFrame")
                : !("sha256:" + cut.frameRef()).equals(proof.path("sourceFrame").asString())))
            throw fail(Reason.INTEGRITY_FAILURE);
        return Optional.of(cut);
    }

    /** Reads only the frozen original publication, never the later native terminal outcome. */
    Optional<Publication> view(Connection c, Row turn, long observedRevision) throws SQLException {
        if (!ManagedProfileCapabilities.publication(authority.publicationProfile(c, turn.text("session_id"))))
            return Optional.empty();
        if (turn.instant("publication_released_at") == null) return Optional.of(Publication.open());
        UUID runId = (UUID) turn.value("run_id");
        if (runId == null || turn.number("publication_revision") > observedRevision)
            throw fail(Reason.INTEGRITY_FAILURE);
        Cut cut = cut(c, new ProcessRunId(runId.toString())).orElseThrow(() -> fail(Reason.INTEGRITY_FAILURE));
        if (cut.sequence() != turn.number("publication_seq") || cut.historyHead() != turn.number("publication_history_head")
                || !cut.publishedAt().equals(turn.instant("publication_released_at"))
                || !cut.evidenceRef().equals(turn.text("publication_barrier_ref"))
                || !Objects.equals(cut.frameRef(), turn.text("publication_frame_ref")))
            throw fail(Reason.INTEGRITY_FAILURE);
        var proof = JSON.readTree(PostgresSessionMaterials.read(c, settings, "sha256:" + cut.evidenceRef(), SCHEMA));
        Row head = one(c, "SELECT command_scope_ref FROM cfa_durable_session_head WHERE scope_id=? AND session_id=?",
                protocol.scope(), turn.text("session_id"));
        var target = proof.path("turnRef");
        if (!turn.text("turn_id").equals(target.path("turnId").asString())
                || !turn.text("session_id").equals(target.path("sessionRef").path("sessionId").asString())
                || !head.text("command_scope_ref").equals(target.path("sessionRef").path("scope").asString()))
            throw fail(Reason.INTEGRITY_FAILURE);
        var outcome = proof.path("foregroundResult");
        try {
            var result = new Publication.ForegroundResult(Publication.Reason.valueOf(outcome.path("reason").asString()),
                    outcome.has("code") ? Optional.of(outcome.path("code").asString()) : Optional.empty());
            return Optional.of(Publication.sealed(cut.sequence(), cut.historyHead(), cut.publishedAt(),
                    "sha256:" + cut.evidenceRef(), result));
        } catch (IllegalArgumentException invalid) {
            throw fail(Reason.INTEGRITY_FAILURE);
        }
    }

    /** The Session head and original submission precede the admission lock held by the caller. */
    void publish(Connection c, ProcessRunId run, long sequence) throws SQLException {
        if (cut(c, run).isPresent()) return;
        Row turn = turn(c, run);
        if (!ManagedProfileCapabilities.publication(authority.publicationProfile(c, turn.text("session_id")))) return;
        if (sequence < 1) throw fail(Reason.INTEGRITY_FAILURE);
        Row emission = one(c, "SELECT schema_id,payload,digest FROM cfa_durable_session_fact "
                + "WHERE scope_id=? AND run_id=? AND emission_seq=? AND origin_kind='EMISSION'",
                protocol.scope(), UUID.fromString(run.value()), sequence);
        byte[] payload = (byte[]) emission.value("payload");
        if (!DurableAgentEmissionSource.SCHEMA.equals(emission.text("schema_id"))
                || !sha(payload).equals(emission.text("digest"))) throw fail(Reason.INTEGRITY_FAILURE);
        Accepted accepted = accepted(run, DurableStore.Envelope.fromStoredBytes(payload).payload());
        if (!accepted.outcome().terminal()) throw fail(Reason.INTEGRITY_FAILURE);
        if(ManagedProfileCapabilities.child(authority.publicationProfile(c,turn.text("session_id")))) {
            boolean successful=accepted.outcome().termination()==io.github.ohyusu.longo.api.runtime.RunTermination.COMPLETED;
            if(!authority.children().lifecycle().ready(c,turn,successful))return;
            authority.children().lifecycle().barrier(c,turn,successful);
        }
        publish(c, turn, run, sequence, accepted.frameRef(), result(accepted.outcome()), null, null, null);
    }

    /** Ordinary terminal closure releases the writer gate even without foreground publication. */
    void settle(Connection c, ProcessRunId run, long sequence, String barrier, String reason,
            Instant at, long revision) throws SQLException {
        if (cut(c, run).isEmpty()) {
            publish(c, turn(c, run), run, sequence, null, Map.of("reason", reason), barrier, at, revision);
        }
    }

    private void publish(Connection c, Row turn, ProcessRunId run, long sequence, String frameRef,
            Map<String, Object> foregroundResult, String settlementRef, Instant settledAt, Long settledRevision) throws SQLException {
        Row head = one(c, "SELECT * FROM cfa_durable_session_head WHERE scope_id=? AND session_id=?",
                protocol.scope(), turn.text("session_id"));
        if (!"BOUND".equals(turn.text("state")) && settlementRef == null) throw fail(Reason.INTEGRITY_FAILURE);
        long historyHead = head.number("head_position");
        if (historyHead != Math.addExact(turn.number("input_position"), sequence)) throw fail(Reason.INTEGRITY_FAILURE);
        long revision = settlementRef == null ? Math.addExact(head.number("revision"), 1) : settledRevision;
        Instant at = settlementRef == null ? now(c) : settledAt;
        Map<String, Object> proof = new LinkedHashMap<>();
        proof.put("schema", SCHEMA);
        proof.put("turnRef", Map.of("sessionRef", Map.of("scope", head.text("command_scope_ref"),
                "sessionId", turn.text("session_id")), "turnId", turn.text("turn_id")));
        proof.put("runId", run.value());
        proof.put("sealedSequence", Long.toString(sequence));
        proof.put("historyHead", Long.toString(historyHead));
        proof.put("publishedAt", WireScalars.microInstant(at));
        proof.put("foregroundResult", foregroundResult);
        if (frameRef != null) proof.put("sourceFrame", "sha256:" + frameRef);
        if (settlementRef != null) proof.put("settlementRef", "sha256:" + settlementRef);
        String material = PostgresSessionMaterials.retain(c, settings, head.text("command_scope_ref"), "TURN",
                turn.text("turn_id"), SCHEMA, PostgresSessionMaterials.canonical(proof));
        String assignment = "publication_seq=?,publication_history_head=?,publication_frame_ref=?,"
                + "publication_barrier_ref=?,publication_released_at=?,publication_revision=?";
        if (update(c, "UPDATE cfa_durable_admission SET projected_seq=?," + assignment + " WHERE scope_id=? AND run_id=? "
                + "AND publication_released_at IS NULL", sequence, sequence, historyHead, frameRef, material.substring(7), at,
                revision, protocol.scope(), UUID.fromString(run.value())) != 1) throw fail(Reason.INTEGRITY_FAILURE);
        if (update(c, "UPDATE cfa_durable_submission SET " + assignment + ",revision=? WHERE scope_id=? AND run_id=? "
                + "AND publication_released_at IS NULL", sequence, historyHead, frameRef, material.substring(7), at,
                revision, revision, protocol.scope(), UUID.fromString(run.value())) != 1) throw fail(Reason.INTEGRITY_FAILURE);
        update(c, "UPDATE cfa_durable_session_head SET revision=? WHERE scope_id=? AND session_id=?", revision,
                protocol.scope(), turn.text("session_id"));
        if (settlementRef == null) authority.event(c, turn.text("session_id"), revision, "TURN_OBSERVED",
                facts("publication", run.value(), material));
    }

    private Row turn(Connection c, ProcessRunId run) throws SQLException {
        return one(c, "SELECT * FROM cfa_durable_submission WHERE scope_id=? AND run_id=?",
                protocol.scope(), UUID.fromString(run.value()));
    }

    record Accepted(String frameRef, DurableAgentOutcome outcome) {}

    static Accepted accepted(ProcessRunId run, byte[] payload) {
        var value = JSON.readTree(payload);
        if (!value.isObject() || value.path("schemaVersion").asInt(-1) != 1
                || !run.value().equals(value.path("runId").asString())) throw fail(Reason.INTEGRITY_FAILURE);
        String frame = value.path("sourceFrame").asString();
        if (!frame.matches("[0-9a-f]{64}")) throw fail(Reason.INTEGRITY_FAILURE);
        return new Accepted(frame, JSON.treeToValue(value.get("outcome"), DurableAgentOutcome.class));
    }

    private static Map<String, Object> result(DurableAgentOutcome outcome) {
        String reason = outcome.termination() == RunTermination.COMPLETED ? "COMPLETED"
                : outcome.termination() == RunTermination.CANCELLED ? "CANCELLED"
                : "budget.duration".equals(outcome.reasonCode()) ? "DEADLINE_EXCEEDED" : "FAILED";
        return Map.of("reason", reason, "code", outcome.reasonCode());
    }
}
