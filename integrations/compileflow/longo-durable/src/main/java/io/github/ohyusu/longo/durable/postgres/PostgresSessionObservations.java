package io.github.ohyusu.longo.durable.postgres;

import io.github.ohyusu.longo.durable.evidence.EvidenceDigests;
import io.github.ohyusu.longo.api.message.*;
import io.github.ohyusu.longo.api.session.TurnRef;
import io.github.ohyusu.longo.api.session.OutputRef;
import io.github.ohyusu.longo.api.session.SessionRef;
import io.github.ohyusu.longo.api.session.EffectEvidence;
import io.github.ohyusu.longo.api.session.EffectObservation;
import io.github.ohyusu.longo.api.wire.*;
import io.github.ohyusu.longo.protocol.runtime.AgentObservationCodec;
import io.github.ohyusu.longo.durable.session.*;
import io.github.ohyusu.longo.durable.session.SessionAuthorityException.Reason;
import com.alibaba.compileflow.durable.spi.store.DurableStore;
import java.sql.*;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.Instant;
import java.util.*;
import tools.jackson.databind.json.JsonMapper;

/**
 * Bounded observation snapshots over the authority's adopted source prefix. No second execution state.
 */
final class PostgresSessionObservations {
    private static final JsonMapper JSON = JsonMapper.builder().build();
    private final String domain;
    private final SessionContractSettings settings;
    private final PostgresSessionEffects adoptedEffects;

    PostgresSessionObservations(String domain, SessionContractSettings settings, PostgresSessionEffects adoptedEffects) {
        this.domain = domain;
        this.settings = settings;
        this.adoptedEffects = adoptedEffects;
    }

    OutputPage outputs(Connection c, TrustedOwner owner, TurnRef turn, ReadCut current, Optional<String> pageRef)
            throws SQLException {
        return outputs(c, owner, turn, current, pageRef, null);
    }

    OutputPage outputs(Connection c, TrustedOwner owner, TurnRef turn, ReadCut current, Optional<String> pageRef,
            String parentSnapshot) throws SQLException {
        if (parentSnapshot == null && (pageRef.isEmpty() || !retainedCollectionRef(pageRef.orElseThrow()))) {
            return reconstructedOutputs(c, owner, turn, current, pageRef);
        }
        Snapshot snapshot = snapshot(c, owner, turn, current, "OUTPUTS", pageRef, parentSnapshot);
        if (snapshot.count() > 0 && !outputsDisclosable(c, owner, turn.sessionRef())) {
            throw fail(Reason.VIEW_CHANGED);
        }
        long offset = pageRef.isEmpty() ? 0 : offset(pageRef.orElseThrow());
        long limit = settings.profile().value().limits().observation().maxPageItems();
        if (offset > snapshot.count()) {
            throw fail(Reason.NOT_FOUND);
        }
        long expected = Math.min(limit, snapshot.count() - offset);
        List<OutputPage.Item> result = new ArrayList<>();
        try (var s = c.prepareStatement(
                "SELECT output_id,kind,content_digest,byte_length,media_type,ordinal FROM cfa_session_output_item "
                + "WHERE snapshot_ref=? AND ordinal>=? ORDER BY ordinal LIMIT ?")) {
            s.setString(1, snapshot.ref());
            s.setLong(2, offset);
            s.setLong(3, limit);
            try (var r = s.executeQuery()) {
                while (r.next()) {
                    if (r.getLong("ordinal") != offset + result.size()) {
                        throw fail(Reason.SNAPSHOT_EXPIRED);
                    }
                    result.add(
                            new OutputPage.Item(r.getString(1), r.getString(2), "sha256:" + r.getString(3), r.getLong(4),
                                    r.getString(5)));
                }
            }
        }
        long next = offset + result.size();
        if (result.size() != expected || next > snapshot.count()) {
            // This is a discardable fixed-cut cache. Missing items must never be
            // mistaken for an authoritative empty collection or skipped page.
            throw fail(Reason.SNAPSHOT_EXPIRED);
        }
        return new OutputPage(snapshot.cut(), snapshot.ref(), snapshot.count(), result,
                next < snapshot.count() ? Optional.of(snapshot.ref() + "." + next) : Optional.empty());
    }

    EffectPage effects(Connection c, TrustedOwner owner, TurnRef turn, ReadCut current, Optional<String> pageRef)
            throws SQLException {
        return effects(c, owner, turn, current, pageRef, null);
    }

