package io.github.ohyusu.longo.code.workspace;

import io.github.ohyusu.longo.api.runtime.AgentCancellationException;
import java.nio.file.StandardCopyOption;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.locks.LockSupport;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import io.github.ohyusu.longo.api.Tool;
import io.github.ohyusu.longo.api.identity.RunId;
import io.github.ohyusu.longo.api.identity.ToolCallId;
import io.github.ohyusu.longo.api.identity.TurnId;
import io.github.ohyusu.longo.api.tool.ToolExecutionContext;
import io.github.ohyusu.longo.api.tool.ToolInput;
import io.github.ohyusu.longo.api.tool.ToolInvocation;
import io.github.ohyusu.longo.api.tool.ToolResult;
import io.github.ohyusu.longo.code.evidence.CodeJson;
import io.github.ohyusu.longo.code.execution.FaultInjector.FaultPoint;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Instant;
import java.util.Arrays;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.BooleanSupplier;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

class CommandInterruptionSettlementTest {
    @TempDir
    Path root;

    @ParameterizedTest
    @ValueSource(ints = {2, 3})
    void cancellationAfterPreparationDoesNotInventDispatchUncertainty(int cancelAt) throws Exception {
        var dispatches = new AtomicInteger();
        try (CodeWorkspace workspace = CodeWorkspace.builder(root).faultInjector((point, index) -> {
            if (point == FaultPoint.COMMAND_AFTER_DISPATCH) {
                dispatches.incrementAndGet();
            }
        }).build()) {
            Tool tool = workspace
                .tools()
                .stream()
                .filter(item -> item.spec().name().equals("run_command"))
                .findFirst()
                .orElseThrow();
            var checks = new AtomicInteger();
            List<String> argv = List.of(Path.of(System.getProperty("java.home"), "bin", "java").toString(), "-version");
            assertThatThrownBy(() -> tool
                .handler()
                .execute(new ToolInvocation(RunId.of("cancel-run"), TurnId.of("cancel-turn"),
                                ToolCallId.of("cancel-call"), tool.spec().name(),
                                ToolInput.json(CodeJson.write(Map.of("argv", argv))), Map.of()),
                        new ToolExecutionContext(Instant.now().plusSeconds(10), () -> checks.incrementAndGet() >= cancelAt))
                .toCompletableFuture()
                .join())
                .hasRootCauseInstanceOf(AgentCancellationException.class);
            assertThat(checks).hasValue(cancelAt);
            assertThat(dispatches).hasValue(0);
            assertThat(workspace.evidenceJson()).doesNotContain("UNKNOWN_AFTER_DISPATCH");
            workspace.stopMutationAdmission();
            workspace.awaitMutationSettlement();
        }
    }

    @Test
    void interruptDuringOutputCapturePreservesCompleteEvidenceAndWorkspaceSettlement() throws Exception {
        CountDownLatch captureEntered = new CountDownLatch(1);
        CountDownLatch releaseCapture = new CountDownLatch(1);
        try (CodeWorkspace workspace = CodeWorkspace
            .builder(root)
            .faultInjector((point, index) -> {
                if (point == FaultPoint.STDOUT_READ) {
                    captureEntered.countDown();
                    try {
                        if (!releaseCapture.await(5, TimeUnit.SECONDS)) {
                            throw new IOException("Test did not release output capture");
                        }
                    } catch (InterruptedException interrupted) {
                        Thread.currentThread().interrupt();
                        throw new IOException(interrupted);
                    }
                }
            })
            .build()) {
            Invocation call = new Invocation(workspace, "output");
            call.thread.start();
            try {
                assertThat(captureEntered.await(5, TimeUnit.SECONDS)).isTrue();
                await(() -> Arrays
                    .stream(call.thread.getStackTrace())
                    .anyMatch(frame -> frame.getMethodName().equals("finishCapture")));
                call.thread.interrupt();
                releaseCapture.countDown();
                call.assertSettled(workspace);
                assertThat(workspace.evidenceJson()).contains("\"captureComplete\":true", "INTERRUPTED_AFTER_DISPATCH");
            } finally {
                releaseCapture.countDown();
                call.thread.join(5_000);
            }
        }
    }

