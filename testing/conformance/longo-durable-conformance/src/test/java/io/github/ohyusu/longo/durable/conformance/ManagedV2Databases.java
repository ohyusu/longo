package io.github.ohyusu.longo.durable.conformance;

import io.github.ohyusu.longo.durable.business.PostgresRefundDeployment;
import java.sql.SQLException;
import javax.sql.DataSource;
import org.flywaydb.core.Flyway;
import org.postgresql.ds.PGSimpleDataSource;

/**
 * Explicit test-only credentials and physical source/target split. No production credential loader.
 */
record ManagedV2Databases(DataSource source, DataSource targetAdmin, DataSource targetBroker,
        PostgresRefundDeployment.Binding binding, String targetUrl) {
    static ManagedV2Databases open(String sourceVariable) throws SQLException {
        String sourceUrl = required(sourceVariable);
        String targetUrl = required(sourceVariable.replace("_TEST_URL", "_TARGET_TEST_URL"));
        if (sourceUrl.equals(targetUrl)) {
            throw new IllegalArgumentException("Source and target need separate databases");
        }
        var source =
                connection(sourceUrl, required("LONGO_MANAGED_V2_SOURCE_USER"), required("LONGO_MANAGED_V2_SOURCE_PASSWORD"));
        var admin =
                connection(targetUrl, required("LONGO_MANAGED_V2_ADMIN_USER"), required("LONGO_MANAGED_V2_ADMIN_PASSWORD"));
        var broker =
                connection(targetUrl, required("LONGO_MANAGED_V2_TARGET_USER"), required("LONGO_MANAGED_V2_TARGET_PASSWORD"));
        String database;
        try (var c = admin.getConnection();
                var s = c.createStatement();
                var r = s.executeQuery("SELECT current_database()")) {
            if (!r.next()) {
                throw new SQLException("Target database identity missing");
            }
            database = r.getString(1);
        }
        var roles = new PostgresRefundDeployment.Roles(required("LONGO_MANAGED_V2_OWNER_ROLE"),
                required("LONGO_MANAGED_V2_TARGET_USER"), required("LONGO_MANAGED_V2_SOURCE_USER"),
                required("LONGO_MANAGED_V2_WORKLOAD_USER"));
        return new ManagedV2Databases(source, admin, broker, new PostgresRefundDeployment.Binding(database, roles),
                targetUrl);
    }

    void installTarget() throws Exception {
        Flyway
            .configure()
            .dataSource(targetAdmin)
            .table("cfa_refund_schema_history")
            .baselineOnMigrate(true)
            .baselineVersion("0")
            .locations("classpath:db/longo-refund/postgres")
            .load()
            .migrate();
        PostgresRefundDeployment.install(targetAdmin, binding);
    }

    DataSource targetAsSource() {
        return connection(targetUrl, required("LONGO_MANAGED_V2_SOURCE_USER"), required("LONGO_MANAGED_V2_SOURCE_PASSWORD"));
    }

    DataSource targetAsWorkload() {
        return connection(targetUrl, required("LONGO_MANAGED_V2_WORKLOAD_USER"),
                required("LONGO_MANAGED_V2_WORKLOAD_PASSWORD"));
    }

    static PGSimpleDataSource connection(String url, String user, String password) {
        var source = new PGSimpleDataSource();
        source.setURL(url);
        source.setUser(user);
        source.setPassword(password);
        source.setConnectTimeout(3);
        source.setSocketTimeout(20);
        return source;
    }

    static String required(String variable) {
        String value = System.getenv(variable);
        if (value == null || value.isBlank()) {
            throw new IllegalStateException(variable + " is required");
        }
        return value;
    }

    @Override
    public String toString() {
        return "ManagedV2Databases[redacted]";
    }
}
