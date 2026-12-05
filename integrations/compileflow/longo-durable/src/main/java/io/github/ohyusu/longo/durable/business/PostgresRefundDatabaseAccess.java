package io.github.ohyusu.longo.durable.business;

import io.github.ohyusu.longo.durable.material.ScopeContext;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.util.*;
import javax.sql.DataSource;

/**
 * Read-only verification of the dedicated target SQL deployment. This is a startup observation,
 * not an OS sandbox or a replacement for the target's transaction-time business authorization.
 * The trusted DBA may change grants; reassembly verifies them again.
 * @hidden
 */
public final class PostgresRefundDatabaseAccess {
    private static final String SCHEMA = "cfa_refund";
    private static final int MAX_ROWS = 4096;

    private PostgresRefundDatabaseAccess() {
    }

    static void verify(DataSource target, DataSource source, PostgresRefundDeployment.Binding binding,
            ScopeContext domain, String account, int timeoutSeconds) {
        Objects.requireNonNull(target);
        Objects.requireNonNull(source);
        Objects.requireNonNull(binding);
        Connection targetConnection = null, sourceConnection = null;
        boolean completed = false;
        try {
            sourceConnection = source.getConnection();
            requireUnowned(sourceConnection);
            Identity sourceIdentity = identity(sourceConnection, timeoutSeconds);
            require(sourceIdentity.sessionUser.equals(binding.roles().source())
                    && sourceIdentity.currentUser.equals(binding.roles().source())
                    && !sourceIdentity.database.equals(binding.database()) && !sourceIdentity.recovery,
                    "SOURCE_IDENTITY");
            role(sourceConnection, binding.roles().source(), true, timeoutSeconds);
            targetConnection = target.getConnection();
            requireUnowned(targetConnection);
            verifyBorrowed(targetConnection, binding, timeoutSeconds);
            Identity targetIdentity = identity(targetConnection, timeoutSeconds);
            int originalIsolation = targetConnection.getTransactionIsolation();
            boolean originalReadOnly = targetConnection.isReadOnly();
            targetConnection.setReadOnly(true);
            targetConnection.setTransactionIsolation(Connection.TRANSACTION_REPEATABLE_READ);
            targetConnection.setAutoCommit(false);
            try (var limits = statement(targetConnection, timeoutSeconds,
                    "SELECT pg_catalog.set_config('search_path','pg_catalog,pg_temp',true),pg_catalog.set_"
                    + "config('statement_timeout',?,true),pg_catalog.set_config('lock_timeout',?,true)",
                    Integer.toString(Math.multiplyExact(timeoutSeconds, 1000)),
                    Integer.toString(Math.min(timeoutSeconds, 5) * 1000))) {
                limits.execute();
            }
            require(!sourceIdentity.database.equals(targetIdentity.database)
                    && !sourceIdentity.sessionUser.equals(targetIdentity.sessionUser), "SEPARATE_DATABASES");
            var roles = binding.roles();
            long owner = role(targetConnection, roles.owner(), false, timeoutSeconds);
            long broker = role(targetConnection, roles.broker(), true, timeoutSeconds);
            long sourceRole = role(targetConnection, roles.source(), true, timeoutSeconds);
            long workload = role(targetConnection, roles.workload(), true, timeoutSeconds);
            require(targetIdentity.owner != broker && targetIdentity.owner != sourceRole
                    && targetIdentity.owner != workload, "TARGET_DATABASE_OWNER");
            try {
                PostgresRefundDeployment.verifyOwnedObjects(targetConnection, owner);
            } catch (IllegalArgumentException | IllegalStateException malformed) {
                throw invalid("TARGET_OBJECT_CONTRACT");
            }
            verifyDatabase(targetConnection, targetIdentity.owner, broker, timeoutSeconds);
            verifyOtherEntrypoints(targetConnection, broker, sourceRole, workload, timeoutSeconds);
            verifySchema(targetConnection, owner, broker, timeoutSeconds);
            verifyTables(targetConnection, owner, broker, timeoutSeconds);
            verifyDomains(targetConnection, owner, broker, timeoutSeconds);
            verifyFunctions(targetConnection, owner, timeoutSeconds);
            verifyBusinessDomain(targetConnection, domain, account, timeoutSeconds);
            targetConnection.rollback();
            targetConnection.setAutoCommit(true);
            targetConnection.setTransactionIsolation(originalIsolation);
            targetConnection.setReadOnly(originalReadOnly);
            completed = true;
        } catch (Rejected failure) {
            throw failure;
        } catch (SQLException | RuntimeException failure) {
            // Driver failures may contain URLs or credential details. Never export their messages or causes.
            throw invalid("DEPLOYMENT_UNCONFIRMED");
        } finally {
            release(targetConnection, completed);
            release(sourceConnection, completed);
        }
    }