    @Test
    void interruptDuringArtifactPublicationRetainsBothStreams() throws Exception {
        var caller = new AtomicReference<Thread>();
        try (CodeWorkspace workspace = CodeWorkspace.builder(root).faultInjector((point, index) -> {
            Thread thread = caller.get();
            if (point == FaultPoint.ARTIFACT_BEFORE_FORCE && thread != null) {
                thread.interrupt();
            }
        }).build()) {
            Invocation call = new Invocation(workspace, "output");
            caller.set(call.thread);
            call.thread.start();
            call.assertSettled(workspace);
            var command = CodeJson.object(workspace.evidenceJson()).get("commands").get(0);
            assertThat(command.get("settlement").get("reason").stringValue()).isEqualTo("INTERRUPTED_AFTER_DISPATCH");
            for (String stream : List.of("stdout", "stderr")) {
                var evidence = command.get(stream);
                assertThat(evidence.get("captureComplete").booleanValue()).isTrue();
                String uri = evidence.get("artifact").stringValue();
                assertThat(uri).startsWith("artifact://");
                Path data = workspace.artifactDirectory().resolve(uri.substring("artifact://".length()) + ".data");
                assertThat(Files.size(data)).isEqualTo(evidence.get("bytes").longValue());
                if ("stdout".equals(stream)) {
                    assertThat(Files.readString(data)).isEqualTo("settled-output");
                }
            }
        }
    }

    @Test
    void blockedArtifactPublicationCannotPreventUnknownCommandSettlement() throws Exception {
        CountDownLatch entered = new CountDownLatch(1);
        CountDownLatch release = new CountDownLatch(1);
        AtomicBoolean first = new AtomicBoolean(true);
        try (CodeWorkspace workspace = CodeWorkspace.builder(root).faultInjector((point, index) -> {
            if (point == FaultPoint.ARTIFACT_BEFORE_FORCE && first.compareAndSet(true, false)) {
                entered.countDown();
                // Model a storage operation that does not respond to interruption.
                while (release.getCount() != 0) {
                    try {
                        release.await();
                    } catch (InterruptedException ignored) {
                        // Deliberately remain blocked until the test releases the operation.
                    }
                }
            }
        }).build()) {
            Invocation call = new Invocation(workspace, "output");
            call.thread.start();
            try {
                assertThat(entered.await(5, TimeUnit.SECONDS)).isTrue();
                call.thread.join(5_000);
                assertThat(call.thread.isAlive()).as("blocked artifact must not hold command settlement indefinitely").isFalse();
                assertThat(call.failure.get()).isNull();
                assertThat(call.result.get().outcome()).isEqualTo(ToolResult.Outcome.UNKNOWN);
                var command = CodeJson.object(workspace.evidenceJson()).get("commands").get(0);
                var output = command.get("stdout");
                assertThat(output.get("captureComplete").booleanValue()).isFalse();
                assertThat(output.get("artifact").stringValue()).isEmpty();
                assertThat(output.get("bytes").longValue()).isEqualTo("settled-output".length());
                assertThat(call.result.get().requireTextOnly()).contains("ARTIFACT_PUBLICATION_UNCONFIRMED");
                assertThat(command.get("verification").get("accepted").booleanValue()).isFalse();
                assertThatThrownBy(workspace::requireMutationOpen)
                    .isInstanceOf(IllegalStateException.class)
                    .hasMessageContaining("settlement is unconfirmed");
                workspace.stopMutationAdmission();
                assertThatThrownBy(workspace::awaitMutationSettlement)
                    .isInstanceOf(IllegalStateException.class)
                    .hasMessageContaining("settlement is unconfirmed");
            } finally {
                release.countDown();
                call.thread.join(5_000);
            }
        }
    }

    @Test
    void anotherInterruptDuringTerminationDoesNotAbandonProcessSettlement() throws Exception {
        try (CodeWorkspace workspace = CodeWorkspace.builder(root).build()) {
            Invocation call = new Invocation(workspace, "slow-shutdown");
            call.thread.start();
            try {
                await(() -> Files.exists(root.resolve("ready")));
                long pid = Long.parseLong(Files.readString(root.resolve("ready")));
                call.thread.interrupt();
                await(() -> Files.exists(root.resolve("settling")));
                call.thread.interrupt();
                Files.writeString(root.resolve("release"), "settlement may complete");
                call.assertSettled(workspace);
                assertThat(ProcessHandle.of(pid).map(ProcessHandle::isAlive).orElse(false)).isFalse();
            } finally {
                Files.writeString(root.resolve("release"), "release fixture on assertion failure");
                call.thread.join(5_000);
            }
        }
    }

