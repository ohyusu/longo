package io.github.ohyusu.longo.producthost.session;

import io.github.ohyusu.longo.harness.session.SessionId;
import io.github.ohyusu.longo.producthost.statefile.OwnerPrivateStateFiles;
import io.github.ohyusu.longo.session.file.SessionStorageKey;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import static org.junit.jupiter.api.Assertions.*;

class WorkspaceResourceAttemptTest {
    @TempDir Path temporary;

    @Test
    void originalObservationAndEnteredIdentityCannotBeRewrittenByAnyTransition() throws Exception {
        var fixture = fixture();
        var prepared = fixture.prepared();
        var binding = prepared.binding();
        var result = new WorkspaceResourceAttempt.ObservedResult("SUCCESS", Map.of("objects", 7));
        var changed = new WorkspaceResourceAttempt.ObservedResult("FAILED", Map.of("reason", "different"));
        var entered = prepared.entered("original-worker");
        var observed = entered.observed(result);
        var revoked = observed.revoked();
        var settled = revoked.settled();
        OwnerPrivateStateFiles.withExistingLock(fixture.gate(), "Original test gate", () -> {
            reject(fixture.path(), prepared, observed);
            reject(fixture.path(), prepared, new WorkspaceResourceAttempt.State(binding,
                    WorkspaceResourceAttempt.Phase.REVOKED, Optional.of("fabricated"), Optional.of(result)));
            WorkspaceResourceAttempt.transition(fixture.path(), prepared, entered);

            reject(fixture.path(), entered, new WorkspaceResourceAttempt.State(binding,
                    WorkspaceResourceAttempt.Phase.ENTERED, Optional.of("other-worker"), Optional.of(result)));
            reject(fixture.path(), entered, revoked);
            WorkspaceResourceAttempt.transition(fixture.path(), entered, observed);

            reject(fixture.path(), observed, entered);
            reject(fixture.path(), observed, new WorkspaceResourceAttempt.State(binding,
                    WorkspaceResourceAttempt.Phase.REVOKED, Optional.of("other-worker"), Optional.of(result)));
            reject(fixture.path(), observed, new WorkspaceResourceAttempt.State(binding,
                    WorkspaceResourceAttempt.Phase.REVOKED, observed.enteredDomainIdentity(), Optional.empty()));
            reject(fixture.path(), observed, new WorkspaceResourceAttempt.State(binding,
                    WorkspaceResourceAttempt.Phase.REVOKED, observed.enteredDomainIdentity(), Optional.of(changed)));
            WorkspaceResourceAttempt.transition(fixture.path(), observed, revoked);

            reject(fixture.path(), revoked, new WorkspaceResourceAttempt.State(binding,
                    WorkspaceResourceAttempt.Phase.SETTLED, revoked.enteredDomainIdentity(), Optional.of(changed)));
            reject(fixture.path(), revoked, new WorkspaceResourceAttempt.State(binding,
                    WorkspaceResourceAttempt.Phase.SETTLED, Optional.empty(), Optional.empty()));
            WorkspaceResourceAttempt.transition(fixture.path(), revoked, settled);
            reject(fixture.path(), settled, revoked);
            assertEquals(settled, WorkspaceResourceAttempt.read(fixture.path()));
            return null;
        });
    }

    @Test
    void unenteredAttemptCanBeRevokedAndSettledWithoutInventingEvidence() throws Exception {
        var fixture = fixture();
        var prepared = fixture.prepared();
        var revoked = prepared.revoked();
        OwnerPrivateStateFiles.withExistingLock(fixture.gate(), "Original test gate", () -> {
            reject(fixture.path(), prepared, revoked.settled());
            WorkspaceResourceAttempt.transition(fixture.path(), prepared, revoked);
            assertThrows(IllegalStateException.class, revoked::revoked);
            WorkspaceResourceAttempt.transition(fixture.path(), revoked, revoked.settled());
            var stored = WorkspaceResourceAttempt.read(fixture.path());
            assertEquals(WorkspaceResourceAttempt.Phase.SETTLED, stored.phase());
            assertTrue(stored.enteredDomainIdentity().isEmpty());
            assertTrue(stored.observedResult().isEmpty());
            return null;
        });
    }

    @Test
    void observedFactWriterUsesTheSameScalarGrammarAsTheReader() {
        var result = new WorkspaceResourceAttempt.ObservedResult("SUCCESS",
                Map.of("small", 1, "long", Long.MAX_VALUE, "flag", true, "text", "original"));
        assertEquals(Map.of("small", 1L, "long", Long.MAX_VALUE, "flag", true, "text", "original"), result.facts());
        assertThrows(UnsupportedOperationException.class, () -> result.facts().put("other", "value"));
        for (Object unsupported : List.of(1.5, List.of("nested"), Map.of("nested", 1))) {
            assertThrows(IllegalStateException.class,
                    () -> new WorkspaceResourceAttempt.ObservedResult("SUCCESS", Map.of("fact", unsupported)));
        }
        var missing = new java.util.HashMap<String,Object>();
        missing.put("fact", null);
        assertThrows(IllegalStateException.class,
                () -> new WorkspaceResourceAttempt.ObservedResult("SUCCESS", missing));
    }

    private static void reject(Path path, WorkspaceResourceAttempt.State expected,
            WorkspaceResourceAttempt.State invalid) throws IOException {
        byte[] original = Files.readAllBytes(path);
        assertThrows(IllegalStateException.class, () -> WorkspaceResourceAttempt.transition(path, expected, invalid));
        assertArrayEquals(original, Files.readAllBytes(path));
        assertEquals(expected, WorkspaceResourceAttempt.read(path));
    }

    private Fixture fixture() throws IOException {
        Path data = OwnerPrivateStateFiles.privateDirectory(temporary.resolve("data"), "Fixture data");
        SessionId owner = SessionId.of("owner");
        String ownerKey = SessionStorageKey.of(owner);
        UUID operation = UUID.randomUUID();
        Path directory = OwnerPrivateStateFiles.privateDirectory(
                data.resolve("resources").resolve(ownerKey).resolve("operations").resolve(operation.toString()),
                "Fixture operation");
        UUID gateId = UUID.randomUUID();
        Path gate = directory.resolve("execution.lock");
        OwnerPrivateStateFiles.atomicCreate(gate, "Fixture gate",
                out -> out.write(gateId.toString().getBytes(java.nio.charset.StandardCharsets.US_ASCII)));
        var binding = new WorkspaceResourceAttempt.Binding(UUID.randomUUID(), owner, ownerKey, operation,
                "a".repeat(64), UUID.randomUUID(), "b".repeat(64), UUID.randomUUID(),
                WorkspaceResourceAttempt.Action.SNAPSHOT_IMPORT, gateId, WorkspaceResourceAttempt.fileIdentity(gate),
                "c".repeat(64), "d".repeat(64), "fixture-platform", Optional.empty());
        var prepared = new WorkspaceResourceAttempt.State(binding, WorkspaceResourceAttempt.Phase.PREPARED,
                Optional.empty(), Optional.empty());
        Path path = directory.resolve("attempt.json");
        OwnerPrivateStateFiles.atomicCreate(path, "Fixture attempt", out -> out.write(WorkspaceResourceAttempt.encode(prepared)));
        return new Fixture(path, gate, prepared);
    }

    private record Fixture(Path path, Path gate, WorkspaceResourceAttempt.State prepared) {}
}
