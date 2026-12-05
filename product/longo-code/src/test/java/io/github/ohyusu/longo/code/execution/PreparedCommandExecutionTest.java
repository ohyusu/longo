package io.github.ohyusu.longo.code.execution;

import io.github.ohyusu.longo.api.identity.*;
import io.github.ohyusu.longo.api.tool.*;
import io.github.ohyusu.longo.code.evidence.CodeJson;
import io.github.ohyusu.longo.code.workspace.*;
import java.nio.file.*;
import java.time.*;
import java.util.*;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import static org.junit.jupiter.api.Assertions.*;

class PreparedCommandExecutionTest {
    @TempDir Path temporary;
    private static final String OCCURRENCE = "a".repeat(64);
    private static final String PREPARED = "sha256:" + "b".repeat(64);

    @Test void prepareAndAbsentObservationDoNotCreateArtifactsOrRunProposedCommand() throws Exception {
        var f = fixture(false);
        var spec = prepare(f, List.of("/usr/bin/touch", "must-not-exist"), "", Map.of("EXACT", "retained"));
        assertEquals(List.of("/usr/bin/touch", "must-not-exist"), spec.argv());
        assertEquals(Map.of("EXACT", "retained"), spec.environment());
        assertArrayEquals(spec.canonicalBytes(), TrustedVerifierSpec.read(spec.canonicalBytes()).canonicalBytes());
        assertFalse(Files.exists(f.artifacts));
        var absent = observe(f, spec);
        assertEquals("ABSENT", absent.checkpointState()); assertFalse(absent.writerSettled());
        assertFalse(Files.exists(f.artifacts)); assertFalse(Files.exists(f.paths.root().resolve("must-not-exist")));
        assertThrows(IllegalArgumentException.class, () -> CommandTool.prepare(f.paths,
                ToolInput.json("{\"argv\":[\"/usr/bin/true\"],\"unexpected\":true}"), policy(f, Map.of())));
    }

    @Test void originalEnvironmentAndInputExecuteOnceButLocalRootExitCannotReleasePersistentWriter() throws Exception {
        var f = fixture(false);
        var spec = prepare(f, List.of("/bin/sh", "-c", "printf '%s' \"$EXACT\" > result; cat >> result"), "-stdin", Map.of("EXACT", "frozen"));
        var guard = new AtomicInteger();
        var first = CommandTool.executePrepared(execution(f, snapshot(f), FaultInjector.NONE), spec, invocation(), context(), guard::incrementAndGet);
        assertEquals("frozen-stdin", Files.readString(f.paths.root().resolve("result")));
        assertEquals("FINISHED", first.checkpointState()); assertFalse(first.writerSettled());
        assertEquals(ToolResult.Outcome.UNKNOWN, first.result().orElseThrow().outcome());
        assertTrue(first.result().orElseThrow().requireTextOnly().contains("EXECUTION_DOMAIN_UNSETTLED"));
        byte[] checkpoint = Files.readAllBytes(f.artifacts.resolve("workspace-evidence.checkpoint"));
        int calls = guard.get();
        var second = CommandTool.executePrepared(execution(f, snapshot(f), FaultInjector.NONE), spec, invocation(), context(), () -> { throw new AssertionError("must not redispatch"); });
        assertEquals(first, second); assertEquals(calls, guard.get());
        assertArrayEquals(checkpoint, Files.readAllBytes(f.artifacts.resolve("workspace-evidence.checkpoint")));
        assertEquals(first, observe(f, spec));
        assertThrows(java.io.IOException.class, () -> CommandTool.observePrepared(f.paths, f.artifacts, OCCURRENCE,
                "sha256:" + "c".repeat(64), spec.originalCommandDigest()));
    }

    @Test void changedWorkspacePermissionAndExpiredDeadlinePreventActualProcessStart() throws Exception {
        var f = fixture(false);
        var spec = prepare(f, List.of("/usr/bin/touch", "started"), "", Map.of());
        String before = snapshot(f);
        Files.writeString(f.paths.root().resolve("drift"), "changed");
        var rejected = CommandTool.executePrepared(execution(f, before, FaultInjector.NONE), spec, invocation(), context(), () -> {});
        assertEquals(ToolResult.Outcome.KNOWN_FAILURE, rejected.result().orElseThrow().outcome());
        assertTrue(rejected.writerSettled()); assertFalse(Files.exists(f.paths.root().resolve("started")));
        var other = fixture(false);
        var next = prepare(other, List.of("/usr/bin/touch", "started"), "", Map.of());
        assertThrows(IllegalStateException.class, () -> CommandTool.executePrepared(execution(other, snapshot(other), FaultInjector.NONE), next,
                invocation(), context(), () -> { throw new IllegalStateException("permission revoked"); }));
        assertFalse(Files.exists(other.artifacts));
        assertThrows(IllegalStateException.class, () -> CommandTool.executePrepared(execution(other, snapshot(other), FaultInjector.NONE), next,
                invocation(), new ToolExecutionContext(Instant.now().minusSeconds(1), () -> false), () -> {}));
        assertFalse(Files.exists(other.paths.root().resolve("started")));
    }