    /**
     * Every target pool checkout verifies its real LOGIN, current role, database and role privileges.
     * Does not replace the complete deployment preflight or target transaction authorization.
     * @hidden
     * @param connection caller-owned connection, still outside a transaction
     * @param binding exact installed target database and roles
     * @param timeoutSeconds bounded SQL timeout, from 1 through 300 seconds
     * @throws SQLException if the database cannot confirm the observation
     */
    public static void verifyBorrowed(Connection connection, PostgresRefundDeployment.Binding binding,
            int timeoutSeconds) throws SQLException {
        Objects.requireNonNull(connection, "connection");
        Objects.requireNonNull(binding, "binding");
        if (timeoutSeconds < 1 || timeoutSeconds > 300) {
            throw new IllegalArgumentException("Invalid target query timeout");
        }
        requireUnowned(connection);
        Identity observed = identity(connection, timeoutSeconds);
        require(observed.database.equals(binding.database()) && observed.sessionUser.equals(binding.roles().broker())
                && observed.currentUser.equals(binding.roles().broker()) && !observed.recovery,
                "TARGET_CONNECTION_IDENTITY");
        long broker = role(connection, binding.roles().broker(), true, timeoutSeconds);
        require(observed.owner != broker, "BROKER_DATABASE_OWNER");
    }

    private static void requireUnowned(Connection connection) throws SQLException {
        require(connection != null && connection.getAutoCommit(), "BORROWED_TRANSACTION_OWNER");
    }

    private record Identity(String database, String sessionUser, String currentUser, boolean recovery, long owner) {}

    private static Identity identity(Connection connection, int timeoutSeconds) throws SQLException {
        try (var statement = statement(connection, timeoutSeconds,
                "SELECT pg_catalog.current_database(),session_user,current_user,pg_catalog.pg_is_in_recovery(),d.datdba::pg_catalog.int8,"
                + "pg_catalog.current_setting('session_replication_role') "
                + "FROM pg_catalog.pg_database d WHERE d.datname=pg_catalog.current_database()");
                var rows = statement.executeQuery()) {
            require(rows.next(), "DATABASE_IDENTITY_MISSING");
            require("origin".equals(rows.getString(6)), "TARGET_TRIGGER_MODE");
            var result =
                    new Identity(rows.getString(1), rows.getString(2), rows.getString(3), rows.getBoolean(4),
                            rows.getLong(5));
            require(!rows.next(), "DATABASE_IDENTITY_AMBIGUOUS");
            return result;
        }
    }

    private static long role(Connection connection, String name, boolean login, int timeoutSeconds) throws SQLException {
        try (var statement = statement(connection, timeoutSeconds,
                "SELECT r.oid::pg_catalog.int8,r.rolcanlogin,r.rolsuper,r.rolcreaterole,r.rolcreatedb,r.rolreplication,r.rolbypassrls,"
                + "EXISTS(SELECT 1 FROM pg_catalog.pg_auth_members m WHERE m.member=r.oid OR m.roleid=r.oid),"
                + "pg_catalog.has_parameter_privilege(r.oid,'session_replication_role','SET'),"
                + "pg_catalog.has_parameter_privilege(r.oid,'session_replication_role','ALTER SYSTEM') "
                + "FROM pg_catalog.pg_roles r WHERE r.rolname=?", name);
                var rows = statement.executeQuery()) {
            require(rows.next(), "ROLE_MISSING");
            long oid = rows.getLong(1);
            require(rows.getBoolean(2) == login, "ROLE_LOGIN");
            for (int column = 3; column <= 8; column++) {
                require(!rows.getBoolean(column), "ROLE_PRIVILEGES");
            }
            require(!rows.getBoolean(9) && !rows.getBoolean(10), "ROLE_PRIVILEGES");
            require(!rows.next(), "ROLE_AMBIGUOUS");
            return oid;
        }
    }

