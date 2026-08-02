package com.alibaba.compileflow.agent.governance;

import com.alibaba.compileflow.agent.api.Agent;
import com.alibaba.compileflow.agent.api.attestation.RunAttestationContext;
import com.alibaba.compileflow.agent.api.attestation.RuntimeAttestation;
import com.alibaba.compileflow.agent.api.attestation.TurnAttestationContext;
import com.alibaba.compileflow.agent.api.identity.MessageId;
import com.alibaba.compileflow.agent.api.identity.RunId;
import com.alibaba.compileflow.agent.api.identity.TurnId;
import com.alibaba.compileflow.agent.api.message.AgentMessage;
import com.alibaba.compileflow.agent.api.model.ModelRequest;
import com.alibaba.compileflow.agent.api.model.ModelResponse;
import com.alibaba.compileflow.agent.api.runtime.AgentRequest;
import com.alibaba.compileflow.agent.testkit.ScriptedModel;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.Set;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class FileRuntimeAttestorTest {

    private static final Instant NOW =
            Instant.parse("2026-08-02T00:00:00Z");

    @TempDir
    Path temporaryDirectory;

    @Test
    void persistsHashChainedSnapshotsWithoutRawApplicationData()
            throws Exception {
        Agent agent = definition();
        ApplicationManifest manifest = manifest(agent);
        GovernanceSnapshotRecorder snapshots = recorder(manifest);
        Path auditFile = temporaryDirectory.resolve("governance.cfaudit");
        RuntimeAttestation run;

        try (FileRuntimeAttestor attestor = new FileRuntimeAttestor(
                auditFile, snapshots)) {
            RunAttestationContext runContext = new RunAttestationContext(
                    RunId.of("run-sensitive-1"),
                    agent,
                    AgentRequest.text("customer secret 123"),
                    Set.of("orders.read"),
                    NOW);
            run = attestor.attestRun(runContext)
                    .toCompletableFuture().join();
            attestor.attestTurn(new TurnAttestationContext(
                            runContext.runId(),
                            TurnId.of("turn-sensitive-1"),
                            agent,
                            new ModelRequest(
                                    List.of(AgentMessage.user(
                                            MessageId.of("message-sensitive-1"),
                                            "tool argument secret 456")),
                                    List.of(),
                                    Map.of()),
                            java.util.Optional.of(run.digest()),
                            List.of("session"),
                            NOW.plusSeconds(1)))
                    .toCompletableFuture().join();

            assertThat(attestor.recordCount()).isEqualTo(2);
        }

        String persisted = Files.readString(
                auditFile, StandardCharsets.UTF_8);
        assertThat(persisted)
                .startsWith("compileflow-agent-audit\t1\n")
                .doesNotContain("customer secret 123")
                .doesNotContain("tool argument secret 456");
        assertThat(persisted.lines()).hasSize(3);

        try (FileRuntimeAttestor reopened = new FileRuntimeAttestor(
                auditFile, recorder(manifest))) {
            assertThat(reopened.recordCount()).isEqualTo(2);
            reopened.attestRun(new RunAttestationContext(
                            RunId.of("run-sensitive-2"),
                            agent,
                            AgentRequest.text("another secret"),
                            Set.of(),
                            NOW.plusSeconds(2)))
                    .toCompletableFuture().join();
            assertThat(reopened.recordCount()).isEqualTo(3);
        }

        assertThat(Files.readString(auditFile).lines()).hasSize(4);
    }

    @Test
    void refusesCorruptOrPartiallyWrittenHistory() throws Exception {
        Agent agent = definition();
        Path auditFile = temporaryDirectory.resolve("corrupt.cfaudit");
        try (FileRuntimeAttestor attestor = new FileRuntimeAttestor(
                auditFile, recorder(manifest(agent)))) {
            attestor.attestRun(new RunAttestationContext(
                            RunId.of("run-1"),
                            agent,
                            AgentRequest.text("hello"),
                            Set.of(),
                            NOW))
                    .toCompletableFuture().join();
        }
        String valid = Files.readString(auditFile);
        Files.writeString(
                auditFile,
                valid.substring(0, valid.length() - 2),
                StandardCharsets.UTF_8);

        assertThatThrownBy(() -> new FileRuntimeAttestor(
                auditFile, recorder(manifest(agent))))
                .isInstanceOf(IOException.class)
                .hasMessageContaining("partial record");
    }

    @Test
    void capacityRejectionIsKnownBeforeAnyRecordBytesAreWritten()
            throws Exception {
        Agent agent = definition();
        GovernanceSnapshotRecorder snapshots = recorder(manifest(agent));
        Path auditFile = temporaryDirectory.resolve("bounded.cfaudit");
        try (FileRuntimeAttestor attestor = new FileRuntimeAttestor(
                auditFile, snapshots, 128)) {
            RunId rejectedRun = RunId.of("run-1");
            assertThatThrownBy(() -> attestor.attestRun(
                            new RunAttestationContext(
                                    rejectedRun,
                                    agent,
                                    AgentRequest.text("hello"),
                                    Set.of(),
                                    NOW))
                    .toCompletableFuture().join())
                    .hasCauseInstanceOf(IllegalStateException.class)
                    .hasMessageContaining("capacity");
            assertThat(attestor.recordCount()).isZero();
            assertThat(snapshots.runSnapshot(rejectedRun)).isEmpty();
        }

        assertThat(Files.readString(auditFile))
                .isEqualTo("compileflow-agent-audit\t1\n");
    }

    @Test
    void holdsAnExclusiveWriterLockForItsLifetime() throws Exception {
        Agent agent = definition();
        Path auditFile = temporaryDirectory.resolve("locked.cfaudit");
        try (FileRuntimeAttestor first = new FileRuntimeAttestor(
                auditFile, recorder(manifest(agent)))) {
            assertThat(first.path()).isEqualTo(auditFile.toAbsolutePath());
            assertThatThrownBy(() -> new FileRuntimeAttestor(
                    auditFile, recorder(manifest(agent))))
                    .isInstanceOf(IOException.class)
                    .hasMessageContaining("locked");
        }
    }

    @Test
    void rejectsAfterCloseWithoutMutatingTheSnapshotRecorder()
            throws Exception {
        Agent agent = definition();
        ApplicationManifest manifest = manifest(agent);
        GovernanceSnapshotRecorder snapshots = recorder(manifest);
        FileRuntimeAttestor attestor = new FileRuntimeAttestor(
                temporaryDirectory.resolve("closed.cfaudit"), snapshots);
        attestor.close();
        RunId runId = RunId.of("run-after-close");

        assertThatThrownBy(() -> attestor.attestRun(
                        new RunAttestationContext(
                                runId,
                                agent,
                                AgentRequest.text("hello"),
                                Set.of(),
                                NOW))
                .toCompletableFuture().join())
                .hasCauseInstanceOf(IllegalStateException.class)
                .hasMessageContaining("closed");
        assertThat(snapshots.runSnapshot(runId)).isEmpty();
    }

    private static GovernanceSnapshotRecorder recorder(
            ApplicationManifest manifest) {
        return new GovernanceSnapshotRecorder(
                manifest, List.of(), List.of());
    }

    private static ApplicationManifest manifest(Agent agent) {
        return ApplicationManifest.create(
                "audit-test",
                "1.0.0",
                Set.of(ReliabilityLevel.GOVERNED),
                List.of(agent),
                NOW);
    }

    private static Agent definition() {
        ScriptedModel model = new ScriptedModel("audit-model")
                .enqueue(ModelResponse.completed(
                        AgentMessage.assistant(
                                MessageId.of("audit-response"),
                                "done",
                                List.of())));
        return Agent.builder()
                .id("audit-agent")
                .version("1.0.0")
                .instructions("Audit safely")
                .model(model)
                .build();
    }
}
