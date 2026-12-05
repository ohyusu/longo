package io.github.ohyusu.longo.governance.attestation;

import io.github.ohyusu.longo.api.Agent;
import io.github.ohyusu.longo.api.identity.MessageId;
import io.github.ohyusu.longo.api.identity.RunId;
import io.github.ohyusu.longo.api.identity.TurnId;
import io.github.ohyusu.longo.api.identity.AgentDefinitionDigests;
import io.github.ohyusu.longo.api.message.AgentMessage;
import io.github.ohyusu.longo.governance.attestation.StepAttestationContext;
import io.github.ohyusu.longo.governance.manifest.ApplicationManifest;
import io.github.ohyusu.longo.harness.AgentHarness;
import io.github.ohyusu.longo.harness.step.HarnessStepContext;
import io.github.ohyusu.longo.harness.step.HarnessStepSnapshot;
import io.github.ohyusu.longo.testkit.ScriptedModel;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.List;
import java.util.Set;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class FileStepAttestorTest {
    private static final Instant NOW = Instant.parse("2026-08-01T00:00:00Z");
    private static final Clock CLOCK = Clock.fixed(NOW, ZoneOffset.UTC);

    @Test
    void sharedRecorderDoesNotStandInForEitherFilesDurableCommit(@TempDir Path directory) throws Exception {
        Agent agent = agent();
        ApplicationManifest manifest = manifest(agent);
        GovernanceSnapshotRecorder recorder = new GovernanceSnapshotRecorder(manifest);
        StepAttestationContext original = context(agent, "run_shared", "turn_shared", "first");
        recorder.attestStep(original).toCompletableFuture().join();
        for (String name : List.of("first.cfaudit", "second.cfaudit")) {
            Path audit = directory.resolve(name);
            try (FileStepAttestor attestor = new FileStepAttestor(audit, recorder)) {
                attestor.attestStep(original).toCompletableFuture().join();
                attestor.attestStep(original).toCompletableFuture().join();
                assertThat(attestor.recordCount()).isEqualTo(1);
            }
            try (FileStepAttestor reopened = new FileStepAttestor(audit, manifest)) {
                reopened.attestStep(original).toCompletableFuture().join();
                assertThat(reopened.recordCount()).isEqualTo(1);
                assertThatThrownBy(() -> reopened
                    .attestStep(context(agent, "run_shared", "turn_shared", "changed"))
                    .toCompletableFuture()
                    .join())
                    .hasCauseInstanceOf(IllegalStateException.class);
            }
        }
    }

    @Test
    void persistsOneRedactedHashChainedRecordPerStep(@TempDir Path directory) throws Exception {
        Agent agent = agent();
        ApplicationManifest manifest = manifest(agent);
        Path audit = directory.resolve("audit.cfaudit");
        StepAttestationContext context = context(agent, "run_1", "turn_1", "private prompt");

        try (FileStepAttestor attestor = new FileStepAttestor(audit, manifest)) {
            var attestation = attestor.attestStep(context).toCompletableFuture().join();
            assertThat(attestation.kind()).isEqualTo("compileflow.step-attestation.v1");
            assertThat(attestor.recordCount()).isEqualTo(1);
        }

        String persisted = Files.readString(audit);
        assertThat(persisted).startsWith("compileflow-agent-audit\t3\n");
        assertThat(persisted.lines()).hasSize(2);
        assertThat(persisted).doesNotContain("private prompt");
        try (FileStepAttestor reopened = new FileStepAttestor(audit, manifest)) {
            assertThat(reopened.recordCount()).isEqualTo(1);
        }
    }

    @Test
    void legacyVersionThreeHistoryCanBeVerifiedAndExtendedWithoutRewriting(@TempDir Path directory) throws Exception {
        Agent agent = agent();
        ApplicationManifest manifest = manifest(agent);
        Path audit = directory.resolve("legacy.cfaudit");
        StepAttestationContext original = context(agent, "legacy_run", "legacy_turn", "original");
        try (FileStepAttestor attestor = new FileStepAttestor(audit, manifest)) {
            attestor.attestStep(original).toCompletableFuture().join();
        }

        String generated = Files.readString(audit);
        String legacy = "compileflow-agent-audit\t3\n"
                + generated.substring(generated.indexOf('\n') + 1);
        Files.writeString(audit, legacy);
        try (FileStepAttestor reopened = new FileStepAttestor(audit, manifest)) {
            assertThat(Files.readString(audit)).isEqualTo(legacy);
            reopened.attestStep(original).toCompletableFuture().join();
            assertThat(reopened.recordCount()).isEqualTo(1);
            reopened.attestStep(context(agent, "next_run", "next_turn", "next")).toCompletableFuture().join();
            assertThat(reopened.recordCount()).isEqualTo(2);
        }

        assertThat(Files.readString(audit)).startsWith(legacy).hasLineCount(3);
        try (FileStepAttestor reopened = new FileStepAttestor(audit, manifest)) {
            assertThat(reopened.recordCount()).isEqualTo(2);
        }
    }

    @Test
    void tamperingIsRejectedOnReopen(@TempDir Path directory) throws Exception {
        Agent agent = agent();
        ApplicationManifest manifest = manifest(agent);
        Path audit = directory.resolve("audit.cfaudit");
        try (FileStepAttestor attestor = new FileStepAttestor(audit, manifest)) {
            attestor.attestStep(context(agent, "run_1", "turn_1", "hello")).toCompletableFuture().join();
        }
        String contents = Files.readString(audit);
        int record = contents.indexOf('\n') + 1;
        char replacement = contents.charAt(record) == 'x' ? 'y' : 'x';
        Files.writeString(audit, contents.substring(0, record) + replacement + contents.substring(record + 1));

        assertThatThrownBy(() -> new FileStepAttestor(audit, manifest))
            .isInstanceOf(IOException.class)
            .hasMessageContaining("sequence");
    }

    @Test
    void exclusiveLockPreventsTwoWriters(@TempDir Path directory) throws Exception {
        Agent agent = agent();
        ApplicationManifest manifest = manifest(agent);
        Path audit = directory.resolve("audit.cfaudit");
        try (FileStepAttestor owner = new FileStepAttestor(audit, manifest)) {
            assertThat(owner.recordCount()).isZero();
            assertThatThrownBy(() -> new FileStepAttestor(audit, manifest))
                .isInstanceOf(IOException.class)
                .hasMessageContaining("locked");
        }
    }

    @Test
    void capacityFailureDoesNotPublishInMemoryAttestation(@TempDir Path directory) throws Exception {
        Agent agent = agent();
        ApplicationManifest manifest = manifest(agent);
        GovernanceSnapshotRecorder recorder = new GovernanceSnapshotRecorder(manifest);
        Path audit = directory.resolve("audit.cfaudit");
        TurnId turnId = TurnId.of("turn_1");
        try (FileStepAttestor attestor = new FileStepAttestor(audit, recorder, 64)) {
            assertThatThrownBy(() -> attestor
                .attestStep(context(agent, "run_1", turnId.value(), "hello"))
                .toCompletableFuture()
                .join())
                .hasCauseInstanceOf(IllegalStateException.class);
        }
        assertThat(recorder.stepAttestation(RunId.of("run_1"), turnId)).isEmpty();
    }

    @Test
    void duplicateStepRejectsTruncatedMediumAndRetiresTheWriter(@TempDir Path directory) throws Exception {
        Agent agent = agent();
        Path audit = directory.resolve("audit.cfaudit");
        StepAttestationContext original = context(agent, "run_1", "turn_1", "first");
        try (FileStepAttestor attestor = new FileStepAttestor(audit, manifest(agent))) {
            attestor.attestStep(original).toCompletableFuture().join();
            byte[] committed = Files.readAllBytes(audit);
            Files.write(audit, new byte[0]);

            assertThatThrownBy(() -> attestor.attestStep(original).toCompletableFuture().join())
                .hasCauseInstanceOf(IOException.class)
                .hasMessageContaining("size changed");
            assertThat(attestor.recordCount()).isEqualTo(1);
            assertThat(Files.size(audit)).isZero();

            // Replacing the lost bytes does not restore the active writer's storage authority.
            Files.write(audit, committed);
            assertThatThrownBy(() -> attestor.attestStep(original).toCompletableFuture().join())
                .hasCauseInstanceOf(IllegalStateException.class)
                .hasMessageContaining("unavailable");
        }
    }

    @Test
    void sameTurnCannotBeReboundToDifferentHarnessStep(@TempDir Path directory) throws Exception {
        Agent agent = agent();
        ApplicationManifest manifest = manifest(agent);
        Path audit = directory.resolve("audit.cfaudit");
        try (FileStepAttestor attestor = new FileStepAttestor(audit, manifest)) {
            attestor.attestStep(context(agent, "run_1", "turn_1", "first")).toCompletableFuture().join();
            assertThatThrownBy(() -> attestor
                .attestStep(context(agent, "run_1", "turn_1", "changed"))
                .toCompletableFuture()
                .join())
                .hasCauseInstanceOf(IllegalStateException.class)
                .hasMessageContaining("different semantic input");
            assertThat(attestor.recordCount()).isEqualTo(1);
        }
    }

    @Test
    void reopenRebuildsStepAndRunIdentityAuthority(@TempDir Path directory) throws Exception {
        Agent agent = agent();
        ApplicationManifest manifest = manifest(agent);
        Path audit = directory.resolve("audit.cfaudit");
        StepAttestationContext original = context(agent, "run_1", "turn_1", "first");
        try (FileStepAttestor attestor = new FileStepAttestor(audit, manifest)) {
            attestor.attestStep(original).toCompletableFuture().join();
        }

        try (FileStepAttestor reopened = new FileStepAttestor(audit, manifest)) {
            reopened.attestStep(original).toCompletableFuture().join();
            assertThat(reopened.recordCount()).isEqualTo(1);
            assertThatThrownBy(() -> reopened
                .attestStep(context(agent, "run_1", "turn_1", "changed"))
                .toCompletableFuture()
                .join())
                .hasCauseInstanceOf(IllegalStateException.class)
                .hasMessageContaining("different semantic input");
            assertThat(reopened.recordCount()).isEqualTo(1);
        }
    }

    private static StepAttestationContext context(Agent agent, String run, String turn, String prompt) {
        RunId runId = RunId.of(run);
        TurnId turnId = TurnId.of(turn);
        HarnessStepContext step = HarnessStepContext
            .builder(agent.id(), runId, turnId, NOW.plusSeconds(30))
            .conversation(List.of(AgentMessage.system(MessageId.of("system_" + turn), agent.instructions()),
                    AgentMessage.user(MessageId.of("user_" + turn), prompt)))
            .build();
        HarnessStepSnapshot snapshot;
        AgentHarness harness = AgentHarness.builder().clock(CLOCK).build();
        {
            snapshot = harness.materializeStep(agent, step).toCompletableFuture().join();
        }
        return new StepAttestationContext(runId, turnId, agent.id(), agent.version(),
                AgentDefinitionDigests.agent(agent), snapshot, step.runLimits(), Set.of(), NOW);
    }

    private static Agent agent() {
        return Agent
            .builder()
            .id("audit-agent")
            .version("1.0.0")
            .instructions("audit")
            .model(new ScriptedModel("model"))
            .build();
    }

    private static ApplicationManifest manifest(Agent agent) {
        return ApplicationManifest.create("audit-test", "1.0.0", List.of(agent), NOW);
    }
}
