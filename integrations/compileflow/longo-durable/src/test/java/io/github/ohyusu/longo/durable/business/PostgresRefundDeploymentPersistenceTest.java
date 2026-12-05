package io.github.ohyusu.longo.durable.business;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.sql.Connection;
import java.sql.SQLException;
import java.util.HashMap;
import java.util.Map;
import javax.sql.DataSource;
import org.flywaydb.core.Flyway;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.postgresql.ds.PGSimpleDataSource;

/**
 * Physical catalog regression on the configured disposable target test database.
 * The persistence changes are rolled back; this does not crash PostgreSQL, start a Managed Host,
 * or qualify native execution/adoption. Existing target data and objects are never dropped.
 */
@EnabledIfEnvironmentVariable(named = "LONGO_DURABLE_TEST_URL", matches = ".+")
class PostgresRefundDeploymentPersistenceTest {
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
        Flyway.configure().dataSource(database).table("cfa_refund_schema_history")
                .baselineOnMigrate(true).baselineVersion("0")
                .locations("classpath:db/longo-refund/postgres").load().migrate();
    }

    @Test
    void unloggedReceiptAndRefundCannotPassTheSharedInstallationAndStartupGate() throws Exception {
        try (Connection connection = database.getConnection()) {
            connection.setAutoCommit(false);
            long owner;
            try {
                try (var statement = connection.createStatement()) {
                    statement.execute("SET LOCAL lock_timeout='3s'");
                    statement.execute("SET LOCAL statement_timeout='10s'");
                }
                owner = schemaOwner(connection);
                assertPersistence(connection, "p");
                PostgresRefundDeployment.verifyOwnedObjects(connection, owner);

                // The referencing refund table changes first; the order/guard tables remain permanent.
                try (var statement = connection.createStatement()) {
                    statement.execute("ALTER TABLE cfa_refund.refund SET UNLOGGED");
                    statement.execute("ALTER TABLE cfa_refund.refund_receipt SET UNLOGGED");
                }
                assertPersistence(connection, "u");
                IllegalStateException rejected = assertThrows(IllegalStateException.class,
                        () -> PostgresRefundDeployment.verifyOwnedObjects(connection, owner));
                assertEquals("Target tables must be permanent", rejected.getMessage());
            } finally {
                connection.rollback();
            }

            assertPersistence(connection, "p");
            PostgresRefundDeployment.verifyOwnedObjects(connection, owner);
            connection.rollback();
        }
    }

    private static long schemaOwner(Connection connection) throws SQLException {
        try (var statement = connection.prepareStatement(
                "SELECT nspowner FROM pg_catalog.pg_namespace WHERE nspname='cfa_refund'");
                var rows = statement.executeQuery()) {
            assertTrue(rows.next());
            long owner = rows.getLong(1);
            assertFalse(rows.next());
            return owner;
        }
    }

    private static void assertPersistence(Connection connection, String expected) throws SQLException {
        Map<String, String> actual = new HashMap<>();
        try (var statement = connection.prepareStatement(
                "SELECT c.relname,c.relpersistence FROM pg_catalog.pg_class c "
                + "JOIN pg_catalog.pg_namespace n ON n.oid=c.relnamespace "
                + "WHERE n.nspname='cfa_refund' AND c.relname IN "
                + "('refund','refund_pkey','refund_receipt','refund_receipt_pkey')");
                var rows = statement.executeQuery()) {
            while (rows.next()) actual.put(rows.getString(1), rows.getString(2));
        }
        assertEquals(Map.of("refund", expected, "refund_pkey", expected,
                "refund_receipt", expected, "refund_receipt_pkey", expected), actual);
    }
}
