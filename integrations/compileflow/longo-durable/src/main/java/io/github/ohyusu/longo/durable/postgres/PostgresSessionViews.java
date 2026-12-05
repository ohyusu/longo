package io.github.ohyusu.longo.durable.postgres;

import java.security.GeneralSecurityException;
import io.github.ohyusu.longo.api.session.CommandRef;
import io.github.ohyusu.longo.api.session.InteractionRef;
import io.github.ohyusu.longo.api.session.SessionRef;
import io.github.ohyusu.longo.api.session.TurnRef;
import io.github.ohyusu.longo.api.wire.WireScalars;
import io.github.ohyusu.longo.durable.evidence.EvidenceDigests;
import io.github.ohyusu.longo.durable.session.*;
import io.github.ohyusu.longo.durable.session.SessionAuthorityException.Reason;
import io.github.ohyusu.longo.protocol.decode.CommandReceiptReader;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.SecureRandom;
import java.sql.*;
import java.time.Instant;
import java.util.*;
import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;
import tools.jackson.databind.json.JsonMapper;

/**
 * Fixed-cut read caches and authenticated event positions. Caller holds the exact Session authority lock.
 */
final class PostgresSessionViews {
    private static final JsonMapper JSON = JsonMapper.builder().build();
    private static final SecureRandom RANDOM = new SecureRandom();
    private final String domain;
    private final SessionContractSettings settings;

    PostgresSessionViews(String domain, SessionContractSettings settings) {
        this.domain = domain;
        this.settings = settings;
    }

    @FunctionalInterface
    interface CommandProjection {
        Object read(String id) throws SQLException;
    }

    @FunctionalInterface
    interface TurnProjection {
        Object read(TurnRef target, String parentSnapshot) throws SQLException;
    }

    @FunctionalInterface
    interface InteractionProjection {
        Object read(InteractionRef target) throws SQLException;
    }

    /** Evaluate current target disclosure lazily only for a page containing effect notifications. */
    @FunctionalInterface
    interface EffectEventDisclosure {
        boolean permits(Connection connection) throws SQLException;
    }

