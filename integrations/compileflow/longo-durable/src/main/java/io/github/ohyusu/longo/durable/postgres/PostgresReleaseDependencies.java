package io.github.ohyusu.longo.durable.postgres;

import io.github.ohyusu.longo.api.management.ReleaseDependencies;
import io.github.ohyusu.longo.api.wire.WireScalars;
import io.github.ohyusu.longo.durable.session.SessionAuthorityException;
import io.github.ohyusu.longo.durable.session.SessionContractSettings;
import java.sql.Connection;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Timestamp;
import java.util.Objects;
import java.util.Optional;

/**
 * Read-only dependency observations for one original Release in its source execution database.
 *
 * <p>The caller owns the active transaction and current management authorization. All mutable counts
 * and the selected policy pointer come from one SQL statement snapshot. Its timestamp is an observation,
 * not a commit time or replayable read cut. The selected immutable policy is subsequently verified from
 * the original protected CAS; a later current policy is never substituted. No worker selector, current
 * publication resolver, Host, target authority, projection refresh or mutation participates.</p>
 *
 * <p>Counts describe the specified source rows, not complete retention or retirement eligibility.
 * Effects count native execution occurrences, not deduplicated public business Operations. Terminal
 * Runs and untagged Runs remain in scope, including any outstanding unknown outcomes.
 * Shared Memory roots are included for originating commands, exact source Session/Release dependencies,
 * and associated Memory scope identities. These joins use the immutable original reference index;
 * equal material digests never imply equal provenance. A Memory root is counted once even when this
 * Release is both contributor and source. Other source-count categories retain their original meaning.
 * CTEs retain only scalar identities and count predicates, never request, result or ciphertext bodies.</p>
 * @hidden
 */