    EffectPage effects(Connection c, TrustedOwner owner, TurnRef turn, ReadCut current, Optional<String> pageRef,
            String parentSnapshot) throws SQLException {
        if (parentSnapshot == null && (pageRef.isEmpty() || !retainedCollectionRef(pageRef.orElseThrow()))) {
            return reconstructedEffects(c, owner, turn, current, pageRef);
        }
        Snapshot snapshot = snapshot(c, owner, turn, current, "EFFECTS", pageRef, parentSnapshot);
        long offset = pageRef.isEmpty() ? 0 : offset(pageRef.orElseThrow());
        long limit = Math.min(100, settings.profile().value().limits().observation().maxPageItems());
        if (offset > snapshot.count()) {
            throw fail(Reason.NOT_FOUND);
        }
        List<Object> items = new ArrayList<>();
        long[] counts = new long[4];
        try (var s = c.prepareStatement(
                "SELECT effect_projection_version,known_applied,known_not_applied,unknown_count,pending_count "
                + "FROM cfa_session_output_snapshot WHERE snapshot_ref=?")) {
            s.setString(1, snapshot.ref());
            try (var r = s.executeQuery()) {
                if (!r.next() || r.getInt(1) != 1) {
                    throw fail(Reason.SNAPSHOT_EXPIRED);
                }
                for (int i = 0; i < 4; i++) {
                    counts[i] = r.getLong(i + 2);
                }
            }
        }
        long expected = Math.min(limit, snapshot.count() - offset);
        try (var s = c.prepareStatement(
                "SELECT ordinal,item_bytes,item_digest FROM cfa_session_effect_item "
                + "WHERE snapshot_ref=? AND ordinal>=? ORDER BY ordinal LIMIT ?")) {
            s.setString(1, snapshot.ref());
            s.setLong(2, offset);
            s.setLong(3, limit);
            try (var r = s.executeQuery()) {
                while (r.next()) {
                    if (r.getLong(1) != offset + items.size()) {
                        throw fail(Reason.SNAPSHOT_EXPIRED);
                    }
                    byte[] bytes = r.getBytes(2);
                    if (!sha(bytes).equals(r.getString(3))) {
                        throw fail(Reason.INTEGRITY_FAILURE);
                    }
                    items.add(JSON.readValue(bytes, Map.class));
                }
            }
        }
        if (items.size() != expected) {
            throw fail(Reason.SNAPSHOT_EXPIRED);
        }
        long next = offset + items.size();
        Optional<String> following =
                next < snapshot.count() ? Optional.of(snapshot.ref() + "." + next) : Optional.empty();
        // Each item has one bounded evidence ref; check the actual encoded envelope as well.
        Map<String, Object> page = new LinkedHashMap<>();
        page.put("apiVersion", "1");
        page.put("collectionRef", snapshot.ref());
        page.put("readCut", SessionViewCodec.cut(snapshot.cut()));
        page.put("items", items);
        following.ifPresent(v -> page.put("nextPageRef", v));
        if (SessionViewCodec.encode(page).length > settings.profile().value().limits().observation().maxPageBytes()) {
            throw fail(Reason.INTEGRITY_FAILURE);
        }
        return new EffectPage(snapshot.cut(), snapshot.ref(), "PARTIAL", counts[0], counts[1], counts[2], counts[3],
                items, following);
    }

    MaterialView material(Connection c, TrustedOwner owner, String scope, String digest) throws SQLException {
        try (var s = c.prepareStatement(
                "SELECT m.schema_id,m.tenant FROM cfa_session_public_material m WHERE m.scope_ref=? AND m.owner_binding_ref=?"
                + " AND m.digest=?")) {
            s.setString(1, scope);
            s.setString(2, owner.ownerBindingRef().substring(7));
            s.setString(3, WireScalars.digest(digest, "contentRef").substring(7));
            try (var r = s.executeQuery()) {
                if (!r.next()) {
                    throw fail(Reason.NOT_FOUND);
                }
                if (!settings.storageNamespaceRef().equals(r.getString(2))) {
                    throw fail(Reason.INTEGRITY_FAILURE);
                }
                String schema = r.getString(1);
                if (EffectEvidence.SCHEMA.equals(schema)) {
                    authorizeEffectMaterial(c, owner, scope, digest);
                } else if (!outputMaterialDisclosable(c, owner, scope)) {
                    throw fail(Reason.NOT_FOUND);
                }
                return new MaterialView(schema, digest, PostgresSessionMaterials.read(c, settings, digest, schema));
            }
        }
    }