    ObservationDocument snapshot(Connection c, TrustedOwner owner, SessionRef session, ReadCut cut, String lifecycle,
            long historyHead, long configRevision, CommandProjection commands, TurnProjection turns, InteractionProjection interactions)
            throws SQLException {
        Instant now = PostgresSessionAuthority.now(c);
        String incomplete = null;
        try (var s = c.prepareStatement(
                "SELECT * FROM cfa_session_view_snapshot WHERE scope_id=? AND scope_ref=? AND owner_"
                + "binding_ref=? AND revision=? AND view_ref=? AND snapshot_expires_at>? AND cursor_expires_"
                + "at>? ORDER BY observed_at DESC LIMIT 1")) {
            bind(s, domain, session.scope(), ownerKey(owner), cut.revision(), cut.viewRef(), now, now);
            try (var r = s.executeQuery()) {
                if (r.next()) {
                    String existing = r.getString("snapshot_ref");
                    if (completeBundle(c, existing, r.getLong("expected_page_count"),
                            r.getLong("expected_collection_count"))) {
                        return document(r.getBytes("manifest_bytes"), r.getString("manifest_digest"));
                    }
                    incomplete = existing;
                }
            }
        }
        reserve(c, owner, now, incomplete);
        String id = UUID.randomUUID().toString();
        byte[] key = new byte[32];
        RANDOM.nextBytes(key);
        long tail = scalar(c,
                "SELECT COALESCE(max(revision),0) FROM cfa_durable_session_revision_fact WHERE scope_id=? AND session_id=?",
                domain, session.sessionId());
        if (tail > cut.revision()) {
            throw fail(Reason.INTEGRITY_FAILURE);
        }
        var limits = settings.profile().value().limits().observation();
        Instant snapshotExpiry = cut.observedAt().plusSeconds(limits.snapshotMaxAgeSeconds()), cursorExpiry =
                cut.observedAt().plusSeconds(limits.cursorMaxAgeSeconds());
        try (var s = c.prepareStatement(
                "INSERT INTO cfa_session_view_snapshot(snapshot_ref,scope_id,session_id,scope_ref,owner_"
                + "binding_ref,revision,view_ref,observed_at,snapshot_expires_at,cursor_expires_at,tail_"
                + "sequence,cursor_key) VALUES(?,?,?,?,?,?,?,?,?,?,?,?)")) {
            bind(s, id, domain, session.sessionId(), session.scope(), ownerKey(owner), cut.revision(), cut.viewRef(),
                    cut.observedAt(), snapshotExpiry, cursorExpiry, tail, key);
            s.executeUpdate();
        }
        Map<String, Object> collections = new LinkedHashMap<>();
        long commandCount = scalar(c, "SELECT count(*) FROM cfa_durable_command WHERE scope_id=? AND owner_session_id=?",
                domain, session.sessionId());
        if (commandCount > settings.profile().value().limits().session().maxAcceptedCommands()) {
            throw fail(Reason.INTEGRITY_FAILURE);
        }
        PageCollector commandPages = new PageCollector(c, id, "commands", cut, commandCount);
        try (var s = c.prepareStatement(
                "SELECT command_id FROM cfa_durable_command WHERE scope_id=? AND owner_session_id=? ORDER "
                + "BY admitted_revision,command_id")) {
            bind(s, domain, session.sessionId());
            try (var r = s.executeQuery()) {
                while (r.next()) {
                    commandPages.add(commands.read(r.getString(1)));
                }
            }
        }
        collections.put("commands", commandPages.finish());
        long turnCount = scalar(c, "SELECT count(*) FROM cfa_durable_submission WHERE scope_id=? AND session_id=?",
                domain, session.sessionId());
        if (turnCount > settings.profile().value().limits().session().maxAcceptedTurns()) {
            throw fail(Reason.INTEGRITY_FAILURE);
        }
        PageCollector turnPages = new PageCollector(c, id, "turns", cut, turnCount);
        try (var s = c.prepareStatement(
                "SELECT turn_id,interaction_created_count FROM cfa_durable_submission WHERE scope_id=? AND "
                + "session_id=? ORDER BY queue_sequence")) {
            bind(s, domain, session.sessionId());
            try (var r = s.executeQuery()) {
                while (r.next()) {
                    turnPages.add(turns.read(TurnRef.of(session, r.getString(1)), id));
                }
            }
        }
        collections.put("turns", turnPages.finish());
        long interactionCount = scalar(c, "SELECT count(*) FROM cfa_durable_inbox WHERE scope_id=? AND session_id=?",
                domain, session.sessionId());
        if (interactionCount > settings.profile().value().limits().session().maxAcceptedTurns() * settings
            .profile()
            .value()
            .limits()
            .session()
            .maxInteractionsPerTurn()) {
            throw fail(Reason.INTEGRITY_FAILURE);
        }
        PageCollector interactionPages = new PageCollector(c, id, "interactions", cut, interactionCount);
        try (var s = c.prepareStatement(
                "SELECT turn_id,interaction_id FROM cfa_durable_inbox WHERE scope_id=? AND session_id=? "
                + "ORDER BY request_revision,interaction_id")) {
            bind(s, domain, session.sessionId());
            try (var r = s.executeQuery()) {
                while (r.next()) {
                    interactionPages.add(interactions.read(InteractionRef.of(TurnRef.of(session, r.getString(1)),
                            r.getString(2))));
                }
            }
        }
        collections.put("interactions", interactionPages.finish());
        Map<String, Object> manifest = new LinkedHashMap<>();
        manifest.put("apiVersion", "1");
        manifest.put("snapshotRef", id);
        manifest.put("sessionRef", SessionViewCodec.ref(session));
        manifest.put("readCut", SessionViewCodec.cut(cut));
        manifest.put("lifecycle", lifecycle);
        manifest.put("configRevision", Long.toString(configRevision));
        manifest.put("historyHead", Long.toString(historyHead));
        manifest.put("collections", collections);
        manifest.put("tailCursor", cursor(id, tail, key));
        manifest.put("expiresAt", WireScalars.microInstant(snapshotExpiry));
        byte[] bytes = SessionViewCodec.encode(manifest);
        requirePage(bytes);
        try (var s = c.prepareStatement(
                "UPDATE cfa_session_view_snapshot SET manifest_bytes=?,manifest_digest=?,expected_page_count=?,"
                + "expected_collection_count=? WHERE snapshot_ref=?")) {
            bind(s, bytes, sha(bytes), scalar(c, "SELECT count(*) FROM cfa_session_view_page WHERE snapshot_ref=?", id),
                    scalar(c, "SELECT count(*) FROM cfa_session_output_snapshot WHERE parent_snapshot_ref=?", id), id);
            s.executeUpdate();
        }
        return new ObservationDocument(bytes);
    }