public final class PostgresReleaseDependencies {
    private static final String OBSERVE =
            """
            WITH p AS (
              SELECT ?::varchar AS scope_id, ?::varchar AS release_ref
            ), d AS MATERIALIZED (
              SELECT d.content_tenant FROM public.cfa_durable_application_domain d JOIN p USING(scope_id)
            ), s AS MATERIALIZED (
              SELECT h.scope_id,h.session_id,h.command_scope_ref,h.release_ref,h.definition_digest,
                     h.execution_requirement_ref,h.lifecycle,h.receipt_coverage
              FROM public.cfa_durable_session_head h JOIN p
                ON h.scope_id=p.scope_id AND h.release_ref=p.release_ref
            ), t AS MATERIALIZED (
              SELECT t.scope_id,t.session_id,t.turn_id,t.run_id,t.state,t.release_ref,t.definition_id,
                     s.release_ref AS original_release,s.definition_digest AS original_definition
              FROM public.cfa_durable_submission t JOIN s USING(scope_id,session_id)
            ), a AS MATERIALIZED (
              SELECT a.run_id,a.release_ref,a.projected_seq,a.settled_at,a.released_at,
                     s.release_ref AS original_release,s.execution_requirement_ref AS original_requirement
              FROM public.cfa_durable_admission a JOIN s USING(scope_id,session_id)
            ), n AS MATERIALIZED (
              SELECT a.release_ref,a.projected_seq,a.settled_at,a.original_release,a.original_requirement,
                     r.run_id AS found_run,r.status AS native_status,r.completed_at AS native_completed_at,
                     r.last_emission_seq,r.execution_requirement_ref AS native_requirement
              FROM a LEFT JOIN public.cf_durable_run r ON r.run_id=a.run_id
            ), e AS MATERIALIZED (
              SELECT e.status,e.running_operation,e.unknown_since,e.review_required_at
              FROM public.cf_durable_effect e JOIN a USING(run_id)
            ), w AS MATERIALIZED (
              SELECT w.status FROM public.cf_durable_wait w JOIN a USING(run_id)
            ), o AS MATERIALIZED (
              SELECT o.status FROM public.cf_durable_outbox o JOIN a USING(run_id)
            ), i AS MATERIALIZED (
              SELECT i.scope_id,i.session_id,i.turn_id,i.interaction_id,i.binding_run_id,i.interaction_state,i.close_basis
              FROM public.cfa_durable_inbox i JOIN s USING(scope_id,session_id)
              WHERE i.interaction_id IS NOT NULL
            ), c AS MATERIALIZED (
              SELECT c.scope_ref,c.command_id,c.application,c.claim_closed
              FROM public.cfa_durable_command c JOIN s
                ON c.scope_id=s.scope_id
               AND (c.owner_session_id=s.session_id OR c.created_session_id=s.session_id)
            ), memory_events AS MATERIALIZED (
              SELECT e.memory_scope_ref,e.command_id FROM public.cfa_durable_memory_event e JOIN p
                ON e.scope_id=p.scope_id
              WHERE EXISTS(SELECT 1 FROM s WHERE s.scope_id=e.scope_id AND s.session_id=e.session_id)
                 OR EXISTS(SELECT 1 FROM public.cfa_durable_memory_source_dependency x
                     WHERE x.memory_scope_ref=e.memory_scope_ref AND x.memory_revision=e.memory_revision
                       AND x.scope_id=p.scope_id AND x.source_release_ref=p.release_ref)
            ), memory_scopes AS (
              SELECT m.memory_scope_ref FROM public.cfa_durable_memory_session m JOIN s USING(scope_id,session_id)
              UNION SELECT memory_scope_ref FROM memory_events
            ), fork_targets AS (
              SELECT DISTINCT h.command_scope_ref,h.session_id
              FROM public.cfa_durable_fork_source_dependency x JOIN p
                ON x.scope_id=p.scope_id AND x.source_release_ref=p.release_ref
              JOIN public.cfa_durable_session_head h ON h.scope_id=x.scope_id AND h.session_id=x.session_id
            ), owners AS (
              SELECT command_scope_ref AS scope_ref, 'SESSION'::text AS owner_kind,
                     session_id AS owner_id FROM s
              UNION
              SELECT s.command_scope_ref, 'TURN', t.turn_id
              FROM t JOIN s USING(scope_id,session_id)
              UNION
              SELECT scope_ref, 'COMMAND', command_id FROM c
              UNION
              SELECT command_scope_ref, 'SESSION', session_id FROM fork_targets
              UNION
              SELECT s.command_scope_ref, 'INTERACTION', i.interaction_id
              FROM i JOIN s USING(scope_id,session_id)
              UNION
              SELECT memory_scope_ref, 'MEMORY_COMMAND', command_id FROM memory_events
              UNION
              SELECT memory_scope_ref, 'MEMORY_SCOPE', memory_scope_ref FROM memory_scopes
            ), roots AS MATERIALIZED (
              SELECT r.tenant,r.digest FROM public.cfa_durable_material_root r JOIN owners x
                ON r.scope_ref=x.scope_ref AND r.owner_kind=x.owner_kind AND r.owner_id=x.owner_id
            ), ph AS (
              SELECT h.revision,h.policy_ref FROM public.cfa_release_admission_policy_head h
              JOIN p USING(scope_id)
            )
            SELECT pg_catalog.statement_timestamp() AS observed_at,
              (SELECT revision FROM ph) AS policy_revision,
              (SELECT policy_ref FROM ph) AS policy_ref,
              EXISTS(SELECT 1 FROM public.cfa_release_admission_policy_fact f JOIN p USING(scope_id)) AS policy_facts,
              (SELECT count(*) FROM s) AS sessions_total,
              (SELECT count(*) FROM s WHERE lifecycle='OPEN') AS sessions_open,
              (SELECT count(*) FROM s WHERE lifecycle='NEW_WORK_CLOSED') AS sessions_closed,
              (SELECT count(*) FROM s WHERE lifecycle='SEALED') AS sessions_sealed,
              (SELECT count(*) FROM s WHERE receipt_coverage='FULL') AS receipt_coverage_full,
              (SELECT count(*) FROM t WHERE state='QUEUED') AS turns_queued,
              (SELECT count(*) FROM t WHERE state='BOUND') AS turns_bound,
              (SELECT count(*) FROM t WHERE state='TERMINAL') AS turns_terminal,
              (SELECT count(*) FROM n WHERE native_status IN('RUNNABLE','RUNNING','WAITING')) AS runs_non_terminal,
              (SELECT count(*) FROM n WHERE native_status IN('SUCCEEDED','FAILED','CANCELLED')) AS runs_terminal,
              (SELECT count(*) FROM n WHERE native_requirement IS NULL) AS runs_untagged,
              (SELECT count(*) FROM w WHERE status='ACTIVE') AS active_waits,
              (SELECT count(*) FROM e WHERE status='PENDING') AS effects_pending,
              (SELECT count(*) FROM e WHERE status='RUNNING') AS effects_running,
              (SELECT count(*) FROM e WHERE unknown_since IS NOT NULL) AS effects_unknown,
              (SELECT count(*) FROM e WHERE status='RUNNING' AND running_operation='RECONCILE') AS effects_reconciling,
              (SELECT count(*) FROM e WHERE review_required_at IS NOT NULL) AS effects_review_required,
              (SELECT count(*) FROM i WHERE interaction_state='OPEN') AS interactions_open,
              (SELECT count(*) FROM i WHERE interaction_state='RESPONDING') AS interactions_responding,
              (SELECT count(*) FROM i WHERE interaction_state='CLOSED'
                  AND close_basis='TARGET_CLOSED_KNOWLEDGE_UNKNOWN') AS interactions_closed_unknown,
              (SELECT count(*) FROM c WHERE application='PENDING') AS commands_pending,
              (SELECT count(*) FROM c WHERE application='UNKNOWN') AS commands_unknown,
              (SELECT count(*) FROM c WHERE NOT claim_closed) AS unclosed_claims,
              (SELECT count(*) FROM n WHERE projected_seq<last_emission_seq) AS projection_lagging,
              (SELECT count(*) FROM n WHERE native_completed_at IS NOT NULL AND settled_at IS NULL) AS unsettled_terminal,
              (SELECT count(*) FROM a WHERE released_at IS NULL) AS unreleased_admissions,
              (SELECT count(*) FROM o WHERE status='PENDING') AS pending_outbox,
              (SELECT count(*) FROM o WHERE status='DELIVERING') AS delivering_outbox,
              (SELECT count(*) FROM roots) AS material_roots,
              (SELECT count(*) FROM (SELECT DISTINCT tenant,digest FROM roots) q) AS content_objects,
              (SELECT count(*) FROM d) AS matching_domains,
              (SELECT content_tenant FROM d) AS content_tenant,
              (SELECT count(*) FROM t WHERE release_ref IS DISTINCT FROM original_release
                  OR definition_id IS DISTINCT FROM original_definition) AS inconsistent_turns,
              (SELECT count(*) FROM n WHERE found_run IS NULL OR release_ref IS DISTINCT FROM original_release
                  OR (original_requirement IS NOT NULL AND native_requirement IS DISTINCT FROM original_requirement))
                  AS inconsistent_runs,
              (SELECT count(*) FROM i WHERE NOT EXISTS(
                  SELECT 1 FROM t WHERE t.scope_id=i.scope_id AND t.session_id=i.session_id
                    AND t.turn_id=i.turn_id AND t.run_id=i.binding_run_id)) AS inconsistent_interactions,
              (SELECT count(*) FROM roots WHERE tenant IS DISTINCT FROM(SELECT content_tenant FROM d))
                  AS inconsistent_roots,
              (SELECT count(*) FROM public.cfa_durable_memory_source_dependency x JOIN p
                  ON x.scope_id=p.scope_id AND x.source_release_ref=p.release_ref
                LEFT JOIN public.cfa_durable_session_head h
                  ON h.scope_id=x.scope_id AND h.session_id=x.source_session_id AND h.command_scope_ref=x.source_scope_ref
                WHERE h.session_id IS NULL OR h.release_ref IS DISTINCT FROM x.source_release_ref)
                  + (SELECT count(*) FROM public.cfa_durable_fork_source_dependency x JOIN p
                  ON x.scope_id=p.scope_id AND x.source_release_ref=p.release_ref
                LEFT JOIN public.cfa_durable_session_head h
                  ON h.scope_id=x.scope_id AND h.session_id=x.source_session_id AND h.command_scope_ref=x.source_scope_ref
                WHERE h.session_id IS NULL OR h.release_ref IS DISTINCT FROM x.source_release_ref)
                  AS inconsistent_memory_dependencies
            """;
    private final String scope;
    private final SessionContractSettings settings;
    private final PostgresReleaseAdmissionPolicies policies;

