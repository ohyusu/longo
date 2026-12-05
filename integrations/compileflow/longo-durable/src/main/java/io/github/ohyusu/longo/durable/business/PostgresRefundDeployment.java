package io.github.ohyusu.longo.durable.business;

import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.sql.Connection;
import java.sql.SQLException;
import java.util.*;
import java.util.regex.Pattern;
import java.util.stream.Collectors;
import javax.sql.DataSource;

/**
 * Explicit DBA installation of the fixed target database's SQL role boundary.
 *
 * <p>The complete {@link PostgresRefundAuthority}, including its trusted admin ingress and material
 * packager, remains in the trusted computing base. Its broker credential can mutate target facts;
 * this boundary denies the ordinary source and workload credentials. It does not isolate code or
 * secrets within a JVM, authenticate caller-supplied actors, or establish a production profile.
 * Roles, passwords, database creation and migrations are provisioning responsibilities.</p>
 * @hidden
 */
public final class PostgresRefundDeployment {
    private static final Pattern IDENTIFIER = Pattern.compile("[A-Za-z_][A-Za-z0-9_]{0,62}");
    private static final String SCHEMA = "cfa_refund";
    static final Set<String> TABLES = Set.of("security_guard", "permission_grant", "refund_request",
            "approval_registry", "orders", "refund_receipt", "refund");
    static final Set<String> DOMAINS = Set.of("opaque", "digest");
    static final Set<String> FUNCTIONS = Set.of("reject_changes", "guard_receipt", "require_committed_receipt", "guard_approval");
    static final Set<String> SELECT_TABLES = Set.of("security_guard", "permission_grant", "refund_request",
            "approval_registry", "orders", "refund_receipt");
    static final Map<String, Set<String>> INSERT_COLUMNS = Map.of(
            "permission_grant", columns("authority_id tenant_id application_id issuer_id subject_id subject_kind action account_id currency amount_limit enabled"),
            "refund_request", columns("authority_id tenant_id application_id operation_namespace request_id issuer_id subject_id subject_kind account_id order_id amount_minor currency expected_order_version"),
            "approval_registry", columns("authority_id tenant_id application_id approval_ref prepared_ref approver_issuer approver_subject approver_kind wait_observed_at expires_at source_authority_id source_scope source_command_id approval_bytes"),
            "refund_receipt", columns("authority_id tenant_id application_id operation_namespace business_key account_id resource_id resource_namespace intent_ref state"),
            "refund", columns("authority_id tenant_id application_id operation_namespace business_key account_id order_id refund_id amount_minor currency prepared_ref approval_ref"));
    static final Map<String, Set<String>> UPDATE_COLUMNS = Map.of(
            "security_guard", Set.of("security_revision"),
            "permission_grant", Set.of("amount_limit", "enabled"),
            "approval_registry", Set.of("revoked_at"),
            "orders", Set.of("refundable_minor", "version"),
            "refund_receipt", columns("state prepared_ref approval_ref dispatch_ref dispatch_bytes result_ref result_bytes receipt_ref receipt_bytes"));
    static final Map<String, Set<String>> COLUMNS = Map.of(
            "security_guard", columns("authority_id tenant_id application_id security_revision"),
            "permission_grant", INSERT_COLUMNS.get("permission_grant"),
            "refund_request", INSERT_COLUMNS.get("refund_request"),
            "approval_registry", union(INSERT_COLUMNS.get("approval_registry"), Set.of("revoked_at")),
            "orders", columns("authority_id tenant_id application_id account_id order_id currency refundable_minor version"),
            "refund_receipt", union(INSERT_COLUMNS.get("refund_receipt"), UPDATE_COLUMNS.get("refund_receipt")),
            "refund", INSERT_COLUMNS.get("refund"));

    private PostgresRefundDeployment() {}

    /** Existing distinct PostgreSQL identifiers; this API never accepts a password or creates a role. */
    public record Roles(String owner, String broker, String source, String workload) {
        /**
         * Validates four distinct role identifiers; existence and privileges are checked during installation.
         *
         * @param owner role that will own the fixed target schema
         * @param broker role used by the trusted refund authority
         * @param source ordinary Longo source role denied access to target objects
         * @param workload ordinary workload role denied access to target objects
         * @throws IllegalArgumentException if an identifier is invalid or two roles are the same
         */
        public Roles {
            owner = identifier(owner);
            broker = identifier(broker);
            source = identifier(source);
            workload = identifier(workload);
            if (new HashSet<>(List.of(owner, broker, source, workload)).size() != 4) {
                throw new IllegalArgumentException("Target roles must be distinct");
            }
        }
        List<String> all() { return List.of(owner, broker, source, workload); }
    }