    ObservationDocument page(Connection c, TrustedOwner owner, SessionRef session, ReadCut cut, String snapshotRef,
            String pageRef) throws SQLException {
        WireScalars.opaqueRef(snapshotRef, "snapshotRef");
        WireScalars.opaqueRef(pageRef, "pageRef");
        try (var s = c.prepareStatement(
                "SELECT p.page_bytes,p.page_digest,s.* FROM cfa_session_view_page p JOIN cfa_session_view_"
                + "snapshot s USING(snapshot_ref) WHERE p.page_ref=?")) {
            bind(s, pageRef);
            try (var r = s.executeQuery()) {
                if (!r.next()) {
                    throw fail(Reason.SNAPSHOT_EXPIRED);
                }
                if (!snapshotRef.equals(r.getString("snapshot_ref"))) {
                    throw fail(Reason.NOT_FOUND);
                }
                authorize(r, owner, session, cut, false, PostgresSessionAuthority.now(c));
                return document(r.getBytes("page_bytes"), r.getString("page_digest"));
            }
        }
    }

    ObservationDocument events(Connection c, TrustedOwner owner, SessionRef session, ReadCut cut, String token,
            EffectEventDisclosure effectDisclosure) throws SQLException {
        Objects.requireNonNull(effectDisclosure, "effectDisclosure");
        WireScalars.opaqueRef(token, "cursor");
        String[] fields = token.split("\\.", -1);
        if (fields.length != 3) {
            throw fail(Reason.INVALID_CURSOR);
        }
        long after;
        try {
            after = Long.parseLong(fields[1]);
            if (after < 0 || !Long.toString(after).equals(fields[1])) {
                throw fail(Reason.INVALID_CURSOR);
            }
        } catch (NumberFormatException e) {
            throw fail(Reason.INVALID_CURSOR);
        }
        byte[] key;
        long originalTail;
        try (var s = c.prepareStatement("SELECT * FROM cfa_session_view_snapshot WHERE snapshot_ref=?")) {
            bind(s, fields[0]);
            try (var r = s.executeQuery()) {
                if (!r.next()) {
                    throw fail(Reason.CURSOR_EXPIRED);
                }
                authorize(r, owner, session, cut, true, PostgresSessionAuthority.now(c));
                key = r.getBytes("cursor_key");
                originalTail = r.getLong("tail_sequence");
            }
        }
        if (after < originalTail
                || !MessageDigest.isEqual(cursor(fields[0], after, key).getBytes(StandardCharsets.US_ASCII),
                        token.getBytes(StandardCharsets.US_ASCII))) {
            throw fail(Reason.INVALID_CURSOR);
        }
        // A claimed position has meaning only after authentication. A forged future
        // position is INVALID_CURSOR, not evidence of a retained-history gap.
        if (after > cut.revision()) {
            throw fail(Reason.CURSOR_GAP);
        }
        List<Object> items = new ArrayList<>();
        long covered = after;
        int scanned = 0;
        Boolean effectEventsVisible = null;
        boolean bounded = false;
        int maxItems = (int) Math.min(100, settings.profile().value().limits().observation().maxPageItems());
        try (var s = c.prepareStatement(
                "SELECT revision,kind,fact_bytes,fact_digest FROM cfa_durable_session_revision_fact WHERE "
                + "scope_id=? AND session_id=? AND revision>? ORDER BY revision LIMIT ?")) {
            bind(s, domain, session.sessionId(), after, maxItems);
            try (var r = s.executeQuery()) {
                while (r.next()) {
                    byte[] fact = r.getBytes("fact_bytes");
                    if (!sha(fact).equals(r.getString("fact_digest"))) {
                        throw fail(Reason.INTEGRITY_FAILURE);
                    }
                    long revision = r.getLong("revision");
                    // Every Session revision has one committed source fact. A filtered event still
                    // advances over its validated source position, never over missing/future facts.
                    if (revision != Math.addExact(covered, 1) || revision > cut.revision()) {
                        throw fail(Reason.CURSOR_GAP);
                    }
                    String sourceKind = r.getString("kind");
                    String kind = switch (sourceKind) {
                        case "CONTEXT_PREPARED", "CONTEXT_CANCELLED", "CHILD_WORK_ACCEPTED", "CHILD_WORK_SETTLED" ->
                            "COMMAND_ADMITTED";
                        case "CONTEXT_RUNNING", "CONTEXT_RECORDED", "CONTEXT_EXPIRED", "CONTEXT_ADOPTED",
                                "CHILD_DISPATCHED", "CHILD_DELIVERED", "CHILD_ADOPTED", "CHILD_NOT_DISPATCHED",
                                "CHILD_CANCEL_REQUESTED", "CHILD_TERMINAL_OBSERVED" ->
                            "SESSION_BOUNDARY";
                        default -> sourceKind;
                    };
                    // Context and Child state changes are coarse Session notifications, as in the Local owner.
                    // The validated source row belongs to this exact Session; private work facts stay private.
                    Object subject = switch (sourceKind) {
                        case "CONTEXT_RUNNING", "CONTEXT_RECORDED", "CONTEXT_EXPIRED", "CONTEXT_ADOPTED",
                                "CHILD_DISPATCHED", "CHILD_DELIVERED", "CHILD_ADOPTED", "CHILD_NOT_DISPATCHED",
                                "CHILD_CANCEL_REQUESTED", "CHILD_TERMINAL_OBSERVED" ->
                            Map.of("type", "SESSION", "sessionRef", SessionViewCodec.ref(session));
                        default -> subject(c, session, kind, fact);
                    };
                    scanned++;
                    if ("EFFECT_OBSERVED".equals(kind)) {
                        if (effectEventsVisible == null) {
                            effectEventsVisible = effectDisclosure.permits(c);
                        }
                        if (!effectEventsVisible) {
                            // Public Session events must not bypass the current target disclosure
                            // required for derived outputs. The cursor covers this hidden fact.
                            covered = revision;
                            continue;
                        }
                    }
                    String observation = "event_"
                            + sha(SessionViewCodec.encode(List.of(session.scope(), cut.viewRef(),
                                    Long.toString(revision), r.getString("fact_digest"))));
                    Object event = Map.of("sequence", Long.toString(revision), "revision", Long.toString(revision),
                            "kind", kind, "subject", subject, "observationRef", observation);
                    items.add(event);
                    byte[] candidate = eventBytes(session, cut, items, cursor(fields[0], revision, key), revision);
                    if (candidate.length > maxPageBytes()) {
                        items.remove(items.size() - 1);
                        if (items.isEmpty()) {
                            throw fail(Reason.OBSERVATION_CAPACITY);
                        }
                        bounded = true;
                        break;
                    }
                    covered = revision;
                }
            }
        }
        // Exhausting the selected rows below the authority head is a missing suffix,
        // not a complete empty page. A bounded page retains its actual covered prefix.
        if (!bounded && scanned < maxItems && covered < cut.revision()) {
            throw fail(Reason.CURSOR_GAP);
        }
        // Empty pages may advance across filtered revisions only after scanning their actual source prefix.
        return new ObservationDocument(eventBytes(session, cut, items, cursor(fields[0], covered, key), covered));
    }

