package io.github.ohyusu.longo.durable.postgres;

import io.github.ohyusu.longo.api.session.SessionRef;
import io.github.ohyusu.longo.durable.material.ExecutionRegistration;
import io.github.ohyusu.longo.durable.material.MaterialEnvelope;
import io.github.ohyusu.longo.durable.material.MaterialProtection;
import io.github.ohyusu.longo.durable.material.ReleaseManifest;
import io.github.ohyusu.longo.durable.material.ScopeContext;
import io.github.ohyusu.longo.durable.session.*;
import io.github.ohyusu.longo.protocol.decode.ProfileReaderV1;
import java.lang.reflect.InvocationHandler;
import java.lang.reflect.Proxy;
import java.sql.*;
import java.util.*;
import javax.crypto.spec.SecretKeySpec;
import org.junit.jupiter.api.Test;
import static org.junit.jupiter.api.Assertions.*;

/** Production owner-root and authenticated storage reads under controlled JDBC, not a PG concurrency test. */
class PostgresRegistrationMaterialsTest {
    private static final SessionRef SESSION = SessionRef.of("scope", "session");
    private static final String NAMESPACE = "registration-materials";

    @Test
    void readsCurrentRouteVariantsOnlyFromTheExactOriginalSessionRoot() throws Exception {
        for (String fixture : List.of("registration", "workspace-mutation-v2")) {
            var registration = ExecutionRegistration.read(resource("execution-registration/" + fixture + ".json"));
            var db = new Database(registration, Optional.empty());
            assertArrayEquals(registration.bytes(), PostgresSessionBindings.readRegistration(
                    db.connection(), settings(Optional.empty()), SESSION, registration.digest()).bytes());
            assertEquals(1, db.contentReads);
            for (SessionRef other : List.of(SessionRef.of("other", "session"), SessionRef.of("scope", "other"))) {
                assertThrows(SessionAuthorityException.class, () -> PostgresSessionBindings.readRegistration(
                        db.connection(), settings(Optional.empty()), other, registration.digest()));
            }
            assertEquals(1, db.contentReads);
        }
    }

    @Test
    void missingDuplicateUnsupportedRootsAndDifferentContentAreRejected() throws Exception {
        var registration = ExecutionRegistration.read(resource("execution-registration/workspace-mutation-v2.json"));
        var db = new Database(registration, Optional.empty());
        var settings = settings(Optional.empty());
        for (var roots : List.of(List.<String>of(), List.of(registration.schema(), registration.schema()),
                List.of("cfa.execution-registration/2"), List.of("cfa.execution-registration/3"))) {
            db.schemas = roots;
            assertThrows(SessionAuthorityException.class, () -> PostgresSessionBindings.readRegistration(
                    db.connection(), settings, SESSION, registration.digest()));
            assertEquals(0, db.contentReads);
        }
        db.schemas = List.of(ExecutionRegistration.SCHEMA);
        db.stored[db.stored.length - 1] ^= 1;
        assertThrows(IllegalStateException.class, () -> PostgresSessionBindings.readRegistration(
                db.connection(), settings, SESSION, registration.digest()));
        assertEquals(1, db.contentReads);
    }

    @Test
    void currentRootDoesNotBypassAuthenticatedSchemaOrDigest() throws Exception {
        var registration = ExecutionRegistration.read(resource("execution-registration/workspace-mutation-v2.json"));
        var key = new MaterialEnvelope.KeyMaterial("key-authority", "key1", new SecretKeySpec(new byte[32], "AES"));
        var protection = new MaterialProtection(new MaterialEnvelope.StorageIdentity(NAMESPACE,
                new ScopeContext("authority", "tenant", "app")), key, MaterialEnvelope.KeyRing.of(key));
        var db = new Database(registration, Optional.of(protection));
        var settings = settings(Optional.of(protection));
        assertEquals(registration.digest(), PostgresSessionBindings.readRegistration(
                db.connection(), settings, SESSION, registration.digest()).digest());
        db.plaintextSchema = "cfa.execution-registration/2";
        assertThrows(IllegalStateException.class, () -> PostgresSessionBindings.readRegistration(
                db.connection(), settings, SESSION, registration.digest()));
        db.plaintextSchema = registration.schema();
        db.stored[db.stored.length - 1] ^= 1;
        assertThrows(IllegalArgumentException.class, () -> PostgresSessionBindings.readRegistration(
                db.connection(), settings, SESSION, registration.digest()));
    }

