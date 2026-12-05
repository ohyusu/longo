package io.github.ohyusu.longo.durable.conformance;

import java.sql.PreparedStatement;
import java.util.stream.IntStream;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import io.github.ohyusu.longo.api.session.CommandReceipt;
import io.github.ohyusu.longo.api.session.InteractionRef;
import io.github.ohyusu.longo.api.wire.CommandReceiptCodec;
import io.github.ohyusu.longo.durable.evidence.EvidenceDocuments;
import io.github.ohyusu.longo.durable.evidence.PostgresDurableEvidenceStore;
import io.github.ohyusu.longo.durable.material.ApprovalFact;
import io.github.ohyusu.longo.durable.material.NativeAdoptionEvidence;
import io.github.ohyusu.longo.durable.material.PreparedCall;
import io.github.ohyusu.longo.durable.postgres.PostgresDurableAgentApplication;
import io.github.ohyusu.longo.durable.postgres.PostgresSessionAuthority;
import io.github.ohyusu.longo.durable.postgres.PostgresSessionMaterials;
import io.github.ohyusu.longo.durable.runtime.DurableAgentProcessActions.ApprovalObservation;
import io.github.ohyusu.longo.durable.session.SessionAuthorityException;
import io.github.ohyusu.longo.durable.session.SessionContractSettings;
import io.github.ohyusu.longo.durable.session.TrustedInteractionActor;
import io.github.ohyusu.longo.protocol.decode.CommandReadContext;
import io.github.ohyusu.longo.protocol.json.RawJsonDocument;
import java.sql.Connection;
import java.sql.ResultSet;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import javax.sql.DataSource;
import tools.jackson.databind.json.JsonMapper;

/**
 * Oracles for the root's real Managed publication fixture. This helper creates no Wait, native
 * receipt, PreparedCall, verification capability or approval authority. Call only after the actual
 * production runtime has reached each gated phase. Assertions do not themselves qualify a profile.
 */
final class ManagedInteractionOracle {
    private static final JsonMapper JSON = JsonMapper.builder().build();
    private final DataSource database;
    private final SessionContractSettings settings;

    ManagedInteractionOracle(DataSource database, SessionContractSettings settings) {
        this.database = database;
        this.settings = settings;
    }

    PreparedCall actualWaitSource(PostgresDurableAgentApplication application, InteractionRef target) throws Exception {
        try (var c = database.getConnection();
                var q = c.prepareStatement(
                        "SELECT i.*,t.run_id AS turn_run,a.run_id AS admitted_run FROM cfa_durable_inbox i JOIN "
                        + "cfa_durable_submission t ON t.scope_id=i.scope_id AND t.session_id=i.session_id AND t."
                        + "turn_id=i.turn_id JOIN cfa_durable_admission a ON a.scope_id=i.scope_id AND a.session_"
                        + "id=i.session_id AND a.turn_id=i.turn_id WHERE i.command_scope_ref=? AND i.interaction_id=?")) {
            bind(q, target);
            try (var r = q.executeQuery()) {
                assertThat(r.next()).isTrue();
                var original = application.inbox().read(c, r.getObject("event_id", UUID.class));
                assertThat(original.eventType()).isEqualTo("WAIT_COMMITTED");
                assertThat(original.runId().value())
                    .isEqualTo(r.getObject("binding_run_id").toString())
                    .isEqualTo(r.getObject("turn_run").toString())
                    .isEqualTo(r.getObject("admitted_run").toString());
                assertThat(original.occurrenceId()).isEqualTo(r.getObject("source_wait_id", UUID.class));
                assertThat(original.payload().get("elementId")).isEqualTo("toolApproval");
                assertThat(((Number) original.payload().get("occurrenceSequence")).longValue())
                    .isEqualTo(r.getLong("source_occurrence_sequence"));
                PreparedCall p =
                        PreparedCall.read(material(c, r, "prepared_call_ref", PreparedCall.SCHEMA),
                                ref(r, "prepared_call_ref"));
                assertThat(p.source().turnRef()).isEqualTo(target.turnRef());
                assertThat(p.source().occurrenceRef().runRef().runId()).isEqualTo(original.runId().value());
                var source = JSON.readTree(material(c, r, "source_occurrence_ref", "cfa.interaction-source/1"));
                assertThat(source.path("eventId").asString()).isEqualTo(original.eventId().toString());
                assertThat(source.path("waitId").asString()).isEqualTo(original.occurrenceId().toString());
                assertThat(source.path("preparedCallRef").asString()).isEqualTo(p.digest());
                assertThat(source.path("requestRef").asString()).isEqualTo(ref(r, "request_ref"));
                assertThat(r.getLong("interaction_ordinal")).isBetween(1L, 8L);
                assertThat(r.next()).isFalse();
                return p;
            }
        }
    }

