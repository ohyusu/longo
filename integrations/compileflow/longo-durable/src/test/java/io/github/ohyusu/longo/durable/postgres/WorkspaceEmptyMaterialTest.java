package io.github.ohyusu.longo.durable.postgres;

import io.github.ohyusu.longo.durable.material.*;
import io.github.ohyusu.longo.durable.session.*;
import io.github.ohyusu.longo.protocol.decode.ProfileReaderV1;
import java.lang.reflect.*;
import java.sql.*;
import java.util.*;
import javax.crypto.spec.SecretKeySpec;
import org.junit.jupiter.api.Test;
import static org.junit.jupiter.api.Assertions.*;

/** Exercises actual material retention, authenticated CAS readback and root creation with controlled JDBC. */
class WorkspaceEmptyMaterialTest {
    private static final String RAW = "opaque-bytes/v1";
    private static final String NAMESPACE = "workspace-empty";

    @Test void emptyFilesRoundTripThroughRawAndProtectedStorageWithOriginalRoots() throws Exception {
        var key = new MaterialEnvelope.KeyMaterial("authority", "key", new SecretKeySpec(new byte[32], "AES"));
        var protection = new MaterialProtection(new MaterialEnvelope.StorageIdentity(NAMESPACE,
                new ScopeContext("authority", "tenant", "app")), key, MaterialEnvelope.KeyRing.of(key));
        for (var configured : List.of(Optional.<MaterialProtection>empty(), Optional.of(protection))) {
            var database = new Database();
            var settings = settings(configured);
            var block = new ManagedMaterialBundle.MaterialBlock(RAW, new byte[0]);
            String digest = PostgresSessionMaterials.retain(database.connection(), settings, "scope", "TURN", "turn", RAW, block.bytes);
            assertEquals(block.digest(), digest);
            assertArrayEquals(new byte[0], PostgresSessionMaterials.read(database.connection(), settings, digest, RAW));
            assertEquals(List.of("scope", "TURN", "turn", NAMESPACE, digest.substring(7), RAW), database.root);
            if (configured.isPresent()) assertTrue(database.stored.length > 0);
        }
    }

    @Test void emptyTypedMaterialFailsBeforeStorageOrRootMutation() throws Exception {
        var database = new Database();
        assertThrows(IllegalStateException.class, () -> new ManagedMaterialBundle.MaterialBlock(PreparedWorkspaceMutation.SCHEMA, new byte[0]));
        assertThrows(RuntimeException.class, () -> PostgresSessionMaterials.retain(database.connection(), settings(Optional.empty()),
                "scope", "TURN", "turn", PreparedWorkspaceMutation.SCHEMA, new byte[0]));
        assertNull(database.stored);
        assertNull(database.root);
    }

    private static SessionContractSettings settings(Optional<MaterialProtection> protection) throws Exception {
        byte[] profileBytes;
        try (var stream = WorkspaceEmptyMaterialTest.class.getResourceAsStream("/material-v2/readonly-profile.json")) {
            profileBytes = Objects.requireNonNull(stream).readAllBytes();
        }
        return new SessionContractSettings(ProfileReaderV1.readEffective(profileBytes, 1_048_576), "sha256:" + "a".repeat(64),
                NAMESPACE, 1, 1, 1, ref -> Optional.empty(), (actor, owner, action) -> false, InteractionAuthorization.DENY,
                InteractionMaterialResolver.UNAVAILABLE, protection);
    }

    private static final class Database {
        byte[] stored;
        String format, schema, digest;
        List<Object> root;
        Object[] namespace;
        Connection connection() {
            return proxy(Connection.class, (p, method, arguments) -> {
                if (method.getName().equals("prepareStatement")) return statement((String) arguments[0]);
                if (method.getName().equals("close")) return null;
                throw new AssertionError(method.getName());
            });
        }
        PreparedStatement statement(String sql) {
            var parameters = new HashMap<Integer, Object>();
            return proxy(PreparedStatement.class, (p, method, arguments) -> {
                if (method.getName().equals("setString") || method.getName().equals("setBytes")) {
                    parameters.put((Integer) arguments[0], arguments[1]); return null;
                }
                if (method.getName().equals("setQueryTimeout") || method.getName().equals("close")) return null;
                if (method.getName().equals("executeUpdate")) {
                    if (sql.startsWith("INSERT INTO cfa_material_storage_namespace")) {
                        namespace = new Object[]{parameters.get(2), parameters.get(3), parameters.get(4), parameters.get(5)};
                    } else if (sql.startsWith("INSERT INTO cfa_durable_content")) {
                        assertEquals(NAMESPACE, parameters.get(1)); digest = (String) parameters.get(2);
                        stored = ((byte[]) parameters.get(3)).clone(); format = (String) parameters.get(4); schema = (String) parameters.get(5);
                    } else if (sql.startsWith("INSERT INTO cfa_durable_material_root"))
                        root = java.util.stream.IntStream.rangeClosed(1, 6).mapToObj(parameters::get).toList();
                    else throw new AssertionError(sql);
                    return 1;
                }
                if (!method.getName().equals("executeQuery")) throw new AssertionError(sql + ":" + method.getName());
                assertEquals(NAMESPACE, parameters.get(1));
                Object[] row;
                if (sql.startsWith("SELECT storage_format,authority_id,tenant_id,application_id")) row = namespace;
                else if (sql.startsWith("SELECT content,storage_format,plaintext_schema")) {
                    assertEquals(digest, parameters.get(2)); row = new Object[]{stored, format, schema};
                } else throw new AssertionError(sql);
                int[] index = {-1};
                return proxy(ResultSet.class, (q, operation, args) -> switch (operation.getName()) {
                    case "next" -> ++index[0] == 0;
                    case "getString", "getBytes" -> row[(Integer) args[0] - 1];
                    case "close" -> null;
                    default -> throw new AssertionError(operation.getName());
                });
            });
        }
    }
    @SuppressWarnings("unchecked") private static <T> T proxy(Class<T> type, InvocationHandler handler) {
        return (T) Proxy.newProxyInstance(type.getClassLoader(), new Class<?>[]{type}, handler);
    }
}
