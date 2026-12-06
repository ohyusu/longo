package io.github.ohyusu.longo.producthost.session;

import io.github.ohyusu.longo.api.identity.*;
import io.github.ohyusu.longo.api.session.*;
import io.github.ohyusu.longo.api.tool.*;
import io.github.ohyusu.longo.code.execution.*;
import io.github.ohyusu.longo.durable.material.*;
import io.github.ohyusu.longo.durable.postgres.ManagedWorkspaceHost;
import io.github.ohyusu.longo.durable.postgres.PostgresManagedWorkspaceRuntime;
import java.nio.charset.StandardCharsets;
import java.nio.file.*;
import java.time.*;
import java.time.temporal.ChronoUnit;
import java.util.*;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import static org.junit.jupiter.api.Assertions.*;

class ManagedWorkspaceCommandAdapterTest {
    @TempDir Path temporary;
    private static final String DOMAIN = digest('d');

    @Test void preparesExactEnvironmentInputAndRunnerWithoutLaunchingOrCreatingArtifacts() throws Exception {
        try (var f = fixture()) {
            var resources = resources(f); Map<String, byte[]> materials = new HashMap<>();
            var adapter = adapter(f, resources, materials);
            var original = preparation(f, input("printf '%s' \"$EXACT\" > once; cat >> once"));
            var prepared = adapter.prepare(original);
            assertEquals(prepared, PreparedWorkspaceCommand.read(prepared.bytes(), prepared.digest()));
            var spec = adapter.retained(prepared);
            assertEquals(Map.of("EXACT", "frozen"), spec.environment());
            assertArrayEquals("-stdin".getBytes(StandardCharsets.UTF_8), spec.stdin());
            assertEquals(f.plan().executionWorkspace().toString(), spec.originalWorkspace());
            assertFalse(Files.exists(f.plan().executionWorkspace().resolve("once")));
            var binding = resources.resolveRetained(f.session()).toCompletableFuture().join();
            assertFalse(Files.exists(resources.artifactRoot(binding)));
            materials.get(prepared.command().environment().content().digest())[0] ^= 1;
            assertThrows(IllegalStateException.class, () -> adapter.retained(prepared));
            for (Path path : f.required()) try (var held = WorkspaceRunLeases.acquireRunLease(path)) { assertNotNull(held); }
        }
    }

    @Test void originalMaterialProjectionIsExactAndRepairNeverExecutesACommand() throws Exception {
        try(var f=fixture()){
            var resources=resources(f);var adapter=adapter(f,resources,new HashMap<>());
            var prepared=adapter.prepare(preparation(f,input("touch must-not-execute")));var spec=adapter.retained(prepared);
            var binding=resources.resolveRetained(f.session()).toCompletableFuture().join();
            var operation=resources.operation(binding,"native-domain","run","command-effect",prepared.digest());
            ManagedWorkspaceCommandEvidence.retain(operation,prepared,spec);
            var path=operation.artifactDirectory().resolve("original-command-material.json");var bytes=Files.readAllBytes(path);
            var original=ManagedWorkspaceCommandEvidence.read(path,resources,binding);
            assertEquals(operation,original.operation());assertEquals(prepared,original.prepared());assertEquals(spec,original.spec());
            assertEquals(List.of(path),ManagedWorkspaceCommandEvidence.candidates(resources.artifactRoot(binding)));
            Files.delete(path);
            var observed=resources.observePrepared(binding,operation,spec.originalCommandDigest(),
                    ()->ManagedWorkspaceCommandEvidence.retain(operation,prepared,spec)).toCompletableFuture().join();
            assertEquals("ABSENT",observed.checkpointState());assertFalse(observed.writerSettled());
            assertArrayEquals(bytes,Files.readAllBytes(path));assertFalse(Files.exists(f.plan().executionWorkspace().resolve("must-not-execute")));
            var node=WorkspaceResourceDocuments.read(bytes,4*1024*1024);
            ((tools.jackson.databind.node.ObjectNode)node).put("runId","other-run");
            Files.write(path,WorkspaceResourceDocuments.encode(node,4*1024*1024));
            assertThrows(IllegalStateException.class,()->ManagedWorkspaceCommandEvidence.read(path,resources,binding));
            assertFalse(Files.exists(f.plan().executionWorkspace().resolve("must-not-execute")));
        }
    }