    private Snapshot snapshot(Connection c, TrustedOwner owner, TurnRef turn, ReadCut current, String kind,
            Optional<String> pageRef, String parentSnapshot) throws SQLException {
        Instant now = PostgresSessionAuthority.now(c);
        Snapshot existing = null;
        String incomplete = null;
        String sql = pageRef.isPresent()
                ? "SELECT * FROM cfa_session_output_snapshot WHERE snapshot_ref=?"
                : "SELECT * FROM cfa_session_output_snapshot WHERE scope_ref=? AND turn_id=? AND revision=? "
                + "AND view_ref=? AND collection_kind=? AND expires_at>? AND parent_snapshot_ref IS NOT "
                + "DISTINCT FROM ? ORDER BY observed_at DESC LIMIT 1";
        try (var s = c.prepareStatement(sql)) {
            if (pageRef.isPresent()) {
                s.setString(1, collection(pageRef.orElseThrow()));
            } else {
                s.setString(1, turn.sessionRef().scope());
                s.setString(2, turn.turnId());
                s.setLong(3, current.revision());
                s.setString(4, current.viewRef());
                s.setString(5, kind);
                s.setTimestamp(6, Timestamp.from(now));
                s.setString(7, parentSnapshot);
            }
            try (var r = s.executeQuery()) {
                if (r.next()) {
                    if (!turn.sessionRef().scope().equals(r.getString("scope_ref"))
                            || !turn.sessionRef().sessionId().equals(r.getString("session_id"))
                            || !turn.turnId().equals(r.getString("turn_id"))
                            || !owner.ownerBindingRef().substring(7).equals(r.getString("owner_binding_ref"))
                            || !kind.equals(r.getString("collection_kind"))) {
                        throw fail(Reason.NOT_FOUND);
                    }
                    if (!current.viewRef().equals(r.getString("view_ref"))) {
                        throw fail(Reason.VIEW_CHANGED);
                    }
                    if (!r.getTimestamp("expires_at").toInstant().isAfter(now)) {
                        throw fail(Reason.SNAPSHOT_EXPIRED);
                    }
                    existing = new Snapshot(r.getString("snapshot_ref"),
                            new ReadCut(r.getString("scope_ref"), r.getLong("revision"), r.getString("view_ref"),
                                    r.getTimestamp("observed_at").toInstant()), r.getLong("total_count"));
                }
            }
        }
        if (existing != null) {
            if (pageRef.isPresent() || completeCollection(c, existing, kind)) {
                if (kind.equals("EFFECTS")) {
                    authorizeEffectSnapshot(c, owner, turn, existing);
                }
                return existing;
            }
            if (pageRef.isPresent()) {
                throw fail(Reason.SNAPSHOT_EXPIRED);
            }
            incomplete = existing.ref();
        }
        if (pageRef.isPresent()) {
            throw fail(Reason.SNAPSHOT_EXPIRED);
        }
        // Observation-only owner serialization; every caller takes its Session lock first and never another Session.
        try (var s = c.prepareStatement("SELECT pg_advisory_xact_lock(hashtextextended(?,0))")) {
            s.setString(1, "observation:" + domain + ":" + owner.ownerBindingRef());
            s.execute();
        }
        // Explicit current-Turn observation may rebuild a lost disposable cache.
        // Invalidate under the same Session -> owner -> cache lock order as expiry.
        if (incomplete != null) {
            try (var s = c.prepareStatement("DELETE FROM cfa_session_output_snapshot WHERE snapshot_ref=?")) {
                s.setString(1, incomplete);
                s.executeUpdate();
            }
        }
        try (var s = c.prepareStatement(
                "DELETE FROM cfa_session_view_snapshot WHERE scope_id=? AND owner_binding_ref=? AND "
                + "snapshot_expires_at<=? AND cursor_expires_at<=?")) {
            s.setString(1, domain);
            s.setString(2, owner.ownerBindingRef().substring(7));
            s.setTimestamp(3, Timestamp.from(now));
            s.setTimestamp(4, Timestamp.from(now));
            s.executeUpdate();
        }
        try (var s = c.prepareStatement(
                "DELETE FROM cfa_session_output_snapshot WHERE scope_id=? AND owner_binding_ref=? AND expires_at<=?")) {
            s.setString(1, domain);
            s.setString(2, owner.ownerBindingRef().substring(7));
            s.setTimestamp(3, Timestamp.from(now));
            s.executeUpdate();
        }
        List<Material> materials = kind.equals("OUTPUTS") && outputsDisclosable(c, owner, turn.sessionRef())
                ? outputMaterials(c, owner, turn, prefix(c, turn)) : List.of();
        List<EffectMaterial> effects = kind.equals("EFFECTS") ? effectMaterials(c, owner, turn, current) : List.of();
        long collectionCount = kind.equals("EFFECTS") ? effects.size() : materials.size();
        String ref = UUID.randomUUID().toString();
        try (var s = c.prepareStatement(
                "INSERT INTO cfa_session_output_snapshot(snapshot_ref,scope_ref,scope_id,session_id,turn_"
                + "id,owner_binding_ref,revision,view_ref,observed_at,expires_at,total_count,collection_kind,"
                + "parent_snapshot_ref) VALUES(?,?,?,?,?,?,?,?,?,?,?,?,?)")) {
            s.setString(1, ref);
            s.setString(2, turn.sessionRef().scope());
            s.setString(3, domain);
            s.setString(4, turn.sessionRef().sessionId());
            s.setString(5, turn.turnId());
            s.setString(6, owner.ownerBindingRef().substring(7));
            s.setLong(7, current.revision());
            s.setString(8, current.viewRef());
            s.setTimestamp(9, Timestamp.from(current.observedAt()));
            s.setTimestamp(10,
                    Timestamp.from(current
                        .observedAt()
                        .plusSeconds(settings.profile().value().limits().observation().snapshotMaxAgeSeconds())));
            s.setLong(11, collectionCount);
            s.setString(12, kind);
            s.setString(13, parentSnapshot);
            s.executeUpdate();
        }
        try (var s = c.prepareStatement(
                "INSERT INTO cfa_session_output_item(snapshot_ref,ordinal,output_id,kind,scope_ref,content_"
                + "digest,byte_length,media_type,source_position,source_digest) VALUES(?,?,?,?,?,?,?,?,?,?)")) {
            for (int i = 0; i < materials.size(); i++) {
                Material m = materials.get(i);
                s.setString(1, ref);
                s.setLong(2, i);
                s.setString(3, m.id());
                s.setString(4, m.kind());
                s.setString(5, turn.sessionRef().scope());
                s.setString(6, m.bytes().digest().substring(7));
                s.setLong(7, m.bytes().byteLength());
                s.setString(8, "application/json");
                s.setLong(9, m.source().position());
                s.setString(10, m.source().digest());
                s.addBatch();
            }
            s.executeBatch();
        }
        if (kind.equals("EFFECTS")) {
            long applied = 0, notApplied = 0, unknown = 0, pending = 0;
            try (var s = c.prepareStatement(
                    "INSERT INTO cfa_session_effect_item(snapshot_ref,ordinal,operation_id,revision,"
                    + "item_bytes,item_digest) VALUES(?,?,?,?,?,?)")) {
                for (int i = 0; i < effects.size(); i++) {
                    EffectMaterial value = effects.get(i);
                    var observation = value.observation();
                    switch (observation.effectKnowledge()) {
                        case APPLIED -> applied++;
                        case NOT_APPLIED -> notApplied++;
                        case UNKNOWN -> {
                            if (observation.dispatchKnowledge() == EffectObservation.DispatchKnowledge.IN_FLIGHT) {
                                pending++;
                            } else {
                                unknown++;
                            }
                        }
                    }
                    s.setString(1, ref);
                    s.setLong(2, i);
                    s.setString(3, observation.operationId());
                    s.setLong(4, observation.revision());
                    s.setBytes(5, value.itemBytes());
                    s.setString(6, sha(value.itemBytes()));
                    s.addBatch();
                }
                s.executeBatch();
            }
            try (var s = c.prepareStatement(
                    "UPDATE cfa_session_output_snapshot SET effect_projection_version=1,known_applied=?,"
                    + "known_not_applied=?,unknown_count=?,pending_count=? WHERE snapshot_ref=?")) {
                s.setLong(1, applied);
                s.setLong(2, notApplied);
                s.setLong(3, unknown);
                s.setLong(4, pending);
                s.setString(5, ref);
                s.executeUpdate();
            }
        }
        return new Snapshot(ref, current, collectionCount);
    }

