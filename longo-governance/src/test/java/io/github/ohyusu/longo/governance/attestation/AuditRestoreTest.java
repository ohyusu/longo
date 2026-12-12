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

class AuditRestoreTest {
    private static final Instant NOW = Instant.parse("2026-08-01T00:00:00Z");
    private static final Clock CLOCK = Clock.fixed(NOW, ZoneOffset.UTC);
    @Test void reopeningPreservesMetadata(@TempDir Path dir) throws Exception {
        var a = agent();
        var original = context(a, "first", "step", "hello");
        var manifest=manifest(a);
        var file=dir.resolve("session.audit");
        StepAttestation before;
        try(var writer=new FileStepAttestor(file,manifest)){
            before=writer.attestStep(original).toCompletableFuture().join();
        }
        var recorder=new GovernanceSnapshotRecorder(manifest);
        try(var reader=new FileStepAttestor(file,recorder)){
            var after=recorder.stepAttestation(original.runId(),original.turnId()).orElseThrow();
            var replay=reader.attestStep(original).toCompletableFuture().join();
            assertThat(after.digest()).isEqualTo(before.digest());
            assertThat(replay).isEqualTo(before);
            assertThat(after).isEqualTo(before);
        }
    }
    @Test void failedOpenDoesNotConsumeSharedRecorderCapacity(@TempDir Path dir) throws Exception {
        var a=agent();
        var manifest=manifest(a);
        var file=dir.resolve("session.audit");
        var first=context(a,"first","step","hello");
        try(var writer=new FileStepAttestor(file,manifest)){
            writer.attestStep(first).toCompletableFuture().join();
            writer.attestStep(context(a,"second","step","hello")).toCompletableFuture().join();
        }
        var recorder=new GovernanceSnapshotRecorder(manifest,1,8);
        assertThatThrownBy(()->new FileStepAttestor(file,recorder)).isInstanceOf(IOException.class);
        assertThat(recorder.stepAttestation(first.runId(), first.turnId())).isEmpty();
        var next=recorder.attestStep(context(a,"later","step","hello")).toCompletableFuture();
        assertThat(next.isCompletedExceptionally()).isFalse();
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