    /**
     * Retains at most one bounded page of projected values, never an entire Session's receipts.
     */
    private final class PageCollector {
        private final Connection connection;
        private final String snapshot;
        private final String kind;
        private final ReadCut cut;
        private final long expected;
        private final String first = UUID.randomUUID().toString();
        private final List<Object> page = new ArrayList<>();
        private final int maxItems =
                (int) Math.min(100, settings.profile().value().limits().observation().maxPageItems());
        private String pageRef = first;
        private long count;

        private PageCollector(Connection connection, String snapshot, String kind, ReadCut cut, long expected) {
            this.connection = connection;
            this.snapshot = snapshot;
            this.kind = kind;
            this.cut = cut;
            this.expected = expected;
        }

        private void add(Object item) throws SQLException {
            if (count >= expected) {
                throw fail(Reason.INTEGRITY_FAILURE);
            }
            page.add(item);
            Optional<String> successor =
                    count + 1 < expected ? Optional.of("00000000-0000-0000-0000-000000000000") : Optional.empty();
            if (page.size() > maxItems || pageBytes(snapshot, kind, cut, page, successor).length > maxPageBytes()) {
                page.remove(page.size() - 1);
                if (page.isEmpty()) {
                    throw fail(Reason.OBSERVATION_CAPACITY);
                }
                String next = UUID.randomUUID().toString();
                storePage(connection, pageRef, snapshot, kind, pageBytes(snapshot, kind, cut, page, Optional.of(next)));
                pageRef = next;
                page.clear();
                page.add(item);
                requirePage(pageBytes(snapshot, kind, cut, page, successor));
            }
            count++;
        }