    /** Actual dedicated target database name, never a JDBC URL or a source authority identifier. */
    public record Binding(String database, Roles roles) {
        /**
         * Binds the dedicated target database name to its explicit SQL role assignment.
         *
         * @param database exact PostgreSQL database identifier, without connection credentials
         * @param roles roles to verify and constrain in that database
         * @throws IllegalArgumentException if the database identifier is outside the bounded application syntax
         */
        public Binding {
            database = identifier(database);
            Objects.requireNonNull(roles, "roles");
        }
    }

    /**
     * Installs the exact ACL using a transient DBA connection, in one transaction, after migration.
     * The database owner is unchanged. Unexpected objects, owners, role membership or ACL recipients
     * cause rejection; this operation never silently cleans another principal's grants.
     *
     * <p>Run while deployment changes are quiescent. Existing source/workload connections are not
     * terminated; their target object permissions are revoked too. Commit failure remains an unknown
     * installation outcome and must be inspected or retried, never reported as a confirmed rollback.</p>
     *
     * @param administrator borrowed source of idle connections for a separate DBA of the exact target database
     * @param binding expected target database and four distinct role identities
     * @throws SQLException if the installation or its transaction resolution fails
     */
    public static void install(DataSource administrator, Binding binding) throws SQLException {
        Objects.requireNonNull(administrator, "administrator");
        Objects.requireNonNull(binding, "binding");
        Connection c = administrator.getConnection();
        boolean owned = false;
        boolean resolved = false;
        boolean committed = false;
        boolean commitStarted = false;
        Throwable primary = null;
        try {
            if (!c.getAutoCommit()) throw new SQLException("Target installer requires an idle DBA connection");
            owned = true;
            c.setAutoCommit(false);
            execute(c, "SET LOCAL search_path=pg_catalog");
            execute(c, "SET LOCAL lock_timeout='5s'");
            execute(c, "SET LOCAL statement_timeout='30s'");
            long installer = administrator(c, binding);
            Map<String, Long> roles = roles(c, binding.roles());
            validateObjects(c, installer, roles.get(binding.roles().owner()));
            validateAcls(c, installer, roles, binding);
            installAcls(c, binding);
            commitStarted = true;
            c.commit();
            committed = true;
            resolved = true;
        } catch (SQLException | RuntimeException | Error failure) {
            primary = failure;
            if (owned) {
                try { c.rollback(); resolved = !commitStarted; }
                catch (SQLException | RuntimeException | Error rollback) {
                    if (rollback != failure) failure.addSuppressed(rollback);
                }
            }
            throw failure;
        } finally {
            // Never reset autoCommit on an unknown transaction or return an uncertain commit handle to a pool.
            // This explicit DBA operation owns the acquired handle; a non-idle borrowed handle is rejected and aborted.
            if (!resolved) {
                try { c.abort(Runnable::run); resolved = true; }
                catch (SQLException | RuntimeException | Error cleanup) {
                    if (primary != null) {
                        if (cleanup != primary) primary.addSuppressed(cleanup);
                    } else throw cleanup;
                }
            }
            if (resolved) {
                try { c.close(); }
                catch (SQLException | RuntimeException | Error cleanup) {
                    if (primary != null) {
                        if (cleanup != primary) primary.addSuppressed(cleanup);
                    } else if (!committed || cleanup instanceof Error) throw cleanup;
                }
            }
        }
    }

    private static long administrator(Connection c, Binding binding) throws SQLException {
        try (var s = c.prepareStatement("SELECT current_database(),current_user,session_user,r.oid,r.rolsuper,d.datdba "
                + "FROM pg_catalog.pg_roles r JOIN pg_catalog.pg_database d ON d.datname=current_database() WHERE r.rolname=current_user");
                var r = s.executeQuery()) {
            if (!r.next() || !binding.database().equals(r.getString(1)) || !r.getBoolean(5)
                    || binding.roles().all().contains(r.getString(2)) || binding.roles().all().contains(r.getString(3))) {
                throw invalid("A separate DBA must install the exact target database");
            }
            return r.getLong(4);
        }
    }

