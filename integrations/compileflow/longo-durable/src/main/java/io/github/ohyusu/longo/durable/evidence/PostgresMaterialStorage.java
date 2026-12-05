package io.github.ohyusu.longo.durable.evidence;

import io.github.ohyusu.longo.durable.material.MaterialEnvelope;
import io.github.ohyusu.longo.durable.material.MaterialProtection;
import java.sql.Connection;
import java.sql.SQLException;
import java.util.Arrays;
import java.util.Objects;
import java.util.Optional;

/**
 * Original content-addressed store with explicit, immutable namespace format. No key lookup callback.
 * @hidden
 */
public final class PostgresMaterialStorage {
    public static final String RUNTIME_SCHEMA = "cfa.runtime-evidence-block/1";
    public static final String PLAINTEXT = "PLAINTEXT";
    public static final String ENVELOPE = "AEAD_V1";

    private PostgresMaterialStorage() {
    }

    /**
     * Retains exact original bytes with a ten-second query timeout and verifies any existing row.
     *
     * @param c caller-owned connection; this method neither commits nor closes it
     * @param namespace immutable storage namespace for the original material
     * @param protection configured namespace protection, or empty for the declared raw format
     * @param digest lower-case SHA-256 of the exact plaintext, without a prefix
     * @param schema schema bound into the authenticated envelope
     * @param exactBytes original plaintext bytes copied before hashing and storage
     * @throws SQLException if namespace or content storage cannot be read or written
     */
    public static void put(Connection c, String namespace, Optional<MaterialProtection> protection, String digest,
            String schema, byte[] exactBytes) throws SQLException {
        put(c, namespace, protection, digest, schema, exactBytes, 10);
    }

    /**
     * Claims the immutable namespace format and retains exact bytes under their content digest.
     * An existing row must decode to those same bytes; conflicts are never overwritten.
     *
     * @param c caller-owned connection; this method neither commits nor closes it
     * @param namespace immutable storage namespace for the original material
     * @param protection configured namespace protection, or empty for the declared raw format
     * @param digest lower-case SHA-256 of the exact plaintext, without a prefix
     * @param schema schema bound into the authenticated envelope
     * @param exactBytes original plaintext bytes copied before hashing and storage
     * @param timeoutSeconds timeout for each database statement, from 1 through 300 seconds
     * @throws SQLException if namespace or content storage cannot be read or written
     * @throws IllegalArgumentException if the timeout is outside its bounds
     * @throws IllegalStateException if the digest, namespace identity, storage format or retained bytes differ
     */
    public static void put(Connection c, String namespace, Optional<MaterialProtection> protection, String digest,
            String schema, byte[] exactBytes, int timeoutSeconds) throws SQLException {
        timeout(timeoutSeconds);
        if (exactBytes.length > MaterialEnvelope.MAX_PLAINTEXT_BYTES) {
            throw invalid("Material exceeds plaintext bounds");
        }
        byte[] bytes = exactBytes.clone();
        EvidenceDigests.verify(digest, bytes);
        Objects.requireNonNull(schema, "schema");
        claimNamespace(c, namespace, protection, timeoutSeconds);
        byte[] stored =
                protection
            .map(p -> MaterialEnvelope.seal(bytes, schema, p.identity(), p.writeKey()))
            .orElse(bytes);
        try (var s = c.prepareStatement(
                "INSERT INTO cfa_durable_content(tenant,digest,content,storage_format,plaintext_schema) "
                + "VALUES(?,?,?,?,?) ON CONFLICT DO NOTHING")) {
            s.setQueryTimeout(timeoutSeconds);
            s.setString(1, namespace);
            s.setString(2, digest);
            s.setBytes(3, stored);
            s.setString(4, protection.isPresent() ? ENVELOPE : PLAINTEXT);
            s.setString(5, protection.isPresent() ? schema : null);
            s.executeUpdate();
        }
        if (!Arrays.equals(bytes, read(c, namespace, protection, digest, schema, timeoutSeconds))) {
            throw invalid("Conflicting original material bytes");
        }
    }

    /**
     * Reads and verifies original material with a ten-second query timeout.
     *
     * @param c caller-owned connection; this method does not close it
     * @param namespace storage namespace containing the original material
     * @param protection configured namespace protection, or empty for the declared raw format
     * @param digest lower-case plaintext SHA-256 to resolve, without a prefix
     * @param expectedSchema expected schema authenticated by an encrypted envelope
     * @return detached original plaintext bytes
     * @throws SQLException if the original row cannot be queried
     */
    public static byte[] read(Connection c, String namespace, Optional<MaterialProtection> protection, String digest,
            String expectedSchema) throws SQLException {
        return read(c, namespace, protection, digest, expectedSchema, 10);
    }

