package io.github.ohyusu.longo.governance.attestation;

import io.github.ohyusu.longo.api.Agent;
import io.github.ohyusu.longo.api.identity.AgentDefinitionDigests;
import io.github.ohyusu.longo.api.identity.MessageId;
import io.github.ohyusu.longo.api.identity.RunId;
import io.github.ohyusu.longo.api.identity.TurnId;
import io.github.ohyusu.longo.api.message.AgentMessage;
import io.github.ohyusu.longo.governance.manifest.ApplicationManifest;
import io.github.ohyusu.longo.governance.manifest.CanonicalDigests;
import io.github.ohyusu.longo.harness.AgentHarness;
import io.github.ohyusu.longo.harness.step.HarnessStepContext;
import io.github.ohyusu.longo.testkit.ScriptedModel;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Base64;
import java.util.List;
import java.util.Set;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class FileStepAttestorIdentityTest {
    private static final Instant NOW = Instant.parse("2026-11-18T00:00:00Z");
    private static final Clock CLOCK = Clock.fixed(NOW, ZoneOffset.UTC);

    @Test
    void ordinaryUnicodeAndDelimiterIdentitiesRemainExactOnReopen(@TempDir Path directory) throws Exception {
        verifyReplay(directory, List.of(new Coordinates("run_ascii", "turn_ascii"),
                new Coordinates("run_中文", "turn_😀"), new Coordinates("run_?:\n7", "turn_:\t?")));
    }

    @Test
    void distinctAcceptedRunCodeUnitsRemainDistinctOnReopen(@TempDir Path directory) throws Exception {
        verifyReplay(directory, List.of(new Coordinates("run_" + (char) 0xd800, "turn"),
                new Coordinates("run_" + (char) 0xd801, "turn"), new Coordinates("run_?", "turn")));
    }

    @Test
    void distinctAcceptedTurnCodeUnitsRemainDistinctOnReopen(@TempDir Path directory) throws Exception {
        verifyReplay(directory, List.of(new Coordinates("run", "turn_" + (char) 0xdc00),
                new Coordinates("run", "turn_" + (char) 0xdc01), new Coordinates("run", "turn_?")));
    }

    @Test
    void maximumAcceptedIdentityLengthsRetainEveryCodeUnit(@TempDir Path directory) throws Exception {
        verifyReplay(directory, List.of(new Coordinates("r".repeat(160), "t".repeat(160)),
                new Coordinates(String.valueOf((char) 0xd800).repeat(160), String.valueOf((char) 0xdc00).repeat(160))));
    }

    @Test
    void incompleteTextCodeUnitIsRejectedOnReopen(@TempDir Path directory) throws Exception {
        RetainedAudit audit = writeOne(directory, "odd.cfaudit");
        replaceField(audit.path(), 2, Base64.getUrlEncoder().withoutPadding().encodeToString(new byte[] {0}));
        assertThatThrownBy(() -> { try (FileStepAttestor ignored = new FileStepAttestor(audit.path(), audit.manifest())) {} })
                .isInstanceOf(IOException.class).hasMessageContaining("incomplete UTF-16 code unit");
    }

    @Test
    void paddedAndMalformedTextFieldsAreRejectedOnReopen(@TempDir Path directory) throws Exception {
        RetainedAudit padded = writeOne(directory, "padded.cfaudit");
        String original = Files.readAllLines(padded.path()).get(1).split("\t", -1)[2];
        String variant = original + "=";
        assertThat(Base64.getUrlDecoder().decode(variant)).containsExactly(Base64.getUrlDecoder().decode(original));
        replaceField(padded.path(), 2, variant);
        assertThatThrownBy(() -> { try (FileStepAttestor ignored = new FileStepAttestor(padded.path(), padded.manifest())) {} })
                .isInstanceOf(IOException.class).hasMessageContaining("canonical base64url");

        RetainedAudit malformed = writeOne(directory, "malformed.cfaudit");
        replaceField(malformed.path(), 2, "*");
        assertThatThrownBy(() -> { try (FileStepAttestor ignored = new FileStepAttestor(malformed.path(), malformed.manifest())) {} })
                .isInstanceOf(IOException.class).hasMessageContaining("valid base64url");
    }

    @Test
    void unsupportedHeadersAreRejectedWithoutChangingTheirFiles(@TempDir Path directory) throws Exception {
        RetainedAudit original = writeOne(directory, "original.cfaudit");
        for (String schema : List.of("1", "2", "99")) {
            Path path = directory.resolve("schema-" + schema + ".cfaudit");
            byte[] bytes = ("longo-audit\t" + schema + "\n").getBytes(StandardCharsets.UTF_8);
            Files.write(path, bytes);
            assertThatThrownBy(() -> { try (FileStepAttestor ignored = new FileStepAttestor(path, original.manifest())) {} })
                    .isInstanceOf(IOException.class).hasMessageContaining("header");
            assertThat(Files.readAllBytes(path)).containsExactly(bytes);
        }
    }

    private static void verifyReplay(Path directory, List<Coordinates> coordinates) throws Exception {
        ScriptedModel model = new ScriptedModel("audit-identity-model");
        Agent agent = Agent.builder().id("audit-identity-agent").version("1")
                .instructions("Observe").model(model).build();
        ApplicationManifest manifest = ApplicationManifest.create("audit-identity", "1", List.of(agent), NOW);
        List<StepAttestationContext> contexts = coordinates.stream().map(value -> context(agent, value)).toList();
        List<StepAttestation> committed = new ArrayList<>();
        Path path = directory.resolve("identities.cfaudit");
        try (FileStepAttestor writer = new FileStepAttestor(path, manifest)) {
            for (var context : contexts) committed.add(writer.attestStep(context).toCompletableFuture().join());
            assertThat(writer.recordCount()).isEqualTo(contexts.size());
        }

        GovernanceSnapshotRecorder restored = new GovernanceSnapshotRecorder(manifest);
        try (FileStepAttestor reader = new FileStepAttestor(path, restored)) {
            for (int index = 0; index < contexts.size(); index++) {
                var original = contexts.get(index);
                assertThat(restored.stepAttestation(original.runId(), original.turnId())).isPresent();
                assertThat(restored.stepAttestation(original.runId(), original.turnId()).orElseThrow().digest())
                        .isEqualTo(committed.get(index).digest());
                assertThat(reader.attestStep(original).toCompletableFuture().join()).isEqualTo(committed.get(index));
            }
            assertThat(reader.recordCount()).isEqualTo(contexts.size());
        }
        assertThat(model.requests()).isEmpty();
    }

    private static StepAttestationContext context(Agent agent, Coordinates identity) {
        RunId run = RunId.of(identity.run());
        TurnId turn = TurnId.of(identity.turn());
        assertThat(run.value()).isEqualTo(identity.run());
        assertThat(turn.value()).isEqualTo(identity.turn());
        HarnessStepContext step = HarnessStepContext.builder(agent.id(), run, turn, NOW.plusSeconds(30))
                .conversation(List.of(AgentMessage.system(MessageId.of("audit-system"), agent.instructions()),
                        AgentMessage.user(MessageId.of("audit-user"), "private audit input"))).build();
        var snapshot = AgentHarness.builder().clock(CLOCK).build().materializeStep(agent, step)
                .toCompletableFuture().join();
        return new StepAttestationContext(run, turn, agent.id(), agent.version(),
                AgentDefinitionDigests.agent(agent), snapshot, step.runLimits(), Set.of(), NOW);
    }

    private static RetainedAudit writeOne(Path directory, String name) throws Exception {
        Agent agent = Agent.builder().id("audit-format-agent").instructions("Observe")
                .model(new ScriptedModel("audit-format-model")).build();
        ApplicationManifest manifest = ApplicationManifest.create("audit-format", "1", List.of(agent), NOW);
        Path path = directory.resolve(name);
        try (FileStepAttestor writer = new FileStepAttestor(path, manifest)) {
            writer.attestStep(context(agent, new Coordinates("run1", "turn"))).toCompletableFuture().join();
        }
        return new RetainedAudit(path, manifest);
    }

    private static void replaceField(Path path, int index, String encoded) throws Exception {
        List<String> lines = Files.readAllLines(path);
        String[] fields = lines.get(1).split("\t", -1);
        fields[index] = encoded;
        fields[8] = CanonicalDigests.sha256(String.join("\t", Arrays.copyOf(fields, 8)));
        Files.writeString(path, lines.get(0) + "\n" + String.join("\t", fields) + "\n");
    }

    private record RetainedAudit(Path path, ApplicationManifest manifest) {}

    private record Coordinates(String run, String turn) {}
}