    @Test
    void repeatedInterruptsDoNotExtendTheCaptureDeadlineOrProveUnfinishedCapture() throws Exception {
        CountDownLatch releaseCapture = new CountDownLatch(1);
        AtomicBoolean interrupting = new AtomicBoolean(true);
        try (CodeWorkspace workspace = CodeWorkspace
            .builder(root)
            .faultInjector((point, index) -> {
                if (point == FaultPoint.STDOUT_READ) {
                    try {
                        releaseCapture.await(5, TimeUnit.SECONDS);
                    } catch (InterruptedException interrupted) {
                        Thread.currentThread().interrupt();
                        throw new IOException(interrupted);
                    }
                }
            })
            .build()) {
            Invocation call = new Invocation(workspace, "output");
            Thread interrupter = new Thread(() -> {
                while (interrupting.get() && call.thread.isAlive()) {
                    call.thread.interrupt();
                    LockSupport.parkNanos(TimeUnit.MILLISECONDS.toNanos(1));
                }
            }, "repeated-settlement-interruption-test");
            call.thread.start();
            try {
                await(() -> Arrays
                    .stream(call.thread.getStackTrace())
                    .anyMatch(frame -> frame.getMethodName().equals("finishCapture")));
                interrupter.start();
                call.thread.join(3_000);
                assertThat(call.thread.isAlive()).isFalse();
                assertThat(call.failure.get()).isNull();
                assertThat(call.result.get().outcome()).isEqualTo(ToolResult.Outcome.UNKNOWN);
                assertThat(call.interruptRestored).isTrue();
                workspace.stopMutationAdmission();
                assertThatThrownBy(workspace::awaitMutationSettlement)
                    .isInstanceOf(IllegalStateException.class)
                    .hasMessageContaining("settlement is unconfirmed");
            } finally {
                interrupting.set(false);
                releaseCapture.countDown();
                interrupter.join(5_000);
                call.thread.join(5_000);
            }
        }
    }

    private static void await(BooleanSupplier condition) throws Exception {
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5);
        while (!condition.getAsBoolean() && System.nanoTime() < deadline) {
            Thread.sleep(1);
        }
        assertThat(condition.getAsBoolean()).isTrue();
    }

    private static final class Invocation {
        final AtomicReference<ToolResult> result = new AtomicReference<>();
        final AtomicReference<Throwable> failure = new AtomicReference<>();
        final AtomicBoolean interruptRestored = new AtomicBoolean();
        final Thread thread;

        Invocation(CodeWorkspace workspace, String mode) {
            thread = new Thread(() -> {
                try {
                    Tool tool = workspace
                        .tools()
                        .stream()
                        .filter(item -> item.spec().name().equals("run_command"))
                        .findFirst()
                        .orElseThrow();
                    List<String> argv = List.of(Path.of(System.getProperty("java.home"), "bin", "java").toString(),
                            "-cp", System.getProperty("java.class.path"), CommandFixture.class.getName(), mode);
                    result.set(tool
                        .handler()
                        .execute(new ToolInvocation(RunId.of("run"), TurnId.of("turn"), ToolCallId.of("call"),
                                        tool.spec().name(), ToolInput.json(CodeJson.write(Map.of("argv", argv))),
                                        Map.of()), new ToolExecutionContext(Instant.now().plusSeconds(30), () -> false))
                        .toCompletableFuture()
                        .join());
                } catch (Throwable thrown) {
                    failure.set(thrown);
                } finally {
                    interruptRestored.set(Thread.currentThread().isInterrupted());
                }
            }, "command-settlement-interruption-test");
        }

        void assertSettled(CodeWorkspace workspace) throws Exception {
            thread.join(5_000);
            assertThat(thread.isAlive()).isFalse();
            assertThat(failure.get()).isNull();
            assertThat(result.get().outcome()).isEqualTo(ToolResult.Outcome.UNKNOWN);
            assertThat(interruptRestored).isTrue();
            workspace.stopMutationAdmission();
            workspace.awaitMutationSettlement();
        }
    }

    public static final class CommandFixture {
        public static void main(String[] args) throws Exception {
            if (args[0].equals("output")) {
                System.out.print("settled-output");
                return;
            }
            Runtime.getRuntime().addShutdownHook(new Thread(() -> {
                try {
                    Files.writeString(Path.of("settling"), "shutdown entered");
                    long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5);
                    while (!Files.exists(Path.of("release")) && System.nanoTime() < deadline) {
                        Thread.sleep(1);
                    }
                } catch (Exception failure) {
                    throw new IllegalStateException(failure);
                }
            }));
            Files.writeString(Path.of("ready.pending"), Long.toString(ProcessHandle.current().pid()));
            Files.move(Path.of("ready.pending"), Path.of("ready"), StandardCopyOption.ATOMIC_MOVE);
            Thread.sleep(10_000);
        }
    }
}