    private static void verifyDatabase(Connection connection, long databaseOwner, long broker, int timeoutSeconds)
            throws SQLException {
        Set<String> brokerRights = new HashSet<>();
        for (Acl entry :
                acl(connection, timeoutSeconds,
                        "SELECT x.grantee::pg_catalog.int8,x.privilege_type,x.is_grantable FROM pg_catalog.pg_database d "
                        + "CROSS JOIN LATERAL pg_catalog.aclexplode(COALESCE(d.datacl,pg_catalog.acldefault('d',d.datdba))) x "
                        + "WHERE d.datname=pg_catalog.current_database()")) {
            // Ownership privileges belong to the actual database owner; the declared broker has CONNECT only.
            // An unlisted grantee is not safe just because it is neither the source nor the workload.
            require(entry.grantee == databaseOwner || entry.grantee == broker, "TARGET_DATABASE_DISCLOSURE");
            if (entry.grantee == broker) {
                require(!entry.grantable && brokerRights.add(entry.privilege), "BROKER_DATABASE_GRANT_OPTION");
            }
        }
        require(brokerRights.equals(Set.of("CONNECT")), "BROKER_DATABASE_PRIVILEGES");
    }

    private static void verifyOtherEntrypoints(Connection connection, long broker, long source, long workload,
            int timeoutSeconds) throws SQLException {
        // A dedicated target database may not contain another privileged call path around the broker.
        try (var statement = statement(connection, timeoutSeconds,
                "SELECT 1 FROM pg_catalog.pg_proc p JOIN pg_catalog.pg_namespace n ON n.oid=p.pronamespace "
                + "WHERE n.nspname NOT IN ('pg_catalog','information_schema') AND n.nspname NOT LIKE 'pg_toast%' "
                + "AND n.nspname NOT LIKE 'pg_temp_%' AND p.prosecdef LIMIT 1");
                var rows = statement.executeQuery()) {
            require(!rows.next(), "UNEXPECTED_SECURITY_DEFINER");
        }
        try (var statement = statement(connection, timeoutSeconds,
                "SELECT n.nspowner::pg_catalog.int8,x.grantee::pg_catalog.int8,x.privilege_type,x.is_grantable "
                + "FROM pg_catalog.pg_namespace n LEFT JOIN LATERAL "
                + "pg_catalog.aclexplode(COALESCE(n.nspacl,pg_catalog.acldefault('n',n.nspowner))) x ON true "
                + "WHERE n.nspname NOT IN ('pg_catalog','information_schema') AND n.nspname NOT LIKE 'pg_toast%' "
                + "AND n.nspname NOT LIKE 'pg_temp_%'");
                var rows = statement.executeQuery()) {
            int count = 0;
            while (rows.next()) {
                require(++count <= MAX_ROWS, "SCHEMA_BOUND");
                long owner = rows.getLong(1), grantee = rows.getLong(2);
                require(owner != broker && owner != source && owner != workload, "RUNTIME_SCHEMA_OWNER");
                if (rows.getObject(2) != null
                        && (grantee == 0 || grantee == broker || grantee == source || grantee == workload)) {
                    require(!rows.getBoolean(4) && !"CREATE".equals(rows.getString(3)), "RUNTIME_SCHEMA_CREATE");
                }
            }
        }
    }

