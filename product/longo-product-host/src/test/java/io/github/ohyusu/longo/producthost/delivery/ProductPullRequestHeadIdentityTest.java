package io.github.ohyusu.longo.producthost.delivery;

import static org.assertj.core.api.Assertions.assertThat;

import io.github.ohyusu.longo.appserver.protocol.AppProtocol;
import java.nio.file.Path;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import java.util.stream.Collectors;
import java.util.stream.IntStream;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

@Timeout(30)
class ProductPullRequestHeadIdentityTest {
    private static final String SESSION = "session-pr-head";
    private static final String RUN = "run-pr-head";
    private static final String COMMIT = "a".repeat(40);
    private static final String BRANCH = "longo/task-head";
    @TempDir Path temporary;

    @Test
    void aForkWithTheSameBranchAndCommitIsNotTheRequestedRepositoryHead() {
        var service = service((directory, command) -> isRepoView(command) ? defaultBranch()
                : listing(command, List.of(request(41, "OPEN", COMMIT, "true"))));

        var preview = service.preview(new AppProtocol.GitPullRequestPreviewParams(SESSION, RUN));

        assertThat(preview.outcome()).isEqualTo(AppProtocol.GitPullRequestPreviewOutcome.READY);
        assertThat(preview.receipt()).isEmpty();
        assertThat(preview.previousRequestNumber()).isZero();
    }

    @Test
    void aForeignHeadAppearingAfterDispatchCannotConfirmCreation() {
        AtomicBoolean dispatched = new AtomicBoolean();
        AtomicInteger creates = new AtomicInteger();
        var service = service((directory, command) -> {
            if (isRepoView(command)) return defaultBranch();
            if (isCreate(command)) {
                creates.incrementAndGet();
                dispatched.set(true);
                return ProductGitHubPullRequestService.CommandResult.failed("response lost");
            }
            return listing(command, dispatched.get() ? List.of(request(42, "OPEN", COMMIT, "true")) : List.of());
        });
        var params = params(service.preview(new AppProtocol.GitPullRequestPreviewParams(SESSION, RUN)));

        var result = service.create(params);

        assertThat(result.outcome()).isEqualTo(AppProtocol.GitPullRequestOutcome.UNKNOWN);
        assertThat(result.receipt()).isEmpty();
        assertThat(creates).hasValue(1);
    }

    @Test
    void reconciliationNeedsTheOriginalRepositoryHeadAndNeverDispatchesAgain() {
        AtomicReference<List<String>> visible = new AtomicReference<>(List.of());
        AtomicInteger creates = new AtomicInteger();
        var service = service((directory, command) -> {
            if (isRepoView(command)) return defaultBranch();
            if (isCreate(command)) {
                creates.incrementAndGet();
                return ProductGitHubPullRequestService.CommandResult.failed("response lost");
            }
            return listing(command, visible.get());
        });
        var params = params(service.preview(new AppProtocol.GitPullRequestPreviewParams(SESSION, RUN)));
        assertThat(service.create(params).outcome()).isEqualTo(AppProtocol.GitPullRequestOutcome.UNKNOWN);
        visible.set(List.of(request(43, "OPEN", COMMIT, "true")));

        assertThat(service.reconcile(params).outcome()).isEqualTo(AppProtocol.GitPullRequestOutcome.UNKNOWN);

        visible.set(List.of(request(43, "OPEN", COMMIT, "true"), request(44, "OPEN", COMMIT, "false")));
        var confirmed = service.reconcile(params);
        assertThat(confirmed.outcome()).isEqualTo(AppProtocol.GitPullRequestOutcome.ALREADY_CREATED);
        assertThat(confirmed.receipt()).singleElement().satisfies(receipt -> assertThat(receipt.number()).isEqualTo(44));
        assertThat(creates).hasValue(1);
    }

    @ParameterizedTest
    @ValueSource(strings = {"missing", "null", "\"false\""})
    void absentOrInvalidRepositoryIdentityIsNotEvidenceOfASameRepositoryHead(String identity) {
        var service = service((directory, command) -> isRepoView(command) ? defaultBranch()
                : listing(command, List.of(request(45, "OPEN", COMMIT, identity))));

        var preview = service.preview(new AppProtocol.GitPullRequestPreviewParams(SESSION, RUN));

        assertThat(preview.outcome()).isEqualTo(AppProtocol.GitPullRequestPreviewOutcome.UNAVAILABLE);
        assertThat(preview.receipt()).isEmpty();
    }

    @Test
    void anExactSameRepositoryHeadStillConfirmsAnExistingPullRequest() {
        var service = service((directory, command) -> isRepoView(command) ? defaultBranch()
                : listing(command, List.of(request(46, "OPEN", COMMIT, "false"))));

        var preview = service.preview(new AppProtocol.GitPullRequestPreviewParams(SESSION, RUN));

        assertThat(preview.outcome()).isEqualTo(AppProtocol.GitPullRequestPreviewOutcome.ALREADY_EXISTS);
        assertThat(preview.receipt()).singleElement().satisfies(receipt -> assertThat(receipt.number()).isEqualTo(46));
    }