    /**
     * The current shared history has no finer declassification proof. Conservatively propagate every
     * retained protected operation to all model/tool output in this Session, including later Turns.
     * Input/approval views have separate authority paths and are not made public by this gate.
     */
    boolean outputsDisclosable(Connection c, TrustedOwner owner, SessionRef session) throws SQLException {
        owner.require(TrustedOwner.Action.READ);
        for(var fork:PostgresForkHistory.initial(c,domain,settings,session).stream().toList()) {
            var checked=new HashSet<String>();
            for(var fact:fork.facts())if(checked.add(fact.runId())) {
                var originalEffects=adoptedEffects.forRead(c,fact.source());
                var originalViews=new PostgresSessionObservations(domain,settings,originalEffects);
                try(var query=c.prepareStatement("SELECT h.owner_binding_ref,h.revision,t.turn_id FROM cfa_durable_session_head h JOIN cfa_durable_submission t USING(scope_id,session_id) WHERE h.scope_id=? AND h.session_id=? AND h.command_scope_ref=? AND t.run_id=?")) {
                    query.setString(1,domain);query.setString(2,fact.sourceSession());query.setString(3,fact.sourceScope());query.setObject(4,UUID.fromString(fact.runId()));
                    try(var source=query.executeQuery()) {
                        if(!source.next()||!owner.ownerBindingRef().equals("sha256:"+source.getString(1)))return false;
                        for(var output:originalViews.disclosedAtCut(c,owner,TurnRef.of(fact.source(),source.getString(3)),source.getLong(2)))
                            if(!output.disclosable())return false;
                    }
                }
            }
        }
        try (var s = c.prepareStatement(
                "SELECT h.revision,t.turn_id FROM cfa_durable_session_head h "
                + "JOIN cfa_durable_submission t USING(scope_id,session_id) WHERE h.scope_id=? AND h.session_id=? "
                + "AND h.command_scope_ref=? ORDER BY t.queue_sequence")) {
            s.setString(1, domain);
            s.setString(2, session.sessionId());
            s.setString(3, session.scope());
            try (var r = s.executeQuery()) {
                long count = 0;
                while (r.next()) {
                    if (++count > settings.profile().value().limits().session().maxAcceptedTurns()) {
                        throw fail(Reason.INTEGRITY_FAILURE);
                    }
                    for (var source : disclosedAtCut(c, owner, TurnRef.of(session, r.getString(2)), r.getLong(1))) {
                        if (!source.disclosable()) {
                            return false;
                        }
                    }
                }
            }
        }
        return true;
    }

    void requireHistoryDisclosure(Connection c, TrustedOwner owner, SessionRef session) throws SQLException {
        if (!outputsDisclosable(c, owner, session)) {
            throw fail(Reason.NOT_FOUND);
        }
    }

    private boolean outputMaterialDisclosable(Connection c, TrustedOwner owner, String scope) throws SQLException {
        try (var s = c.prepareStatement(
                "SELECT session_id FROM cfa_durable_session_head WHERE scope_id=? AND command_scope_ref=?")) {
            s.setString(1, domain);
            s.setString(2, scope);
            try (var r = s.executeQuery()) {
                if (!r.next()) {
                    return false;
                }
                return outputsDisclosable(c, owner, SessionRef.of(scope, r.getString(1)));
            }
        }
    }

    private List<Material> outputMaterials(Connection c, TrustedOwner owner, TurnRef turn, Prefix prefix)
            throws SQLException {
        List<Material> materials = new ArrayList<>();
        for (Source source : messages(c, turn, prefix)) {
            Material material = outputMaterial(turn, source);
            if (material == null) continue;
            CanonicalMaterial bytes = material.bytes();
            String outputId = material.id(), schema = outputSchema(material.kind());
            PostgresSessionMaterials.retain(c, settings, turn.sessionRef().scope(), "TURN_OUTPUT", outputId, schema,
                    bytes.bytes());
            try (var s = c.prepareStatement(
                    "INSERT INTO cfa_session_public_material(scope_ref,owner_binding_ref,tenant,digest,schema_"
                    + "id) VALUES(?,?,?,?,?) ON CONFLICT DO NOTHING")) {
                s.setString(1, turn.sessionRef().scope());
                s.setString(2, owner.ownerBindingRef().substring(7));
                s.setString(3, settings.storageNamespaceRef());
                s.setString(4, bytes.digest().substring(7));
                s.setString(5, schema);
                s.executeUpdate();
            }
            materials.add(material);
        }
        return List.copyOf(materials);
    }

