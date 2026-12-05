package io.github.ohyusu.longo.example.managed;

import io.github.ohyusu.longo.service.application.storage.ManagedFiles;
import io.github.ohyusu.longo.durable.business.PostgresRefundDeployment;
import io.github.ohyusu.longo.protocol.json.StrictJsonReader;
import java.nio.file.Path;
import java.util.Set;
import javax.sql.DataSource;
import org.flywaydb.core.Flyway;
import static io.github.ohyusu.longo.example.managed.ManagedConfiguration.*;

/**
 * Explicit administrator entry point; service startup never invokes it. Does not create databases or roles.
 */
public final class ManagedAdmin {
    private ManagedAdmin() {
    }

    public static void main(String[] arguments) {
        try {
            if (arguments.length != 1) {
                throw invalid();
            }
            Path file = Path.of(arguments[0]).toAbsolutePath().normalize();
            var fields = object(StrictJsonReader.read(ManagedFiles.read(file, 65536), 65536).root(),
                    Set.of("schema", "source"), Set.of("targetAdmin", "targetDeployment"));
            if (!text(fields, "schema").equals("cfa.managed-starter-install/v1")
                    || fields.containsKey("targetAdmin") != fields.containsKey("targetDeployment")) {
                throw invalid();
            }
            DataSource source = database(fields.get("source"), file.getParent());
            DataSource target =
                    fields.containsKey("targetAdmin") ? database(fields.get("targetAdmin"), file.getParent()) : null;
            var binding = target == null ? null : deployment(fields.get("targetDeployment"));
            if (target != null) {
                String sourceIdentity = identity(source, null, false);
                String targetIdentity = identity(target, binding.database(), true);
                if (sourceIdentity.equals(targetIdentity)) {
                    throw invalid();
                }
            }
            Flyway
                .configure()
                .dataSource(source)
                .locations("classpath:db/compileflow-durable/postgres/migration")
                .load()
                .migrate();
            migrate(source, "cfa_evidence_schema_history", "classpath:db/longo/durable");
            migrate(source, "cfa_session_schema_history", "classpath:db/longo/session");
            if (target != null) {
                Flyway
                    .configure()
                    .dataSource(target)
                    .table("cfa_refund_schema_history")
                    .locations("classpath:db/longo-refund/postgres")
                    .load()
                    .migrate();
                PostgresRefundDeployment.install(target, binding);
            }
            System.out.println("Installation confirmed; no service started");
        } catch (Exception failure) {
            System.err.println("Installation not confirmed; inspect deployment state before retrying");
            System.exit(1);
        }
    }

    private static String identity(DataSource database, String expected, boolean administrator) throws Exception {
        try (var connection = database.getConnection();
                var statement = connection.prepareStatement(
                        "SELECT pg_catalog.current_database(), pg_catalog.inet_server_addr()::pg_catalog.text, pg_"
                        + "catalog.inet_server_port(), rolsuper FROM pg_catalog.pg_roles WHERE rolname=current_user")) {
            statement.setQueryTimeout(10);
            try (var rows = statement.executeQuery()) {
                if (!rows.next() || (expected != null && !expected.equals(rows.getString(1)))
                        || (administrator && !rows.getBoolean(4))) {
                    throw invalid();
                }
                return rows.getString(1) + "@" + rows.getString(2) + ":" + rows.getInt(3);
            }
        }
    }

    private static void migrate(DataSource source, String table, String location) {
        Flyway
            .configure()
            .dataSource(source)
            .table(table)
            .baselineOnMigrate(true)
            .baselineVersion("0")
            .locations(location)
            .load()
            .migrate();
    }
}