    /**
     * Binds dependency observation to one existing execution domain and its retained material store.
     * @param executionScope exact source execution scope whose dependencies are observed
     * @param settings Session contract and protected storage namespace for that domain
     */
    public PostgresReleaseDependencies(String executionScope, SessionContractSettings settings) {
        scope = WireScalars.opaqueRef(executionScope, "executionScope");
        if (scope.length() > 160) {
            throw new IllegalArgumentException("Execution scope exceeds domain bound");
        }
        this.settings = Objects.requireNonNull(settings, "settings");
        policies = new PostgresReleaseAdmissionPolicies(scope, settings);
    }

    /**
     * Observes matching source rows even when this worker does not support their original requirement.
     * A missing policy is a static-domain observation, never an inferred rejection of new CREATE.
     *
     * @param connection caller-owned active transaction; the method neither commits nor closes it
     * @param releaseRef exact typed Release reference, not an alias or current default
     * @return one source observation; no target, artifact-pin or fleet coverage is implied
     * @throws SessionAuthorityException source access or integrity failed; never represented as zero counts
     */
    public ReleaseDependencies.Source read(Connection connection, String releaseRef) {
        Objects.requireNonNull(connection, "connection");
        releaseRef = WireScalars.digest(releaseRef, "releaseRef");
        try {
            return observe(connection, releaseRef);
        } catch (SQLException unavailable) {
            throw new SessionAuthorityException(SessionAuthorityException.Reason.STORE_UNAVAILABLE);
        } catch (PostgresReleaseAdmissionPolicies.Failure invalidPolicy) {
            throw invalidPolicy.code() == PostgresReleaseAdmissionPolicies.Code.UNAVAILABLE
                    ? new SessionAuthorityException(SessionAuthorityException.Reason.STORE_UNAVAILABLE)
                    : integrity();
        }
    }

