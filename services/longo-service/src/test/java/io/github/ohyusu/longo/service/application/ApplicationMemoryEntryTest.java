package io.github.ohyusu.longo.service.application;

import static io.github.ohyusu.longo.api.profile.EffectiveProfile.Capability.*;

import io.github.ohyusu.longo.api.profile.EffectiveProfile;
import io.github.ohyusu.longo.api.wire.InternalMaterialCodec;
import io.github.ohyusu.longo.service.RegisteredManagedExecutionHost;
import java.nio.file.*;
import java.util.*;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import static org.junit.jupiter.api.Assertions.*;

/** Public launch policy tests; no provider, source connection or runtime qualification is created. */
class ApplicationMemoryEntryTest {
    @TempDir Path directory;
    @Test void ordinaryHostEntryPreservesOriginalProfileBytes() throws Exception {
        var config = config(false); var expected = ApplicationPreviewProfile.create("memory-entry-domain");
        assertEquals(expected, ManagedApplications.sessionProfile(config, "memory-entry-domain", false));
        assertEquals(List.of(), expected.value().capabilities());
        assertTrue(expected.value().limits().memory().isEmpty());
    }
    @Test void explicitMemoryEntryUsesOrdinaryGraphCapabilitiesWithoutInferringContextOrPublication() throws Exception {
        var base = ApplicationPreviewProfile.create("memory-entry-domain");
        var enabled = ManagedApplications.sessionProfile(config(false), "memory-entry-domain", true);
        assertEquals(List.of(MEMORY), enabled.value().capabilities());
        assertEquals(EffectiveProfile.MemoryLimits.standard(), enabled.value().limits().memory().orElseThrow());
        assertEquals(base.value().limits().session().maxAcceptedCommands() + 384, enabled.value().limits().session().maxAcceptedCommands());
        assertTrue(enabled.value().contextCapabilities().isEmpty());
        assertFalse(enabled.value().execution().actions().contains(EffectiveProfile.Action.PREPARE_CONTEXT));
        assertFalse(enabled.value().formats().materialWriters().contains("cfa.turn-publication-view/1"));
        assertEquals(base.value().retention(), enabled.value().retention());
    }
    @Test void explicitMemoryPreservesExistingControlsAndQualificationWithoutNewConfigurationSchema() throws Exception {
        var config = config(true); var prior = ManagedApplications.sessionProfile(config, "memory-entry-domain", false);
        var enabled = ManagedApplications.sessionProfile(config, "memory-entry-domain", true);
        assertEquals(List.of(SESSION_UPDATES, TURN_PAUSE), prior.value().capabilities());
        assertEquals(List.of(MEMORY, SESSION_UPDATES, TURN_PAUSE), enabled.value().capabilities());
        assertEquals(8, enabled.value().limits().session().maxSessionUpdates());
        assertEquals(2, enabled.value().limits().session().maxSessionPauseCauses());
        assertTrue(enabled.value().execution().actions().containsAll(prior.value().execution().actions()));
        assertEquals(((EffectiveProfile.PgExecution)prior.value().execution()).qualificationRef(), ((EffectiveProfile.PgExecution)enabled.value().execution()).qualificationRef());
        assertEquals(prior.value().controlRecovery(), enabled.value().controlRecovery());
    }
    @Test void missingCurrentMemoryAuthorizationIsRejectedBeforePublicationConstruction() {
        assertThrows(NullPointerException.class, () -> RegisteredManagedExecutionHost.createWithMemory(List.of(), null));
    }
    private ApplicationConfiguration config(boolean controls) throws Exception {
        var fields = new LinkedHashMap<String, Object>();
        fields.put("schema", "cfa.managed-read-host/v1");
        fields.put("mode", "PREVIEW"); fields.put("scope", Map.of("authorityId", "authority", "tenantId", "tenant", "applicationId", "app"));
        fields.put("executionScope", "memory-entry-domain"); fields.put("defaultReleaseRef", "sha256:" + "a".repeat(64));
        for (String key : List.of("source", "inboxKey", "material", "auth", "listen")) fields.put(key, Map.of());
        fields.put("releases", List.of());
        if (controls) fields.put("sessionControls", Map.of("maxSessionUpdates", "8", "maxSessionPauseCauses", "2"));
        Path file = Files.createTempFile(directory, "host-", ".json"); Files.write(file, InternalMaterialCodec.encode(fields, 65536).bytes());
        return new ApplicationConfiguration(file);
    }
}
