package io.github.ohyusu.longo.durable.postgres;

import io.github.ohyusu.longo.api.session.TurnRef;
import io.github.ohyusu.longo.durable.session.SessionAuthorityException.Reason;
import io.github.ohyusu.longo.durable.session.TurnView;
import com.alibaba.compileflow.durable.api.run.ProcessRun;
import java.sql.Connection;
import java.sql.SQLException;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import tools.jackson.databind.json.JsonMapper;

import static io.github.ohyusu.longo.durable.postgres.PostgresSessionAuthority.fail;
import static io.github.ohyusu.longo.durable.postgres.PostgresSessionAuthority.sha;
import static io.github.ohyusu.longo.durable.postgres.PostgresSessionAuthority.update;

/**
 * Adopts a bounded native observation under the original Session lock. No native lock, dispatch,
 * operator action, or new recovery owner. The native view is one statement snapshot, not a
 * monotonic native review version. The Session revision records when this projection was adopted.
 */
final class PostgresSessionNativeReview {
    static final String KIND = "TURN_OBSERVED";
    static final String SCHEMA = "cfa.native-review-observation/1";
    private static final JsonMapper JSON = JsonMapper.builder().build();
    private static final Set<String> FIELDS = Set.of("schema", "runId", "turnId", "reviewRequired");

    private PostgresSessionNativeReview() {}

    /** The caller holds the original Session head lock and supplies one exact native statement observation. */
    static long refresh(Connection c, String domain, TurnRef turn, UUID run, ProcessRun observed,
            long lockedHeadRevision) throws SQLException {
        if (!run.toString().equals(observed.runId().value())) throw fail(Reason.INTEGRITY_FAILURE);
        boolean required = observed.activeWork().reviewRequiredEffects() > 0;
        boolean previous = atCut(c, domain, turn, run, lockedHeadRevision);
        if (required == previous) return lockedHeadRevision;
        long revision = Math.addExact(lockedHeadRevision, 1);
        byte[] bytes = PostgresSessionMaterials.canonical(Map.of("schema", SCHEMA, "runId", run.toString(),
                "turnId", turn.turnId(), "reviewRequired", required));
        if (update(c, "UPDATE cfa_durable_session_head SET revision=? WHERE scope_id=? AND session_id=? "
                + "AND command_scope_ref=? AND revision=?", revision, domain, turn.sessionRef().sessionId(),
                turn.sessionRef().scope(), lockedHeadRevision) != 1) throw fail(Reason.INTEGRITY_FAILURE);
        if (update(c, "UPDATE cfa_durable_submission SET revision=? WHERE scope_id=? AND session_id=? "
                + "AND turn_id=? AND run_id=? AND state='BOUND'", revision, domain,
                turn.sessionRef().sessionId(), turn.turnId(), run) != 1) throw fail(Reason.INTEGRITY_FAILURE);
        update(c, "INSERT INTO cfa_durable_session_revision_fact(scope_id,session_id,revision,kind,fact_bytes,"
                + "fact_digest) VALUES(?,?,?,?,?,?)", domain, turn.sessionRef().sessionId(), revision, KIND, bytes,
                sha(bytes));
        return revision;
    }

    /** Reads only an already adopted fact. A historical cut never re-reads live native state. */
    static boolean atCut(Connection c, String domain, TurnRef turn, UUID run, long revision) throws SQLException {
        try (var query = c.prepareStatement(
                "SELECT fact_bytes,fact_digest FROM cfa_durable_session_revision_fact "
                + "WHERE scope_id=? AND session_id=? AND kind=? AND revision<=? "
                + "AND CASE WHEN kind='TURN_OBSERVED' "
                + "AND substring(fact_bytes FROM 1 FOR 1)=decode('7b','hex') "
                + "THEN convert_from(fact_bytes,'UTF8')::jsonb ELSE '{}'::jsonb END "
                + "@> jsonb_build_object('schema',?::text,'runId',?::text) "
                + "ORDER BY revision DESC LIMIT 1")) {
            query.setString(1, domain);
            query.setString(2, turn.sessionRef().sessionId());
            query.setString(3, KIND);
            query.setLong(4, revision);
            query.setString(5, SCHEMA);
            query.setString(6, run.toString());
            try (var row = query.executeQuery()) {
                if (!row.next()) return false;
                byte[] bytes = row.getBytes(1);
                if (!sha(bytes).equals(row.getString(2))) throw fail(Reason.INTEGRITY_FAILURE);
                Map<?, ?> value = JSON.readValue(bytes, Map.class);
                if (!value.keySet().equals(FIELDS) || !SCHEMA.equals(value.get("schema"))
                        || !run.toString().equals(value.get("runId")) || !turn.turnId().equals(value.get("turnId"))
                        || !(value.get("reviewRequired") instanceof Boolean required))
                    throw fail(Reason.INTEGRITY_FAILURE);
                if (row.next()) throw fail(Reason.INTEGRITY_FAILURE);
                return required;
            }
        }
    }

    static TurnView.State progress(String submission, boolean childBlocked, boolean reviewRequired,
            boolean pendingInteraction) {
        if (childBlocked) return TurnView.State.BLOCKED_CHILD_WORK;
        return switch (submission) {
            case "QUEUED" -> TurnView.State.QUEUED;
            case "BOUND" -> reviewRequired ? TurnView.State.BLOCKED_EFFECT_REVIEW
                    : pendingInteraction ? TurnView.State.WAITING : TurnView.State.RUNNING;
            case "TERMINAL" -> TurnView.State.TERMINAL;
            default -> throw fail(Reason.INTEGRITY_FAILURE);
        };
    }
}