    @Test void crashAfterActualDispatchRetainsStartedIdentityAndObservationNeverRestartsIt() throws Exception {
        var f = fixture(false);
        var spec = prepare(f, List.of("/usr/bin/touch", "once"), "", Map.of());
        assertThrows(FaultInjector.SimulatedCrash.class, () -> CommandTool.executePrepared(execution(f, snapshot(f),
                (point, index) -> { if (point == FaultInjector.FaultPoint.COMMAND_AFTER_DISPATCH) throw new FaultInjector.SimulatedCrash("lost worker"); }),
                spec, invocation(), context(), () -> {}));
        var retained = observe(f, spec);
        assertEquals("STARTED", retained.checkpointState()); assertFalse(retained.writerSettled()); assertTrue(retained.result().isEmpty());
        var recovered = CommandTool.executePrepared(execution(f, snapshot(f), FaultInjector.NONE), spec, invocation(), context(), () -> { throw new AssertionError("no retry"); });
        assertEquals(retained, recovered);
        Files.delete(f.artifacts.resolve("workspace-evidence.checkpoint"));
        assertThrows(java.io.IOException.class, () -> observe(f, spec));
        assertFalse(Files.exists(f.artifacts.resolve("workspace-evidence.checkpoint")));
    }

    @Test void independentOciCleanupReceiptAllowsOriginalSuccessAndReadOnlyReopening() throws Exception {
        var f = fixture(true);
        var spec = prepare(f, List.of("/usr/bin/touch", "once"), "", Map.of());
        var original = CommandTool.executePrepared(execution(f, snapshot(f), FaultInjector.NONE), spec, invocation(), context(), () -> {});
        assertEquals(ToolResult.Outcome.SUCCEEDED, original.result().orElseThrow().outcome());
        assertTrue(original.writerSettled()); assertTrue(Files.exists(f.paths.root().resolve("once")));
        String log = Files.readString(f.runtime.resolveSibling("docker.log"));
        byte[] checkpoint = Files.readAllBytes(f.artifacts.resolve("workspace-evidence.checkpoint"));
        assertEquals(original, CommandTool.observePrepared(WorkspacePaths.open(f.paths.root()), f.artifacts,
                OCCURRENCE, PREPARED, spec.originalCommandDigest()));
        assertEquals(log, Files.readString(f.runtime.resolveSibling("docker.log")));
        assertArrayEquals(checkpoint, Files.readAllBytes(f.artifacts.resolve("workspace-evidence.checkpoint")));
    }

    @Test void originalPreparedVerificationCanSettleWithZeroExitAndFailedTests() throws Exception {
        var f = fixture(true);
        Path wrapper = f.paths.root().resolve("mvnw");
        Files.writeString(f.paths.root().resolve("pom.xml"), "<project/>");
        Files.writeString(wrapper, """
                #!/bin/sh
                set -eu
                mkdir -p target/failsafe-reports
                echo '<failsafe-summary result="255"><completed>1</completed><errors>1</errors><failures>0</failures><skipped>0</skipped></failsafe-summary>' >target/failsafe-reports/failsafe-summary.xml
                echo '[ERROR] Tests run: 1, Failures: 0, Errors: 1, Skipped: 0' >&2
                """);
        assertTrue(wrapper.toFile().setExecutable(true));
        var env = f.runner.effectiveEnvironment(Map.of());
        var policy = new CommandTool.PreparationPolicy(false, "maven", Duration.ofSeconds(5), env,
                f.runner.fingerprint(), f.runner.configuredEvidence());
        var spec = CommandTool.prepare(f.paths, ToolInput.json("{\"argv\":[\"./mvnw\",\"test\"]}"), policy);
        var execution = new CommandTool.PreparedExecution(f.paths, f.artifacts, f.runner, f.home, f.tmp, false,
                Duration.ofSeconds(5), "maven", snapshot(f), OCCURRENCE, PREPARED, Clock.systemUTC(), Duration.ofDays(7), FaultInjector.NONE);
        var original = CommandTool.executePrepared(execution, spec, invocation(), context(), () -> {});
        assertTrue(original.writerSettled());
        var result = original.result().orElseThrow();
        assertEquals(ToolResult.Outcome.KNOWN_FAILURE, result.outcome());
        assertEquals("code.command-verification-failed", result.errorCode());
        assertTrue(result.requireTextOnly().contains("\"exitCode\":0"));
        assertTrue(result.requireTextOnly().contains("MAVEN_FAILSAFE_TEST_FAILURE"));
        byte[] checkpoint = Files.readAllBytes(f.artifacts.resolve("workspace-evidence.checkpoint"));
        assertEquals(original, observe(f, spec));
        assertEquals(original, CommandTool.executePrepared(execution, spec, invocation(), context(), () -> fail("no redispatch")));
        assertArrayEquals(checkpoint, Files.readAllBytes(f.artifacts.resolve("workspace-evidence.checkpoint")));
    }

