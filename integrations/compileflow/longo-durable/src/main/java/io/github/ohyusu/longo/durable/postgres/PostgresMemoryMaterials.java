package io.github.ohyusu.longo.durable.postgres;

import static io.github.ohyusu.longo.durable.postgres.PostgresSessionAuthority.fail;
import static io.github.ohyusu.longo.durable.postgres.PostgresSessionAuthority.rows;

import io.github.ohyusu.longo.api.session.SessionRef;
import io.github.ohyusu.longo.api.wire.CanonicalMaterial;
import io.github.ohyusu.longo.api.wire.MemoryCodec;
import io.github.ohyusu.longo.api.wire.WireScalars;
import io.github.ohyusu.longo.durable.session.MaterialView;
import io.github.ohyusu.longo.durable.session.MemoryAuthorization;
import io.github.ohyusu.longo.durable.session.SessionAuthorityException.Reason;
import io.github.ohyusu.longo.durable.session.SessionContractSettings;
import io.github.ohyusu.longo.durable.session.TrustedOwner;
import java.sql.Connection;
import java.sql.SQLException;
import java.util.Arrays;
import java.util.Optional;

/** Public claim materials reached through an original member Session, never through a bare CAS root. */
final class PostgresMemoryMaterials {
    private static final String SCHEMA = "cfa.memory-claim/1";

    private PostgresMemoryMaterials() {}

    static Optional<MaterialView> material(Connection c, SessionContractSettings settings,
            PostgresSessionMemory memory, MemoryAuthorization authorization, TrustedOwner owner,
            SessionRef session, String contentRef) throws SQLException {
        owner.require(TrustedOwner.Action.READ);
        String ref = WireScalars.digest(contentRef, "contentRef");
        // Classify only a public claim belonging to this exact member Session. A miss leaves the
        // ordinary Session material path unchanged and, crucially, takes no Memory lock before it.
        var matches = rows(c, "SELECT m.memory_scope_ref FROM cfa_durable_memory_session s "
                + "JOIN cfa_durable_session_head h ON h.scope_id=s.scope_id AND h.session_id=s.session_id "
                + "JOIN cfa_durable_memory_claim m ON m.memory_scope_ref=s.memory_scope_ref "
                + "WHERE h.command_scope_ref=? AND s.session_id=? AND m.material_ref=?",
                session.scope(), session.sessionId(), ref.substring(7));
        if (matches.isEmpty()) return Optional.empty();
        if (matches.size() != 1) throw fail(Reason.INTEGRITY_FAILURE);
        requireRead(owner, authorization);
        var scope = memory.scope(c, owner, session); // Exact original actor bytes and owner membership.
        if (!scope.value().equals(matches.get(0).text("memory_scope_ref"))) throw fail(Reason.INTEGRITY_FAILURE);
        final PostgresSessionMemory.Locked locked;
        try {
            locked = memory.lock(c, scope); // Replays original receipts, protected roots and dependencies.
        } catch (PostgresSessionMemory.Refused refused) {
            throw PostgresSessionAuthority.memoryFailure(refused, true);
        }
        var canonical = claim(locked.state(), ref);
        byte[] original = PostgresSessionMaterials.read(c, settings, ref, SCHEMA);
        if (!Arrays.equals(canonical.bytes(), original)) throw fail(Reason.INTEGRITY_FAILURE);
        requireRead(owner, authorization);
        return Optional.of(new MaterialView(SCHEMA, ref, original));
    }

    /** Historical disclosure deliberately does not select latest versions or re-authorize their use. */
    static CanonicalMaterial claim(PostgresMemoryState state, String contentRef) {
        var matches = state.claims.values().stream()
                .filter(value -> value.value().version().materialRef().equals(contentRef)).toList();
        if (matches.size() != 1) throw fail(Reason.INTEGRITY_FAILURE);
        var claim = matches.get(0).value();
        var version = claim.version();
        if (!version.claim().scope().equals(state.scope)
                || !state.claims.containsKey(version)) throw fail(Reason.INTEGRITY_FAILURE);
        var canonical = MemoryCodec.claimMaterial(version.claim(), version.revision(), claim.kind(), claim.text(),
                claim.validFrom(), claim.validUntil(), claim.recordedAt(), claim.contribution(), claim.sources());
        if (!canonical.digest().equals(contentRef)) throw fail(Reason.INTEGRITY_FAILURE);
        return canonical;
    }

    private static void requireRead(TrustedOwner owner, MemoryAuthorization authorization) {
        owner.require(TrustedOwner.Action.READ);
        if (!authorization.permits(owner.actor(), owner.ownerBindingRef(), MemoryAuthorization.Access.READ))
            throw fail(Reason.UNAUTHORIZED);
    }
}
