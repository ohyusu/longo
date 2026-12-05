package io.github.ohyusu.longo.harness.session;

import io.github.ohyusu.longo.api.identity.MessageId;
import io.github.ohyusu.longo.api.message.AgentMessage;
import io.github.ohyusu.longo.harness.step.MessageSourceLineage;
import io.github.ohyusu.longo.harness.step.OmittedSourceMessage;
import io.github.ohyusu.longo.harness.step.StepSourceEvidence;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;
import static org.junit.jupiter.api.Assertions.*;

class LocalContextLineageReuseTest {
    @Test void sharedDagKeepsClaimsOperationsRootOrderAndOriginalMaterials() {
        try (var f = new LocalContextLineageTest.Fixture()) {
            var claim = f.claim();
            var operation = f.operation("shared", 1);
            var common = new ArrayList<AgentMessage>();
            for (int n = 0; n < 32; n++) common.add(f.message("common-" + n, n == 0
                    ? new StepSourceEvidence(List.of(claim), List.of(), List.of(), List.of(), List.of(operation))
                    : StepSourceEvidence.NONE));
            var leaves = new ArrayList<AgentMessage>();
            for (int n = 0; n < 8; n++) {
                var side = f.message("side-" + n, StepSourceEvidence.NONE);
                var history = new ArrayList<MessageSourceLineage>();
                common.forEach(message -> history.add(f.lineage(message)));
                history.add(f.lineage(side));
                leaves.add(f.message("leaf-" + n, new StepSourceEvidence(List.of(claim), List.of(), history, List.of())));
            }
            assertEquals(8, leaves.stream().map(m -> f.session.memoryLineage.get(m.id()).sourceEvidenceRef()).distinct().count());
            Collections.reverse(leaves);
            var before = copyMaterials(f.session);
            var slots = new LinkedHashMap<>(f.session.memoryLineageSlots);
            long revision = f.session.revision;
            long allocated = f.session.memoryEvidenceAllocated;

            var closure = LocalContextLineage.freeze(f.session, leaves, List.of());
            assertEquals(List.of(claim), closure.claims());
            assertEquals(List.of(operation), closure.operations());
            assertEquals(leaves.stream().map(m -> f.lineage(m).materialRef()).toList(), closure.rootMaterialRefs());
            var typed = new StepSourceEvidence(List.of(claim), List.of(), leaves.stream().map(f::lineage).toList(), List.of());
            var inline = LocalContextLineage.fromEvidence(f.session, typed);
            assertEquals(closure.claims(), inline.claims());
            assertEquals(closure.operations(), inline.operations());
            assertEquals(List.of(typed.digest()), inline.rootMaterialRefs());
            assertEquals(revision, f.session.revision);
            assertEquals(allocated, f.session.memoryEvidenceAllocated);
            assertEquals(slots, f.session.memoryLineageSlots);
            assertMaterialsEqual(before, f.session.privateEvidence);
        }
    }

    @Test void everyLaterHistoryFactStillChecksDigestMaterialAndClaims() {
        for (String conflict : List.of("digest", "material", "claims")) {
            try (var f = new LocalContextLineageTest.Fixture()) {
                var ancestor = f.message("ancestor", new StepSourceEvidence(List.of(f.claim()), List.of(), List.of(), List.of()));
                var actual = f.lineage(ancestor);
                var first = f.message("first", history(actual));
                var wrong = new MessageSourceLineage(actual.messageId(),
                        conflict.equals("digest") ? LocalContextLineageTest.D2 : actual.messageDigest(),
                        conflict.equals("material") ? LocalContextLineageTest.D2 : actual.materialRef(),
                        conflict.equals("claims") ? List.of() : actual.claims(), true, false);
                var later = f.message("later", history(wrong));
                var failure = assertThrows(SessionAppendRejectedException.class,
                        () -> LocalContextLineage.freeze(f.session, List.of(first, later), List.of()), conflict);
                assertEquals("context.provenance-unavailable", failure.reasonCode(), conflict);
            }
        }
    }