    @Test void timeoutAndBackendCleanupFailureRemainUnknownAndCannotDispatchAgain() throws Exception {
        var f = fixture(true);
        var spec = CommandTool.prepare(f.paths, ToolInput.json(CodeJson.write(Map.of(
                "argv", List.of("/bin/sleep", "2"), "timeoutSeconds", 1))), policy(f, Map.of()));
        Files.writeString(f.runtime.resolveSibling("docker.rm-fails"), "unconfirmed cleanup");
        var result = CommandTool.executePrepared(execution(f, snapshot(f), FaultInjector.NONE), spec, invocation(),
                context(), () -> {});
        assertEquals(ToolResult.Outcome.UNKNOWN, result.result().orElseThrow().outcome()); assertFalse(result.writerSettled());
        var log = Files.readString(f.runtime.resolveSibling("docker.log"));
        assertEquals(result, observe(f, spec));
        assertEquals(log, Files.readString(f.runtime.resolveSibling("docker.log")));
        // Cleanup this test's own fake domain without replaying its command.
        Files.delete(f.runtime.resolveSibling("docker.rm-fails"));
        CommandRunner.recoverOciExecutionDomains(f.runtime, f.paths.root(), f.artifacts);
    }

    @Test void preparedCancellationAndCaptureFailureRetainUnknownOriginalResult() throws Exception {
        for (boolean cancel : List.of(true, false)) {
            var f = fixture(true);
            var cancelled = new java.util.concurrent.atomic.AtomicBoolean();
            var spec = prepare(f, List.of("/bin/sleep", "2"), "", Map.of());
            FaultInjector fault = (point, index) -> {
                if (cancel && point == FaultInjector.FaultPoint.COMMAND_AFTER_DISPATCH) cancelled.set(true);
                if (!cancel && point == FaultInjector.FaultPoint.STDOUT_READ) throw new java.io.IOException("capture unavailable");
            };
            var original = CommandTool.executePrepared(execution(f, snapshot(f), fault), spec, invocation(),
                    new ToolExecutionContext(Instant.now().plusSeconds(10), cancelled::get), () -> {});
            assertEquals(ToolResult.Outcome.UNKNOWN, original.result().orElseThrow().outcome());
            assertEquals(original, observe(f, spec));
            var log = Files.readString(f.runtime.resolveSibling("docker.log"));
            assertEquals(original, CommandTool.executePrepared(execution(f, snapshot(f), FaultInjector.NONE), spec,
                    invocation(), context(), () -> { throw new AssertionError("original must not restart"); }));
            assertEquals(log, Files.readString(f.runtime.resolveSibling("docker.log")));
        }
    }

    @Test void submillisecondPolicyAndBuildToolExpansionPreserveOriginalRequestedTimeout() throws Exception {
        var f = fixture(false);
        var shortPolicy = new CommandTool.PreparationPolicy(false, "none", Duration.ofNanos(123456), Map.of(),
                f.runner.fingerprint(), f.runner.configuredEvidence());
        var shortSpec = CommandTool.prepare(f.paths, ToolInput.json("{\"argv\":[\"/usr/bin/true\"],\"timeoutSeconds\":1}"), shortPolicy);
        assertEquals(Duration.ofNanos(123456), TrustedVerifierSpec.read(shortSpec.canonicalBytes()).effectiveTimeout());
        assertEquals(Duration.ofSeconds(1), shortSpec.requestedTimeout());
        var buildPolicy = new CommandTool.PreparationPolicy(false, "maven", Duration.ofMinutes(10), Map.of(),
                f.runner.fingerprint(), f.runner.configuredEvidence());
        var buildSpec = CommandTool.prepare(f.paths, ToolInput.json("{\"argv\":[\"mvn\",\"test\"],\"timeoutSeconds\":1}"), buildPolicy);
        assertEquals(Duration.ofSeconds(1), buildSpec.requestedTimeout()); assertEquals(Duration.ofMinutes(10), buildSpec.effectiveTimeout());
        assertEquals("HOST_BUILD_TOOL_MAXIMUM", buildSpec.timeoutSource()); assertFalse(Files.exists(f.artifacts));
    }