        private Object finish() throws SQLException {
            if (count != expected) {
                throw fail(Reason.INTEGRITY_FAILURE);
            }
            storePage(connection, pageRef, snapshot, kind, pageBytes(snapshot, kind, cut, page, Optional.empty()));
            page.clear();
            return Map.of("count", Long.toString(count), "firstPageRef", first);
        }
    }

    private void storePage(Connection c, String ref, String snapshot, String kind, byte[] bytes) throws SQLException {
        requirePage(bytes);
        try (var s = c.prepareStatement(
                "INSERT INTO cfa_session_view_page(page_ref,snapshot_ref,collection,page_bytes,page_digest) VALUES(?,?,?,?,?)")) {
            bind(s, ref, snapshot, kind, bytes, sha(bytes));
            s.executeUpdate();
        }
    }

    private static byte[] pageBytes(String snapshot, String kind, ReadCut cut, List<Object> items,
            Optional<String> next) {
        Map<String, Object> page = new LinkedHashMap<>();
        page.put("snapshotRef", snapshot);
        page.put("collection", kind);
        page.put("readCut", SessionViewCodec.cut(cut));
        page.put("items", items);
        next.ifPresent(value -> page.put("nextPageRef", value));
        return SessionViewCodec.encode(page);
    }

    private static byte[] eventBytes(SessionRef session, ReadCut cut, List<Object> items, String next, long covered) {
        return SessionViewCodec.encode(Map.of("apiVersion", "1", "sessionRef", SessionViewCodec.ref(session), "viewRef",
                cut.viewRef(), "readCut", SessionViewCodec.cut(cut), "events", items, "nextCursor", next, "coverage",
                Map.of("kind", "COMPLETE_VISIBLE_PREFIX", "throughSequence", Long.toString(covered))));
    }