    private static void verifySchema(Connection connection, long owner, long broker, int timeoutSeconds)
            throws SQLException {
        try (var statement = statement(connection, timeoutSeconds,
                "SELECT n.oid::pg_catalog.int8,n.nspowner::pg_catalog.int8 FROM pg_catalog.pg_namespace n WHERE n.nspname=?",
                SCHEMA);
                var rows = statement.executeQuery()) {
            require(rows.next() && rows.getLong(2) == owner, "SCHEMA_OWNER");
            require(!rows.next(), "SCHEMA_AMBIGUOUS");
        }
        exactAcl(acl(connection, timeoutSeconds,
                        "SELECT x.grantee::pg_catalog.int8,x.privilege_type,x.is_grantable FROM pg_catalog.pg_namespace n "
                        + "CROSS JOIN LATERAL pg_catalog.aclexplode(COALESCE(n.nspacl,pg_catalog.acldefault('n',n.nspowner))) x "
                        + "WHERE n.nspname=?", SCHEMA), owner, broker, Set.of("USAGE"));
    }

    private record Relation(long oid, String name, String kind, long owner) {}

    private static void verifyTables(Connection connection, long owner, long broker, int timeoutSeconds)
            throws SQLException {
        List<Relation> relations = new ArrayList<>();
        try (var statement = statement(connection, timeoutSeconds,
                "SELECT c.oid::pg_catalog.int8,c.relname,c.relkind::pg_catalog.text,c.relowner::pg_catalog.int8 FROM pg_catalog.pg_class c "
                + "JOIN pg_catalog.pg_namespace n ON n.oid=c.relnamespace WHERE n.nspname=?", SCHEMA);
                var rows = statement.executeQuery()) {
            while (rows.next()) {
                require(relations.size() < MAX_ROWS, "RELATION_BOUND");
                relations.add(new Relation(rows.getLong(1), rows.getString(2), rows.getString(3), rows.getLong(4)));
            }
        }
        Set<String> tables = new HashSet<>();
        for (Relation relation : relations) {
            require(relation.owner == owner, "RELATION_OWNER");
            // Index ownership follows its table; it carries no independent grants.
            if (relation.kind.equals("i")) {
                continue;
            }
            require(relation.kind.equals("r") && PostgresRefundDeployment.TABLES.contains(relation.name)
                    && tables.add(relation.name), "UNEXPECTED_TARGET_RELATION");
            Set<String> read =
                    PostgresRefundDeployment.SELECT_TABLES.contains(relation.name) ? Set.of("SELECT") : Set.of();
            exactAcl(acl(connection, timeoutSeconds,
                            "SELECT x.grantee::pg_catalog.int8,x.privilege_type,x.is_grantable FROM pg_catalog.pg_class c "
                            + "CROSS JOIN LATERAL pg_catalog.aclexplode(COALESCE(c.relacl,pg_catalog.acldefault('r',c.relowner))) x "
                            + "WHERE c.oid=?::pg_catalog.oid", relation.oid), owner, broker, read);
            verifyColumns(connection, relation, owner, broker, timeoutSeconds);
        }
        require(tables.equals(PostgresRefundDeployment.TABLES), "TARGET_TABLE_SET");
    }

    private static void verifyColumns(Connection connection, Relation relation, long owner, long broker,
            int timeoutSeconds) throws SQLException {
        Set<String> columns = new HashSet<>();
        Map<String, Set<String>> observed = new HashMap<>();
        try (var statement = statement(connection, timeoutSeconds,
                "SELECT a.attname,x.grantee::pg_catalog.int8,x.privilege_type,x.is_grantable FROM pg_catalog.pg_attribute a "
                + "LEFT JOIN LATERAL pg_catalog.aclexplode(CASE WHEN pg_catalog.cardinality(a.attacl)>0 THEN a.attacl END) x ON true "
                + "WHERE a.attrelid=?::pg_catalog.oid AND a.attnum>0 AND NOT a.attisdropped", relation.oid);
                var rows = statement.executeQuery()) {
            int count = 0;
            while (rows.next()) {
                require(++count <= MAX_ROWS, "COLUMN_BOUND");
                String column = rows.getString(1);
                columns.add(column);
                if (rows.getObject(2) == null) {
                    continue;
                }
                long grantee = rows.getLong(2);
                if (grantee == owner) {
                    continue;
                }
                require(grantee == broker && !rows.getBoolean(4), "COLUMN_GRANTEE");
                require(observed
                            .computeIfAbsent(column, ignored -> new HashSet<>())
                            .add(rows.getString(3)), "COLUMN_DUPLICATE_GRANT");
            }
        }
        Set<String> insert = PostgresRefundDeployment.INSERT_COLUMNS.getOrDefault(relation.name, Set.of());
        Set<String> update = PostgresRefundDeployment.UPDATE_COLUMNS.getOrDefault(relation.name, Set.of());
        require(columns.equals(PostgresRefundDeployment.COLUMNS.get(relation.name)), "TARGET_COLUMN_SET");
        for (String column : columns) {
            Set<String> expected = new HashSet<>();
            if (insert.contains(column)) {
                expected.add("INSERT");
            }
            if (update.contains(column)) {
                expected.add("UPDATE");
            }
            require(observed.getOrDefault(column, Set.of()).equals(expected), "COLUMN_PRIVILEGES");
        }
    }