    @Test void realProcessUsesRetainedValuesAndUnsettledHostRetainsAllWWithoutRerun() throws Exception {
        try (var f = fixture()) {
            var resources = resources(f); var adapter = adapter(f, resources, new HashMap<>());
            var prepared = adapter.prepare(preparation(f, input("printf '%s' \"$EXACT\" > once; cat >> once")));
            var spec = adapter.retained(prepared);
            var binding = resources.resolveRetained(f.session()).toCompletableFuture().join();
            var operation = resources.operation(binding, "native-domain", "run", "command-effect", prepared.digest());
            var checks = new AtomicInteger();
            Runnable guard = () -> {
                checks.incrementAndGet();
                for (Path path : f.required()) assertThrows(IllegalStateException.class, () -> WorkspaceRunLeases.acquireRunLease(path));
            };
            var result = resources.executePrepared(binding, operation, invocation(), spec, prepared.expectedWorkspaceDigest(),
                    configuration(f, Map.of("EXACT", "changed-current")), context(), guard, Clock.systemUTC(), Duration.ofDays(7), FaultInjector.NONE)
                    .toCompletableFuture().join();
            assertEquals("frozen-stdin", Files.readString(f.plan().executionWorkspace().resolve("once")));
            assertEquals("FINISHED", result.checkpointState()); assertFalse(result.writerSettled());
            assertEquals(ToolResult.Outcome.UNKNOWN, result.result().orElseThrow().outcome());
            assertTrue(checks.get() > 0);
            for (Path path : f.required()) assertThrows(IllegalStateException.class, () -> WorkspaceRunLeases.acquireRunLease(path));
            Files.writeString(f.plan().executionWorkspace().resolve("once"), "external-marker");
            var repeated = resources.executePrepared(binding, operation, invocation(), spec, prepared.expectedWorkspaceDigest(),
                    configuration(f, Map.of()), context(), () -> fail("original command must not restart"),
                    Clock.systemUTC(), Duration.ofDays(7), FaultInjector.NONE).toCompletableFuture().join();
            assertEquals(result, repeated); assertEquals("external-marker", Files.readString(f.plan().executionWorkspace().resolve("once")));
            assertEquals(result, resources.observePrepared(binding, operation, spec.originalCommandDigest()).toCompletableFuture().join());
        }
    }

    @Test void retainedWWithAbsentCheckpointNeverBecomesNewDispatchOrRelease() throws Exception {
        try (var f = fixture()) {
            var resources = resources(f); var adapter = adapter(f, resources, new HashMap<>());
            var prepared = adapter.prepare(preparation(f, input("touch once"))); var spec = adapter.retained(prepared);
            var binding = resources.resolveRetained(f.session()).toCompletableFuture().join();
            var operation = resources.operation(binding, "native-domain", "run", "missing-checkpoint", prepared.digest());
            try (var held = f.original().store().acquireManagedOperation(f.committed(), operation)) { held.retain(); }
            var result = resources.executePrepared(binding, operation, invocation(), spec, prepared.expectedWorkspaceDigest(),
                    configuration(f, Map.of()), context(), () -> fail("no dispatch on retained W"),
                    Clock.systemUTC(), Duration.ofDays(7), FaultInjector.NONE).toCompletableFuture().join();
            assertEquals("ABSENT", result.checkpointState()); assertFalse(result.writerSettled());
            assertEquals(result, resources.observePrepared(binding, operation, spec.originalCommandDigest()).toCompletableFuture().join());
            assertFalse(Files.exists(operation.artifactDirectory())); assertFalse(Files.exists(f.plan().executionWorkspace().resolve("once")));
            for (Path path : f.required()) assertThrows(IllegalStateException.class, () -> WorkspaceRunLeases.acquireRunLease(path));
        }
    }