    /** Pure reconstruction over original accepted facts; does not mint output material or lock a Session. */
    OriginalMemoryOutput originalMemoryOutput(Connection c, TrustedOwner owner, TurnRef turn, OutputRef exact)
            throws SQLException {
        owner.require(TrustedOwner.Action.READ);
        if (!outputsDisclosable(c, owner, turn.sessionRef())) throw fail(Reason.NOT_FOUND);
        Material match = null;
        for (Source source : messages(c, turn, prefix(c, turn))) {
            Material material = outputMaterial(turn, source);
            if (material == null || !material.id().equals(exact.outputId())) continue;
            if (match != null) throw fail(Reason.INTEGRITY_FAILURE);
            OutputRef actual = OutputRef.of(material.id(), OutputRef.Kind.valueOf(material.kind()),
                    material.bytes().digest(), material.bytes().byteLength(), "application/json");
            if (!actual.equals(exact)) throw fail(Reason.NOT_FOUND);
            match = material;
        }
        if (match == null) throw fail(Reason.NOT_FOUND);
        String schema = outputSchema(match.kind());
        // Public OutputRef originated from the ordinary outputs path, whose original root must remain.
        try (var query = c.prepareStatement("SELECT 1 FROM cfa_durable_material_root WHERE tenant=? AND scope_ref=? "
                + "AND owner_kind='TURN_OUTPUT' AND owner_id=? AND digest=? AND schema_id=?")) {
            query.setString(1, settings.storageNamespaceRef()); query.setString(2, turn.sessionRef().scope());
            query.setString(3, exact.outputId()); query.setString(4, exact.contentRef().substring(7)); query.setString(5, schema);
            try (var row = query.executeQuery()) { if (!row.next() || row.next()) throw fail(Reason.INTEGRITY_FAILURE); }
        }
        byte[] retained = PostgresSessionMaterials.read(c, settings, exact.contentRef(), schema);
        if (!Arrays.equals(retained, match.bytes().bytes())) throw fail(Reason.INTEGRITY_FAILURE);
        try (var query = c.prepareStatement("SELECT run_id,emission_seq,schema_id,payload,digest FROM cfa_durable_session_fact "
                + "WHERE scope_id=? AND session_id=? AND position=? AND origin_kind='EMISSION'")) {
            query.setString(1, domain); query.setString(2, turn.sessionRef().sessionId()); query.setLong(3, match.source().position());
            try (var row = query.executeQuery()) {
                if (!row.next() || !DurableAgentEmissionSource.SCHEMA.equals(row.getString("schema_id"))
                        || !match.source().digest().equals(row.getString("digest"))
                        || !sha(row.getBytes("payload")).equals(row.getString("digest"))) throw fail(Reason.INTEGRITY_FAILURE);
                Map<String, Object> fact = JSON.readValue(DurableStore.Envelope.fromStoredBytes(row.getBytes("payload")).payload(), Map.class);
                String run = AgentObservationCodec.text(fact, "runId"), frame = AgentObservationCodec.text(fact, "sourceFrame");
                if (!run.equals(row.getString("run_id"))) throw fail(Reason.INTEGRITY_FAILURE);
                EvidenceDigests.require(frame);
                List<AgentMessage> delta = AgentObservationCodec.decodeMessages(fact.get("messages"));
                int index = -1;
                for (int i = 0; i < delta.size(); i++) if (delta.get(i).id().equals(match.source().message().id())) {
                    if (index >= 0 || !AgentObservationCodec.encodeMessages(List.of(delta.get(i))).equals(
                            AgentObservationCodec.encodeMessages(List.of(match.source().message())))) throw fail(Reason.INTEGRITY_FAILURE);
                    index = i;
                }
                if (index < 0) throw fail(Reason.INTEGRITY_FAILURE);
                long messageIndex = Math.addExact(AgentObservationCodec.longValue(fact.get("fromMessage"), "fromMessage"), index);
                var original = new OriginalMemoryOutput(match.bytes(), schema, match.source().message(),
                        match.source().position(), row.getLong("emission_seq"), row.getString("digest"), run, frame, messageIndex);
                if (row.next()) throw fail(Reason.INTEGRITY_FAILURE);
                return original;
            }
        }
    }

    record OriginalMemoryOutput(CanonicalMaterial bytes, String schema, AgentMessage message,
            long position, long emissionSequence, String acceptedDigest, String runId, String sourceFrameRef,
            long messageIndex) {}

    private static Material outputMaterial(TurnRef turn, Source source) {
        AgentMessage message = source.message();
        CanonicalMaterial bytes; String kind;
        if (message.role() == MessageRole.TOOL) {
            bytes = PublicContentCodec.toolResultPayload(message.toolResultPayload().orElseThrow()); kind = "TOOL_RESULT";
        } else if (message.role() == MessageRole.ASSISTANT && !message.content().isEmpty()) {
            bytes = PublicContentCodec.messagePayload(message.content()); kind = "MESSAGE";
        } else return null;
        String outputId = "out_" + sha(PostgresSessionMaterials.canonical(List.of(turn.turnId(),
                Long.toString(source.position()), message.id().value())));
        return new Material(outputId, kind, bytes, source);
    }

    private static String outputSchema(String kind) {
        return kind.equals("TOOL_RESULT") ? "compileflow-agent.tool-result-payload/v1" : "compileflow-agent.message-payload/v1";
    }

    private List<EffectMaterial> effectMaterials(Connection c, TrustedOwner owner, TurnRef turn, ReadCut cut)
            throws SQLException {
        List<EffectMaterial> result = new ArrayList<>();
        for (var source : disclosedAtCut(c, owner, turn, cut.revision())) {
            var value = source.observation();
            if (!source.disclosable()) {
                continue;
            }
            EffectEvidence evidence = value.evidence(turn.sessionRef().scope());
            CanonicalMaterial material = PublicContentCodec.effectEvidence(evidence);
            PostgresSessionMaterials.retain(c, settings, turn.sessionRef().scope(), "EFFECT_EVIDENCE",
                    value.operationId(), EffectEvidence.SCHEMA, material.bytes());
            try (var s = c.prepareStatement(
                    "INSERT INTO cfa_session_public_material(scope_ref,owner_binding_ref,tenant,digest,schema_id) "
                    + "VALUES(?,?,?,?,?) ON CONFLICT DO NOTHING")) {
                s.setString(1, turn.sessionRef().scope());
                s.setString(2, owner.ownerBindingRef().substring(7));
                s.setString(3, settings.storageNamespaceRef());
                s.setString(4, material.digest().substring(7));
                s.setString(5, EffectEvidence.SCHEMA);
                s.executeUpdate();
            }
            try (var s = c.prepareStatement(
                    "INSERT INTO cfa_session_effect_material(scope_ref,digest,scope_id,session_id,turn_id,operation_id,revision) "
                    + "VALUES(?,?,?,?,?,?,?) ON CONFLICT DO NOTHING")) {
                s.setString(1, turn.sessionRef().scope());
                s.setString(2, material.digest().substring(7));
                s.setString(3, domain);
                s.setString(4, turn.sessionRef().sessionId());
                s.setString(5, turn.turnId());
                s.setString(6, value.operationId());
                s.setLong(7, value.revision());
                s.executeUpdate();
            }
            result.add(new EffectMaterial(value, effectItemBytes(turn.sessionRef().scope(), value, material.digest())));
        }
        return List.copyOf(result);
    }

    // These bytes enter an authenticated collection digest and must be identical across JVMs.
    // The bounded item has two opaque identities, a count, closed enums and one evidence digest.
    static byte[] effectItemBytes(String scope, PostgresSessionEffects.Observation value, String evidenceRef) {
        return InternalMaterialCodec.encode(Map.of("operationRef",
                Map.of("scope", scope, "operationId", value.operationId()), "revision",
                Long.toString(value.revision()), "effectKind", value.effectKind().name(), "effectKnowledge",
                value.effectKnowledge().name(), "dispatchKnowledge", value.dispatchKnowledge().name(),
                "evidenceRefs", List.of(evidenceRef)), 4096).bytes();
    }