    private static Map<String, Long> roles(Connection c, Roles expected) throws SQLException {
        Map<String, Long> ids = new HashMap<>();
        try (var s = c.prepareStatement("SELECT oid,rolname,rolcanlogin,rolsuper,rolcreatedb,rolcreaterole,rolreplication,rolbypassrls "
                + "FROM pg_catalog.pg_roles WHERE rolname=ANY(?)")) {
            s.setArray(1, c.createArrayOf("text", expected.all().toArray(String[]::new)));
            try (var r = s.executeQuery()) {
                while (r.next()) {
                    String name = r.getString(2);
                    if (r.getBoolean(3) == name.equals(expected.owner())) throw invalid("Target role LOGIN disposition differs");
                    for (int column = 4; column <= 8; column++) if (r.getBoolean(column)) throw invalid("Target role has elevated attributes");
                    ids.put(name, r.getLong(1));
                }
            }
        }
        if (ids.size() != 4) throw invalid("All target roles must already exist");
        try (var s = c.prepareStatement("SELECT 1 FROM pg_catalog.pg_auth_members m JOIN pg_catalog.pg_roles r "
                + "ON r.oid=m.roleid OR r.oid=m.member WHERE r.rolname=ANY(?) LIMIT 1")) {
            s.setArray(1, c.createArrayOf("text", expected.all().toArray(String[]::new)));
            try (var r = s.executeQuery()) { if (r.next()) throw invalid("Target roles must have no incoming or outgoing membership"); }
        }
        try (var s = c.prepareStatement("SELECT pg_catalog.pg_get_userbyid(datdba) FROM pg_catalog.pg_database WHERE datname=current_database()");
                var r = s.executeQuery()) {
            if (!r.next() || List.of(expected.broker(), expected.source(), expected.workload()).contains(r.getString(1)))
                throw invalid("Application role must not own the target database");
        }
        return Map.copyOf(ids);
    }

    static void verifyOwnedObjects(Connection c, long owner) throws SQLException {
        validateObjects(c, owner, owner);
    }

