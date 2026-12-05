package io.github.ohyusu.longo.durable.business;

import io.github.ohyusu.longo.durable.material.MaterialEnvelope;
import io.github.ohyusu.longo.durable.material.MaterialProtection;
import io.github.ohyusu.longo.durable.material.ScopeContext;
import java.lang.reflect.InvocationHandler;
import java.lang.reflect.Proxy;
import java.nio.charset.StandardCharsets;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.util.*;
import java.util.regex.Pattern;
import javax.crypto.spec.SecretKeySpec;
import javax.sql.DataSource;
import org.junit.jupiter.api.Test;
import static org.junit.jupiter.api.Assertions.*;

/**
 * Runs the public Managed verifier against a closed catalog double, without a database.
 * Base table columns, function bodies and trigger declarations come from the retained migration.
 * These replacements are legal PostgreSQL DDL; this test observes their catalog properties,
 * not execution of their DDL or of a refund transaction:
 *
 * <pre>
 * CREATE OR REPLACE TRIGGER immutable_receipt BEFORE UPDATE OR DELETE
 * ON cfa_refund.refund_receipt FOR EACH ROW WHEN (false)
 * EXECUTE FUNCTION cfa_refund.guard_receipt();
 *
 * CREATE OR REPLACE TRIGGER immutable_receipt BEFORE UPDATE OF state OR DELETE
 * ON cfa_refund.refund_receipt FOR EACH ROW
 * EXECUTE FUNCTION cfa_refund.guard_receipt();
 *
 * CREATE SCHEMA restored_guard AUTHORIZATION refund_owner;
 * CREATE FUNCTION restored_guard.guard_receipt() RETURNS trigger LANGUAGE plpgsql
 * AS $$ BEGIN RETURN NEW; END; $$;
 * CREATE OR REPLACE TRIGGER immutable_receipt BEFORE UPDATE OR DELETE
 * ON cfa_refund.refund_receipt FOR EACH ROW
 * EXECUTE FUNCTION restored_guard.guard_receipt();
 * </pre>
 *
 * PostgreSQL 17 catalog-pg-trigger documents tgfoid, tgqual and tgattr independently;
 * sql-createtrigger documents WHEN and UPDATE OF, including multiple trigger events.
 * The alternate schema/function are owner-controlled, SECURITY INVOKER, with no runtime CREATE.
 */
class PostgresRefundTriggerAssemblyTest {
    private static final ScopeContext DOMAIN = new ScopeContext("target", "tenant", "application");
    private static final PostgresRefundDeployment.Roles ROLES =
            new PostgresRefundDeployment.Roles("refund_owner", "refund_broker", "cfa_source", "workload");
    private static final PostgresRefundDeployment.Binding BINDING =
            new PostgresRefundDeployment.Binding("refund_db", ROLES);
    private static final long OWNER = 100, BROKER = 101, SOURCE = 102, WORKLOAD = 103, DATABASE_OWNER = 9;
    private static final String SCHEMA = "cfa_refund";
    private static final String MIGRATION =
            "/db/longo-refund/postgres/V1__exact_refund_authority.sql";

    @Test void migratedTriggersPassThePublicReadOnlyVerifier() throws Exception {
        var fixture = new Fixture(Change.NONE);
        assertDoesNotThrow(fixture::verify);
        assertEquals(1, fixture.triggerReads);
        assertEquals(1, fixture.businessDomainReads);
        assertEquals(1, fixture.target.rollbacks);
        assertFalse(fixture.target.aborted);
        assertFalse(fixture.source.aborted);
        fixture.assertReleased();
    }

    @Test void whenFalseCannotQualifyAnImmutableReceiptTrigger() throws Exception {
        rejects(Change.WHEN_FALSE);
    }

    @Test void updateOfStateCannotQualifyTheAllColumnReceiptGuard() throws Exception {
        rejects(Change.UPDATE_OF_STATE);
    }

    @Test void aSameNamedFunctionInAnotherSchemaCannotQualify() throws Exception {
        rejects(Change.OTHER_SCHEMA);
    }

