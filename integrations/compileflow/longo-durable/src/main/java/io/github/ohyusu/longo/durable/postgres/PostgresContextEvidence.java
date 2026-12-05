package io.github.ohyusu.longo.durable.postgres;

import io.github.ohyusu.longo.durable.evidence.*;
import io.github.ohyusu.longo.durable.session.SessionContractSettings;
import java.sql.*;
import java.util.*;

/** Original evidence/receipt store borrowed within the caller's Session transaction. */
final class PostgresContextEvidence implements DurableEvidenceStore {
    private final Connection connection;
    private final SessionContractSettings settings;
    private final String scope;
    private final String ownerKind;
    private final String ownerId;
    private long retainedBytes;

    PostgresContextEvidence(Connection connection, SessionContractSettings settings, String scope,
            String ownerKind, String ownerId) throws SQLException {
        if (connection.getAutoCommit() || connection.isReadOnly())
            throw new IllegalArgumentException("Context evidence requires the caller's writable transaction");
        this.connection = connection; this.settings = settings; this.scope = scope;
        this.ownerKind = ownerKind; this.ownerId = ownerId;
    }

    @Override public void put(String digest, byte[] content) {
        EvidenceDigests.verify(digest, content);
        try { PostgresSessionMaterials.retain(connection, settings, scope, ownerKind, ownerId,
                PostgresMaterialStorage.RUNTIME_SCHEMA, content); retainedBytes=Math.addExact(retainedBytes,content.length); }
        catch (SQLException failure) { throw new IllegalStateException("Context evidence unavailable", failure); }
    }

    long retainedBytes(){return retainedBytes;}

    @Override public byte[] get(String digest) {
        try { return PostgresMaterialStorage.read(connection, settings.storageNamespaceRef(),
                settings.materialProtection(), EvidenceDigests.require(digest), PostgresMaterialStorage.RUNTIME_SCHEMA); }
        catch (SQLException failure) { throw new IllegalStateException("Context evidence unavailable", failure); }
    }

    @Override public Optional<String> receipt(String run, String effect, String operation, String request) {
        EvidenceDigests.require(request);
        try (var query = connection.prepareStatement("SELECT request_digest,result_digest FROM cfa_durable_receipt "
                + "WHERE tenant=? AND run_id=? AND effect_id=? AND operation=?")) {
            query.setString(1, settings.storageNamespaceRef()); query.setString(2, run);
            query.setString(3, effect); query.setString(4, operation);
            try (var rows = query.executeQuery()) {
                if (!rows.next()) return Optional.empty();
                if (!request.equals(rows.getString(1))) throw new IllegalStateException("Original Context request differs");
                String result = EvidenceDigests.require(rows.getString(2));
                if (rows.next()) throw new IllegalStateException("Ambiguous original Context receipt");
                return Optional.of(result);
            }
        } catch (SQLException failure) { throw new IllegalStateException("Context receipt unavailable", failure); }
    }

    @Override public void confirm(String run, String effect, String operation, String request, String result) {
        EvidenceDigests.require(request); EvidenceDigests.require(result);
        try (var query = connection.prepareStatement("INSERT INTO cfa_durable_receipt"
                + "(tenant,run_id,effect_id,operation,request_digest,result_digest) VALUES(?,?,?,?,?,?) "
                + "ON CONFLICT(tenant,run_id,effect_id,operation) DO NOTHING")) {
            query.setString(1, settings.storageNamespaceRef()); query.setString(2, run);
            query.setString(3, effect); query.setString(4, operation); query.setString(5, request); query.setString(6, result);
            query.executeUpdate();
        } catch (SQLException failure) { throw new IllegalStateException("Context receipt unavailable", failure); }
        if (!receipt(run,effect,operation,request).filter(result::equals).isPresent())
            throw new IllegalStateException("Original Context result differs");
    }
}