    private static void validateObjects(Connection c, long installer, long owner) throws SQLException {
        try (var s = c.prepareStatement("SELECT oid,nspowner FROM pg_catalog.pg_namespace WHERE nspname='cfa_refund'");
                var r = s.executeQuery()) {
            if (!r.next()) throw invalid("Target refund schema has not been migrated");
            knownOwner(r.getLong(2), installer, owner);
        }
        Set<String> relations = new HashSet<>();
        try (var s = c.prepareStatement("SELECT c.relname,c.relkind,c.relowner,c.relispartition,c.relpersistence FROM pg_catalog.pg_class c "
                + "JOIN pg_catalog.pg_namespace n ON n.oid=c.relnamespace WHERE n.nspname='cfa_refund'");
                var r = s.executeQuery()) {
            while (r.next()) {
                String name = r.getString(1), kind = r.getString(2);
                boolean table = TABLES.contains(name) && kind.equals("r");
                boolean index = TABLES.stream().anyMatch(t -> name.equals(t + "_pkey")) && kind.equals("i");
                if ((!table && !index) || r.getBoolean(4)) throw invalid("Unexpected target relation");
                // Commit acknowledgement cannot make UNLOGGED target facts survive crash recovery.
                if (table && !"p".equals(r.getString(5))) throw invalid("Target tables must be permanent");
                knownOwner(r.getLong(3), installer, owner);
                relations.add(name);
            }
        }
        if (relations.size() != TABLES.size() * 2 || !relations.containsAll(TABLES)) throw invalid("Target relation set differs");
        for (String table : TABLES) {
            Set<String> actual = new HashSet<>();
            try (var s = c.prepareStatement("SELECT a.attname,a.attisdropped FROM pg_catalog.pg_attribute a JOIN pg_catalog.pg_class t ON t.oid=a.attrelid "
                    + "JOIN pg_catalog.pg_namespace n ON n.oid=t.relnamespace WHERE n.nspname='cfa_refund' AND t.relname=? AND a.attnum>0")) {
                s.setString(1, table);
                try (var r = s.executeQuery()) {
                    while (r.next()) {
                        if (r.getBoolean(2)) throw invalid("Target contains a dropped column");
                        actual.add(r.getString(1));
                    }
                }
            }
            if (!actual.equals(COLUMNS.get(table))) throw invalid("Target columns differ from fixed adapter");
        }
        Map<String, String> expectedBodies = functionBodies();
        Set<String> functions = new HashSet<>();
        try (var s = c.prepareStatement("SELECT p.proname,p.pronargs,p.proowner,p.prosecdef,p.prokind,p.prosrc,p.proconfig,"
                + "p.prorettype='pg_catalog.trigger'::pg_catalog.regtype,l.lanname,p.proleakproof,p.proisstrict "
                + "FROM pg_catalog.pg_proc p JOIN pg_catalog.pg_namespace n ON n.oid=p.pronamespace "
                + "JOIN pg_catalog.pg_language l ON l.oid=p.prolang WHERE n.nspname='cfa_refund'"); var r = s.executeQuery()) {
            while (r.next()) {
                String name = r.getString(1);
                if (!FUNCTIONS.contains(name) || !functions.add(name) || r.getInt(2) != 0 || r.getBoolean(4)
                        || !"f".equals(r.getString(5)) || !expectedBodies.get(name).equals(r.getString(6).strip())
                        || r.getObject(7) != null || !r.getBoolean(8) || !"plpgsql".equals(r.getString(9))
                        || r.getBoolean(10) || r.getBoolean(11)) throw invalid("Target trigger function differs from migrated source");
                knownOwner(r.getLong(3), installer, owner);
            }
        }
        if (!functions.equals(FUNCTIONS)) throw invalid("Target trigger functions are missing");
        Set<String> expectedTypes = new HashSet<>(TABLES); expectedTypes.addAll(DOMAINS);
        for (String name : List.copyOf(expectedTypes)) expectedTypes.add("_" + name);
        Set<String> types = new HashSet<>();
        try (var s = c.prepareStatement("SELECT t.typname,t.typowner,t.typtype FROM pg_catalog.pg_type t "
                + "JOIN pg_catalog.pg_namespace n ON n.oid=t.typnamespace WHERE n.nspname='cfa_refund'"); var r = s.executeQuery()) {
            while (r.next()) {
                String name = r.getString(1);
                if (!expectedTypes.contains(name) || (DOMAINS.contains(name) && !"d".equals(r.getString(3)))) throw invalid("Unexpected target type");
                knownOwner(r.getLong(2), installer, owner); types.add(name);
            }
        }
        if (!types.equals(expectedTypes)) throw invalid("Target domains or generated types are missing");
        Map<String, String> triggers = Map.of("immutable_request", "refund_request/reject_changes/27",
                "immutable_refund", "refund/reject_changes/27", "immutable_receipt", "refund_receipt/guard_receipt/27",
                "committed_receipt", "refund_receipt/require_committed_receipt/21", "immutable_approval", "approval_registry/guard_approval/27");
        Set<String> actualTriggers = new HashSet<>();
        try (var s = c.prepareStatement("SELECT g.tgname,t.relname,p.proname,g.tgtype,g.tgenabled,g.tgdeferrable,g.tginitdeferred,"
                + "p.pronamespace=n.oid,g.tgqual IS NULL,g.tgattr=''::pg_catalog.int2vector "
                + "FROM pg_catalog.pg_trigger g JOIN pg_catalog.pg_class t ON t.oid=g.tgrelid "
                + "JOIN pg_catalog.pg_namespace n ON n.oid=t.relnamespace JOIN pg_catalog.pg_proc p ON p.oid=g.tgfoid "
                + "WHERE n.nspname='cfa_refund' AND NOT g.tgisinternal"); var r = s.executeQuery()) {
            while (r.next()) {
                String name = r.getString(1); boolean deferred = name.equals("committed_receipt");
                if (!Objects.equals(triggers.get(name), r.getString(2) + "/" + r.getString(3) + "/" + r.getInt(4))
                        || !"O".equals(r.getString(5)) || r.getBoolean(6) != deferred || r.getBoolean(7) != deferred
                        || !r.getBoolean(8) || !r.getBoolean(9) || !r.getBoolean(10)
                        || !actualTriggers.add(name)) throw invalid("Target immutability trigger differs");
            }
        }
        if (!actualTriggers.equals(triggers.keySet())) throw invalid("Target immutability trigger missing");
    }

