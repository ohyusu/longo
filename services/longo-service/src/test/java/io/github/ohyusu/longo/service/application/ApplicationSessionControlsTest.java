package io.github.ohyusu.longo.service.application;

import static io.github.ohyusu.longo.api.profile.EffectiveProfile.Capability.*;

import io.github.ohyusu.longo.api.profile.EffectiveProfile;
import io.github.ohyusu.longo.api.wire.InternalMaterialCodec;
import io.github.ohyusu.longo.protocol.json.StrictJsonReader;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import static org.junit.jupiter.api.Assertions.*;

class ApplicationSessionControlsTest {
    @TempDir Path directory;

    @Test void explicitControlsPreserveExecutionIdentity() throws Exception {
        var original = ApplicationPreviewProfile.create("managed-pause-domain");
        assertEquals(java.util.List.of(), original.value().capabilities());
        var base = config("cfa.managed-read-host/v1", null);
        assertTrue(base.sessionControls().isEmpty());
        var optedIn = config("cfa.managed-read-host/v1",
                Map.of("maxSessionUpdates", "8", "maxSessionPauseCauses", "2"));
        var enabled = optedIn.sessionControls().orElseThrow().apply(original);
        assertEquals(java.util.List.of(SESSION_UPDATES, TURN_PAUSE), enabled.value().capabilities());
        assertEquals(8, enabled.value().limits().session().maxSessionUpdates());
        assertEquals(2, enabled.value().limits().session().maxSessionPauseCauses());
        assertEquals(original.value().limits().session().maxAcceptedCommands() + 12,
                enabled.value().limits().session().maxAcceptedCommands());
        var before = (EffectiveProfile.PgExecution) original.value().execution();
        var after = (EffectiveProfile.PgExecution) enabled.value().execution();
        assertEquals(before.transactionDomainRef(), after.transactionDomainRef());
        assertEquals(before.qualificationRef(), after.qualificationRef());
        assertEquals(java.util.List.of(), original.value().capabilities());
    }

    @Test void updatesAndPauseDeclareOnlyTheirOwnCapabilities() throws Exception {
        var original = ApplicationPreviewProfile.create("managed-pause-domain");
        var updates = config("cfa.managed-read-host/v1",
                Map.of("maxSessionUpdates", "8", "maxSessionPauseCauses", "0"))
                .sessionControls().orElseThrow().apply(original);
        assertEquals(List.of(SESSION_UPDATES), updates.value().capabilities());
        assertEquals(8, updates.value().limits().session().maxSessionUpdates());
        assertEquals(0, updates.value().limits().session().maxSessionPauseCauses());
        assertEquals(original.value().limits().session().maxAcceptedCommands() + 8,
                updates.value().limits().session().maxAcceptedCommands());

        var pause = config("cfa.managed-read-host/v1",
                Map.of("maxSessionUpdates", "0", "maxSessionPauseCauses", "2"))
                .sessionControls().orElseThrow().apply(original);
        assertEquals(List.of(TURN_PAUSE), pause.value().capabilities());
        assertEquals(0, pause.value().limits().session().maxSessionUpdates());
        assertEquals(2, pause.value().limits().session().maxSessionPauseCauses());
        assertEquals(original.value().limits().session().maxAcceptedCommands() + 4,
                pause.value().limits().session().maxAcceptedCommands());
        for (var profile : List.of(updates, pause)) {
            var execution = (EffectiveProfile.PgExecution) profile.value().execution();
            var before = (EffectiveProfile.PgExecution) original.value().execution();
            assertEquals(before.transactionDomainRef(), execution.transactionDomainRef());
            assertEquals(before.qualificationRef(), execution.qualificationRef());
            assertEquals(original.value().retention(), profile.value().retention());
            assertEquals(original.value().controlRecovery(), profile.value().controlRecovery());
        }
        assertThrows(IllegalArgumentException.class, () -> config("cfa.managed-read-host/v1",
                Map.of("maxSessionUpdates", "0", "maxSessionPauseCauses", "0")));
    }

    @Test void onlyTheCurrentSchemaAcceptsExplicitOptionalControls() {
        var controls = Map.of("maxSessionUpdates", "8", "maxSessionPauseCauses", "2");
        assertDoesNotThrow(() -> config("cfa.managed-read-host/v1", null));
        assertDoesNotThrow(() -> config("cfa.managed-read-host/v1", controls));
        for (String schema : List.of("cfa.managed-read-host/v2", "cfa.managed-read-host/v3",
                "cfa.managed-read-host/v4", "cfa.managed-read-host/v5")) {
            assertThrows(IllegalArgumentException.class, () -> config(schema, controls), schema);
        }
    }

    @Test void rejectsPartialCoercedOrUnboundedConfiguration() {
        for (String invalid : List.of("null", "{}", "{\"maxSessionUpdates\":\"8\"}",
                "{\"maxSessionPauseCauses\":\"2\"}",
                "{\"maxSessionUpdates\":8,\"maxSessionPauseCauses\":\"2\"}",
                "{\"maxSessionUpdates\":\"0\",\"maxSessionPauseCauses\":\"0\"}",
                "{\"maxSessionUpdates\":\"00\",\"maxSessionPauseCauses\":\"2\"}",
                "{\"maxSessionUpdates\":\"65537\",\"maxSessionPauseCauses\":\"2\"}",
                "{\"maxSessionUpdates\":\"8\",\"maxSessionPauseCauses\":\"1025\"}",
                "{\"maxSessionUpdates\":\"8\",\"maxSessionPauseCauses\":\"02\"}",
                "{\"maxSessionUpdates\":\"8\",\"maxSessionPauseCauses\":\"2\",\"all\":true}")) {
            assertThrows(IllegalArgumentException.class, () -> ApplicationConfiguration.sessionControls(
                    StrictJsonReader.read(invalid.getBytes(StandardCharsets.UTF_8), 4096).root()));
        }
    }

    private ApplicationConfiguration config(String schema, Object controls) throws Exception {
        Map<String, Object> fields = new LinkedHashMap<>();
        fields.put("schema", schema);
        fields.put("mode", "PREVIEW");
        fields.put("scope", Map.of("authorityId", "authority", "tenantId", "tenant", "applicationId", "app"));
        fields.put("executionScope", "managed-pause-domain");
        fields.put("defaultReleaseRef", "sha256:" + "a".repeat(64));
        for (String key : List.of("source", "inboxKey", "material", "auth", "listen")) fields.put(key, Map.of());
        fields.put("releases", List.of());
        if (controls != null) fields.put("sessionControls", controls);
        Path file = Files.createTempFile(directory, "host-", ".json");
        Files.write(file, InternalMaterialCodec.encode(fields, 65536).bytes());
        return new ApplicationConfiguration(file);
    }
}