    private static void verifyDomains(Connection connection, long owner, long broker, int timeoutSeconds)
            throws SQLException {
        Set<String> domains = new HashSet<>();
        try (var statement = statement(connection, timeoutSeconds,
                "SELECT t.typname,t.typowner::pg_catalog.int8 FROM pg_catalog.pg_type t JOIN pg_catalog.pg_namespace n "
                + "ON n.oid=t.typnamespace WHERE n.nspname=? AND t.typtype='d'", SCHEMA);
                var rows = statement.executeQuery()) {
            while (rows.next()) {
                require(rows.getLong(2) == owner && PostgresRefundDeployment.DOMAINS.contains(rows.getString(1))
                        && domains.add(rows.getString(1)), "TARGET_DOMAIN_OWNER");
            }
        }
        require(domains.equals(PostgresRefundDeployment.DOMAINS), "TARGET_DOMAIN_SET");
        for (String name : domains) {
            exactAcl(acl(connection, timeoutSeconds,
                            "SELECT x.grantee::pg_catalog.int8,x.privilege_type,x.is_grantable FROM pg_catalog.pg_type t "
                            + "JOIN pg_catalog.pg_namespace n ON n.oid=t.typnamespace "
                            + "CROSS JOIN LATERAL pg_catalog.aclexplode(COALESCE(t.typacl,pg_catalog.acldefault('T',t.typowner))) x "
                            + "WHERE n.nspname=? AND t.typname=? AND t.typtype='d'", SCHEMA, name), owner, broker,
                    Set.of("USAGE"));
        }
    }

    private static void verifyFunctions(Connection connection, long owner, int timeoutSeconds) throws SQLException {
        Set<String> functions = new HashSet<>();
        try (var statement = statement(connection, timeoutSeconds,
                "SELECT p.oid::pg_catalog.int8,p.proname,p.proowner::pg_catalog.int8,p.pronargs,p.prosecdef,p.prokind::pg_catalog.text,"
                + "p.prorettype='pg_catalog.trigger'::pg_catalog.regtype FROM pg_catalog.pg_proc p "
                + "JOIN pg_catalog.pg_namespace n ON n.oid=p.pronamespace WHERE n.nspname=?", SCHEMA);
                var rows = statement.executeQuery()) {
            while (rows.next()) {
                String name = rows.getString(2);
                require(PostgresRefundDeployment.FUNCTIONS.contains(name) && functions.add(name)
                        && rows.getLong(3) == owner && rows.getInt(4) == 0 && !rows.getBoolean(5)
                        && rows.getString(6).equals("f") && rows.getBoolean(7), "TARGET_FUNCTION_CONTRACT");
                exactAcl(acl(connection, timeoutSeconds,
                                "SELECT x.grantee::pg_catalog.int8,x.privilege_type,x.is_grantable FROM pg_catalog.pg_proc p "
                                + "CROSS JOIN LATERAL pg_catalog.aclexplode(COALESCE(p.proacl,pg_catalog.acldefault('f',p.proowner))) x "
                                + "WHERE p.oid=?::pg_catalog.oid", rows.getLong(1)), owner, -1, Set.of());
            }
        }
        require(functions.equals(PostgresRefundDeployment.FUNCTIONS), "TARGET_FUNCTION_SET");
    }