    private static void validateAcls(Connection c, long installer, Map<String, Long> roles, Binding binding) throws SQLException {
        Set<Long> allowed = new HashSet<>(roles.values()); allowed.add(0L); allowed.add(installer);
        // Only the explicitly named old PUBLIC/application grants may be removed. Foreign ACLs are not silently erased.
        String sql = "WITH target_acl AS ("
                + "SELECT n.nspacl AS acl FROM pg_catalog.pg_namespace n WHERE n.nspname='cfa_refund' UNION ALL "
                + "SELECT t.relacl FROM pg_catalog.pg_class t JOIN pg_catalog.pg_namespace n ON n.oid=t.relnamespace WHERE n.nspname='cfa_refund' UNION ALL "
                + "SELECT a.attacl FROM pg_catalog.pg_attribute a JOIN pg_catalog.pg_class t ON t.oid=a.attrelid JOIN pg_catalog.pg_namespace n ON n.oid=t.relnamespace WHERE n.nspname='cfa_refund' UNION ALL "
                + "SELECT p.proacl FROM pg_catalog.pg_proc p JOIN pg_catalog.pg_namespace n ON n.oid=p.pronamespace WHERE n.nspname='cfa_refund' UNION ALL "
                + "SELECT t.typacl FROM pg_catalog.pg_type t JOIN pg_catalog.pg_namespace n ON n.oid=t.typnamespace WHERE n.nspname='cfa_refund' UNION ALL "
                + "SELECT d.datacl FROM pg_catalog.pg_database d WHERE d.datname=current_database()) "
                + "SELECT x.grantee,x.grantor FROM target_acl a CROSS JOIN LATERAL "
                + "pg_catalog.aclexplode(CASE WHEN pg_catalog.cardinality(a.acl)>0 THEN a.acl END) x";
        try (var s = c.prepareStatement(sql); var r = s.executeQuery()) {
            while (r.next()) if (!allowed.contains(r.getLong(1)) || !Set.of(installer, roles.get(binding.roles().owner())).contains(r.getLong(2)))
                throw invalid("Target ACL contains an unrecognized recipient or grantor");
        }
        // Local default grants add to global grants. A dedicated owner must not quietly grant future objects to another role.
        try (var s = c.prepareStatement("SELECT x.grantee,x.grantor FROM pg_catalog.pg_default_acl d "
                + "CROSS JOIN LATERAL pg_catalog.aclexplode(d.defaclacl) x WHERE d.defaclrole=? "
                + "AND (d.defaclnamespace=0 OR d.defaclnamespace='cfa_refund'::pg_catalog.regnamespace)")) {
            long owner = roles.get(binding.roles().owner()); s.setLong(1, owner);
            try (var r = s.executeQuery()) {
                while (r.next()) if ((r.getLong(1) != 0 && r.getLong(1) != owner) || r.getLong(2) != owner)
                    throw invalid("Target owner has unexpected default privilege recipients");
            }
        }
    }