    @Test void omissionVerifiesTheRootWithoutPreventingALaterRetainedDependency() {
        for (boolean omittedFirst : List.of(true, false)) {
            try (var f = new LocalContextLineageTest.Fixture()) {
                var claim = f.claim();
                var operation = f.operation("original", 1);
                var ancestor = f.message("ancestor", new StepSourceEvidence(List.of(claim), List.of(), List.of(), List.of(), List.of(operation)));
                var actual = f.lineage(ancestor);
                var deleted = f.message("deleted", omitted(actual.messageId(), actual.messageDigest(), actual.materialRef()));
                var retained = f.message("retained", history(actual));
                var onlyOmitted = LocalContextLineage.freeze(f.session, List.of(deleted), List.of());
                assertTrue(onlyOmitted.claims().isEmpty());
                assertTrue(onlyOmitted.operations().isEmpty());
                var roots = omittedFirst ? List.of(deleted, retained) : List.of(retained, deleted);
                var combined = LocalContextLineage.freeze(f.session, roots, List.of());
                assertEquals(List.of(claim), combined.claims());
                assertEquals(List.of(operation), combined.operations());
                assertEquals(roots.stream().map(m -> f.lineage(m).materialRef()).toList(), combined.rootMaterialRefs());
            }
        }
    }

    @Test void laterOmittedFactsStillCheckDigestAndMaterialAfterTheOwnerWasVerified() {
        for (boolean wrongDigest : List.of(true, false)) {
            try (var f = new LocalContextLineageTest.Fixture()) {
                var ancestor = f.message("ancestor", StepSourceEvidence.NONE);
                var actual = f.lineage(ancestor);
                var first = f.message("first", history(actual));
                var later = f.message("later", omitted(actual.messageId(),
                        wrongDigest ? LocalContextLineageTest.D2 : actual.messageDigest(),
                        wrongDigest ? actual.materialRef() : LocalContextLineageTest.D2));
                var failure = assertThrows(SessionAppendRejectedException.class,
                        () -> LocalContextLineage.freeze(f.session, List.of(first, later), List.of()));
                assertEquals("context.provenance-unavailable", failure.reasonCode());
            }
        }
    }

    @Test void eachNewClosureRevalidatesRetainedBytesAndCanRecoverAfterRestoration() {
        for (boolean ownerMaterial : List.of(true, false)) {
            for (boolean remove : List.of(true, false)) {
                try (var f = new LocalContextLineageTest.Fixture()) {
                    var ancestor = f.message("ancestor", StepSourceEvidence.NONE);
                    var last = f.message("last", history(f.lineage(ancestor)));
                    var typed = history(f.lineage(last));
                    LocalContextLineage.freeze(f.session, List.of(last), List.of());
                    LocalContextLineage.fromEvidence(f.session, typed);
                    LocalContextLineage.retainedMaterials(f.session, List.of(last));
                    var index = f.session.memoryLineage.get(ancestor.id());
                    String ref = ownerMaterial ? index.value().materialRef() : index.sourceEvidenceRef();
                    byte[] original = f.session.privateEvidence.get(ref).clone();
                    if (remove) f.session.privateEvidence.remove(ref);
                    else f.session.privateEvidence.put(ref, "{}".getBytes(StandardCharsets.UTF_8));
                    assertThrows(SessionAppendRejectedException.class,
                            () -> LocalContextLineage.freeze(f.session, List.of(last), List.of()));
                    assertThrows(SessionAppendRejectedException.class,
                            () -> LocalContextLineage.fromEvidence(f.session, typed));
                    assertThrows(SessionAppendRejectedException.class,
                            () -> LocalContextLineage.retainedMaterials(f.session, List.of(last)));
                    f.session.privateEvidence.put(ref, original);
                    assertDoesNotThrow(() -> LocalContextLineage.freeze(f.session, List.of(last), List.of()));
                }
            }
        }
    }

