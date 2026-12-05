package io.github.ohyusu.longo.durable.postgres;

import io.github.ohyusu.longo.durable.evidence.EvidenceDigests;
import io.github.ohyusu.longo.durable.evidence.PostgresMaterialStorage;
import io.github.ohyusu.longo.durable.material.MaterialProtection;
import io.github.ohyusu.longo.durable.session.SessionContractSettings;
import io.github.ohyusu.longo.api.wire.WireScalars;
import io.github.ohyusu.longo.durable.session.SessionAuthorityException;
import java.nio.charset.StandardCharsets;
import java.sql.Connection;
import java.sql.SQLException;
import java.util.*;

/**
 * Exact byte retention and first-party evidence encoding; no execution or GC authority.
 */
public final class PostgresSessionMaterials {
    private PostgresSessionMaterials() {
    }

    /**
     * Reads exact retained bytes using the contract's namespace and protection policy.
     *
     * @param c borrowed connection; the caller owns transaction and authorization
     * @param settings admitted Session contract storage settings
     * @param ref exact material reference prefixed with {@code sha256:}
     * @param expectedSchema schema the retained material must satisfy
     * @return verified retained plaintext bytes
     * @throws SQLException if the storage read fails
     */
    public static byte[] read(Connection c, SessionContractSettings settings, String ref, String expectedSchema)
            throws SQLException {
        return read(c, settings.storageNamespaceRef(), settings.materialProtection(), ref, expectedSchema);
    }

    /**
     * Reads and verifies material within the explicitly selected storage namespace.
     *
     * @param c borrowed connection; the caller owns transaction and authorization
     * @param namespace exact material storage namespace
     * @param protection protection policy required to decode retained material, if configured
     * @param ref exact material reference prefixed with {@code sha256:}
     * @param expectedSchema schema the retained material must satisfy
     * @return verified retained plaintext bytes
     * @throws SQLException if the storage read fails
     */
    public static byte[] read(Connection c, String namespace, Optional<MaterialProtection> protection, String ref,
            String expectedSchema) throws SQLException {
        return PostgresMaterialStorage.read(c, namespace, protection,
                WireScalars.digest(ref, "materialRef").substring(7), expectedSchema);
    }

    /**
     * Retains exact bytes and their owner root within the caller's transaction.
     *
     * @param c borrowed connection; this method does not commit it
     * @param settings admitted Session contract storage settings
     * @param scope exact authority scope of the retention root
     * @param ownerKind kind of the object retaining the material
     * @param ownerId identity of that retaining object
     * @param schema schema identity of the retained bytes
     * @param bytes plaintext payload of at most 16 MiB; only opaque-bytes/v1 may be empty
     * @return digest reference prefixed with {@code sha256:}
     * @throws SQLException if material or root storage fails
     */
    public static String retain(Connection c, SessionContractSettings settings, String scope, String ownerKind,
            String ownerId, String schema, byte[] bytes) throws SQLException {
        return retain(c, settings.storageNamespaceRef(), settings.materialProtection(), scope, ownerKind, ownerId,
                schema, bytes);
    }

    private static String retain(Connection c, String namespace, Optional<MaterialProtection> protection, String scope,
            String ownerKind, String ownerId, String schema, byte[] bytes) throws SQLException {
        if ((bytes.length == 0 && !"opaque-bytes/v1".equals(schema)) || bytes.length > 16 * 1024 * 1024) {
            throw failure();
        }
        String digest = EvidenceDigests.sha256(bytes);
        PostgresMaterialStorage.put(c, namespace, protection, digest, schema, bytes);
        try (var s = c.prepareStatement(
                "INSERT INTO cfa_durable_material_root(scope_ref,owner_kind,owner_id,tenant,digest,schema_"
                + "id) VALUES(?,?,?,?,?,?) ON CONFLICT DO NOTHING")) {
            s.setString(1, scope);
            s.setString(2, ownerKind);
            s.setString(3, ownerId);
            s.setString(4, namespace);
            s.setString(5, digest);
            s.setString(6, schema);
            s.executeUpdate();
        }
        return "sha256:" + digest;
    }

    /**
     * D2 evidence fields use strings for all wide integers; no arbitrary numeric JSON is accepted.
     */
    static byte[] canonical(Object value) {
        StringBuilder out = new StringBuilder();
        append(out, value);
        return out.toString().getBytes(StandardCharsets.UTF_8);
    }

    private static void append(StringBuilder out, Object value) {
        if (value instanceof String text) {
            out.append('"');
            for (int i = 0; i < text.length(); i++) {
                char ch = text.charAt(i);
                switch (ch) {
                    case '"' -> out.append("\\\"");
                    case '\\' -> out.append("\\\\");
                    case '\b' -> out.append("\\b");
                    case '\f' -> out.append("\\f");
                    case '\n' -> out.append("\\n");
                    case '\r' -> out.append("\\r");
                    case '\t' -> out.append("\\t");
                    default -> {
                        if (ch < 0x20) {
                            out.append("\\u");
                            String hex = Integer.toHexString(ch);
                            out.append("0".repeat(4 - hex.length())).append(hex);
                        } else {
                            if (Character.isHighSurrogate(ch)) {
                                if (i + 1 >= text.length() || !Character.isLowSurrogate(text.charAt(i + 1))) {
                                    throw failure();
                                }
                                out.append(ch).append(text.charAt(++i));
                            } else if (Character.isLowSurrogate(ch)) {
                                throw failure();
                            } else {
                                out.append(ch);
                            }
                        }
                    }
                }
            }
            out.append('"');
        } else if (value instanceof Boolean flag) {
            out.append(flag);
        } else if (value instanceof Map<?, ?> map) {
            out.append('{');
            boolean first = true;
            TreeMap<String, Object> sorted = new TreeMap<>();
            for (var e : map.entrySet()) {
                if (!(e.getKey() instanceof String key)) {
                    throw failure();
                }
                sorted.put(key, e.getValue());
            }
            for (var e : sorted.entrySet()) {
                if (!first) {
                    out.append(',');
                }
                first = false;
                append(out, e.getKey());
                out.append(':');
                append(out, e.getValue());
            }
            out.append('}');
        } else if (value instanceof List<?> list) {
            out.append('[');
            for (int i = 0; i < list.size(); i++) {
                if (i > 0) {
                    out.append(',');
                }
                append(out, list.get(i));
            }
            out.append(']');
        } else {
            throw failure();
        }
    }

    static SessionAuthorityException failure() {
        return new SessionAuthorityException(SessionAuthorityException.Reason.INTEGRITY_FAILURE);
    }
}