    private static void installAcls(Connection c, Binding binding) throws SQLException {
        Roles roles = binding.roles();
        String owner = quote(roles.owner()), broker = quote(roles.broker());
        String revoke = "PUBLIC," + broker + "," + quote(roles.source()) + "," + quote(roles.workload());
        execute(c, "ALTER SCHEMA cfa_refund OWNER TO " + owner);
        for (String table : sorted(TABLES)) execute(c, "ALTER TABLE cfa_refund." + quote(table) + " OWNER TO " + owner);
        for (String name : sorted(FUNCTIONS)) execute(c, "ALTER FUNCTION cfa_refund." + quote(name) + "() OWNER TO " + owner);
        for (String name : sorted(DOMAINS)) execute(c, "ALTER DOMAIN cfa_refund." + quote(name) + " OWNER TO " + owner);
        execute(c, "REVOKE ALL PRIVILEGES ON DATABASE " + quote(binding.database()) + " FROM " + revoke);
        execute(c, "REVOKE ALL PRIVILEGES ON SCHEMA cfa_refund FROM " + revoke);
        execute(c, "REVOKE ALL PRIVILEGES ON ALL TABLES IN SCHEMA cfa_refund FROM " + revoke);
        for (String table : sorted(TABLES)) execute(c, "REVOKE ALL PRIVILEGES (" + columnList(COLUMNS.get(table)) + ") ON TABLE cfa_refund." + quote(table) + " FROM " + revoke);
        execute(c, "REVOKE ALL PRIVILEGES ON ALL FUNCTIONS IN SCHEMA cfa_refund FROM " + revoke);
        for (String name : sorted(DOMAINS)) execute(c, "REVOKE ALL PRIVILEGES ON DOMAIN cfa_refund." + quote(name) + " FROM " + revoke);
        execute(c, "REVOKE ALL PRIVILEGES ON SCHEMA public FROM " + revoke);
        // The owner is dedicated to this fixed target schema; future privileged objects cannot inherit PUBLIC execution/usage.
        for (String objectKind : List.of("TABLES", "SEQUENCES", "FUNCTIONS", "TYPES")) {
            execute(c, "ALTER DEFAULT PRIVILEGES FOR ROLE " + owner + " REVOKE ALL PRIVILEGES ON " + objectKind + " FROM PUBLIC");
            execute(c, "ALTER DEFAULT PRIVILEGES FOR ROLE " + owner + " IN SCHEMA cfa_refund REVOKE ALL PRIVILEGES ON " + objectKind + " FROM PUBLIC");
        }
        execute(c, "GRANT CONNECT ON DATABASE " + quote(binding.database()) + " TO " + broker);
        execute(c, "GRANT USAGE ON SCHEMA cfa_refund TO " + broker);
        for (String name : sorted(DOMAINS)) execute(c, "GRANT USAGE ON DOMAIN cfa_refund." + quote(name) + " TO " + broker);
        for (String table : sorted(SELECT_TABLES)) execute(c, "GRANT SELECT ON TABLE cfa_refund." + quote(table) + " TO " + broker);
        grantColumns(c, broker, "INSERT", INSERT_COLUMNS);
        grantColumns(c, broker, "UPDATE", UPDATE_COLUMNS);
    }

    private static void grantColumns(Connection c, String role, String privilege, Map<String, Set<String>> columns) throws SQLException {
        for (String table : sorted(columns.keySet())) execute(c, "GRANT " + privilege + " (" + columnList(columns.get(table))
                + ") ON TABLE cfa_refund." + quote(table) + " TO " + role);
    }
    private static Map<String, String> functionBodies() {
        try (InputStream input = PostgresRefundDeployment.class.getResourceAsStream("/db/longo-refund/postgres/V1__exact_refund_authority.sql")) {
            if (input == null) throw invalid("Fixed refund migration resource missing");
            byte[] bytes = input.readNBytes(65_537);
            if (bytes.length > 65_536) throw invalid("Fixed refund migration resource exceeds bound");
            String sql = new String(bytes, StandardCharsets.UTF_8);
            Map<String, String> result = new HashMap<>();
            for (String function : FUNCTIONS) {
                String marker = "CREATE FUNCTION cfa_refund." + function + "() RETURNS trigger LANGUAGE plpgsql AS $$";
                int start = sql.indexOf(marker), end = start < 0 ? -1 : sql.indexOf("$$;", start + marker.length());
                if (start < 0 || end < 0 || sql.indexOf(marker, start + marker.length()) >= 0) throw invalid("Fixed trigger definition missing or duplicated");
                result.put(function, sql.substring(start + marker.length(), end).strip());
            }
            return Map.copyOf(result);
        } catch (IOException failure) { throw new IllegalStateException("Fixed refund migration resource unavailable", failure); }
    }
    private static void knownOwner(long actual, long installer, long owner) {
        if (actual != installer && actual != owner) throw invalid("Target object belongs to an unrecognized owner");
    }
    private static Set<String> columns(String text) { return Set.of(text.split(" ")); }
    private static Set<String> union(Set<String> first, Set<String> second) {
        Set<String> result = new HashSet<>(first); result.addAll(second); return Set.copyOf(result);
    }
    private static List<String> sorted(Collection<String> values) { return values.stream().sorted().toList(); }
    private static String columnList(Set<String> columns) { return sorted(columns).stream().map(PostgresRefundDeployment::quote).collect(Collectors.joining(",")); }
    private static String identifier(String value) {
        if (value == null || !IDENTIFIER.matcher(value).matches() || value.startsWith("pg_")) throw new IllegalArgumentException("A bounded application PostgreSQL identifier is required");
        return value;
    }
    private static String quote(String value) { return "\"" + identifier(value) + "\""; }
    private static IllegalStateException invalid(String reason) { return new IllegalStateException(reason); }
    private static void execute(Connection c, String sql) throws SQLException {
        try (var statement = c.createStatement()) { statement.execute(sql); }
    }
}