    private boolean completeBundle(Connection c, String snapshot, long expectedPages, long expectedCollections)
            throws SQLException {
        if (expectedPages < 3 || expectedCollections < 0
                || scalar(c, "SELECT count(*) FROM cfa_session_view_page WHERE snapshot_ref=?", snapshot) != expectedPages
                || scalar(c, "SELECT count(*) FROM cfa_session_output_snapshot WHERE parent_snapshot_ref=?", snapshot) != expectedCollections) {
            return false;
        }
        // Retain only counts/ordinal bounds in this integrity check, never all material
        // bytes. The PK makes count/min/max sufficient to prove the contiguous cache set.
        if (scalar(c,
                "SELECT count(*) FROM cfa_session_output_snapshot WHERE parent_snapshot_ref=? AND "
                + "collection_kind='EFFECTS' AND effect_projection_version<>1", snapshot) != 0) {
            return false;
        }
        return scalar(c,
                "SELECT count(*) FROM (SELECT s.snapshot_ref,s.total_count,count(i.ordinal) AS present,"
                + "min(i.ordinal) AS first_ordinal,max(i.ordinal) AS last_ordinal FROM cfa_session_output_snapshot s "
                + "LEFT JOIN (SELECT snapshot_ref,ordinal FROM cfa_session_output_item UNION ALL "
                + "SELECT snapshot_ref,ordinal FROM cfa_session_effect_item) i USING(snapshot_ref) WHERE s.parent_snapshot_ref=? "
                + "GROUP BY s.snapshot_ref,s.total_count,s.collection_kind,s.effect_projection_version HAVING "
                + "s.collection_kind<>'EFFECTS' OR s.effect_projection_version=1) AS cuts WHERE total_count<>present OR "
                + "(total_count>0 AND (first_ordinal<>0 OR last_ordinal<>total_count-1))", snapshot) == 0;
    }

    private void reserve(Connection c, TrustedOwner owner, Instant now, String incomplete) throws SQLException {
        try (var s = c.prepareStatement("SELECT pg_advisory_xact_lock(hashtextextended(?,0))")) {
            bind(s, "observation:" + domain + ":" + owner.ownerBindingRef());
            s.execute();
        }
        // Preserve Session -> owner -> cache lock ordering, including invalidation.
        // Only an explicit new snapshot request replaces a lost bundle; page reads
        // retain their original references and report expiry instead.
        if (incomplete != null) {
            try (var s = c.prepareStatement("DELETE FROM cfa_session_view_snapshot WHERE snapshot_ref=?")) {
                bind(s, incomplete);
                s.executeUpdate();
            }
        }
        try (var s = c.prepareStatement(
                "DELETE FROM cfa_session_view_snapshot WHERE scope_id=? AND owner_binding_ref=? AND "
                + "snapshot_expires_at<=? AND cursor_expires_at<=?")) {
            bind(s, domain, ownerKey(owner), now, now);
            s.executeUpdate();
        }
        try (var s = c.prepareStatement(
                "DELETE FROM cfa_session_output_snapshot WHERE scope_id=? AND owner_binding_ref=? AND expires_at<=?")) {
            bind(s, domain, ownerKey(owner), now);
            s.executeUpdate();
        }
        // Only simultaneously valid explicit manifests consume the owner budget. Expired manifests
        // may retain their original event key until cursor expiry without occupying a manifest slot.
        long count = scalar(c,
                "SELECT count(*) FROM cfa_session_view_snapshot WHERE scope_id=? AND owner_binding_ref=? "
                + "AND snapshot_expires_at>?", domain, ownerKey(owner), now);
        if (count >= settings.profile().value().limits().observation().maxConcurrentSnapshotsPerOwner()) {
            throw fail(Reason.OBSERVATION_CAPACITY);
        }
    }

