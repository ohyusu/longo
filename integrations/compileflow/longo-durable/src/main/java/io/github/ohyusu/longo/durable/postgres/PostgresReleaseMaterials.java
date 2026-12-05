package io.github.ohyusu.longo.durable.postgres;

import io.github.ohyusu.longo.api.session.SessionRef;
import io.github.ohyusu.longo.api.session.TurnRef;
import io.github.ohyusu.longo.api.wire.WireScalars;
import io.github.ohyusu.longo.durable.material.ReleaseManifest;
import io.github.ohyusu.longo.durable.session.SessionAuthorityException;
import io.github.ohyusu.longo.durable.session.SessionContractSettings;
import java.sql.Connection;
import java.sql.SQLException;
import java.util.Objects;

/** Current Release grammar under the original owner root, never arbitrary CAS schema discovery. */
final class PostgresReleaseMaterials {
    static ReleaseManifest readSession(Connection connection, SessionContractSettings settings, SessionRef owner,
            String releaseRef) throws SQLException {
        Objects.requireNonNull(owner);
        return read(connection, settings, owner.scope(), "SESSION", owner.sessionId(), releaseRef);
    }

    static ReleaseManifest readTurn(Connection connection, SessionContractSettings settings, TurnRef owner,
            String releaseRef) throws SQLException {
        Objects.requireNonNull(owner);
        return read(connection, settings, owner.sessionRef().scope(), "TURN", owner.turnId(), releaseRef);
    }

    private static ReleaseManifest read(Connection connection, SessionContractSettings settings, String scope,
            String kind, String id, String ref) throws SQLException {
        WireScalars.digest(ref, "releaseRef");
        String schema;
        try (var query = connection.prepareStatement(
                "SELECT schema_id FROM cfa_durable_material_root WHERE scope_ref=? AND owner_kind=? "
                + "AND owner_id=? AND tenant=? AND digest=?")) {
            query.setQueryTimeout(10);
            query.setString(1, scope); query.setString(2, kind); query.setString(3, id);
            query.setString(4, settings.storageNamespaceRef()); query.setString(5, ref.substring(7));
            try (var rows = query.executeQuery()) {
                if (!rows.next()) throw failure();
                schema = rows.getString(1);
                if (rows.next() || !ReleaseManifest.SCHEMA.equals(schema)) {
                    throw failure();
                }
            }
        }
        byte[] bytes = PostgresSessionMaterials.read(connection, settings, ref, schema);
        ReleaseManifest release = ReleaseManifest.read(bytes, ref);
        if (!schema.equals(release.schema())) throw failure();
        return release;
    }

    private static SessionAuthorityException failure() {
        return new SessionAuthorityException(SessionAuthorityException.Reason.INTEGRITY_FAILURE);
    }
    private PostgresReleaseMaterials() {}
}