    private ReleaseDependencies.Source observe(Connection connection, String releaseRef) throws SQLException {
        if (connection.getAutoCommit()) {
            throw new IllegalArgumentException("Dependency observation requires a caller-owned transaction");
        }
        Captured captured;
        try (var query = connection.prepareStatement(OBSERVE)) {
            query.setQueryTimeout(10);
            query.setString(1, scope);
            query.setString(2, releaseRef.substring(7));
            try (var row = query.executeQuery()) {
                if (!row.next()) {
                    throw integrity();
                }
                captured = capture(row);
                if (row.next()) {
                    throw integrity();
                }
            }
        }
        Optional<ReleaseDependencies.Policy> policy = Optional.empty();
        if (captured.policyRef() != null) {
            // This exact immutable fact was selected in the count statement, not from a newer head.
            var original = policies.retained(connection, captured.policyRef());
            var value = original.policy();
            if (!original.policyRef().equals(captured.policyRef()) || !value.domainRef().equals(scope)
                    || value.revision() != captured.policyRevision()) {
                throw integrity();
            }
            policy = Optional.of(
                    new ReleaseDependencies.Policy(original.policyRef(), value.revision(),
                            value.admittedReleaseRefs().contains(releaseRef),
                            value.defaultReleaseRef().equals(releaseRef)));
        }
        var source = captured.counts();
        return new ReleaseDependencies.Source(source.observedAt(), policy, source.sessions(), source.turns(),
                source.runs(), source.activeWaits(), source.effects(), source.interactions(), source.commands(),
                source.projection(), source.retention());
    }