    @Test
    void aBoundedPrefixCannotProveNoMatchingHeadWhenOlderRequestsWereOmitted() {
        List<String> requests = new ArrayList<>();
        IntStream.range(0, 101).forEach(i -> requests.add(request(200 - i, "CLOSED", "b".repeat(40), "true")));
        requests.add(request(99, "OPEN", COMMIT, "false"));
        var service = service((directory, command) -> isRepoView(command) ? defaultBranch() : listing(command, requests));

        var preview = service.preview(new AppProtocol.GitPullRequestPreviewParams(SESSION, RUN));

        assertThat(preview.outcome()).isEqualTo(AppProtocol.GitPullRequestPreviewOutcome.UNAVAILABLE);
        assertThat(preview.receipt()).isEmpty();
    }

    @Test
    void exactlyOneHundredCompleteNonMatchingRequestsCanStillProduceAPreview() {
        List<String> requests = IntStream.range(0, 100)
                .mapToObj(i -> request(200 - i, "CLOSED", "b".repeat(40), "false")).toList();
        var service = service((directory, command) -> isRepoView(command) ? defaultBranch() : listing(command, requests));

        var preview = service.preview(new AppProtocol.GitPullRequestPreviewParams(SESSION, RUN));

        assertThat(preview.outcome()).isEqualTo(AppProtocol.GitPullRequestPreviewOutcome.READY);
        assertThat(preview.previousRequestNumber()).isEqualTo(200);
    }

    private ProductGitHubPullRequestService service(ProductGitHubPullRequestService.CommandRunner runner) {
        var pushed = new AppProtocol.GitPushReceipt(SESSION, RUN, "origin", "https://github.com/acme/orders.git",
                BRANCH, "refs/heads/" + BRANCH, COMMIT, "b".repeat(40), Instant.EPOCH.toString());
        var preview = new AppProtocol.GitPushPreviewResult(AppProtocol.GitPushPreviewOutcome.ALREADY_PUSHED,
                SESSION, RUN, "origin", pushed.remoteLocation(), BRANCH, pushed.remoteRef(), COMMIT, COMMIT,
                "", List.of(pushed), "", "");
        var commit = new AppProtocol.GitCommitReceipt(UUID.randomUUID().toString(), SESSION, RUN, COMMIT,
                "b".repeat(40), "c".repeat(40), BRANCH, "Review exact head", Instant.EPOCH.toString());
        return new ProductGitHubPullRequestService(temporary, ignored -> preview,
                (session, run) -> Optional.of(commit), Optional.empty(), runner);
    }

    private static AppProtocol.GitPullRequestParams params(AppProtocol.GitPullRequestPreviewResult preview) {
        return new AppProtocol.GitPullRequestParams(UUID.randomUUID().toString(), SESSION, RUN, preview.host(),
                preview.repository(), preview.baseBranch(), preview.headBranch(), preview.commitOid(),
                preview.previousRequestNumber(), preview.suggestedTitle(), preview.suggestedBody(), false,
                preview.previewDigest());
    }

    private static boolean isRepoView(List<String> command) {
        return command.subList(0, 3).equals(List.of("gh", "repo", "view"));
    }

    private static boolean isCreate(List<String> command) {
        return command.subList(0, 3).equals(List.of("gh", "pr", "create"));
    }

    private static ProductGitHubPullRequestService.CommandResult defaultBranch() {
        return ProductGitHubPullRequestService.CommandResult.success("{\"defaultBranchRef\":{\"name\":\"main\"}}");
    }

    // Model the documented gh --json projection and bounded --limit response, without a hosted request.
    private static ProductGitHubPullRequestService.CommandResult listing(List<String> command, List<String> rows) {
        assertThat(command.subList(0, 3)).isEqualTo(List.of("gh", "pr", "list"));
        int limit = Integer.parseInt(command.get(command.indexOf("--limit") + 1));
        boolean selected = List.of(command.get(command.indexOf("--json") + 1).split(",")).contains("isCrossRepository");
        String json = rows.stream().limit(limit)
                .map(row -> selected ? row : row.replaceAll(",\"isCrossRepository\":(?:true|false|null|\"false\")", ""))
                .collect(Collectors.joining(",", "[", "]"));
        return ProductGitHubPullRequestService.CommandResult.success(json);
    }

    private static String request(long number, String state, String commit, String identity) {
        return "{\"number\":" + number + ",\"url\":\"https://github.com/acme/orders/pull/" + number
                + "\",\"title\":\"Review exact head\",\"isDraft\":false,\"state\":\"" + state
                + "\",\"baseRefName\":\"main\",\"headRefName\":\"" + BRANCH + "\",\"headRefOid\":\"" + commit
                + "\"" + (identity.equals("missing") ? "" : ",\"isCrossRepository\":" + identity) + "}";
    }
}
