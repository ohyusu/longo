package io.github.ohyusu.longo.durable.postgres;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.sql.Connection;
import java.sql.SQLException;
import javax.sql.DataSource;
import org.flywaydb.core.Flyway;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.postgresql.ds.PGSimpleDataSource;

/**
 * Real catalog checks for the existing base application startup gate. The caller supplies a
 * disposable PostgreSQL database. DDL is rolled back; no schema is cleaned or dropped.
 * This does not qualify crash recovery or the optional full Session contract.
 */
@EnabledIfEnvironmentVariable(named = "LONGO_DURABLE_TEST_URL", matches = ".+")
class PostgresApplicationPersistenceTest {
    private static DataSource database;

    @BeforeAll
    static void schema() {
        var pg = new PGSimpleDataSource();
        pg.setURL(System.getenv("LONGO_DURABLE_TEST_URL"));
        pg.setUser(System.getenv().getOrDefault("LONGO_DURABLE_TEST_USER", "postgres"));
        pg.setPassword(System.getenv().getOrDefault("LONGO_DURABLE_TEST_PASSWORD", ""));
        pg.setConnectTimeout(3);
        pg.setSocketTimeout(15);
        database = pg;
        Flyway.configure().dataSource(database).baselineOnMigrate(true).baselineVersion("0")
                .locations("classpath:db/compileflow-durable/postgres/migration").load().migrate();
        Flyway.configure().dataSource(database).table("cfa_evidence_schema_history")
                .baselineOnMigrate(true).baselineVersion("0")
                .locations("classpath:db/longo/durable").load().migrate();
    }

    @Test
    void originalReceiptMustRemainPermanentAlongsideNativeExecutionFacts() throws Exception {
        try (Connection connection = database.getConnection()) {
            connection.setAutoCommit(false);
            try {
                bound(connection);
                PostgresDurableAgentApplication.validatePersistence(connection, false);
                assertReceiptPersistence(connection, "p");
                try (var statement = connection.createStatement()) {
                    statement.execute("ALTER TABLE public.cfa_durable_receipt SET UNLOGGED");
                }
                assertReceiptPersistence(connection, "u");
                SQLException failure = assertThrows(SQLException.class,
                        () -> PostgresDurableAgentApplication.validatePersistence(connection, false));
                assertEquals("Longo durable relations must be permanent and resolve to their original public objects",
                        failure.getMessage());
            } finally {
                connection.rollback();
            }
            assertReceiptPersistence(connection, "p");
            PostgresDurableAgentApplication.validatePersistence(connection, false);
            connection.rollback();
        }
    }

    @Test
    void temporaryReceiptShadowIsRejectedEvenWhenCurrentSchemaIsPublic() throws Exception {
        try (Connection connection = database.getConnection()) {
            connection.setAutoCommit(false);
            try {
                bound(connection);
                PostgresDurableAgentApplication.validatePersistence(connection, false);
                try (var statement = connection.createStatement()) {
                    statement.execute("CREATE TEMP TABLE cfa_durable_receipt (marker integer)");
                    try (var rows = statement.executeQuery("SELECT current_schema()")) {
                        assertTrue(rows.next());
                        assertEquals("public", rows.getString(1));
                    }
                }
                assertThrows(SQLException.class,
                        () -> PostgresDurableAgentApplication.validatePersistence(connection, false));
            } finally {
                connection.rollback();
            }
            PostgresDurableAgentApplication.validatePersistence(connection, false);
            connection.rollback();
        }
    }

    private static void bound(Connection connection) throws SQLException {
        try (var statement = connection.createStatement()) {
            statement.execute("SET LOCAL search_path = public");
            statement.execute("SET LOCAL lock_timeout = '3s'");
            statement.execute("SET LOCAL statement_timeout = '10s'");
        }
    }

    private static void assertReceiptPersistence(Connection connection, String expected) throws SQLException {
        try (var statement = connection.createStatement();
                var rows = statement.executeQuery(
                        "SELECT relpersistence FROM pg_catalog.pg_class WHERE oid='public.cfa_durable_receipt'::regclass "
                        + "OR oid IN (SELECT indexrelid FROM pg_catalog.pg_index "
                        + "WHERE indrelid='public.cfa_durable_receipt'::regclass)")) {
            int objects = 0;
            while (rows.next()) {
                assertEquals(expected, rows.getString(1));
                objects++;
            }
            assertTrue(objects >= 2, "The original table and its primary-key index were inspected");
        }
    }
}