    private static void rejects(Change change) throws Exception {
        var fixture = new Fixture(change);
        var rejected = assertThrows(IllegalStateException.class, fixture::verify);
        assertEquals("Refund database deployment rejected: TARGET_OBJECT_CONTRACT", rejected.getMessage());
        assertEquals(1, fixture.triggerReads);
        assertEquals(0, fixture.businessDomainReads);
        assertTrue(fixture.target.aborted);
        assertTrue(fixture.source.aborted);
        fixture.assertReleased();
    }

    private enum Change { NONE, WHEN_FALSE, UPDATE_OF_STATE, OTHER_SCHEMA }
    private record Function(long oid, String schema, String name, String body) {}
    private record Trigger(String name, String table, long functionOid, int type, boolean deferred,
            String when, List<Integer> updateColumns) {}

    private static final class Fixture {
        final Map<String, List<String>> columns = new LinkedHashMap<>();
        final Map<Long, String> tables = new LinkedHashMap<>();
        final Map<Long, Function> functions = new LinkedHashMap<>();
        final List<Trigger> triggers = new ArrayList<>();
        final Endpoint target = new Endpoint(this, false), source = new Endpoint(this, true);
        int triggerReads, businessDomainReads, writes;

        Fixture(Change change) throws Exception {
            String migration;
            try (var input = Objects.requireNonNull(getClass().getResourceAsStream(MIGRATION))) {
                migration = new String(input.readAllBytes(), StandardCharsets.UTF_8);
            }
            var table = Pattern.compile("(?ms)^CREATE TABLE cfa_refund\\.([a-z_]+) \\(\\n(.*?)^\\);")
                    .matcher(migration);
            while (table.find()) {
                var names = new ArrayList<String>();
                var column = Pattern.compile("(?m)^    ([a-z_]+) (?:cfa_refund\\.[a-z_]+|text|bigint|boolean|timestamptz\\(6\\)|bytea)(?:\\s|[,]).*$")
                        .matcher(table.group(2));
                while (column.find()) names.add(column.group(1));
                columns.put(table.group(1), List.copyOf(names));
                tables.put(300L + tables.size(), table.group(1));
            }
            assertEquals(7, tables.size());
            assertEquals(18, columns.get("refund_receipt").size());
            assertEquals(10, columns.get("refund_receipt").indexOf("state") + 1);

            var function = Pattern.compile("(?s)CREATE FUNCTION cfa_refund\\.([a-z_]+)\\(\\) RETURNS trigger LANGUAGE plpgsql AS \\$\\$(.*?)\\$\\$;")
                    .matcher(migration);
            while (function.find()) {
                long oid = 500L + functions.size();
                functions.put(oid, new Function(oid, SCHEMA, function.group(1), function.group(2).strip()));
            }
            assertEquals(4, functions.size());
            if (change == Change.OTHER_SCHEMA) {
                functions.put(600L, new Function(600L, "restored_guard", "guard_receipt", "BEGIN RETURN NEW; END;"));
            }
            var trigger = Pattern.compile("(?s)CREATE (CONSTRAINT )?TRIGGER ([a-z_]+) (BEFORE|AFTER) (UPDATE OR DELETE|INSERT OR UPDATE) ON cfa_refund\\.([a-z_]+)\\s+(DEFERRABLE INITIALLY DEFERRED )?FOR EACH ROW EXECUTE FUNCTION cfa_refund\\.([a-z_]+)\\(\\);")
                    .matcher(migration);
            while (trigger.find()) {
                String name = trigger.group(2);
                long oid = functions.values().stream().filter(f -> f.schema.equals(SCHEMA)
                        && f.name.equals(trigger.group(7))).findFirst().orElseThrow().oid;
                int events = trigger.group(4).equals("UPDATE OR DELETE") ? 16 | 8 : 4 | 16;
                int type = 1 | events | (trigger.group(3).equals("BEFORE") ? 2 : 0);
                boolean changed = name.equals("immutable_receipt");
                triggers.add(new Trigger(name, trigger.group(5),
                        changed && change == Change.OTHER_SCHEMA ? 600L : oid, type, trigger.group(6) != null,
                        changed && change == Change.WHEN_FALSE ? "false" : null,
                        changed && change == Change.UPDATE_OF_STATE ? List.of(10) : List.of()));
            }
            assertEquals(5, triggers.size());
        }