    void callAckHasNoInventedNativeTimeOrApprovalFact(InteractionRef target) throws Exception {
        try (var c = database.getConnection();
                var q = joined(c, target);
                var r = q.executeQuery()) {
            assertThat(r.next()).isTrue();
            assertThat(r.getString("application")).isEqualTo("APPLIED");
            assertThat(r.getString("ack_basis")).isEqualTo("INTERACTION_ADOPTED");
            assertThat(r.getTimestamp("response_adoption_observed_at")).isNotNull();
            assertThat(r.getString("native_adoption_evidence_ref")).isNull();
            assertThat(r.getString("approval_fact_ref")).isNull();
            var ack = JSON.readTree(material(c, r, "adoption_evidence_ref", "cfa.interaction-adoption/1"));
            assertThat(ack.path("sourceKind").asString()).isEqualTo("CALL_ACK");
            assertThat(ack.has("waitObservedAt")).isFalse();
            assertThat(ack.has("resolvedAt")).isFalse();
            assertThat(ack.path("runId").asString()).isEqualTo(r.getObject("binding_run_id").toString());
        }
    }

    NativeAdoptionEvidence nativeResultRetainsItsOwnTime(InteractionRef target, boolean requireLateProjection)
            throws Exception {
        try (var c = database.getConnection();
                var q = joined(c, target);
                var r = q.executeQuery()) {
            assertThat(r.next()).isTrue();
            assertThat(r.getString("application")).isEqualTo("APPLIED");
            var evidence = NativeAdoptionEvidence.read(material(c, r, "native_adoption_evidence_ref",
                            NativeAdoptionEvidence.SCHEMA), ref(r, "native_adoption_evidence_ref"));
            var fact =
                    ApprovalFact.read(material(c, r, "approval_fact_ref", ApprovalFact.SCHEMA),
                            ref(r, "approval_fact_ref"));
            var store =
                    new PostgresDurableEvidenceStore(database, settings.storageNamespaceRef(), 5,
                            settings.materialProtection());
            ApprovalObservation original =
                    new EvidenceDocuments(store)
                .read(evidence.originalObservationRef().substring(7), ApprovalObservation.class);
            assertThat(evidence.observedAt()).isEqualTo(original.waitObservation().observedAt());
            assertThat(original.waitObservation().requestId()).isEqualTo(r.getString("request_ref"));
            assertThat(evidence.waitOccurrenceSequence()).isEqualTo(r.getLong("source_occurrence_sequence"));
            assertThat(fact.waitObservedAt()).isEqualTo(original.waitObservation().observedAt());
            assertThat(fact.adoptionEvidenceRef()).isEqualTo(evidence.digest());
            assertThat(fact.preparedCallRef()).isEqualTo(ref(r, "prepared_call_ref"));
            if (requireLateProjection) {
                assertThat(evidence.projectedAt()).isAfter(r.getTimestamp("approval_deadline").toInstant());
            }
            try (var nativeReceipt = c.prepareStatement(
                    "SELECT count(*) FROM cfa_durable_receipt WHERE tenant=? AND run_id=? AND "
                    + "operation='approval' AND request_digest=? AND result_digest=?")) {
                nativeReceipt.setString(1, settings.storageNamespaceRef());
                nativeReceipt.setString(2, r.getObject("binding_run_id").toString());
                nativeReceipt.setString(3, r.getString("request_ref"));
                nativeReceipt.setString(4, evidence.originalObservationRef().substring(7));
                try (var count = nativeReceipt.executeQuery()) {
                    assertThat(count.next()).isTrue();
                    assertThat(count.getLong(1)).isOne();
                }
            }
            return evidence;
        }
    }