    @Test void ociEffectiveEnvironmentIsPureIdempotentAndRequiredBeforeDispatch() throws Exception {
        var f = fixture(true);
        byte[] log = Files.readAllBytes(f.runtime.resolveSibling("docker.log"));
        var effective = f.runner.effectiveEnvironment(Map.of("LANG", "C.UTF-8", "HOME", "/host-home",
                "PATH", "/host-bin", "PROVIDER_KEY", "must-not-cross"));
        assertEquals("C.UTF-8", effective.get("LANG"));
        assertEquals("/home/longo", effective.get("HOME"));
        assertFalse(effective.containsKey("PATH")); assertFalse(effective.containsKey("PROVIDER_KEY"));
        assertEquals(effective, f.runner.effectiveEnvironment(effective));
        assertThrows(java.io.IOException.class, () -> f.runner.effectiveEnvironment(Map.of("LANG", "invalid\nvalue")));
        assertArrayEquals(log, Files.readAllBytes(f.runtime.resolveSibling("docker.log")));
        var spec = prepare(f, List.of("/usr/bin/touch", "once"), "", Map.of("LANG", "C.UTF-8"));
        assertEquals(effective, spec.environment());
        var unprojected = CommandTool.prepare(f.paths, ToolInput.json("{\"argv\":[\"/usr/bin/touch\",\"must-not-run\"]}"),
                new CommandTool.PreparationPolicy(false, "none", Duration.ofSeconds(5), Map.of("LANG", "C.UTF-8"),
                        f.runner.fingerprint(), f.runner.configuredEvidence()));
        assertThrows(IllegalStateException.class, () -> CommandTool.executePrepared(execution(f, snapshot(f), FaultInjector.NONE),
                unprojected, invocation(), context(), () -> fail("unprojected environment cannot dispatch")));
        assertArrayEquals(log, Files.readAllBytes(f.runtime.resolveSibling("docker.log")));
        assertFalse(Files.exists(f.paths.root().resolve("must-not-run")));
    }

    private Fixture fixture(boolean oci) throws Exception {
        Path base = Files.createDirectory(temporary.resolve(UUID.randomUUID().toString()));
        var paths = WorkspacePaths.open(Files.createDirectory(base.resolve("workspace")));
        Path artifacts = base.resolve("artifacts");
        CommandRunner runner = CommandRunner.unconfinedHost(); Path runtime = null;
        Path home = artifacts.resolve("execution-home"), tmp = artifacts.resolve("execution-tmp");
        if (oci) {
            var support = new OciContainerCommandRunnerTest(); support.temporary = base;
            runtime = support.fakeDocker();
            Files.createDirectories(home); Files.createDirectories(tmp); Files.createDirectory(artifacts.resolve("execution-control"));
            runner = CommandRunner.oci(runtime, "registry.example/java@sha256:" + "a".repeat(64), "linux/amd64", "/workspace",
                    paths.root(), home, tmp, artifacts.resolve("execution-control"));
            runner.requireRecoverableExecutionDomain();
        }
        return new Fixture(paths, artifacts, home, tmp, runner, runtime);
    }
    private static CommandTool.PreparationPolicy policy(Fixture f, Map<String, String> env) throws java.io.IOException {
        return new CommandTool.PreparationPolicy(true, "none", Duration.ofSeconds(5), f.runner.effectiveEnvironment(env),
                f.runner.fingerprint(), f.runner.configuredEvidence());
    }
    private static TrustedVerifierSpec prepare(Fixture f, List<String> argv, String stdin, Map<String, String> env) throws Exception {
        return CommandTool.prepare(f.paths, ToolInput.json(CodeJson.write(Map.of("argv", argv, "stdin", stdin))), policy(f, env));
    }
    private static String snapshot(Fixture f) { return "sha256:" + WorkspaceEvidence.captureTree(f.paths, f.artifacts, FaultInjector.NONE).digest(); }
    private static CommandTool.PreparedExecution execution(Fixture f, String before, FaultInjector faults) {
        return new CommandTool.PreparedExecution(f.paths, f.artifacts, f.runner, f.home, f.tmp, true,
                Duration.ofSeconds(5), "none", before, OCCURRENCE, PREPARED, Clock.systemUTC(), Duration.ofDays(7), faults);
    }
    private static CommandSettlement.PreparedObservation observe(Fixture f, TrustedVerifierSpec spec) throws Exception {
        return CommandTool.observePrepared(f.paths, f.artifacts, OCCURRENCE, PREPARED, spec.originalCommandDigest());
    }
    private static ToolInvocation invocation() { return new ToolInvocation(RunId.of("run"), TurnId.of("turn"), ToolCallId.of("call"), "run_command", ToolInput.json("{}"), Map.of()); }
    private static ToolExecutionContext context() { return new ToolExecutionContext(Instant.now().plusSeconds(10), () -> false); }
    private record Fixture(WorkspacePaths paths, Path artifacts, Path home, Path tmp, CommandRunner runner, Path runtime) {}
}
