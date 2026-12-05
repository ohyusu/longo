package io.github.ohyusu.longo.producthost.delivery;

import static org.assertj.core.api.Assertions.assertThat;

import io.github.ohyusu.longo.appserver.protocol.AppProtocol;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Instant;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.api.io.TempDir;

@Timeout(30)
class ProductPullRequestUncertaintyTest {
    private static final String SESSION = "session-pr-uncertainty";
    private static final String RUN = "run-pr-uncertainty";
    private static final String COMMIT = "a".repeat(40);
    @TempDir
    Path temporary;

    @Test
    void dispatchedTimeoutAndAnEmptyObservationRemainUnknownUntilPositiveEvidence() {
        AtomicBoolean visible = new AtomicBoolean();
        AtomicInteger creates = new AtomicInteger();
        var service = service(temporary, (directory, command) -> {
            if (operation(command).equals(List.of("gh", "repo", "view"))) {
                return success("{\"defaultBranchRef\":{\"name\":\"main\"}}");
            }
            if (operation(command).equals(List.of("gh", "pr", "create"))) {
                creates.incrementAndGet();
                return ProductGitHubPullRequestService.CommandResult.failed("GitHub CLI timed out");
            }
            assertThat(operation(command)).isEqualTo(List.of("gh", "pr", "list"));
            return success(visible.get() ? requests() : "[]");
        });
        var params = params(service.preview(new AppProtocol.GitPullRequestPreviewParams(SESSION, RUN)));

        var created = service.create(params);

        assertThat(created.outcome()).isEqualTo(AppProtocol.GitPullRequestOutcome.UNKNOWN);
        assertThat(created.operationId()).isEqualTo(params.operationId());
        assertThat(created.receipt()).isEmpty();
        visible.set(true);
        assertThat(service.reconcile(params).outcome()).isEqualTo(AppProtocol.GitPullRequestOutcome.ALREADY_CREATED);
        assertThat(creates).hasValue(1);
    }

    @Test
    void reconciliationCannotProveNonCreationFromATemporarilyEmptyListing() {
        AtomicBoolean visible = new AtomicBoolean();
        AtomicInteger creates = new AtomicInteger();
        var service = service(temporary, (directory, command) -> {
            if (operation(command).equals(List.of("gh", "repo", "view"))) {
                return success("{\"defaultBranchRef\":{\"name\":\"main\"}}");
            }
            if (operation(command).equals(List.of("gh", "pr", "create"))) {
                creates.incrementAndGet();
                return success("");
            }
            assertThat(operation(command)).isEqualTo(List.of("gh", "pr", "list"));
            return success(visible.get() ? requests() : "[]");
        });
        var params = params(service.preview(new AppProtocol.GitPullRequestPreviewParams(SESSION, RUN)));
        assertThat(service.create(params).outcome()).isEqualTo(AppProtocol.GitPullRequestOutcome.UNKNOWN);

        assertThat(service.reconcile(params).outcome()).isEqualTo(AppProtocol.GitPullRequestOutcome.UNKNOWN);

        visible.set(true);
        var reconciled = service.reconcile(params);
        assertThat(reconciled.outcome()).isEqualTo(AppProtocol.GitPullRequestOutcome.ALREADY_CREATED);
        assertThat(reconciled.receipt()).singleElement()
            .satisfies(receipt -> assertThat(receipt.commitOid()).isEqualTo(COMMIT));
        assertThat(creates).hasValue(1);
    }