    /**
     * Eight distinct logical keys compete at one original target; only one may be selected.
     */
    Selected competingResponses(PostgresSessionAuthority authority, TrustedInteractionActor principal,
            RawJsonDocument originalRequest, CommandReadContext.Respond context) throws Exception {
        var workers = Executors.newFixedThreadPool(8);
        var start = new CountDownLatch(1);
        List<Selected> accepted = new ArrayList<>();
        try {
            var futures = IntStream
                .range(0, 8)
                .mapToObj(i -> workers.submit(() -> {
                    String key = "respond-" + UUID.randomUUID();
                    start.await();
                    try {
                        return new Selected(key, authority.respond(principal, key, originalRequest, context));
                    } catch (SessionAuthorityException rejected) {
                        assertThat(rejected.reason()).isEqualTo(
                                SessionAuthorityException.Reason.INTERACTION_ALREADY_DECIDED);
                        return null;
                    }
                }))
                .toList();
            start.countDown();
            for (var future : futures) {
                Selected value = future.get(12, TimeUnit.SECONDS);
                if (value != null) {
                    accepted.add(value);
                }
            }
        } finally {
            start.countDown();
            workers.shutdownNow();
        }
        assertThat(accepted).hasSize(1);
        Selected selected = accepted.get(0);
        assertOriginalKeyReplay(authority, principal, originalRequest, context, selected);
        try (var c = database.getConnection();
                var q = joined(c, context.target());
                var r = q.executeQuery()) {
            assertThat(r.next()).isTrue();
            assertThat(r.getString("decided_response_command_id")).isEqualTo(selected
                .receipt()
                .commandRef()
                .commandId());
            assertThat(r.next()).isFalse();
        }
        return selected;
    }

    void assertOriginalKeyReplay(PostgresSessionAuthority authority, TrustedInteractionActor principal,
            RawJsonDocument originalRequest, CommandReadContext.Respond context, Selected selected) {
        var replay = authority.respond(principal, selected.key(), originalRequest, context);
        assertThat(CommandReceiptCodec.encode(replay).bytes())
            .containsExactly(CommandReceiptCodec.encode(selected.receipt()).bytes());
    }

    void rejectsUnrelatedApproverDisclosure(PostgresSessionAuthority authority, TrustedInteractionActor unrelated,
            InteractionRef target, String viewRef, String selectedKey) {
        rejects(() -> authority.interaction(unrelated, target));
        rejects(() -> authority.interactionMaterial(unrelated, target.turnRef().sessionRef().scope(), viewRef));
        rejects(() -> authority.lookupResponse(unrelated, target.turnRef().sessionRef(), selectedKey));
    }

    private static void rejects(Runnable action) {
        assertThatThrownBy(action::run)
            .isInstanceOfSatisfying(SessionAuthorityException.class, e -> assertThat(e.reason())
                .isEqualTo(SessionAuthorityException.Reason.NOT_FOUND));
    }

    private PreparedStatement joined(Connection c, InteractionRef target) throws Exception {
        var q = c.prepareStatement(
                "SELECT i.*,c.application,c.ack_basis FROM cfa_durable_inbox i JOIN cfa_durable_command c "
                + "ON c.command_id=i.decided_response_command_id WHERE i.command_scope_ref=? AND i."
                + "interaction_id=?");
        bind(q, target);
        return q;
    }

    private static void bind(PreparedStatement s, InteractionRef target) throws Exception {
        s.setString(1, target.turnRef().sessionRef().scope());
        s.setString(2, target.interactionId());
    }

    private byte[] material(Connection c, ResultSet r, String column, String schema) throws Exception {
        return PostgresSessionMaterials.read(c, settings, ref(r, column), schema);
    }

    private static String ref(ResultSet r, String column) throws Exception {
        String value = r.getString(column);
        assertThat(value).isNotNull();
        return "sha256:" + value;
    }

    record Selected(String key, CommandReceipt receipt) {}
}
