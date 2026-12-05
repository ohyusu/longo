package io.github.ohyusu.longo.service;

import io.github.ohyusu.longo.api.RunLimits;
import io.github.ohyusu.longo.api.session.ChildTargetRef;
import io.github.ohyusu.longo.api.session.ParentScopeRef;
import io.github.ohyusu.longo.api.wire.InternalMaterialCodec;
import io.github.ohyusu.longo.api.wire.SessionConfigurationCodec;
import io.github.ohyusu.longo.durable.postgres.PostgresManagedRuntime.ChildTargetSnapshot;
import io.github.ohyusu.longo.protocol.json.StrictJsonReader;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.*;
import java.util.*;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import static org.junit.jupiter.api.Assertions.*;

class ManagedChildTargetStateTest {
    @TempDir Path directory;

    @Test void initializationPublishesOneCanonicalSortedOriginalAndRestorationPreservesIt() throws Exception {
        Path file = directory.resolve("targets.json");
        var first = snapshot("a", "scope-a", "a".repeat(64));
        var second = snapshot("b", "scope-b", "b".repeat(64));
        try (var state = ManagedChildTargetState.open(file, ManagedChildTargetState.Mode.INITIALIZE, List.of("b", "a"))) {
            assertTrue(state.parentScope("a").isEmpty()); assertFalse(Files.exists(file));
            state.publish(List.of(second, first));
            assertThrows(IllegalStateException.class, () -> state.publish(List.of(first, second)));
        }
        byte[] original = Files.readAllBytes(file);
        String canonical = new String(original, StandardCharsets.UTF_8);
        assertTrue(canonical.indexOf("\"targetId\":\"a\"") < canonical.indexOf("\"targetId\":\"b\""));
        assertEquals(Set.of("schema", "targets"), StrictJsonReader.read(original, 1_048_576).root().members().keySet());
        try (var files = Files.list(directory)) { assertFalse(files.anyMatch(p -> p.toString().endsWith(".pending"))); }
        try (var state = ManagedChildTargetState.open(file, ManagedChildTargetState.Mode.RESTORE, List.of("a", "b"))) {
            assertEquals(Optional.of(ParentScopeRef.of("scope-a")), state.parentScope("a"));
            assertEquals(Optional.of(ParentScopeRef.of("scope-b")), state.parentScope("b"));
            state.publish(List.of(second, first));
        }
        assertArrayEquals(original, Files.readAllBytes(file));
    }

    @Test void modeCannotSilentlyReinitializeOrRestoreAnAbsentOriginal() throws Exception {
        Path file = directory.resolve("targets.json");
        assertThrows(IOException.class, () -> ManagedChildTargetState.open(file, ManagedChildTargetState.Mode.RESTORE, List.of("a")));
        initialize(file, snapshot("a", "original", "a".repeat(64)));
        byte[] original = Files.readAllBytes(file);
        assertThrows(FileAlreadyExistsException.class, () -> ManagedChildTargetState.open(file, ManagedChildTargetState.Mode.INITIALIZE, List.of("a")));
        assertArrayEquals(original, Files.readAllBytes(file));
    }

    @Test void competingOwnerFailsImmediatelyAndReleaseAllowsOnlyExactRestoration() throws Exception {
        Path file = directory.resolve("targets.json");
        try (var first = ManagedChildTargetState.open(file, ManagedChildTargetState.Mode.INITIALIZE, List.of("a"))) {
            assertThrows(IOException.class, () -> ManagedChildTargetState.open(file, ManagedChildTargetState.Mode.INITIALIZE, List.of("a")));
            first.publish(List.of(snapshot("a", "original", "a".repeat(64))));
        }
        try (var restored = ManagedChildTargetState.open(file, ManagedChildTargetState.Mode.RESTORE, List.of("a"))) {
            assertEquals("original", restored.parentScope("a").orElseThrow().value());
        }
    }

    @Test void originalDescriptorRefScopeAndIdentityMembershipMustAllMatch() throws Exception {
        Path file = directory.resolve("targets.json");var original = snapshot("a", "original", "a".repeat(64)); initialize(file, original);
        byte[] bytes = Files.readAllBytes(file);
        assertThrows(IllegalArgumentException.class, () -> ManagedChildTargetState.open(file, ManagedChildTargetState.Mode.RESTORE, List.of("b")));
        for (var changed : List.of(snapshot("a", "replacement", "a".repeat(64)), snapshot("a", "original", "b".repeat(64)))) {
            try (var state = ManagedChildTargetState.open(file, ManagedChildTargetState.Mode.RESTORE, List.of("a"))) {
                assertThrows(IOException.class, () -> state.publish(List.of(changed)));
            }
            assertArrayEquals(bytes, Files.readAllBytes(file));
        }
        try (var state = ManagedChildTargetState.open(file, ManagedChildTargetState.Mode.RESTORE, List.of("a"))) {
            assertThrows(IllegalArgumentException.class, () -> state.parentScope("other"));
            assertThrows(IllegalArgumentException.class, () -> state.publish(List.of()));
            assertThrows(IllegalArgumentException.class, () -> state.publish(List.of(original, original)));
        }
    }

    @Test void noExistingFileIsRewrittenEvenIfItAppearsAfterInitializationOpen() throws Exception {
        Path file = directory.resolve("targets.json");byte[] independentlyCreated = "preserve-existing-bytes".getBytes(StandardCharsets.UTF_8);
        try (var state = ManagedChildTargetState.open(file, ManagedChildTargetState.Mode.INITIALIZE, List.of("a"))) {
            Files.write(file, independentlyCreated, StandardOpenOption.CREATE_NEW);
            assertThrows(FileAlreadyExistsException.class, () -> state.publish(List.of(snapshot("a", "original", "a".repeat(64)))));
        }
        assertArrayEquals(independentlyCreated, Files.readAllBytes(file));
    }

