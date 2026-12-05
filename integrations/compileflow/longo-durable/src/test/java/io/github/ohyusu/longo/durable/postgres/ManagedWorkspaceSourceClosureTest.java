package io.github.ohyusu.longo.durable.postgres;

import io.github.ohyusu.longo.api.session.SessionRef;
import io.github.ohyusu.longo.api.session.TurnRef;
import io.github.ohyusu.longo.api.wire.CommandIntentCodec;
import io.github.ohyusu.longo.durable.material.*;
import java.lang.reflect.Proxy;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.*;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.Test;
import static org.junit.jupiter.api.Assertions.*;

/** External source closure tests; successful identity resolution grants no dispatch authority. */
class ManagedWorkspaceSourceClosureTest {
    @Test void mutationAndCommandCloseBothExternalReferencesWithOneOriginalOwnerRead() throws Exception {
        var mutation = mutation();
        var command = new PreparedWorkspaceCommand(mutation.source(), mutation.target(), mutation.expectedWorkspaceDigest(),
                new PreparedWorkspaceCommand.CommandSpecification("argv", List.of("test"), ".", blob('a', 0),
                        new SchemaContent(PreparedWorkspaceCommand.CommandSpecification.ENVIRONMENT_SCHEMA, 1, "private", blob('b', 2)),
                        new SchemaContent(PreparedWorkspaceCommand.CommandSpecification.RUNNER_SCHEMA, 1, "private", blob('c', 2)),
                        Duration.ofSeconds(1), Duration.ofSeconds(1), "policy"));
        for (PreparedOperation operation : List.of(mutation, command)) {
            var reads = new AtomicInteger();
            var host = host(operation, mutation.target(), reads);
            var verified = new HashSet<String>();
            require(operation, source("workspace-plan", mutation.target().planDigest()), null, operation.source().turnRef(), host, verified);
            require(operation, source("workspace-execution-domain", mutation.target().executionDomainRef()), null, operation.source().turnRef(), host, verified);
            assertEquals(1, reads.get());
        }
    }

    @Test void substitutedSessionStoreOperationPlanAndDomainFailAndCannotPoisonTheVerifiedCache() throws Exception {
        var operation = mutation(); var t = operation.target();
        for (var wrong : List.of(
                new WorkspaceTarget(SessionRef.of("another-scope", t.sessionRef().sessionId()), t.storeId(), t.resourceOperationId(), t.planDigest(), t.executionDomainRef()),
                new WorkspaceTarget(t.sessionRef(), "00000000-0000-0000-0000-000000000099", t.resourceOperationId(), t.planDigest(), t.executionDomainRef()),
                new WorkspaceTarget(t.sessionRef(), t.storeId(), "00000000-0000-0000-0000-000000000099", t.planDigest(), t.executionDomainRef()),
                new WorkspaceTarget(t.sessionRef(), t.storeId(), t.resourceOperationId(), digest('9'), t.executionDomainRef()),
                new WorkspaceTarget(t.sessionRef(), t.storeId(), t.resourceOperationId(), t.planDigest(), digest('9')))) {
            var cache = new HashSet<String>(); var reads = new AtomicInteger();
            var reference = source("workspace-plan", t.planDigest());
            var host = host(operation, wrong, reads);
            assertThrows(IllegalStateException.class, () -> require(operation, reference, null, operation.source().turnRef(), host, cache));
            assertTrue(cache.isEmpty());
            assertThrows(IllegalStateException.class, () -> require(operation, reference, null, operation.source().turnRef(), host, cache));
            assertEquals(2, reads.get());
        }
    }

    @Test void foreignOwnerRoleDigestAndHostCannotBorrowWorkspaceSourceClosure() throws Exception {
        var operation = mutation(); var reads = new AtomicInteger(); var host = host(operation, operation.target(), reads);
        var reference = source("workspace-plan", operation.target().planDigest());
        assertThrows(IllegalStateException.class, () -> require(operation, reference, null,
                TurnRef.of(operation.source().turnRef().sessionRef(), "other-turn"), host, new HashSet<>()));
        assertThrows(IllegalStateException.class, () -> require(operation, source("workspace-plan", digest('9')), null,
                operation.source().turnRef(), host, new HashSet<>()));
        assertThrows(IllegalStateException.class, () -> require(operation, source("unregistered-source", operation.target().planDigest()), null,
                operation.source().turnRef(), host, new HashSet<>()));
        var materialHost = (ManagedMaterialHost) Proxy.newProxyInstance(getClass().getClassLoader(), new Class<?>[]{ManagedMaterialHost.class},
                (proxy, method, args) -> { throw new AssertionError("No fallback authority is allowed"); });
        assertThrows(IllegalStateException.class, () -> require(operation, reference, null, operation.source().turnRef(), materialHost, new HashSet<>()));
        assertThrows(IllegalStateException.class, () -> require(original(), reference, null, operation.source().turnRef(), host, new HashSet<>()));
        assertEquals(0, reads.get());
    }