    private List<DisclosedObservation> disclosedAtCut(Connection c, TrustedOwner owner, TurnRef turn, long revision)
            throws SQLException {
        return adoptedEffects.projectAtCut(c, turn, revision,
                (value, source) -> new DisclosedObservation(value, disclosable(c, owner, turn, value, source)));
    }

    /** A decision for this read only; the full source is released after its current permission check. */
    private record DisclosedObservation(PostgresSessionEffects.Observation observation, boolean disclosable) {}

    boolean disclosable(Connection c, TrustedOwner owner, TurnRef turn, PostgresSessionEffects.Observation value,
            Optional<ReadDisclosureBinding> source) throws SQLException {
        if (value.effectKind() == EffectObservation.EffectKind.READ) {
            return source.isPresent() && settings.effectDisclosure().permitsRead(owner, source.orElseThrow());
        }
        var proposal = adoptedEffects.prepared(c, value);
        var canonical = value.preparedRef().equals(value.canonicalPreparedRef())
                ? proposal : adoptedEffects.canonicalPrepared(c, value);
        if (proposal.isEmpty() || canonical.isEmpty()) return false;
        var proposed = proposal.orElseThrow();
        var original = canonical.orElseThrow();
        if (!proposed.source().turnRef().equals(turn)) throw fail(Reason.INTEGRITY_FAILURE);
        return settings.effectDisclosure().permitsOperation(owner, proposed.source().turnRef(), proposed)
                && (proposed.digest().equals(original.digest())
                    || settings.effectDisclosure().permitsOperation(owner, original.source().turnRef(), original));
    }

    private void authorizeEffectSnapshot(Connection c, TrustedOwner owner, TurnRef turn, Snapshot snapshot)
            throws SQLException {
        Map<String, Long> retained = new HashMap<>();
        try (var s = c.prepareStatement(
                "SELECT operation_id,revision FROM cfa_session_effect_item WHERE snapshot_ref=? ORDER BY ordinal LIMIT ?")) {
            s.setString(1, snapshot.ref());
            s.setInt(2, PostgresSessionEffects.MAX_SOURCES + 1);
            try (var r = s.executeQuery()) {
                while (r.next()) {
                    if (retained.size() == PostgresSessionEffects.MAX_SOURCES) throw fail(Reason.INTEGRITY_FAILURE);
                    if (retained.put(r.getString(1), r.getLong(2)) != null) throw fail(Reason.INTEGRITY_FAILURE);
                }
            }
        }
        List<DisclosedObservation> original = adoptedEffects.projectAtCut(c, turn, snapshot.cut().revision(),
                (value, source) -> {
                    Long revision = retained.remove(value.operationId());
                    if (revision == null) return new DisclosedObservation(value, true);
                    if (value.revision() != revision) throw fail(Reason.INTEGRITY_FAILURE);
                    return new DisclosedObservation(value, disclosable(c, owner, turn, value, source));
                });
        if (!retained.isEmpty()) throw fail(Reason.INTEGRITY_FAILURE);
        for (var value : original) {
            if (!value.disclosable()) throw fail(Reason.VIEW_CHANGED);
        }
    }

    private void authorizeEffectMaterial(Connection c, TrustedOwner owner, String scope, String digest)
            throws SQLException {
        try (var s = c.prepareStatement(
                "SELECT m.session_id,m.turn_id,m.operation_id,m.revision,"
                + "GREATEST(m.revision,t.linked_revision) AS read_cut_revision FROM cfa_session_effect_material m "
                + "JOIN cfa_durable_session_turn_effect t USING(scope_id,session_id,turn_id,operation_id) "
                + "WHERE m.scope_ref=? AND m.digest=? AND m.scope_id=? ORDER BY m.turn_id")) {
            s.setString(1, scope);
            s.setString(2, digest.substring(7));
            s.setString(3, domain);
            try (var r = s.executeQuery()) {
                while (r.next()) {
                    TurnRef turn = TurnRef.of(SessionRef.of(scope, r.getString(1)), r.getString(2));
                    String operation = r.getString(3);
                    long revision = r.getLong(4);
                    // The original material selected the latest fact at a cut already containing this link.
                    // No later fact can lie between its revision and the link; new facts advance the locked head.
                    long readCut = r.getLong(5);
                    List<Boolean> permitted = adoptedEffects.projectAtCut(c, turn, readCut,
                            (value, source) -> value.operationId().equals(operation) && value.revision() == revision
                                    && PublicContentCodec.effectEvidence(value.evidence(scope)).digest().equals(digest)
                                    && disclosable(c, owner, turn, value, source));
                    if (permitted.contains(true)) return;
                }
            }
        }
        throw fail(Reason.NOT_FOUND);
    }

    private Prefix prefix(Connection c, TurnRef turn) throws SQLException {
        UUID run;
        long adopted;
        try (var s = c.prepareStatement(
                "SELECT t.run_id,a.projected_seq FROM cfa_durable_submission t LEFT JOIN cfa_durable_"
                + "admission a ON a.run_id=t.run_id WHERE t.scope_id=? AND t.session_id=? AND t.turn_id=?")) {
            s.setString(1, domain);
            s.setString(2, turn.sessionRef().sessionId());
            s.setString(3, turn.turnId());
            try (var r = s.executeQuery()) {
                if (!r.next()) {
                    throw fail(Reason.NOT_FOUND);
                }
                run = r.getObject(1, UUID.class);
                adopted = r.getLong(2);
                if (run != null && r.wasNull()) throw fail(Reason.INTEGRITY_FAILURE);
            }
        }
        return new Prefix(run, adopted);
    }

