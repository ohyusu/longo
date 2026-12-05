package io.github.ohyusu.longo.producthost.session;

import io.github.ohyusu.longo.producthost.configuration.ProductModelProfile;
import java.nio.file.*;
import java.util.*;
import java.util.concurrent.CompletionException;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import static org.junit.jupiter.api.Assertions.*;

class WorkspaceResourceRecoveryTest {
    @TempDir Path temporary;

    @Test void reopenedProductReadsExactRetainedLookupAndOriginalPlanThroughTheSameLocalAuthority() throws Exception {
        try (var f = fixture()) {
            var first = f.admission((s,p) -> {}, p -> {}).prepare(f.created().lookupRef(), f.created().result().sessionRef(), f.plan(), "");
            var original = snapshot(first.originalPackage());
            var reopened = ProductResourceStore.openExisting(f.data(), f.plan().sourceRepositoryRoot().resolve(f.plan().sourceWorkspaceRelative()),
                    ProductModelProfile.parse("deepseek", "fixture", "max", 131072, "FIXED"));
            var retained = reopened.readResourceCreation(f.plan().ownerSessionId());
            assertEquals(f.created().lookupRef(), retained.lookup());
            assertEquals(f.created().result().sessionRef(), retained.session());
            var recovered = new WorkspaceResourceCreation(f.access()).recover(reopened, f.plan().ownerSessionId()).toCompletableFuture().join();
            assertEquals(first.plan(), recovered.plan()); assertEquals(first.digest(), recovered.digest());
            assertEquals(first.creation().command(), recovered.creation().command());
            assertEquals(first.creation().receiptDigest(), recovered.creation().receiptDigest());
            assertEquals(f.created().lookupRef(), recovered.creation().lookup());
            assertEquals(original, snapshot(first.originalPackage()));
            assertEquals(1, f.sessions().size()); assertEquals(0, f.models().get());
        }
    }

    @Test void retainedReceiptCannotBypassRevokedCurrentReadAuthority() throws Exception {
        try (var f = fixture()) {
            var first = f.admission((s,p) -> {}, p -> {}).prepare(f.created().lookupRef(), f.created().result().sessionRef(), f.plan(), "");
            var original = snapshot(first.originalPackage());
            f.readAllowed().set(false);
            assertThrows(CompletionException.class, () -> new WorkspaceResourceCreation(f.access()).recover(f.store(), f.plan().ownerSessionId()).toCompletableFuture().join());
            assertEquals(original, snapshot(first.originalPackage()));
            assertEquals(1, f.sessions().size()); assertEquals(0, f.models().get());
        }
    }

    @Test void missingOriginalLookupNeverFallsBackToTheCommandReferenceOrAllocatesAReplacement() throws Exception {
        try (var f = fixture()) {
            var first = f.admission((s,p) -> {}, p -> {}).prepare(f.created().lookupRef(), f.created().result().sessionRef(), f.plan(), "");
            Path binding = first.originalPackage().resolve("resource-binding.json");
            var document = WorkspaceResourceDocuments.read(Files.readAllBytes(binding), WorkspaceResourcePlan.MAX_DOCUMENT_BYTES);
            ((tools.jackson.databind.node.ObjectNode) document).put("formatVersion", 1).remove("creationLookup");
            byte[] incomplete = WorkspaceResourceDocuments.encode(document, WorkspaceResourcePlan.MAX_DOCUMENT_BYTES); Files.write(binding, incomplete);
            var rejected = assertThrows(IllegalStateException.class,
                    () -> new WorkspaceResourceCreation(f.access()).recover(f.store(), f.plan().ownerSessionId()));
            assertEquals("session.original-creation-lookup-unavailable", rejected.getMessage());
            assertArrayEquals(incomplete, Files.readAllBytes(binding));
            assertEquals(1, f.sessions().size()); assertEquals(0, f.models().get());
            assertFalse(Files.exists(f.plan().targetRepositoryRoot()));
        }
    }

    private WorkspaceResourceAdmissionTest.Fixture fixture() throws Exception {
        var factory = new WorkspaceResourceAdmissionTest(); factory.temporary = temporary; return factory.fixture();
    }
    private static Map<String, String> snapshot(Path root) throws Exception {
        var result = new TreeMap<String, String>();
        try (var paths = Files.walk(root)) {
            for (var path : paths.filter(Files::isRegularFile).toList())
                result.put(root.relativize(path).toString(), WorkspaceResourceDocuments.digest(Files.readAllBytes(path)));
        }
        return result;
    }
}