    @Test void commandIntentAndProfileKeepExactSourceSchemaAndDigestRequirements() throws Exception {
        var operation = original(); var bytes = "{}".getBytes(StandardCharsets.UTF_8);
        for (var entry : Map.of("command-intent", CommandIntentCodec.INTENT_VERSION, "effective-profile", "cfa.effective-profile/1").entrySet()) {
            var block = new ManagedMaterialBundle.MaterialBlock(entry.getValue(), bytes);
            var ref = source(entry.getKey(), block.digest());
            require(operation, ref, block, operation.source().turnRef(), null, new HashSet<>());
            assertThrows(IllegalStateException.class, () -> require(operation, ref, null, operation.source().turnRef(), null, new HashSet<>()));
            assertThrows(IllegalStateException.class, () -> require(operation, ref, new ManagedMaterialBundle.MaterialBlock("opaque-bytes/v1", bytes), operation.source().turnRef(), null, new HashSet<>()));
            assertThrows(IllegalStateException.class, () -> require(operation, source(entry.getKey(), digest('9')), block, operation.source().turnRef(), null, new HashSet<>()));
            assertThrows(IllegalStateException.class, () -> require(operation, source("native-source", block.digest()), block, operation.source().turnRef(), null, new HashSet<>()));
        }
    }

    @Test void anArtifactDigestCannotStandInForRequiredSourceAuthority() throws Exception {
        var release = ReleaseManifest.read(bytes("release"));
        var runtime = RuntimeDescriptor.read(bytes("runtimeDescriptor"));
        var original = SessionBinding.read(bytes("binding"));
        var defaults = new ManagedMaterialBundle.MaterialBlock("opaque-bytes/v1", "{}".getBytes(StandardCharsets.UTF_8));
        var content = original.resolvedDefaults();
        var binding = new SessionBinding(original.sessionRef(), release.digest(), Map.of(), original.modelBindings(),
                release.executionArtifacts().classpath().get(0).content().digest(),
                new SchemaContent(content.schemaId(), content.schemaRevision(), content.codecId(),
                        new Blob(defaults.digest(), defaults.bytes.length, "application/json")), original.boundAt());
        var bundle = new ManagedMaterialBundle.Bundle(); bundle.add(binding); bundle.add(defaults);
        bundle.add(new ManagedMaterialBundle.MaterialBlock(release.schema(), release.bytes()));
        var host = (ManagedMaterialHost) Proxy.newProxyInstance(getClass().getClassLoader(), new Class<?>[]{ManagedMaterialHost.class},
                (proxy, method, args) -> { throw new AssertionError("Missing source must reject before external reads"); });
        var failure = assertThrows(IllegalStateException.class, () -> ManagedMaterialBundle.closeBundle(bundle, release,
                runtime, TurnRef.of(binding.sessionRef(), "turn"), host));
        assertEquals("Original source authority material unavailable", failure.getMessage());
    }

    private static void require(Material material, MaterialReference reference, ManagedMaterialBundle.MaterialBlock block,
            TurnRef owner, ManagedMaterialHost host, Set<String> verified) {
        ManagedMaterialBundle.requireSourceEvidence(material, reference, block, owner, host, verified);
    }
    private static ManagedWorkspaceHost host(PreparedOperation expected, WorkspaceTarget original, AtomicInteger reads) {
        return (ManagedWorkspaceHost) Proxy.newProxyInstance(ManagedWorkspaceHost.class.getClassLoader(), new Class<?>[]{ManagedWorkspaceHost.class},
                (proxy, method, args) -> {
                    assertEquals("originalWorkspaceTarget", method.getName());
                    assertEquals(expected.source(), args[0]); assertEquals(expected.source().resourceBindingId(), args[1]);
                    reads.incrementAndGet(); return original;
                });
    }
    private static PreparedWorkspaceMutation mutation() throws Exception {
        var source = original().source();
        var target = new WorkspaceTarget(source.turnRef().sessionRef(), "00000000-0000-0000-0000-000000000001",
                "00000000-0000-0000-0000-000000000002", digest('1'), digest('2'));
        return new PreparedWorkspaceMutation(source, target, digest('3'), List.of(new PreparedWorkspaceMutation.FileChange("A.java",
                new PreparedWorkspaceMutation.FileState(PreparedWorkspaceMutation.FileKind.ABSENT, Optional.empty(), Set.of()),
                new PreparedWorkspaceMutation.FileState(PreparedWorkspaceMutation.FileKind.REGULAR, Optional.of(blob('4', 1)), Set.of()))), List.of());
    }
    private static PreparedCall original() throws Exception {
        return PreparedCall.read(bytes("prepared"));
    }
    private static byte[] bytes(String name) throws Exception {
        try (var input = ManagedWorkspaceSourceClosureTest.class.getResourceAsStream("/material-v2/" + name + ".json")) {
            return Objects.requireNonNull(input).readAllBytes();
        }
    }
    private static MaterialReference source(String role, String digest) { return new MaterialReference(digest, MaterialReference.Kind.SOURCE_EVIDENCE, role, Optional.empty()); }
    private static Blob blob(char c, long size) { return new Blob(digest(c), size, "application/octet-stream"); }
    private static String digest(char c) { return "sha256:" + String.valueOf(c).repeat(64); }
}