    private List<Source> messages(Connection c, TurnRef turn, Prefix frozen) throws SQLException {
        UUID run = frozen.run();
        long adopted = frozen.projectedSequence();
        validatePrefix(c, turn, frozen);
        if (run == null) {
            return List.of();
        }
        List<Source> result = new ArrayList<>();
        long next = -1, sequence = 0, totalBytes = 0;
        try (var s = c.prepareStatement(
                "SELECT position,origin_kind,emission_seq,schema_id,payload,digest FROM cfa_durable_"
                + "session_fact WHERE scope_id=? AND session_id=? AND run_id=? AND (origin_kind='INPUT' OR "
                + "emission_seq<=?) ORDER BY position")) {
            s.setString(1, domain);
            s.setString(2, turn.sessionRef().sessionId());
            s.setObject(3, run);
            s.setLong(4, adopted);
            s.setFetchSize(1);
            try (var r = s.executeQuery()) {
                while (r.next()) {
                    byte[] bytes = r.getBytes("payload");
                    totalBytes += bytes.length;
                    if (totalBytes > 64L * 1024 * 1024 || !sha(bytes).equals(r.getString("digest"))) {
                        throw fail(Reason.INTEGRITY_FAILURE);
                    }
                    Map<String, Object> value = AgentObservationCodec.exactMap(JSON.readValue(DurableStore.Envelope
                                        .fromStoredBytes(bytes)
                                        .payload(), Map.class),
                            r.getString("origin_kind").equals("INPUT")
                            ? Set.of("schemaVersion", "messages", "initialMessageCount")
                            : Set.of("schemaVersion", "runId", "sourceFrame", "fromMessage", "toMessage", "messages",
                                    "usage", "phase", "outcome"), "Session source");
                    if (AgentObservationCodec.longValue(value.get("schemaVersion"), "schemaVersion") != 1) {
                        throw fail(Reason.INTEGRITY_FAILURE);
                    }
                    if (r.getString("origin_kind").equals("INPUT")) {
                        if (next != -1 || !PostgresDurableAgentHistory.INPUT_SCHEMA.equals(r.getString("schema_id"))) {
                            throw fail(Reason.INTEGRITY_FAILURE);
                        }
                        next = AgentObservationCodec.longValue(value.get("initialMessageCount"), "initialMessageCount");
                        continue;
                    }
                    if (!DurableAgentEmissionSource.SCHEMA.equals(r.getString("schema_id"))
                            || !run.toString().equals(value.get("runId")) || r.getLong("emission_seq") != ++sequence) {
                        throw fail(Reason.INTEGRITY_FAILURE);
                    }
                    List<AgentMessage> delta = ((List<?>) value.get("messages")).isEmpty()
                            ? List.of()
                            : AgentObservationCodec.decodeMessages(value.get("messages"));
                    long from = AgentObservationCodec.longValue(value.get("fromMessage"), "fromMessage"), to =
                            AgentObservationCodec.longValue(value.get("toMessage"), "toMessage");
                    if (from != next || to != from + delta.size() || result.size() + delta.size() > 65536) {
                        throw fail(Reason.INTEGRITY_FAILURE);
                    }
                    next = to;
                    for (AgentMessage message : delta) {
                        result.add(new Source(message, r.getLong("position"), r.getString("digest")));
                    }
                }
            }
        }
        if (next < 0 || sequence != adopted) {
            throw fail(Reason.INTEGRITY_FAILURE);
        }
        return List.copyOf(result);
    }

    private void validatePrefix(Connection c, TurnRef turn, Prefix frozen) throws SQLException {
        if (frozen.projectedSequence() < 0 || frozen.run() == null && frozen.projectedSequence() != 0)
            throw fail(Reason.INTEGRITY_FAILURE);
        if (frozen.run() == null) return; // An authenticated pre-binding cut remains empty after original admission.
        Prefix actual = prefix(c, turn);
        if (!frozen.run().equals(actual.run()) || actual.projectedSequence() < frozen.projectedSequence())
            throw fail(Reason.INTEGRITY_FAILURE);
    }

    private Rebuilt reconstruct(Connection c, TrustedOwner owner, TurnRef turn, ReadCut current, String kind,
            Optional<String> pageRef) throws SQLException {
        var tokens = new PostgresObservationTokens(c, domain, owner, turn, kind);
        PostgresObservationTokens.State original = pageRef.isPresent()
                ? tokens.decode(pageRef.orElseThrow(), current, PostgresSessionAuthority.now(c)) : null;
        ReadCut cut = original == null ? current : original.cut();
        Prefix frozen = original == null ? prefix(c, turn) : new Prefix(original.run(), original.projectedSequence());
        validatePrefix(c, turn, frozen);
        boolean permittedOutputs = !kind.equals("OUTPUTS") || outputsDisclosable(c, owner, turn.sessionRef());
        if (!permittedOutputs && original != null && original.count() > 0) throw fail(Reason.VIEW_CHANGED);
        List<Material> outputs = kind.equals("OUTPUTS") && permittedOutputs
                ? outputMaterials(c, owner, turn, frozen) : List.of();
        List<EffectMaterial> effects = kind.equals("EFFECTS") ? effectMaterials(c, owner, turn, cut) : List.of();
        int count = kind.equals("OUTPUTS") ? outputs.size() : effects.size();
        byte[] digest = collectionDigest(kind, outputs, effects);
        if (original != null && (original.count() != count || !MessageDigest.isEqual(original.digest(), digest)))
            throw fail(Reason.INTEGRITY_FAILURE);
        var state = original != null ? original : new PostgresObservationTokens.State(cut, frozen.run(),
                frozen.projectedSequence(), cut.observedAt().plusSeconds(
                        settings.profile().value().limits().observation().snapshotMaxAgeSeconds()), count, digest, 0);
        return new Rebuilt(tokens, state, outputs, effects);
    }