    private void authorize(ResultSet row, TrustedOwner owner, SessionRef session, ReadCut cut, boolean cursor,
            Instant now) throws SQLException {
        if (!domain.equals(row.getString("scope_id")) || !session.scope().equals(row.getString("scope_ref"))
                || !session.sessionId().equals(row.getString("session_id"))
                || !ownerKey(owner).equals(row.getString("owner_binding_ref"))) {
            throw fail(Reason.NOT_FOUND);
        }
        if (!cut.viewRef().equals(row.getString("view_ref"))) {
            throw fail(Reason.VIEW_CHANGED);
        }
        if (!row.getTimestamp(cursor ? "cursor_expires_at" : "snapshot_expires_at").toInstant().isAfter(now)) {
            throw fail(cursor ? Reason.CURSOR_EXPIRED : Reason.SNAPSHOT_EXPIRED);
        }
    }

    private Object subject(Connection c, SessionRef session, String kind, byte[] fact) throws SQLException {
        if (kind.equals("COMMAND_ADMITTED") || kind.equals("SESSION_BOUNDARY") || kind.equals("CONTROL_OBSERVED")) {
            JsonNodeInfo info = commandInfo(fact);
            if (!session.scope().equals(info.scope)) {
                throw fail(Reason.INTEGRITY_FAILURE);
            }
            if (kind.equals("SESSION_BOUNDARY")) {
                return Map.of("type", "SESSION", "sessionRef", SessionViewCodec.ref(session));
            }
            return Map.of("type", "COMMAND", "commandRef", SessionViewCodec.ref(CommandRef.of(info.scope, info.id)));
        }
        if (kind.equals("INTERACTION_OBSERVED")) {
            var ref = JSON.readTree(fact).path("interactionRef");
            if (!session.scope().equals(ref.path("turnRef").path("sessionRef").path("scope").asString())
                    || !session.sessionId().equals(ref.path("turnRef").path("sessionRef").path("sessionId").asString())) {
                throw fail(Reason.INTEGRITY_FAILURE);
            }
            return Map.of("type", "INTERACTION", "interactionRef", ref);
        }
        if (kind.equals("EFFECT_OBSERVED")) {
            var node = JSON.readTree(fact);
            var turn = node.path("turnRef");
            if (!session.scope().equals(turn.path("sessionRef").path("scope").asString())
                    || !session.sessionId().equals(turn.path("sessionRef").path("sessionId").asString())) {
                throw fail(Reason.INTEGRITY_FAILURE);
            }
            return Map.of("type", "TURN", "turnRef", turn);
        }
        if (!kind.equals("TURN_OBSERVED")) {
            throw fail(Reason.INTEGRITY_FAILURE);
        }
        String turn = null;
        if (fact.length > 0 && fact[0] == '{') {
            var node = JSON.readTree(fact);
            String run = node.path("runId").asString();
            turn = turnFor(c, session, "run_id", UUID.fromString(run));
        } else {
            List<String> fields = framed(fact);
            if (fields.size() == 4 && fields.get(0).equals("preparationFailed")) {
                turn = turnFor(c, session, "turn_id", fields.get(1));
                if (!turn.equals(turnFor(c, session, "barrier_evidence_ref", fields.get(3)))) {
                    throw fail(Reason.INTEGRITY_FAILURE);
                }
            } else {
                if (fields.size() != 3) {
                    throw fail(Reason.INTEGRITY_FAILURE);
                }
                turn = switch (fields.get(0)) {
                    case "binding", "publication" -> turnFor(c, session, "run_id", UUID.fromString(fields.get(1)));
                    case "terminal" -> turnFor(c, session, "barrier_evidence_ref", fields.get(2));
                    case "expired" -> turnFor(c, session, "turn_id", fields.get(1));
                    default -> throw fail(Reason.INTEGRITY_FAILURE);
                };
            }
        }
        return Map.of("type", "TURN", "turnRef", SessionViewCodec.ref(TurnRef.of(session, turn)));
    }

    private record JsonNodeInfo(String scope, String id) {}