    @Test
    void bodyStagingFailureNeverDispatchesAndRemainsNotCreated() throws Exception {
        Path notDirectory = Files.createFile(temporary.resolve("not-a-directory"));
        Path output = temporary.resolve("staging-probe.log");
        Path java = Path.of(System.getProperty("java.home"), "bin", "java");
        Process process = new ProcessBuilder(java.toString(), "-Djava.io.tmpdir=" + notDirectory,
                "-cp", System.getProperty("java.class.path"), StagingFailureProbe.class.getName(),
                temporary.toString()).redirectErrorStream(true).redirectOutput(output.toFile()).start();
        try {
            assertThat(process.waitFor(10, TimeUnit.SECONDS)).isTrue();
            String text = Files.readString(output);
            assertThat(process.exitValue()).as(text).isZero();
            assertThat(text).contains("STAGING_NOT_DISPATCHED creates=0");
        } finally {
            if (process.isAlive()) {
                process.destroyForcibly();
                assertThat(process.waitFor(2, TimeUnit.SECONDS)).isTrue();
            }
            process.getInputStream().close();
            process.getErrorStream().close();
            process.getOutputStream().close();
        }
    }

    public static final class StagingFailureProbe {
        public static void main(String[] args) {
            AtomicInteger creates = new AtomicInteger();
            var service = service(Path.of(args[0]), (directory, command) -> {
                if (operation(command).equals(List.of("gh", "repo", "view"))) {
                    return success("{\"defaultBranchRef\":{\"name\":\"main\"}}");
                }
                if (operation(command).equals(List.of("gh", "pr", "list"))) {
                    return success("[]");
                }
                creates.incrementAndGet();
                throw new AssertionError("Staging failed before creation could be dispatched");
            });
            var params = params(service.preview(new AppProtocol.GitPullRequestPreviewParams(SESSION, RUN)));
            var result = service.create(params);
            if (result.outcome() != AppProtocol.GitPullRequestOutcome.NOT_CREATED || creates.get() != 0) {
                throw new AssertionError(result.outcome() + " creates=" + creates.get());
            }
            System.out.println("STAGING_NOT_DISPATCHED creates=0");
        }
    }

    private static ProductGitHubPullRequestService service(Path repository,
            ProductGitHubPullRequestService.CommandRunner runner) {
        String branch = "longo/task-uncertainty";
        var receipt = new AppProtocol.GitPushReceipt(SESSION, RUN, "origin", "https://github.com/acme/orders.git",
                branch, "refs/heads/" + branch, COMMIT, "b".repeat(40), Instant.EPOCH.toString());
        var push = new AppProtocol.GitPushPreviewResult(AppProtocol.GitPushPreviewOutcome.ALREADY_PUSHED,
                SESSION, RUN, "origin", receipt.remoteLocation(), branch, receipt.remoteRef(), COMMIT, COMMIT,
                "", List.of(receipt), "", "");
        var commit = new AppProtocol.GitCommitReceipt(UUID.randomUUID().toString(), SESSION, RUN, COMMIT,
                "b".repeat(40), "c".repeat(40), branch, "Review exact task", Instant.EPOCH.toString());
        return new ProductGitHubPullRequestService(repository, ignored -> push,
                (session, run) -> Optional.of(commit), Optional.empty(), runner);
    }

    private static AppProtocol.GitPullRequestParams params(AppProtocol.GitPullRequestPreviewResult preview) {
        return new AppProtocol.GitPullRequestParams(UUID.randomUUID().toString(), SESSION, RUN, preview.host(),
                preview.repository(), preview.baseBranch(), preview.headBranch(), preview.commitOid(),
                preview.previousRequestNumber(), preview.suggestedTitle(), preview.suggestedBody(), false,
                preview.previewDigest());
    }

    private static List<String> operation(List<String> command) {
        return command.subList(0, 3);
    }

    private static ProductGitHubPullRequestService.CommandResult success(String value) {
        return ProductGitHubPullRequestService.CommandResult.success(value);
    }

    private static String requests() {
        return "[{\"number\":81,\"url\":\"https://github.com/acme/orders/pull/81\","
                + "\"title\":\"Review exact task\",\"isDraft\":false,\"state\":\"OPEN\","
                + "\"baseRefName\":\"main\",\"headRefName\":\"longo/task-uncertainty\","
                + "\"headRefOid\":\"" + COMMIT + "\",\"isCrossRepository\":false}]";
    }
}
