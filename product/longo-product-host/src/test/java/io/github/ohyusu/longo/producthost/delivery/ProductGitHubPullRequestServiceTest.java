package io.github.ohyusu.longo.producthost.delivery;

import java.io.IOException;
import static org.assertj.core.api.Assertions.assertThat;
import io.github.ohyusu.longo.appserver.protocol.AppProtocol;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicBoolean;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class ProductGitHubPullRequestServiceTest {
    private static final String SESSION = "session-pr";
    private static final String RUN = "run-pr";
    private static final String COMMIT = "a".repeat(40);
    @TempDir
    Path temporary;

    @Test
    void previewsAndCreatesOneExactPullRequestUsingAHostOwnedBodyFile() {
        List<List<String>> commands = new ArrayList<>();
        AtomicBoolean created = new AtomicBoolean();
        ProductGitHubPullRequestService service = service((directory, command) -> {
            commands.add(command);
            if (command.subList(0, 3).equals(List.of("gh", "repo", "view"))) {
                return success("{\"defaultBranchRef\":{\"name\":\"main\"}}");
            }
            if (command.subList(0, 3).equals(List.of("gh", "pr", "list"))) {
                return success(created.get() ? requests(41, "OPEN") : "[]");
            }
            assertThat(command.subList(0, 3)).isEqualTo(List.of("gh", "pr", "create"));
            int bodyIndex = command.indexOf("--body-file") + 1;
            assertThat(readString(Path.of(command.get(bodyIndex))))
                .contains("## Summary")
                .contains("Reviewed and verified in Longo Code");
            assertThat(command).containsSubsequence("--base", "main", "--head", "longo/task-41").doesNotContain(
                    "--draft");
            created.set(true);
            return success("https://github.com/acme/orders/pull/41\n");
        });

        AppProtocol.GitPullRequestPreviewResult preview =
                service.preview(new AppProtocol.GitPullRequestPreviewParams(SESSION, RUN));
        assertThat(preview.outcome()).isEqualTo(AppProtocol.GitPullRequestPreviewOutcome.READY);
        assertThat(preview.repository()).isEqualTo("acme/orders");
        assertThat(preview.baseBranch()).isEqualTo("main");
        assertThat(preview.headBranch()).isEqualTo("longo/task-41");
        assertThat(preview.previousRequestNumber()).isZero();

        AppProtocol.GitPullRequestResult result = service.create(params(preview, false));

        assertThat(result.outcome()).isEqualTo(AppProtocol.GitPullRequestOutcome.CREATED);
        assertThat(result.receipt())
            .singleElement()
            .satisfies(receipt -> {
                assertThat(receipt.number()).isEqualTo(41);
                assertThat(receipt.url()).isEqualTo("https://github.com/acme/orders/pull/41");
                assertThat(receipt.commitOid()).isEqualTo(COMMIT);
            });
        assertThat(commands).anySatisfy(command -> assertThat(command).contains("--body-file"));
    }

    @Test
    void neverRetriesAnUnknownCreationAndReconcilesByARequestNewerThanThePreview() {
        AtomicBoolean dispatched = new AtomicBoolean();
        AtomicBoolean observable = new AtomicBoolean();
        ProductGitHubPullRequestService service = service((directory, command) -> {
            if (command.subList(0, 3).equals(List.of("gh", "repo", "view"))) {
                return success("{\"defaultBranchRef\":{\"name\":\"main\"}}");
            }
            if (command.subList(0, 3).equals(List.of("gh", "pr", "create"))) {
                dispatched.set(true);
                return success("");
            }
            if (dispatched.get() && !observable.get()) {
                return ProductGitHubPullRequestService.CommandResult.failed("network response lost");
            }
            return success(observable.get() ? requests(52, "OPEN") : requests(39, "CLOSED", "c".repeat(40)));
        });
        AppProtocol.GitPullRequestPreviewResult preview =
                service.preview(new AppProtocol.GitPullRequestPreviewParams(SESSION, RUN));
        assertThat(preview.previousRequestNumber()).isEqualTo(39);
        AppProtocol.GitPullRequestParams params = params(preview, true);

        AppProtocol.GitPullRequestResult unknown = service.create(params);

        assertThat(unknown.outcome()).isEqualTo(AppProtocol.GitPullRequestOutcome.UNKNOWN);
        assertThat(dispatched.get()).isTrue();
        observable.set(true);
        AppProtocol.GitPullRequestResult reconciled = service.reconcile(params);
        assertThat(reconciled.outcome()).isEqualTo(AppProtocol.GitPullRequestOutcome.ALREADY_CREATED);
        assertThat(reconciled.receipt()).singleElement().extracting(AppProtocol.GitPullRequestReceipt::number).isEqualTo(
                52L);
    }

    @Test
    void createsAndReconcilesFromThePushedUpstreamWhenTheLocalBranchIsMain() {
        String location = "https://github.com/acme/orders.git";
        var created = new AtomicBoolean();
        ProductGitHubPullRequestService.CommandRunner host = (directory, command) -> {
            if ("repo".equals(command.get(1))) return success("{\"defaultBranchRef\":{\"name\":\"main\"}}");
            assertThat(command).containsSubsequence("--head", "longo/task-41");
            if ("list".equals(command.get(2))) return success(created.get() ? requests(41, "OPEN") : "[]");
            assertThat(command.get(2)).isEqualTo("create");
            assertThat(created.compareAndSet(false, true)).isTrue();
            return success("https://github.com/acme/orders/pull/41");
        };
        var service = service(location, "main", "longo/task-41", host);
        var preview = service.preview(new AppProtocol.GitPullRequestPreviewParams(SESSION, RUN));
        assertThat(preview.outcome()).isEqualTo(AppProtocol.GitPullRequestPreviewOutcome.READY);
        assertThat(preview.headBranch()).isEqualTo("longo/task-41");
        var original = params(preview, false);
        assertThat(service.create(original).outcome()).isEqualTo(AppProtocol.GitPullRequestOutcome.CREATED);

        var reopened = service(location, "main", "longo/task-41", host);
        for (var result : List.of(reopened.reconcile(original), reopened.create(original))) {
            assertThat(result.outcome()).isEqualTo(AppProtocol.GitPullRequestOutcome.ALREADY_CREATED);
            assertThat(result.receipt().get(0).headBranch()).isEqualTo("longo/task-41");
        }
    }

    @Test
    void refusesAnUpstreamDefaultBranchEvenWhenTheLocalBranchHasAnotherName() {
        var service = service("https://github.com/acme/orders.git", "longo/task-41", "main", (directory, command) -> {
            if ("repo".equals(command.get(1))) return success("{\"defaultBranchRef\":{\"name\":\"main\"}}");
            return success("[]");
        });
        var preview = service.preview(new AppProtocol.GitPullRequestPreviewParams(SESSION, RUN));
        assertThat(preview.outcome()).isEqualTo(AppProtocol.GitPullRequestPreviewOutcome.UNAVAILABLE);
        assertThat(preview.reasonCode()).isEqualTo("git.pull-request-default-branch");
    }

    @Test
    void refusesAnUpstreamNameBeyondThePullRequestProtocolLimit() {
        String longBranch = "topic/".repeat(86) + "review";
        var service = service("https://github.com/acme/orders.git", "local", longBranch, (directory, command) -> {
            throw new AssertionError("An unrepresentable branch cannot be queried");
        });
        var preview = service.preview(new AppProtocol.GitPullRequestPreviewParams(SESSION, RUN));
        assertThat(preview.outcome()).isEqualTo(AppProtocol.GitPullRequestPreviewOutcome.UNAVAILABLE);
        assertThat(preview.reasonCode()).isEqualTo("git.pull-request-head-branch-unavailable");
    }

    @Test
    void anotherHostedTargetCannotAcknowledgeTheOriginalCreation() {
        var original = observedService("https://github.com/acme/orders.git", "main", "[]");
        var originalParams = params(original.preview(new AppProtocol.GitPullRequestPreviewParams(SESSION, RUN)), true);
        for (var changed : List.of(
                observedService("https://github.com/acme/archive.git", "main",
                        requests(41, "OPEN").replace("acme/orders", "acme/archive")),
                observedService("https://github.com/acme/orders.git", "stable",
                        requests(41, "OPEN").replace("\"main\"", "\"stable\"")))) {
            assertThat(changed.create(originalParams).outcome()).isEqualTo(AppProtocol.GitPullRequestOutcome.STALE);
            assertThat(changed.reconcile(originalParams).outcome()).isEqualTo(AppProtocol.GitPullRequestOutcome.UNKNOWN);
        }
    }

    @Test
    void replaySelectsTheOriginalCommitAfterAnotherOpenRequestMovedItsHead() {
        var original = observedService("https://github.com/acme/orders.git", "main", requests(39, "CLOSED", "c".repeat(40)));
        var originalParams = params(original.preview(new AppProtocol.GitPullRequestPreviewParams(SESSION, RUN)), true);
        String receipts = requests(41, "MERGED").replace("]", ",") + requests(42, "OPEN", "d".repeat(40)).substring(1);
        var reopened = observedService("ssh://github.com/acme/orders.git", "main", receipts);
        for (var result : List.of(reopened.create(originalParams), reopened.reconcile(originalParams))) {
            assertThat(result.outcome()).isEqualTo(AppProtocol.GitPullRequestOutcome.ALREADY_CREATED);
            assertThat(result.receipt()).singleElement().satisfies(receipt -> {
                assertThat(receipt.number()).isEqualTo(41);
                assertThat(receipt.commitOid()).isEqualTo(COMMIT);
            });
        }
        var movedOnly = observedService("github.com:acme/orders.git", "main", requests(42, "OPEN", "d".repeat(40)));
        assertThat(movedOnly.create(originalParams).outcome()).isEqualTo(AppProtocol.GitPullRequestOutcome.STALE);
        assertThat(movedOnly.reconcile(originalParams).outcome()).isEqualTo(AppProtocol.GitPullRequestOutcome.UNKNOWN);
    }

    @Test
    void recoveryCannotChooseBetweenTwoNewRequestsForTheSameCommit() {
        var original = observedService("https://github.com/acme/orders.git", "main", "[]");
        var params = params(original.preview(new AppProtocol.GitPullRequestPreviewParams(SESSION, RUN)), false);
        String listing = requests(41, "CLOSED").replace("]", ",") + requests(42, "OPEN").substring(1);
        var dispatched = new AtomicBoolean();
        var originalProcess = service((directory, command) -> {
            if ("repo".equals(command.get(1))) return success("{\"defaultBranchRef\":{\"name\":\"main\"}}");
            if ("list".equals(command.get(2))) return success(dispatched.get() ? listing : "[]");
            assertThat(command.subList(0, 3)).isEqualTo(List.of("gh", "pr", "create"));
            dispatched.set(true);
            return success("https://github.com/acme/orders/pull/41\n");
        });
        var created = originalProcess.create(params);
        assertThat(created.outcome()).isEqualTo(AppProtocol.GitPullRequestOutcome.CREATED);
        assertThat(created.receipt().get(0).number()).isEqualTo(41);
        var reopened = observedService("https://github.com/acme/orders.git", "main", listing);
        var observed = reopened.reconcile(params);
        assertThat(observed.outcome()).isEqualTo(AppProtocol.GitPullRequestOutcome.UNKNOWN);
        assertThat(observed.receipt()).isEmpty();
        var repeat = reopened.create(params);
        assertThat(repeat.outcome()).isEqualTo(AppProtocol.GitPullRequestOutcome.STALE);
        assertThat(repeat.receipt()).isEmpty();
    }

    private ProductGitHubPullRequestService observedService(String remote, String base, String listing) {
        return service(remote, (directory, command) -> {
            if (command.subList(0, 3).equals(List.of("gh", "repo", "view"))) {
                return success("{\"defaultBranchRef\":{\"name\":\"" + base + "\"}}");
            }
            assertThat(command.subList(0, 3)).isEqualTo(List.of("gh", "pr", "list"));
            return success(listing);
        });
    }

    @Test
    void returnsAnExistingOpenRequestInsteadOfCreatingADuplicate() {
        ProductGitHubPullRequestService service = service((directory, command) -> {
            if (command.subList(0, 3).equals(List.of("gh", "repo", "view"))) {
                return success("{\"defaultBranchRef\":{\"name\":\"main\"}}");
            }
            assertThat(command.subList(0, 3)).isEqualTo(List.of("gh", "pr", "list"));
            return success(requests(63, "OPEN"));
        });

        AppProtocol.GitPullRequestPreviewResult preview =
                service.preview(new AppProtocol.GitPullRequestPreviewParams(SESSION, RUN));

        assertThat(preview.outcome()).isEqualTo(AppProtocol.GitPullRequestPreviewOutcome.ALREADY_EXISTS);
        assertThat(preview.receipt()).singleElement().extracting(AppProtocol.GitPullRequestReceipt::number).isEqualTo(
                63L);
    }

    @Test
    void returnsAnExistingOpenRequestWhenItsHeadMovedAfterPushObservation() {
        String hostedOid = "d".repeat(40);
        ProductGitHubPullRequestService service = service((directory, command) -> {
            if (command.subList(0, 3).equals(List.of("gh", "repo", "view"))) {
                return success("{\"defaultBranchRef\":{\"name\":\"main\"}}");
            }
            assertThat(command.subList(0, 3)).isEqualTo(List.of("gh", "pr", "list"));
            return success(requests(64, "OPEN", hostedOid));
        });

        AppProtocol.GitPullRequestPreviewResult preview =
                service.preview(new AppProtocol.GitPullRequestPreviewParams(SESSION, RUN));

        assertThat(preview.outcome()).isEqualTo(AppProtocol.GitPullRequestPreviewOutcome.ALREADY_EXISTS);
        assertThat(preview.receipt())
            .singleElement()
            .extracting(AppProtocol.GitPullRequestReceipt::commitOid)
            .isEqualTo(hostedOid);
    }

    @Test
    void recoversAnExactClosedRequestInsteadOfOfferingADuplicateAfterRestart() {
        ProductGitHubPullRequestService service = service((directory, command) -> {
            if (command.subList(0, 3).equals(List.of("gh", "repo", "view"))) {
                return success("{\"defaultBranchRef\":{\"name\":\"main\"}}");
            }
            assertThat(command.subList(0, 3)).isEqualTo(List.of("gh", "pr", "list"));
            return success(requests(65, "CLOSED"));
        });

        AppProtocol.GitPullRequestPreviewResult preview =
                service.preview(new AppProtocol.GitPullRequestPreviewParams(SESSION, RUN));

        assertThat(preview.outcome()).isEqualTo(AppProtocol.GitPullRequestPreviewOutcome.ALREADY_EXISTS);
        assertThat(preview.receipt())
            .singleElement()
            .satisfies(receipt -> {
                assertThat(receipt.number()).isEqualTo(65);
                assertThat(receipt.state()).isEqualTo("CLOSED");
            });
    }

    @Test
    void rejectsCredentialBearingOrAmbiguousHostedTargetsBeforeRunningGitHubCli() {
        List<String> unsafe = List.of("https://token@github.com/acme/orders.git",
                "https://github.com/acme/orders.git?token=secret", "https://github.com/acme/orders.git#fragment",
                "ftp://github.com/acme/orders.git", "https://github.com:443/acme/orders.git",
                "git@github.com:acme/orders.git");

        unsafe.forEach(remote -> {
            AtomicBoolean invoked = new AtomicBoolean();
            ProductGitHubPullRequestService service = service(remote, (directory, command) -> {
                invoked.set(true);
                return ProductGitHubPullRequestService.CommandResult.failed("must not run");
            });

            AppProtocol.GitPullRequestPreviewResult preview =
                    service.preview(new AppProtocol.GitPullRequestPreviewParams(SESSION, RUN));

            assertThat(preview.outcome()).isEqualTo(AppProtocol.GitPullRequestPreviewOutcome.UNAVAILABLE);
            assertThat(preview.reasonCode()).isEqualTo("git.pull-request-host-unsupported");
            assertThat(invoked).isFalse();
        });
    }

    @Test
    void acceptsTheCredentialFreeScpAndSshGitHubForms() {
        List<String> supported = List.of("github.com:acme/orders.git", "ssh://github.com/acme/orders.git");

        supported.forEach(remote -> {
            ProductGitHubPullRequestService service = service(remote, (directory, command) -> {
                if (command.subList(0, 3).equals(List.of("gh", "repo", "view"))) {
                    return success("{\"defaultBranchRef\":{\"name\":\"main\"}}");
                }
                return success("[]");
            });

            AppProtocol.GitPullRequestPreviewResult preview =
                    service.preview(new AppProtocol.GitPullRequestPreviewParams(SESSION, RUN));

            assertThat(preview.outcome()).isEqualTo(AppProtocol.GitPullRequestPreviewOutcome.READY);
            assertThat(preview.host()).isEqualTo("github.com");
            assertThat(preview.repository()).isEqualTo("acme/orders");
        });
    }

    private ProductGitHubPullRequestService service(ProductGitHubPullRequestService.CommandRunner runner) {
        return service("https://github.com/acme/orders.git", runner);
    }

    private ProductGitHubPullRequestService service(String remoteLocation,
            ProductGitHubPullRequestService.CommandRunner runner) {
        return service(remoteLocation, "longo/task-41", "longo/task-41", runner);
    }

    private ProductGitHubPullRequestService service(String remoteLocation, String localBranch, String upstreamBranch,
            ProductGitHubPullRequestService.CommandRunner runner) {
        String remoteRef = "refs/heads/" + upstreamBranch;
        AppProtocol.GitPushReceipt pushed = new AppProtocol.GitPushReceipt(SESSION, RUN, "origin", remoteLocation,
                localBranch, remoteRef, COMMIT, "b".repeat(40),
                Instant.now().toString());
        AppProtocol.GitPushPreviewResult push = new AppProtocol.GitPushPreviewResult(AppProtocol.GitPushPreviewOutcome.ALREADY_PUSHED,
                SESSION, RUN, "origin", remoteLocation, localBranch, remoteRef, COMMIT,
                COMMIT, "", List.of(pushed), "", "");
        AppProtocol.GitCommitReceipt commit = new AppProtocol.GitCommitReceipt(UUID.randomUUID().toString(), SESSION,
                RUN, COMMIT, "b".repeat(40), "c".repeat(40), localBranch, "Fix order retries",
                Instant.now().toString());
        return new ProductGitHubPullRequestService(temporary, ignored -> push, (sessionId, runId) -> Optional.of(commit),
                Optional.empty(), runner);
    }

    private static AppProtocol.GitPullRequestParams params(AppProtocol.GitPullRequestPreviewResult preview,
            boolean draft) {
        return new AppProtocol.GitPullRequestParams(UUID.randomUUID().toString(), preview.sessionId(), preview.runId(),
                preview.host(), preview.repository(), preview.baseBranch(), preview.headBranch(), preview.commitOid(),
                preview.previousRequestNumber(), preview.suggestedTitle(), preview.suggestedBody(), draft,
                preview.previewDigest());
    }

    private static ProductGitHubPullRequestService.CommandResult success(String stdout) {
        return ProductGitHubPullRequestService.CommandResult.success(stdout);
    }

    private static String readString(Path path) {
        try {
            return Files.readString(path);
        } catch (IOException failure) {
            throw new AssertionError("Could not read staged pull-request body", failure);
        }
    }

    private static String requests(long number, String state) {
        return requests(number, state, COMMIT);
    }

    private static String requests(long number, String state, String commitOid) {
        return "[{\"number\":" + number + ",\"url\":\"https://github.com/acme/orders/pull/" + number
                + "\",\"title\":\"Fix order retries\",\"isDraft\":false,\"state\":\"" + state
                + "\",\"baseRefName\":\"main\",\"headRefName\":\"longo/task-41\",\"headRefOid\":\"" + commitOid
                + "\",\"isCrossRepository\":false}]";
    }
}