        void verify() {
            var key = new MaterialEnvelope.KeyMaterial("test-keys", "1",
                    new SecretKeySpec(new byte[32], "AES"));
            var protection = new MaterialProtection(
                    new MaterialEnvelope.StorageIdentity("target-materials", DOMAIN), key, MaterialEnvelope.KeyRing.of(key));
            var authority = new PostgresRefundAuthority(target.dataSource(), DOMAIN, "account", "cfa",
                    new PostgresRefundAuthority.TargetAccess("orders", "slot", "vault", "logical", "audience"),
                    protection, 1, BINDING);
            authority.verifyManagedDeployment(source.dataSource());
        }

        void assertReleased() {
            assertEquals(1, target.borrows);
            assertEquals(1, source.borrows);
            assertTrue(target.closed);
            assertTrue(source.closed);
            assertEquals(0, writes, "Managed assembly must not mutate business state or install DDL/ACL");
        }

        List<Object[]> query(Endpoint endpoint, String sql, Map<Integer, Object> parameters) {
            if (sql.startsWith("SELECT pg_catalog.current_database()")) {
                String role = endpoint.source ? ROLES.source() : ROLES.broker();
                return rows(row(endpoint.source ? "source_db" : BINDING.database(),
                        role, role, false, DATABASE_OWNER, "origin"));
            }
            if (sql.startsWith("SELECT r.oid::pg_catalog.int8,r.rolcanlogin")) {
                String name = (String) parameters.get(1);
                if (endpoint.source) assertEquals(ROLES.source(), name);
                long oid = name.equals(ROLES.owner()) ? OWNER : name.equals(ROLES.broker()) ? BROKER
                        : name.equals(ROLES.source()) ? SOURCE : name.equals(ROLES.workload()) ? WORKLOAD : -1;
                assertNotEquals(-1, oid);
                return rows(row(oid, oid != OWNER, false, false, false, false, false, false, false, false));
            }
            assertFalse(endpoint.source, "Source is only inspected for its actual login and database identity");
            assertFalse(endpoint.autoCommit);
            assertTrue(endpoint.readOnly);
            assertEquals(Connection.TRANSACTION_REPEATABLE_READ, endpoint.isolation);

            if (sql.startsWith("SELECT oid,nspowner FROM pg_catalog.pg_namespace")) return rows(row(200L, OWNER));
            if (sql.startsWith("SELECT c.relname,c.relkind,c.relowner")) {
                var result = new ArrayList<Object[]>();
                tables.values().forEach(name -> {
                    result.add(row(name, "r", OWNER, false, "p"));
                    result.add(row(name + "_pkey", "i", OWNER, false, "p"));
                });
                return result;
            }
            if (sql.startsWith("SELECT a.attname,a.attisdropped")) {
                return columns.get(parameters.get(1)).stream().map(name -> row(name, false)).toList();
            }
            if (sql.startsWith("SELECT p.proname,p.pronargs")) {
                return functions.values().stream().filter(f -> f.schema.equals(SCHEMA))
                        .map(f -> row(f.name, 0, OWNER, false, "f", f.body, null, true, "plpgsql", false, false)).toList();
            }
            if (sql.startsWith("SELECT t.typname,t.typowner,t.typtype")) {
                var result = new ArrayList<Object[]>();
                var names = new ArrayList<>(tables.values()); names.addAll(List.of("opaque", "digest"));
                for (String name : names) {
                    result.add(row(name, OWNER, name.equals("opaque") || name.equals("digest") ? "d" : "c"));
                    result.add(row("_" + name, OWNER, "b"));
                }
                return result;
            }
            if (sql.startsWith("SELECT g.tgname,")) return triggerRows(sql);
            if (sql.startsWith("SELECT x.grantee") && sql.contains("FROM pg_catalog.pg_database d")) {
                return rows(row(DATABASE_OWNER, "CONNECT", false), row(DATABASE_OWNER, "CREATE", false),
                        row(DATABASE_OWNER, "TEMPORARY", false), row(BROKER, "CONNECT", false));
            }
            if (sql.startsWith("SELECT 1 FROM pg_catalog.pg_proc")) return List.of(); // All functions SECURITY INVOKER.
            if (sql.startsWith("SELECT n.nspowner::pg_catalog.int8,x.grantee")) {
                var result = new ArrayList<Object[]>(rows(row(OWNER, OWNER, "USAGE", false),
                        row(OWNER, OWNER, "CREATE", false), row(OWNER, BROKER, "USAGE", false)));
                if (functions.containsKey(600L)) {
                    result.add(row(OWNER, OWNER, "USAGE", false));
                    result.add(row(OWNER, OWNER, "CREATE", false));
                }
                return result;
            }
            if (sql.startsWith("SELECT n.oid::pg_catalog.int8,n.nspowner")) return rows(row(200L, OWNER));
            if (sql.startsWith("SELECT x.grantee") && sql.contains("FROM pg_catalog.pg_namespace n")) {
                return rows(row(OWNER, "USAGE", false), row(OWNER, "CREATE", false), row(BROKER, "USAGE", false));
            }
            if (sql.startsWith("SELECT c.oid::pg_catalog.int8,c.relname")) {
                var result = new ArrayList<Object[]>();
                tables.forEach((oid, name) -> {
                    result.add(row(oid, name, "r", OWNER));
                    result.add(row(oid + 100, name + "_pkey", "i", OWNER));
                });
                return result;
            }
            if (sql.startsWith("SELECT x.grantee") && sql.contains("FROM pg_catalog.pg_class c")) {
                String name = tables.get(((Number) parameters.get(1)).longValue());
                return PostgresRefundDeployment.SELECT_TABLES.contains(name) ? rows(row(BROKER, "SELECT", false)) : List.of();
            }
            if (sql.startsWith("SELECT a.attname,x.grantee")) {
                String name = tables.get(((Number) parameters.get(1)).longValue());
                var result = new ArrayList<Object[]>();
                for (String column : columns.get(name)) {
                    boolean insert = PostgresRefundDeployment.INSERT_COLUMNS.getOrDefault(name, Set.of()).contains(column);
                    boolean update = PostgresRefundDeployment.UPDATE_COLUMNS.getOrDefault(name, Set.of()).contains(column);
                    if (insert) result.add(row(column, BROKER, "INSERT", false));
                    if (update) result.add(row(column, BROKER, "UPDATE", false));
                    if (!insert && !update) result.add(row(column, null, null, null));
                }
                return result;
            }
            if (sql.startsWith("SELECT t.typname,t.typowner::pg_catalog.int8")) {
                return rows(row("opaque", OWNER), row("digest", OWNER));
            }
            if (sql.startsWith("SELECT x.grantee") && sql.contains("FROM pg_catalog.pg_type t")) {
                return rows(row(BROKER, "USAGE", false));
            }
            if (sql.startsWith("SELECT p.oid::pg_catalog.int8,p.proname")) {
                return functions.values().stream().filter(f -> f.schema.equals(SCHEMA))
                        .map(f -> row(f.oid, f.name, OWNER, 0, false, "f", true)).toList();
            }
            if (sql.startsWith("SELECT x.grantee") && sql.contains("FROM pg_catalog.pg_proc p")) {
                return rows(row(OWNER, "EXECUTE", false));
            }
            if (sql.equals("SELECT authority_id,tenant_id,application_id FROM cfa_refund.security_guard")) {
                businessDomainReads++;
                return rows(row(DOMAIN.authorityId(), DOMAIN.tenantId(), DOMAIN.applicationId()));
            }
            if (sql.startsWith("SELECT 1 FROM cfa_refund.") && sql.endsWith(" LIMIT 1")) return List.of();
            throw new AssertionError("Unexpected catalog query: " + sql);
        }