    private static JsonNodeInfo commandInfo(byte[] bytes) {
        var node = JSON.readTree(bytes);
        if (node.has("commandRef")) {
            var ref = node.get("commandRef");
            return new JsonNodeInfo(ref.get("scope").asString(), ref.get("commandId").asString());
        }
        // New control evidence writes both the exact command and its scope, never a guessed current command.
        if (node.has("scope") && node.has("commandId")) {
            return new JsonNodeInfo(node.get("scope").asString(), node.get("commandId").asString());
        }
        throw fail(Reason.INTEGRITY_FAILURE);
    }

    private String turnFor(Connection c, SessionRef session, String column, Object value) throws SQLException {
        // Column values are fixed literals selected only by the closed event branch above.
        try (var s = c.prepareStatement(
                "SELECT turn_id FROM cfa_durable_submission WHERE scope_id=? AND session_id=? AND " + column + "=?")) {
            bind(s, domain, session.sessionId(), value);
            try (var r = s.executeQuery()) {
                if (!r.next()) {
                    throw fail(Reason.INTEGRITY_FAILURE);
                }
                String result = r.getString(1);
                if (r.next()) {
                    throw fail(Reason.INTEGRITY_FAILURE);
                }
                return result;
            }
        }
    }

    private static List<String> framed(byte[] bytes) {
        String text = new String(bytes, StandardCharsets.UTF_8);
        List<String> result = new ArrayList<>();
        int at = 0;
        while (at < text.length()) {
            int colon = text.indexOf(':', at);
            if (colon < 0 || colon - at > 10) {
                throw fail(Reason.INTEGRITY_FAILURE);
            }
            int n;
            try {
                n = Integer.parseInt(text.substring(at, colon));
            } catch (NumberFormatException e) {
                throw fail(Reason.INTEGRITY_FAILURE);
            }
            if (n < 0 || n > text.length() - colon - 1 || result.size() >= 4) {
                throw fail(Reason.INTEGRITY_FAILURE);
            }
            result.add(text.substring(colon + 1, colon + 1 + n));
            at = colon + 1 + n;
        }
        return result;
    }

    private static String cursor(String snapshot, long after, byte[] secret) {
        String value = snapshot + "." + after;
        try {
            Mac mac = Mac.getInstance("HmacSHA256");
            mac.init(new SecretKeySpec(secret, "HmacSHA256"));
            return value + "." + HexFormat.of().formatHex(mac.doFinal(value.getBytes(StandardCharsets.US_ASCII)));
        } catch (GeneralSecurityException impossible) {
            throw new IllegalStateException("HMAC unavailable");
        }
    }

    private ObservationDocument document(byte[] bytes, String digest) {
        if (bytes == null || !sha(bytes).equals(digest)) {
            throw fail(Reason.INTEGRITY_FAILURE);
        }
        requirePage(bytes);
        return new ObservationDocument(bytes);
    }

    private void requirePage(byte[] bytes) {
        if (bytes.length < 1 || bytes.length > maxPageBytes()) {
            throw fail(Reason.OBSERVATION_CAPACITY);
        }
    }

    private long maxPageBytes() {
        return Math.min(4_194_304, settings.profile().value().limits().observation().maxPageBytes());
    }

    private static String sha(byte[] bytes) {
        return EvidenceDigests.sha256(bytes);
    }

    private static String ownerKey(TrustedOwner owner) {
        return owner.ownerBindingRef().substring(7);
    }

    private static long scalar(Connection c, String sql, Object... args) throws SQLException {
        try (var s = c.prepareStatement(sql)) {
            bind(s, args);
            try (var r = s.executeQuery()) {
                r.next();
                return r.getLong(1);
            }
        }
    }

    private static void bind(PreparedStatement statement, Object... args) throws SQLException {
        for (int i = 0; i < args.length; i++) {
            Object value = args[i];
            if (value instanceof Instant instant) {
                statement.setTimestamp(i + 1, Timestamp.from(instant));
            } else if (value instanceof byte[] bytes) {
                statement.setBytes(i + 1, bytes);
            } else {
                statement.setObject(i + 1, value);
            }
        }
    }

    private static SessionAuthorityException fail(Reason reason) {
        return new SessionAuthorityException(reason);
    }
}