    @Test void knownPreDispatchRefusalReleasesAllWAndRemainsOriginalObservation() throws Exception {
        try (var f = fixture()) {
            var resources = resources(f); var adapter = adapter(f, resources, new HashMap<>());
            var prepared = adapter.prepare(preparation(f, input("touch once"))); var spec = adapter.retained(prepared);
            var binding = resources.resolveRetained(f.session()).toCompletableFuture().join();
            var operation = resources.operation(binding, "native-domain", "run", "changed-tree", prepared.digest());
            Files.writeString(f.plan().executionWorkspace().resolve("changed"), "drift");
            var result = resources.executePrepared(binding, operation, invocation(), spec, prepared.expectedWorkspaceDigest(),
                    configuration(f, Map.of()), context(), () -> {}, Clock.systemUTC(), Duration.ofDays(7), FaultInjector.NONE)
                    .toCompletableFuture().join();
            assertTrue(result.writerSettled()); assertEquals(ToolResult.Outcome.KNOWN_FAILURE, result.result().orElseThrow().outcome());
            assertFalse(Files.exists(f.plan().executionWorkspace().resolve("once")));
            for (Path path : f.required()) try (var held = WorkspaceRunLeases.acquireRunLease(path)) { assertNotNull(held); }
            assertEquals(result, resources.observePrepared(binding, operation, spec.originalCommandDigest()).toCompletableFuture().join());
        }
    }

    private WorkspaceExecutionResourcesTest.Fixture fixture() throws Exception {
        var factory = new WorkspaceExecutionResourcesTest(); factory.temporary = temporary; return factory.fixture(true);
    }
    private static WorkspaceExecutionResources resources(WorkspaceExecutionResourcesTest.Fixture f) {
        return new WorkspaceExecutionResources(f.original().store(), f.original().access(), DOMAIN, (s, a) -> {});
    }
    private static ManagedWorkspaceCommandAdapter adapter(WorkspaceExecutionResourcesTest.Fixture f,
            WorkspaceExecutionResources resources, Map<String, byte[]> materials) {
        return new ManagedWorkspaceCommandAdapter(resources, "workspace", "run_command", new ManagedWorkspaceFileAdapter.Materials() {
            public void retain(String digest, byte[] bytes) { materials.putIfAbsent(digest, bytes.clone()); }
            public byte[] read(String digest) { return materials.get(digest).clone(); }
        }, target -> configuration(f, Map.of("EXACT", "frozen")), Clock.systemUTC(), Duration.ofDays(7), FaultInjector.NONE);
    }
    private static ManagedWorkspaceCommandConfiguration configuration(WorkspaceExecutionResourcesTest.Fixture f, Map<String, String> env) {
        return new ManagedWorkspaceCommandConfiguration(CommandRunner.unconfinedHost(),
                f.original().data().resolve("command-home"), f.original().data().resolve("command-tmp"),
                true, "none", Duration.ofSeconds(10), env);
    }
    private static ManagedWorkspaceHost.Preparation preparation(WorkspaceExecutionResourcesTest.Fixture f, String input) {
        byte[] bytes = input.getBytes(StandardCharsets.UTF_8);
        Instant now = Instant.now().truncatedTo(ChronoUnit.MICROS);
        var source = new PreparedOperationSource(TurnRef.of(f.session(), "turn"), CommandRef.of(f.session().scope(), "submit"),
                new OccurrenceRef(new RunRef("native-domain", "run"), "preparation-effect"), digest('1'), digest('2'), digest('3'), digest('4'),
                "call", "run_command", new SchemaContent(PostgresManagedWorkspaceRuntime.TOOL_INPUT_SCHEMA, 1, "tool-input",
                new Blob("sha256:" + WorkspaceResourceDocuments.digest(bytes), bytes.length, "application/json")),
                "workspace", digest('5'), now, now.plusSeconds(600), 0);
        var target = new WorkspaceTarget(f.session(), f.plan().storeId().toString(), f.plan().resourceOperationId().toString(),
                "sha256:" + f.committed().digest(), DOMAIN);
        return new ManagedWorkspaceHost.Preparation(source, target, ToolCall.of(ToolCallId.of("call"), "run_command", ToolInput.json(input), Map.of()));
    }
    private static String input(String script) {
        return new String(WorkspaceResourceDocuments.encode(Map.of("argv", List.of("/bin/sh", "-c", script),
                "stdin", "-stdin", "timeoutSeconds", 5), 4096), StandardCharsets.UTF_8);
    }
    private static ToolInvocation invocation() {
        return new ToolInvocation(RunId.of("run"), TurnId.of("turn"), ToolCallId.of("call"),
                "run_command", ToolInput.json("{}"), Map.of());
    }
    private static ToolExecutionContext context() { return new ToolExecutionContext(Instant.now().plusSeconds(30), () -> false); }
    private static String digest(char c) { return "sha256:" + String.valueOf(c).repeat(64); }
}