        private List<Object[]> triggerRows(String sql) {
            triggerReads++;
            // Project only columns requested by the actual verifier. The old seven-column query
            // cannot accidentally see the additional catalog facts used by the regression.
            String[] projection = sql.substring("SELECT ".length(), sql.indexOf(" FROM ")).split(",");
            var result = new ArrayList<Object[]>();
            for (Trigger trigger : triggers) {
                Function function = functions.get(trigger.functionOid);
                var values = new HashMap<String, Object>();
                values.put("g.tgname", trigger.name);
                values.put("t.relname", trigger.table);
                values.put("p.proname", function.name);
                values.put("g.tgtype", trigger.type);
                values.put("g.tgenabled", "O");
                values.put("g.tgdeferrable", trigger.deferred);
                values.put("g.tginitdeferred", trigger.deferred);
                values.put("p.pronamespace=n.oid", function.schema.equals(SCHEMA));
                values.put("g.tgqual IS NULL", trigger.when == null);
                values.put("g.tgattr=''::pg_catalog.int2vector", trigger.updateColumns.isEmpty());
                var row = new Object[projection.length];
                for (int i = 0; i < projection.length; i++) {
                    String column = projection[i].strip();
                    assertTrue(values.containsKey(column), "Unmodeled trigger projection: " + column);
                    row[i] = values.get(column);
                }
                result.add(row);
            }
            return result;
        }
    }