    @Test void restorationRechecksFileBytesBeforeConfirmingTheBoundApplication() throws Exception {
        Path file = directory.resolve("targets.json");var original = snapshot("a", "original", "a".repeat(64)); initialize(file, original);
        try (var state = ManagedChildTargetState.open(file, ManagedChildTargetState.Mode.RESTORE, List.of("a"))) {
            Files.writeString(file, "{}", StandardOpenOption.TRUNCATE_EXISTING);
            assertThrows(IOException.class, () -> state.publish(List.of(original)));
        }
        assertEquals("{}", Files.readString(file));
    }

    @Test void snapshotsCopyBothDirectionsAndRejectBindingDigestMismatch() {
        var original = snapshot("a", "original", "a".repeat(64));byte[] before = original.descriptorBytes();
        byte[] supplied = before.clone();var copied = new ChildTargetSnapshot(original.ref(), supplied);supplied[0] ^= 1;
        byte[] returned = copied.descriptorBytes();returned[0] ^= 1;
        assertArrayEquals(before, copied.descriptorBytes());
        assertThrows(IllegalArgumentException.class, () -> new ChildTargetSnapshot(new ChildTargetRef("a", "sha256:" + "f".repeat(64)), before));
    }

    @Test void strictStateRejectsDuplicateFieldsUnknownShapeAndNoncanonicalOriginal() throws Exception {
        Path valid = directory.resolve("valid.json"); initialize(valid, snapshot("a", "original", "a".repeat(64)));
        String canonical = Files.readString(valid);
        List<String> invalid = List.of(" " + canonical,
                canonical.replace("\"schema\":\"cfa.managed-child-target-state/1\"", "\"schema\":\"unknown/1\""),
                canonical.substring(0, canonical.length()-1) + ",\"extra\":true}",
                canonical.replaceFirst("\\{", "{\"schema\":\"duplicate\","));
        for (int i=0; i<invalid.size(); i++) {
            Path file = directory.resolve("invalid-" + i + ".json");Files.writeString(file, invalid.get(i));
            assertThrows(RuntimeException.class, () -> ManagedChildTargetState.open(file, ManagedChildTargetState.Mode.RESTORE, List.of("a")));
        }
        Path oversized = directory.resolve("oversized.json");Files.write(oversized, new byte[1_048_577]);
        assertThrows(IOException.class, () -> ManagedChildTargetState.open(oversized, ManagedChildTargetState.Mode.RESTORE, List.of("a")));
    }

    @Test void rejectsSymlinkStateAndClosedOwnerCannotSupplyScopesOrPublish() throws Exception {
        Path actual = directory.resolve("actual.json");initialize(actual, snapshot("a", "original", "a".repeat(64)));
        Path linked = directory.resolve("linked.json");Files.createSymbolicLink(linked, actual.getFileName());
        assertThrows(IOException.class, () -> ManagedChildTargetState.open(linked, ManagedChildTargetState.Mode.RESTORE, List.of("a")));
        var state = ManagedChildTargetState.open(actual, ManagedChildTargetState.Mode.RESTORE, List.of("a"));state.close();state.close();
        assertThrows(IllegalStateException.class, () -> state.parentScope("a"));
        assertThrows(IllegalStateException.class, () -> state.publish(List.of(snapshot("a", "original", "a".repeat(64)))));
    }

    @Test void initializationDoesNotCreateStateForWrongSnapshotMembershipOrDescriptorIdentity() throws Exception {
        Path file = directory.resolve("targets.json");var original = snapshot("a", "original", "a".repeat(64));
        assertThrows(IllegalArgumentException.class, () -> ManagedChildTargetState.open(file, ManagedChildTargetState.Mode.INITIALIZE, List.of("a", "a")));
        try (var state = ManagedChildTargetState.open(file, ManagedChildTargetState.Mode.INITIALIZE, List.of("a"))) {
            assertThrows(IllegalArgumentException.class, () -> state.publish(List.of(snapshot("b", "original", "a".repeat(64)))));
            var mismatched = new ChildTargetSnapshot(new ChildTargetRef("b", original.ref().bindingRef()), original.descriptorBytes());
            assertThrows(IllegalArgumentException.class, () -> state.publish(List.of(mismatched)));
            assertFalse(Files.exists(file));
        }
    }

    private static void initialize(Path path, ChildTargetSnapshot target) throws Exception {
        try (var state = ManagedChildTargetState.open(path, ManagedChildTargetState.Mode.INITIALIZE, List.of(target.ref().targetId()))) { state.publish(List.of(target)); }
    }
    private static ChildTargetSnapshot snapshot(String id, String scope, String profile) {
        var descriptor = InternalMaterialCodec.encode(Map.of("schema", "cfa.pg-child-target/1", "targetId", id,
                "transactionDomainRef", "original-execution", "parentScope", scope, "ownerBindingRef", "sha256:" + "1".repeat(64),
                "createIntentRef", "sha256:" + "2".repeat(64), "profileRef", "sha256:" + profile,
                "runLimits", SessionConfigurationCodec.limits(RunLimits.defaults())), 1_048_576);
        return new ChildTargetSnapshot(new ChildTargetRef(id, descriptor.digest()), descriptor.bytes());
    }
}
