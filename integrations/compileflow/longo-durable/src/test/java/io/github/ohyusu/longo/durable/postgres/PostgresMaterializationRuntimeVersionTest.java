package io.github.ohyusu.longo.durable.postgres;

import io.github.ohyusu.longo.api.session.SessionRef;
import io.github.ohyusu.longo.api.session.TurnRef;
import io.github.ohyusu.longo.durable.evidence.EvidenceDigests;
import io.github.ohyusu.longo.durable.material.InvocationAuthority;
import io.github.ohyusu.longo.durable.material.ReleaseManifest;
import io.github.ohyusu.longo.durable.material.RuntimeAttestation;
import io.github.ohyusu.longo.durable.material.RuntimeCompatibility;
import io.github.ohyusu.longo.durable.material.RuntimeDescriptor;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Optional;
import org.junit.jupiter.api.Test;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/** Current canonical grammar only; original admission/configuration authority has a separate PG oracle. */
class PostgresMaterializationRuntimeVersionTest {
    private static final String CONFIGURATION = "sha256:" + "f".repeat(64);

    @Test
    void noConfigurationIsAValidCurrentCapabilityValue() throws IOException {
        var value = retained(Optional.empty());
        byte[] golden = resource("materialization-runtime/without-configuration.json");
        assertThat(PostgresMaterializationRuntime.encode(value)).containsExactly(golden);
        assertThat(PostgresMaterializationRuntime.parse(golden, ref(golden)))
            .containsEntry("schema", PostgresMaterializationRuntime.SCHEMA)
            .doesNotContainKey("configurationRef");
    }

    @Test
    void configurationIsRetainedByTheSameCurrentGrammar() throws IOException {
        var value = retained(Optional.of(CONFIGURATION));
        byte[] golden = resource("materialization-runtime/with-configuration.json");
        assertThat(PostgresMaterializationRuntime.encode(value)).containsExactly(golden);
        assertThat(PostgresMaterializationRuntime.parse(golden, ref(golden)))
            .containsEntry("schema", PostgresMaterializationRuntime.SCHEMA)
            .containsEntry("configurationRef", CONFIGURATION);
    }

    @Test
    void obsoleteSchemaCannotBeReadWithEitherCapabilityValue() throws IOException {
        for (String fixture : List.of("without-configuration", "with-configuration")) {
            byte[] obsolete = text(resource("materialization-runtime/" + fixture + ".json"))
                .replace("cfa.materialization-runtime/1", "cfa.materialization-runtime/2")
                .getBytes(StandardCharsets.UTF_8);
            assertThatThrownBy(() -> PostgresMaterializationRuntime.parse(obsolete, ref(obsolete)))
                .isInstanceOf(IllegalStateException.class);
        }
    }

    @Test
    void referencesAndClosedMandatoryFieldsStayStrict() throws IOException {
        byte[] original = resource("materialization-runtime/without-configuration.json");
        byte[] unknown = (text(original).substring(0, original.length - 1) + ",\"unexpected\":\"value\"}")
            .getBytes(StandardCharsets.UTF_8);
        byte[] missing = text(original).replace(",\"turnId\":\"turn1\"", "").getBytes(StandardCharsets.UTF_8);
        assertThatThrownBy(() -> PostgresMaterializationRuntime.parse(original, "sha256:" + "0".repeat(64)))
            .isInstanceOf(IllegalStateException.class);
        assertThatThrownBy(() -> PostgresMaterializationRuntime.parse(unknown, ref(unknown)))
            .isInstanceOf(IllegalStateException.class);
        assertThatThrownBy(() -> PostgresMaterializationRuntime.parse(missing, ref(missing)))
            .isInstanceOf(IllegalStateException.class);
    }

    @Test
    void configurationMustBeAnOptionalDigestString() throws IOException {
        String configured = text(resource("materialization-runtime/with-configuration.json"));
        for (String invalid : List.of("null", "17", "false", "\"not-a-digest\"")) {
            byte[] malformed = configured.replace("\"configurationRef\":\"" + CONFIGURATION + "\"",
                    "\"configurationRef\":" + invalid).getBytes(StandardCharsets.UTF_8);
            assertThatThrownBy(() -> PostgresMaterializationRuntime.parse(malformed, ref(malformed)))
                .isInstanceOfAny(IllegalArgumentException.class, IllegalStateException.class);
        }
    }

    @Test
    void relabellingOrRemovingConfigurationCannotPreserveAnOriginalByteReference() throws IOException {
        byte[] configured = resource("materialization-runtime/with-configuration.json");
        byte[] removed = text(configured).replace("\"configurationRef\":\"" + CONFIGURATION + "\",", "")
            .getBytes(StandardCharsets.UTF_8);
        byte[] obsolete = text(configured).replace("cfa.materialization-runtime/1", "cfa.materialization-runtime/2")
            .getBytes(StandardCharsets.UTF_8);
        assertThatThrownBy(() -> PostgresMaterializationRuntime.parse(removed, ref(configured)))
            .isInstanceOf(IllegalStateException.class);
        assertThatThrownBy(() -> PostgresMaterializationRuntime.parse(configured, ref(obsolete)))
            .isInstanceOf(IllegalStateException.class);
    }

    private static PostgresMaterializationRuntime.Retained retained(Optional<String> configuration) throws IOException {
        var invocation = InvocationAuthority.read(resource("material-v2/invocation.json"));
        var runtime = new ManagedRefundHost.RuntimeEvidence(
                RuntimeAttestation.read(resource("material-v2/runtimeAttestation.json")),
                RuntimeCompatibility.read(resource("material-v2/runtimeCompatibility.json")),
                RuntimeDescriptor.read(resource("material-v2/runtimeDescriptor.json")));
        return new PostgresMaterializationRuntime.Retained(TurnRef.of(SessionRef.of("version-scope", "session1"), "turn1"),
                ReleaseManifest.read(resource("material-v2/release.json")).digest(), "a".repeat(64), "sha256:" + "b".repeat(64),
                invocation.occurrenceRef().runRef().runId(), invocation.occurrenceRef().effectId(), "c".repeat(64), 7,
                "d".repeat(64), "sha256:" + "e".repeat(64), runtime, invocation, configuration);
    }

    private static String text(byte[] bytes) {
        return new String(bytes, StandardCharsets.UTF_8);
    }

    private static byte[] resource(String path) throws IOException {
        try (var input = PostgresMaterializationRuntimeVersionTest.class.getResourceAsStream("/" + path)) {
            if (input == null) throw new IOException("Missing current grammar fixture: " + path);
            return input.readAllBytes();
        }
    }

    private static String ref(byte[] bytes) {
        return "sha256:" + EvidenceDigests.sha256(bytes);
    }
}