    private OutputPage reconstructedOutputs(Connection c, TrustedOwner owner, TurnRef turn, ReadCut current,
            Optional<String> pageRef) throws SQLException {
        Rebuilt rebuilt = reconstruct(c, owner, turn, current, "OUTPUTS", pageRef);
        var state = rebuilt.state();
        int end = Math.min(state.count(), state.offset() + Math.toIntExact(Math.min(100,
                settings.profile().value().limits().observation().maxPageItems())));
        List<OutputPage.Item> items = rebuilt.outputs().subList(state.offset(), end).stream()
                .map(m -> new OutputPage.Item(m.id(), m.kind(), m.bytes().digest(), m.bytes().byteLength(), "application/json"))
                .toList();
        return new OutputPage(state.cut(), rebuilt.tokens().encode(state, 0), state.count(), items,
                end < state.count() ? Optional.of(rebuilt.tokens().encode(state, end)) : Optional.empty());
    }

    private EffectPage reconstructedEffects(Connection c, TrustedOwner owner, TurnRef turn, ReadCut current,
            Optional<String> pageRef) throws SQLException {
        Rebuilt rebuilt = reconstruct(c, owner, turn, current, "EFFECTS", pageRef);
        var state = rebuilt.state();
        int end = Math.min(state.count(), state.offset() + Math.toIntExact(Math.min(100,
                settings.profile().value().limits().observation().maxPageItems())));
        long[] counts = new long[4];
        for (EffectMaterial material : rebuilt.effects()) {
            var value = material.observation();
            switch (value.effectKnowledge()) {
                case APPLIED -> counts[0]++;
                case NOT_APPLIED -> counts[1]++;
                case UNKNOWN -> counts[value.dispatchKnowledge() == EffectObservation.DispatchKnowledge.IN_FLIGHT ? 3 : 2]++;
            }
        }
        List<Object> items = new ArrayList<>();
        for (EffectMaterial material : rebuilt.effects().subList(state.offset(), end))
            items.add(JSON.readValue(material.itemBytes(), Map.class));
        String collection = rebuilt.tokens().encode(state, 0);
        Optional<String> next = end < state.count() ? Optional.of(rebuilt.tokens().encode(state, end)) : Optional.empty();
        Map<String, Object> envelope = new LinkedHashMap<>();
        envelope.put("apiVersion", "1"); envelope.put("collectionRef", collection);
        envelope.put("readCut", SessionViewCodec.cut(state.cut())); envelope.put("items", items);
        next.ifPresent(value -> envelope.put("nextPageRef", value));
        if (SessionViewCodec.encode(envelope).length > settings.profile().value().limits().observation().maxPageBytes())
            throw fail(Reason.INTEGRITY_FAILURE);
        return new EffectPage(state.cut(), collection, "PARTIAL", counts[0], counts[1], counts[2], counts[3], items, next);
    }

    private static byte[] collectionDigest(String kind, List<Material> outputs, List<EffectMaterial> effects) {
        try {
            MessageDigest digest = MessageDigest.getInstance("SHA-256");
            digest.update(kind.getBytes(StandardCharsets.US_ASCII));
            for (Material value : outputs) {
                byte[] bytes = SessionViewCodec.encode(List.of(value.id(), value.kind(), value.bytes().digest(),
                        Long.toString(value.bytes().byteLength())));
                digest.update(ByteBuffer.allocate(4).putInt(bytes.length).array()); digest.update(bytes);
            }
            for (EffectMaterial value : effects) {
                byte[] bytes = value.itemBytes();
                digest.update(ByteBuffer.allocate(4).putInt(bytes.length).array()); digest.update(bytes);
            }
            return digest.digest();
        } catch (NoSuchAlgorithmException impossible) { throw new IllegalStateException(impossible); }
    }

    private static boolean completeCollection(Connection c, Snapshot snapshot, String kind) throws SQLException {
        if (kind.equals("EFFECTS")) {
            try (var s =
                    c.prepareStatement(
                            "SELECT effect_projection_version FROM cfa_session_output_snapshot WHERE snapshot_ref=?")) {
                s.setString(1, snapshot.ref());
                try (var r = s.executeQuery()) {
                    if (!r.next() || r.getInt(1) != 1) {
                        return false;
                    }
                }
            }
        }
        String table = kind.equals("EFFECTS") ? "cfa_session_effect_item" : "cfa_session_output_item";
        try (var s =
                c.prepareStatement("SELECT count(*),min(ordinal),max(ordinal) FROM " + table + " WHERE snapshot_ref=?")) {
            s.setString(1, snapshot.ref());
            try (var r = s.executeQuery()) {
                r.next();
                return r.getLong(1) == snapshot.count()
                        && (snapshot.count() == 0 || r.getLong(2) == 0 && r.getLong(3) == snapshot.count() - 1);
            }
        }
    }

    private static boolean retainedCollectionRef(String page) {
        return page.matches("[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}(\\.[0-9]+)?");
    }

    private static String collection(String page) {
        int at = page.lastIndexOf('.');
        return at < 0 ? page : page.substring(0, at);
    }

    private static long offset(String page) {
        if (page.indexOf('.') < 0) {
            return 0;
        }
        try {
            String suffix = page.substring(page.lastIndexOf('.') + 1);
            long v = Long.parseLong(suffix);
            if (v < 0 || !Long.toString(v).equals(suffix)) {
                throw fail(Reason.NOT_FOUND);
            }
            return v;
        } catch (NumberFormatException e) {
            throw fail(Reason.NOT_FOUND);
        }
    }

    private static String sha(byte[] bytes) {
        return EvidenceDigests.sha256(bytes);
    }

    private static SessionAuthorityException fail(Reason reason) {
        return new SessionAuthorityException(reason);
    }

    private record Prefix(UUID run, long projectedSequence) {}

    private record Rebuilt(PostgresObservationTokens tokens, PostgresObservationTokens.State state,
            List<Material> outputs, List<EffectMaterial> effects) {}

    private record Source(AgentMessage message, long position, String digest) {}

    private record Material(String id, String kind, CanonicalMaterial bytes, Source source) {}

    private record EffectMaterial(PostgresSessionEffects.Observation observation, byte[] itemBytes) {}

    private record Snapshot(String ref, ReadCut cut, long count) {}
}