    private static final class Endpoint {
        final Fixture fixture;
        final boolean source;
        boolean autoCommit = true, readOnly, closed, aborted;
        int isolation = Connection.TRANSACTION_READ_COMMITTED, borrows, rollbacks;

        Endpoint(Fixture fixture, boolean source) { this.fixture = fixture; this.source = source; }

        DataSource dataSource() {
            return proxy(DataSource.class, (self, method, args) -> {
                if (!method.getName().equals("getConnection")) throw new AssertionError(method.getName());
                borrows++;
                return proxy(Connection.class, (connection, operation, values) -> switch (operation.getName()) {
                    case "getAutoCommit" -> autoCommit;
                    case "setAutoCommit" -> { autoCommit = (boolean) values[0]; yield null; }
                    case "isReadOnly" -> readOnly;
                    case "setReadOnly" -> { readOnly = (boolean) values[0]; yield null; }
                    case "getTransactionIsolation" -> isolation;
                    case "setTransactionIsolation" -> { isolation = (int) values[0]; yield null; }
                    case "prepareStatement" -> statement(((String) values[0]).replaceAll("\\s+", " ").strip());
                    case "rollback" -> { rollbacks++; yield null; }
                    case "abort" -> { aborted = true; yield null; }
                    case "close" -> { closed = true; yield null; }
                    default -> throw new AssertionError("Unexpected connection operation: " + operation.getName());
                });
            });
        }

        PreparedStatement statement(String sql) {
            if (!sql.startsWith("SELECT ")) {
                fixture.writes++;
                throw new AssertionError("Verifier must be read-only: " + sql);
            }
            var parameters = new HashMap<Integer, Object>();
            return proxy(PreparedStatement.class, (self, method, args) -> switch (method.getName()) {
                case "setObject", "setString" -> { parameters.put((int) args[0], args[1]); yield null; }
                case "setQueryTimeout", "setMaxRows", "close" -> null;
                case "executeQuery" -> result(fixture.query(this, sql, parameters));
                case "execute" -> {
                    assertTrue(sql.startsWith("SELECT pg_catalog.set_config("));
                    assertFalse(source);
                    assertFalse(autoCommit);
                    assertTrue(readOnly);
                    yield true;
                }
                default -> throw new AssertionError("Unexpected statement operation: " + method.getName());
            });
        }
    }

    private static ResultSet result(List<Object[]> rows) {
        int[] cursor = {-1};
        return proxy(ResultSet.class, (self, method, args) -> {
            if (method.getName().equals("next")) return ++cursor[0] < rows.size();
            if (method.getName().equals("close")) return null;
            Object value = rows.get(cursor[0])[(int) args[0] - 1];
            return switch (method.getName()) {
                case "getString" -> value == null ? null : value.toString();
                case "getLong" -> value == null ? 0L : ((Number) value).longValue();
                case "getInt" -> value == null ? 0 : ((Number) value).intValue();
                case "getBoolean" -> value != null && (boolean) value;
                case "getObject" -> value;
                default -> throw new AssertionError("Unexpected result operation: " + method.getName());
            };
        });
    }

    private static Object[] row(Object... values) { return values; }
    private static List<Object[]> rows(Object[]... values) { return Arrays.asList(values); }
    private static <T> T proxy(Class<T> type, InvocationHandler handler) {
        return type.cast(Proxy.newProxyInstance(type.getClassLoader(), new Class<?>[]{type}, handler));
    }
}