    /**
     * Reads one original CAS row and verifies its format, identity and plaintext digest.
     *
     * @param c caller-owned connection; this method does not close it
     * @param namespace storage namespace containing the original material
     * @param protection configured namespace protection, or empty for the declared raw format
     * @param digest lower-case plaintext SHA-256 to resolve, without a prefix
     * @param expectedSchema expected schema authenticated by an encrypted envelope
     * @param timeoutSeconds timeout for the query, from 1 through 300 seconds
     * @return detached original plaintext bytes
     * @throws SQLException if the original row cannot be queried
     * @throws IllegalArgumentException if the timeout is outside its bounds
     * @throws IllegalStateException if the original is absent or fails format, identity or integrity checks
     */
    public static byte[] read(Connection c, String namespace, Optional<MaterialProtection> protection, String digest,
            String expectedSchema, int timeoutSeconds) throws SQLException {
        timeout(timeoutSeconds);
        EvidenceDigests.require(digest);
        Objects.requireNonNull(expectedSchema, "expectedSchema");
        checkIdentity(namespace, protection);
        try (var s = c.prepareStatement(
                "SELECT content,storage_format,plaintext_schema FROM cfa_durable_content WHERE tenant=? AND digest=?")) {
            s.setQueryTimeout(timeoutSeconds);
            s.setString(1, namespace);
            s.setString(2, digest);
            try (var r = s.executeQuery()) {
                if (!r.next()) {
                    throw invalid("Required original material is unavailable");
                }
                return decodeStored(namespace, protection, digest, expectedSchema,
                        r.getBytes(1), r.getString(2), r.getString(3));
            }
        }
    }

    /**
     * Decodes one projected original CAS row. Joined evidence reads use the same format, identity,
     * digest and AEAD checks as an individual lookup; this method grants no owner or execution authority.
     *
     * @param namespace namespace from which the row was selected
     * @param protection configured protection for that exact namespace, or empty for raw storage
     * @param digest expected plaintext SHA-256 without a prefix
     * @param expectedSchema expected schema authenticated by an encrypted envelope
     * @param stored exact retained row bytes, copied before decoding
     * @param format retained storage-format discriminator
     * @param plaintextSchema retained envelope schema, unused for the raw format
     * @return detached plaintext verified against the original digest and configured protection
     */
    public static byte[] decodeStored(String namespace, Optional<MaterialProtection> protection, String digest,
            String expectedSchema, byte[] stored, String format, String plaintextSchema) {
        EvidenceDigests.require(digest);
        Objects.requireNonNull(expectedSchema, "expectedSchema");
        checkIdentity(namespace, protection);
        byte[] bytes = Objects.requireNonNull(stored, "stored").clone();
        if (protection.isEmpty()) {
            if (ENVELOPE.equals(format)) {
                throw invalid("Encrypted material requires configured protection");
            }
            if (!PLAINTEXT.equals(format) || plaintextSchema != null) {
                throw invalid("Invalid plaintext material storage format");
            }
            EvidenceDigests.verify(digest, bytes);
            return bytes;
        }
        if (!ENVELOPE.equals(format)) {
            throw invalid("Encrypted storage requires an authenticated material envelope");
        }
        if (!expectedSchema.equals(plaintextSchema)) {
            throw invalid("Material plaintext schema differs");
        }
        var p = protection.orElseThrow();
        return MaterialEnvelope.open(bytes, p.identity(), "sha256:" + digest, expectedSchema, p.readKeys());
    }

    private static void checkIdentity(String namespace, Optional<MaterialProtection> protection) {
        Objects.requireNonNull(protection, "protection");
        if (protection.isPresent() && !namespace.equals(protection.orElseThrow().identity().storageNamespaceRef())) {
            throw invalid("Storage namespace differs from protection identity");
        }
    }

    private static void claimNamespace(Connection c, String namespace, Optional<MaterialProtection> protection,
            int timeoutSeconds) throws SQLException {
        checkIdentity(namespace, protection);
        String format = protection.isPresent() ? ENVELOPE : PLAINTEXT;
        var context = protection.map(p -> p.identity().scopeContext());
        try (var s = c.prepareStatement(
                "INSERT INTO cfa_material_storage_namespace(tenant,storage_format,authority_id,tenant_id,"
                + "application_id) VALUES(?,?,?,?,?) ON CONFLICT DO NOTHING")) {
            s.setQueryTimeout(timeoutSeconds);
            s.setString(1, namespace);
            s.setString(2, format);
            s.setString(3, context.map(v -> v.authorityId()).orElse(null));
            s.setString(4, context.map(v -> v.tenantId()).orElse(null));
            s.setString(5, context.map(v -> v.applicationId()).orElse(null));
            s.executeUpdate();
        }
        try (var s = c.prepareStatement(
                "SELECT storage_format,authority_id,tenant_id,application_id FROM cfa_material_storage_namespace WHERE tenant=?")) {
            s.setQueryTimeout(timeoutSeconds);
            s.setString(1, namespace);
            try (var r = s.executeQuery()) {
                if (!r.next() || !format.equals(r.getString(1))
                        || !Objects.equals(context.map(v -> v.authorityId()).orElse(null), r.getString(2))
                        || !Objects.equals(context.map(v -> v.tenantId()).orElse(null), r.getString(3))
                        || !Objects.equals(context.map(v -> v.applicationId()).orElse(null), r.getString(4))) {
                    throw invalid("Storage namespace format or domain cannot be changed");
                }
            }
        }
    }

    private static void timeout(int value) {
        if (value < 1 || value > 300) {
            throw new IllegalArgumentException("Query timeout must be between 1 and 300 seconds");
        }
    }

    private static IllegalStateException invalid(String message) {
        return new IllegalStateException(message);
    }
}