    private static void verifyBusinessDomain(Connection connection, ScopeContext domain, String account,
            int timeoutSeconds) throws SQLException {
        try (var statement = statement(connection, timeoutSeconds,
                "SELECT authority_id,tenant_id,application_id FROM cfa_refund.security_guard");
                var rows = statement.executeQuery()) {
            require(rows.next() && domain.authorityId().equals(rows.getString(1))
                    && domain.tenantId().equals(rows.getString(2)) && domain.applicationId().equals(rows.getString(3))
                    && !rows.next(), "SINGLE_TARGET_DOMAIN");
        }
        for (String table : List.of("permission_grant", "refund_request", "approval_registry", "orders",
                "refund_receipt")) {
            String predicate = "authority_id<>? OR tenant_id<>? OR application_id<>?";
            Object[] values = {domain.authorityId(), domain.tenantId(), domain.applicationId()};
            if (!table.equals("approval_registry")) {
                predicate += " OR account_id<>?";
                values = new Object[] {domain.authorityId(), domain.tenantId(), domain.applicationId(), account};
            }
            // Table names are the closed first-party list above; neither SQL identifiers nor SQL enter from a caller.
            try (var statement = statement(connection, timeoutSeconds,
                    "SELECT 1 FROM cfa_refund." + table + " WHERE " + predicate + " LIMIT 1", values);
                    var rows = statement.executeQuery()) {
                require(!rows.next(), "SINGLE_TARGET_ACCOUNT");
            }
        }
    }

    private record Acl(long grantee, String privilege, boolean grantable) {}

    private static List<Acl> acl(Connection connection, int timeoutSeconds, String sql, Object... arguments)
            throws SQLException {
        List<Acl> result = new ArrayList<>();
        try (var statement = statement(connection, timeoutSeconds, sql, arguments);
                var rows = statement.executeQuery()) {
            while (rows.next()) {
                require(result.size() < MAX_ROWS, "ACL_BOUND");
                result.add(new Acl(rows.getLong(1), rows.getString(2), rows.getBoolean(3)));
            }
        }
        return result;
    }

    private static void exactAcl(List<Acl> entries, long owner, long broker, Set<String> expected) {
        Set<String> actual = new HashSet<>();
        for (Acl entry : entries) {
            if (entry.grantee == owner) {
                continue;
            }
            require(entry.grantee == broker && !entry.grantable && actual.add(entry.privilege), "OBJECT_GRANTEE");
        }
        require(actual.equals(expected), "OBJECT_PRIVILEGES");
    }

    private static PreparedStatement statement(Connection connection, int timeoutSeconds, String sql,
            Object... arguments) throws SQLException {
        PreparedStatement result = connection.prepareStatement(sql);
        try {
            result.setQueryTimeout(timeoutSeconds);
            result.setMaxRows(MAX_ROWS + 1);
            for (int index = 0; index < arguments.length; index++) {
                result.setObject(index + 1, arguments[index]);
            }
            return result;
        } catch (SQLException | RuntimeException failure) {
            try {
                result.close();
            } catch (SQLException ignored) {
                /* retain the original failure */
            }
            throw failure;
        }
    }

    private static void release(Connection connection, boolean verified) {
        if (connection == null) {
            return;
        }
        if (!verified) {
            try {
                connection.abort(Runnable::run);
            } catch (SQLException | RuntimeException unconfirmed) {
                // Never return a possibly live rejected handle to its pool.
                return;
            }
        }
        try {
            connection.close();
        } catch (SQLException | RuntimeException ignored) {
            // close may already have returned the physical connection; never abort a possible next borrower.
        }
    }

    private static void require(boolean accepted, String reason) {
        if (!accepted) {
            throw invalid(reason);
        }
    }

    private static Rejected invalid(String reason) {
        return new Rejected(reason);
    }

    private static final class Rejected extends IllegalStateException {
        private static final long serialVersionUID = 1L;

        private Rejected(String reason) {
            super("Refund database deployment rejected: " + reason);
        }
    }
}