    private static SessionContractSettings settings(Optional<MaterialProtection> protection) throws Exception {
        var profile = ProfileReaderV1.readEffective(resource("material-v2/readonly-profile.json"), 1_048_576);
        var release = ReleaseManifest.read(resource("material-v2/release.json"));
        return new SessionContractSettings(profile, release.digest(), NAMESPACE, 1, 1, 1, ref -> Optional.empty(),
                (actor, owner, action) -> false, InteractionAuthorization.DENY, InteractionMaterialResolver.UNAVAILABLE,
                protection);
    }

    private static byte[] resource(String path) throws Exception {
        try (var input = PostgresRegistrationMaterialsTest.class.getResourceAsStream("/" + path)) {
            return Objects.requireNonNull(input, path).readAllBytes();
        }
    }

    private static final class Database {
        final ExecutionRegistration registration;
        final String format;
        String plaintextSchema;
        List<String> schemas;
        byte[] stored;
        int contentReads;

        Database(ExecutionRegistration registration, Optional<MaterialProtection> protection) {
            this.registration = registration;
            schemas = List.of(registration.schema());
            plaintextSchema = protection.isPresent() ? registration.schema() : null;
            stored = protection.map(p -> MaterialEnvelope.seal(registration.bytes(), registration.schema(),
                    p.identity(), p.writeKey())).orElseGet(registration::bytes);
            format = protection.isPresent() ? "AEAD_V1" : "PLAINTEXT";
        }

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
                if (method.getName().equals("setString")) {
                    parameters.put((Integer) arguments[0], arguments[1]);
                    return null;
                }
                if (method.getName().equals("setQueryTimeout") || method.getName().equals("close")) return null;
                if (!method.getName().equals("executeQuery")) throw new AssertionError(method.getName());
                List<Object[]> values;
                if (sql.startsWith("SELECT schema_id FROM")) {
                    assertTrue(sql.contains("owner_kind='SESSION'"));
                    boolean exact = Objects.equals(parameters.get(1), SESSION.scope())
                            && Objects.equals(parameters.get(2), SESSION.sessionId())
                            && Objects.equals(parameters.get(3), NAMESPACE)
                            && Objects.equals(parameters.get(4), registration.digest().substring(7));
                    values = exact ? schemas.stream().map(schema -> new Object[]{schema}).toList() : List.of();
                } else if (sql.startsWith("SELECT content,storage_format,plaintext_schema")) {
                    assertEquals(NAMESPACE, parameters.get(1));
                    assertEquals(registration.digest().substring(7), parameters.get(2));
                    contentReads++;
                    values = Collections.singletonList(new Object[]{stored, format, plaintextSchema});
                } else throw new AssertionError(sql);
                int[] index = {-1};
                return proxy(ResultSet.class, (r, operation, args) -> switch (operation.getName()) {
                    case "next" -> ++index[0] < values.size();
                    case "getString", "getBytes" -> values.get(index[0])[(Integer) args[0] - 1];
                    case "close" -> null;
                    default -> throw new AssertionError(operation.getName());
                });
            });
        }
    }

    @SuppressWarnings("unchecked")
    private static <T> T proxy(Class<T> type, InvocationHandler handler) {
        return (T) Proxy.newProxyInstance(type.getClassLoader(), new Class<?>[]{type}, handler);
    }
}
