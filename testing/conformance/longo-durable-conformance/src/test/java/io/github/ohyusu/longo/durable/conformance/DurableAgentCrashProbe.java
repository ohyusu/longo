package io.github.ohyusu.longo.durable.conformance;

import io.github.ohyusu.longo.api.identity.RunId;
import io.github.ohyusu.longo.api.runtime.AgentRequest;
import io.github.ohyusu.longo.durable.evidence.PostgresDurableEvidenceStore;
import com.alibaba.compileflow.durable.postgres.PostgresDurableStore;
import com.alibaba.compileflow.engine.config.ProcessRuntimeMode;
import java.nio.file.Path;

/**
 * Fresh JVM stopped by the parent only after a database-observable, exact crash cut point.
 */
public final class DurableAgentCrashProbe {
    private DurableAgentCrashProbe() {
    }

    public static void main(String[] args) throws Exception {
        try (var database = DurablePostgresFixture.faultConnections(DurablePostgresFixture.fromEnvironment())) {
            run(args, database);
        }
    }

    private static void run(String[] args, javax.sql.DataSource database) throws Exception {
        var evidence = new PostgresDurableEvidenceStore(database, args[1], 5);
        var fault =
                DurableAgentFaultFixture.cutStore(evidence, DurableAgentFaultFixture.Cut.valueOf(args[3]),
                        Path.of(args[4]));
        var deployment = DurableAgentFaultFixture.deployment(args[2], null, false);
        try (var host = DurableAgentFaultFixture.createHost(ProcessRuntimeMode.valueOf(args[5]), fault,
                new PostgresDurableStore(database), deployment)) {
            host.start();
            host.agents().start(RunId.of(args[0]), deployment, AgentRequest.text("charge once"));
            Thread.sleep(120_000);
            throw new IllegalStateException("Crash marker was not consumed by the parent");
        }
    }
}