    private Captured capture(ResultSet row) throws SQLException {
        if (count(row, "matching_domains") != 1
                || !settings.storageNamespaceRef().equals(row.getString("content_tenant"))
                || count(row, "inconsistent_turns") != 0 || count(row, "inconsistent_runs") != 0
                || count(row, "inconsistent_interactions") != 0 || count(row, "inconsistent_roots") != 0
                || count(row, "inconsistent_memory_dependencies") != 0) {
            throw integrity();
        }
        String rawPolicy = row.getString("policy_ref");
        long revision = row.getLong("policy_revision");
        boolean revisionMissing = row.wasNull();
        boolean policyFacts = row.getBoolean("policy_facts");
        if (row.wasNull() || (rawPolicy == null) != revisionMissing || (rawPolicy != null) != policyFacts
                || (!revisionMissing && revision < 1)) {
            throw integrity();
        }
        Timestamp observedAt = row.getTimestamp("observed_at");
        if (observedAt == null) {
            throw integrity();
        }
        try {
            var source = new ReleaseDependencies.Source(observedAt.toInstant(), Optional.empty(),
                    new ReleaseDependencies.Sessions(count(row, "sessions_total"), count(row, "sessions_open"),
                            count(row, "sessions_closed"), count(row, "sessions_sealed"),
                            count(row, "receipt_coverage_full")),
                    new ReleaseDependencies.Turns(count(row, "turns_queued"), count(row, "turns_bound"),
                            count(row, "turns_terminal")),
                    new ReleaseDependencies.Runs(count(row, "runs_non_terminal"), count(row, "runs_terminal"),
                            count(row, "runs_untagged")), count(row, "active_waits"),
                    new ReleaseDependencies.Effects(count(row, "effects_pending"), count(row, "effects_running"),
                            count(row, "effects_unknown"), count(row, "effects_reconciling"),
                            count(row, "effects_review_required")),
                    new ReleaseDependencies.Interactions(count(row, "interactions_open"),
                            count(row, "interactions_responding"), count(row, "interactions_closed_unknown")),
                    new ReleaseDependencies.Commands(count(row, "commands_pending"), count(row, "commands_unknown"),
                            count(row, "unclosed_claims")),
                    new ReleaseDependencies.Projection(count(row, "projection_lagging"),
                            count(row, "unsettled_terminal"), count(row, "unreleased_admissions"),
                            count(row, "pending_outbox"), count(row, "delivering_outbox")),
                    new ReleaseDependencies.Retention(count(row, "material_roots"), count(row, "content_objects")));
            String policyRef = rawPolicy == null ? null : WireScalars.digest("sha256:" + rawPolicy, "policyRef");
            return new Captured(source, policyRef, revision);
        } catch (IllegalArgumentException invalidSource) {
            throw integrity();
        }
    }

    private record Captured(ReleaseDependencies.Source counts, String policyRef, long policyRevision) {}

    private static long count(ResultSet row, String column) throws SQLException {
        long value = row.getLong(column);
        if (row.wasNull() || value < 0) {
            throw integrity();
        }
        return value;
    }

    private static SessionAuthorityException integrity() {
        return new SessionAuthorityException(SessionAuthorityException.Reason.INTEGRITY_FAILURE);
    }
}
