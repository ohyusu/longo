package io.github.ohyusu.longo.durable.conformance;

import com.zaxxer.hikari.HikariConfig;
import com.zaxxer.hikari.HikariDataSource;
import java.sql.SQLException;
import java.util.UUID;
import javax.sql.DataSource;
import org.flywaydb.core.Flyway;
import org.postgresql.ds.PGSimpleDataSource;

/**
 * Shared explicit database setup; never cleans a database or owns application resources.
 */
final class DurablePostgresFixture {
    // CREATE/DROP DATABASE copy or synchronize database files. Their administrative
    // budget is independent of the execution connection's 10-second socket bound.
    private static final int DATABASE_DDL_TIMEOUT_SECONDS = 60;

    private DurablePostgresFixture() {
    }

    static PGSimpleDataSource fromEnvironment() {
        return fromEnvironment("LONGO_DURABLE_TEST_URL");
    }

    static PGSimpleDataSource fromEnvironment(String databaseVariable) {
        var database = new PGSimpleDataSource();
        String url = System.getenv(databaseVariable);
        if (url == null || url.isBlank()) {
            throw new IllegalStateException(databaseVariable + " must identify an isolated test database");
        }
        database.setURL(url);
        database.setUser(System.getenv().getOrDefault("LONGO_DURABLE_TEST_USER", "postgres"));
        database.setPassword(System.getenv().getOrDefault("LONGO_DURABLE_TEST_PASSWORD", ""));
        database.setConnectTimeout(3);
        database.setSocketTimeout(10);
        return database;
    }

    /**
     * Creates a fresh, test-owned database retained for diagnosis. Administrative
     * DDL uses its own budget; the returned execution connection keeps the normal
     * socket bound. A lost DDL acknowledgement is not retried or treated as success.
     */
    static PGSimpleDataSource retainedDatabase(String databaseVariable, String purpose) throws SQLException {
        if (!purpose.matches("[a-z][a-z0-9_]{0,23}")) {
            throw new IllegalArgumentException("Invalid test database purpose");
        }
        var admin = fromEnvironment(databaseVariable);
        admin.setSocketTimeout(DATABASE_DDL_TIMEOUT_SECONDS + 5);
        String name = "cfa_" + purpose + "_" + UUID.randomUUID().toString().replace("-", "");
        executeDatabaseDdl(admin, "CREATE DATABASE " + name + " TEMPLATE template0", name);
        var database = fromEnvironment(databaseVariable);
        database.setDatabaseName(name);
        database.setCurrentSchema("public");
        return database;
    }

    /**
     * A fault scenario owns its own CF claim space as well as its evidence namespace.
     * The PostgreSQL protocol uses the public schema, so search_path is not isolation.
     * The configured test database is only the administrative connection for this fixture.
     */
    static IsolatedDatabase isolatedFaultDatabase() throws SQLException {
        PGSimpleDataSource admin = fromEnvironment();
        admin.setSocketTimeout(DATABASE_DDL_TIMEOUT_SECONDS + 5);
        var isolated = createFaultDatabase(admin, "template0");
        try {
            migrate(isolated.database());
            return isolated;
        } catch (RuntimeException | Error failure) {
            try { isolated.close(); }
            catch (SQLException cleanup) { failure.addSuppressed(cleanup); }
            throw failure;
        }
    }

    private static IsolatedDatabase createFaultDatabase(PGSimpleDataSource admin, String template) throws SQLException {
        if (!template.equals("template0") && !template.matches("cfa_fault_[a-f0-9]{32}"))
            throw new IllegalArgumentException("Not an isolated fault fixture template");
        String name = "cfa_fault_" + UUID.randomUUID().toString().replace("-", "");
        executeDatabaseDdl(admin, "CREATE DATABASE " + name + " TEMPLATE " + template, name);
        PGSimpleDataSource database = fromEnvironment();
        database.setDatabaseName(name);
        return new IsolatedDatabase(admin, database, name);
    }

    record IsolatedDatabase(PGSimpleDataSource admin, PGSimpleDataSource database, String name) implements AutoCloseable {
        /** Clones a migrated, unused template into a new independent claim space. */
        IsolatedDatabase fork() throws SQLException {
            return createFaultDatabase(admin, name);
        }

        @Override
        public void close() throws SQLException {
            // Do not force-disconnect a live worker. A still-owned test database must fail cleanup.
            if (!name.matches("cfa_fault_[a-f0-9]{32}") || !name.equals(database.getDatabaseName()))
                throw new IllegalStateException("Not the original fault fixture database");
            executeDatabaseDdl(admin, "DROP DATABASE " + name, name);
        }
    }

    private static void executeDatabaseDdl(PGSimpleDataSource admin, String sql, String databaseName) throws SQLException {
        try (var connection = admin.getConnection(); var statement = connection.createStatement()) {
            statement.setQueryTimeout(DATABASE_DDL_TIMEOUT_SECONDS);
            statement.execute(sql);
        } catch (SQLException failure) {
            // Preserve the original name for investigation. A lost CREATE acknowledgement
            // is not permission to retry blindly or drop a database with uncertain ownership.
            throw new SQLException("Test fixture database operation failed for " + databaseName,
                    failure.getSQLState(), failure.getErrorCode(), failure);
        }
    }

    /** Owns a bounded connection pool for the case, not the administrative database. */
    static HikariDataSource faultConnections(PGSimpleDataSource source) {
        var configuration = new HikariConfig();
        configuration.setDataSource(source);
        configuration.setMaximumPoolSize(8);
        configuration.setMinimumIdle(0);
        configuration.setPoolName("durable-fault-" + source.getDatabaseName());
        return new HikariDataSource(configuration);
    }

    /** Explicit non-publication assembly for tests that drive native commits without starting workers. */
    static com.alibaba.compileflow.common.extension.ExtensionResources controlOnlyResources(
            DataSource database, String scope) {
        return com.alibaba.compileflow.common.extension.ExtensionResources.builder()
                .bind(io.github.ohyusu.longo.durable.DurableAgentPublication.class,
                        io.github.ohyusu.longo.durable.DurableAgentPublication.NONE)
                .bind(io.github.ohyusu.longo.durable.evidence.DurableEvidenceStore.class,
                        new io.github.ohyusu.longo.durable.evidence.PostgresDurableEvidenceStore(database, scope, 5))
                .bind(io.github.ohyusu.longo.durable.DurableAgentEventDestination.class, event -> {
                    throw new IllegalStateException("Control-only fixture does not deliver events");
                }).build();
    }

    static void migrate(DataSource database) {
        Flyway
            .configure()
            .dataSource(database)
            .locations("classpath:db/compileflow-durable/postgres/migration")
            .load()
            .migrate();
        Flyway
            .configure()
            .dataSource(database)
            .table("cfa_evidence_schema_history")
            .baselineOnMigrate(true)
            .baselineVersion("0")
            .locations("classpath:db/longo/durable")
            .load()
            .migrate();
    }
}