    @Test void firstBadMessageDigestStillPrecedesMissingOwnedMaterial() {
        try (var f = new LocalContextLineageTest.Fixture()) {
            var ancestor = f.message("ancestor", StepSourceEvidence.NONE);
            var actual = f.lineage(ancestor);
            f.session.privateEvidence.remove(actual.materialRef());
            var wrong = new MessageSourceLineage(actual.messageId(), LocalContextLineageTest.D2,
                    actual.materialRef(), actual.claims(), true, false);
            var failure = assertThrows(SessionAppendRejectedException.class,
                    () -> LocalContextLineage.fromEvidence(f.session, history(wrong)));
            assertEquals("context.provenance-unavailable", failure.reasonCode());
        }
    }

    @Test void retainedMaterialsCopiesOnlyTheSelectedPrefixAndKeepsPrivateBytesIndependent() {
        try (var f = new LocalContextLineageTest.Fixture()) {
            var first = f.message("first", StepSourceEvidence.NONE);
            var selected = f.message("selected", history(f.lineage(first)));
            var later = f.message("later", history(f.lineage(selected)));
            var before = copyMaterials(f.session);
            var retained = LocalContextLineage.retainedMaterials(f.session, List.of(selected));
            assertTrue(retained.containsKey(f.lineage(first).materialRef()));
            assertTrue(retained.containsKey(f.lineage(selected).materialRef()));
            assertFalse(retained.containsKey(f.lineage(later).materialRef()));
            assertFalse(retained.containsKey(f.session.memoryLineage.get(later.id()).sourceEvidenceRef()));
            retained.forEach((ref, bytes) -> assertArrayEquals(before.get(ref), bytes));
            byte[] returned = retained.get(f.lineage(first).materialRef());
            returned[0] ^= 1;
            assertMaterialsEqual(before, f.session.privateEvidence);
        }
    }

    @Test void duplicateCommittedMessageOrSequenceCannotBecomeAnOwnedCacheHit() {
        for (boolean duplicateMessage : List.of(true, false)) {
            try (var f = new LocalContextLineageTest.Fixture()) {
                var first = f.message("first", StepSourceEvidence.NONE);
                var entry = f.session.committed.get(0);
                var different = AgentMessage.assistant(MessageId.of("different"), "different", List.of());
                f.session.committed.add(new SessionEntry(duplicateMessage ? 2 : entry.sequence(), entry.runId(),
                        duplicateMessage ? first : different, Instant.parse("2026-10-27T00:00:00Z"), Map.of()));
                var failure = assertThrows(SessionAppendRejectedException.class,
                        () -> LocalContextLineage.freeze(f.session, List.of(first), List.of()));
                assertEquals("context.provenance-unavailable", failure.reasonCode());
            }
        }
    }

    private static StepSourceEvidence history(MessageSourceLineage fact) {
        return new StepSourceEvidence(fact.claims(), List.of(), List.of(fact), List.of());
    }

    private static StepSourceEvidence omitted(MessageId message, String digest, String material) {
        return new StepSourceEvidence(List.of(), List.of(), List.of(),
                List.of(new OmittedSourceMessage(message, digest, material, "context.source-invalidated")));
    }

    private static Map<String, byte[]> copyMaterials(AgentSession session) {
        var copy = new LinkedHashMap<String, byte[]>();
        session.privateEvidence.forEach((ref, bytes) -> copy.put(ref, bytes.clone()));
        return copy;
    }

    private static void assertMaterialsEqual(Map<String, byte[]> expected, Map<String, byte[]> actual) {
        assertEquals(expected.keySet(), actual.keySet());
        expected.forEach((ref, bytes) -> assertArrayEquals(bytes, actual.get(ref), ref));
    }
}
