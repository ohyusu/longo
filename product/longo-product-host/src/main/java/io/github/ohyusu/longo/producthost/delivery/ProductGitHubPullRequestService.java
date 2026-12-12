package io.github.ohyusu.longo.producthost.delivery;

import java.net.URI;
import io.github.ohyusu.longo.appserver.protocol.AppProtocol;
import io.github.ohyusu.longo.appserver.store.TaskBriefStore;
import io.github.ohyusu.longo.code.execution.GitProcessBoundary;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.nio.file.attribute.PosixFilePermission;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HexFormat;
import java.util.List;
import java.util.Locale;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.function.Function;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.json.JsonMapper;

/**
 * Minimal GitHub-hosted pull-request adapter owned by the Java Product Host.
 *
 * <p>The adapter deliberately uses the user's existing {@code gh} login and
 * never accepts a token from the Renderer or Agent. Preview binds the exact
 * pushed commit, repository, base branch and prior request number. Creation is
 * explicit, never retried after an uncertain response, and reconciliation only
 * observes hosted state.</p>
 */
final class ProductGitHubPullRequestService {
    private static final Duration COMMAND_TIMEOUT = Duration.ofSeconds(30);
    private static final int MAX_OUTPUT_BYTES = 2 * 1_024 * 1_024;
    private static final int MAX_OBSERVED_REQUESTS = 100;
    private static final ObjectMapper JSON = JsonMapper.builder().build();
    private final Path repository;
    private final Function<AppProtocol.GitPushPreviewParams, AppProtocol.GitPushPreviewResult> pushPreview;
    private final CommitReceiptLookup commitLookup;
    private final Optional<TaskBriefStore> taskBriefStore;
    private final CommandRunner commands;

    ProductGitHubPullRequestService(Path repository,
            Function<AppProtocol.GitPushPreviewParams, AppProtocol.GitPushPreviewResult> pushPreview,
            CommitReceiptLookup commitLookup, Optional<TaskBriefStore> taskBriefStore) {
        this(repository, pushPreview, commitLookup, taskBriefStore, ProductGitHubPullRequestService::runCommand);
    }

    ProductGitHubPullRequestService(Path repository,
            Function<AppProtocol.GitPushPreviewParams, AppProtocol.GitPushPreviewResult> pushPreview,
            CommitReceiptLookup commitLookup, Optional<TaskBriefStore> taskBriefStore, CommandRunner commands) {
        this.repository = Objects.requireNonNull(repository, "repository");
        this.pushPreview = Objects.requireNonNull(pushPreview, "pushPreview");
        this.commitLookup = Objects.requireNonNull(commitLookup, "commitLookup");
        this.taskBriefStore = Objects.requireNonNull(taskBriefStore, "taskBriefStore");
        this.commands = Objects.requireNonNull(commands, "commands");
    }

    AppProtocol.GitPullRequestPreviewResult preview(AppProtocol.GitPullRequestPreviewParams params) {
        return preview(params, null);
    }

    private AppProtocol.GitPullRequestPreviewResult preview(AppProtocol.GitPullRequestPreviewParams params,
            AppProtocol.GitPullRequestParams original) {
        Objects.requireNonNull(params, "params");
        TargetDiscovery discovery = discoverTarget(params.sessionId(), params.runId());
        if (!discovery.available()) {
            return unavailable(params.sessionId(), params.runId(), discovery.reasonCode(), discovery.explanation());
        }
        PullRequestTarget target = discovery.target().orElseThrow();
        if (original != null && !matches(target, original)) {
            return unavailable(params.sessionId(), params.runId(), "git.pull-request-target-changed",
                    "The hosted target changed after the pull-request preview was created");
        }
        Observation observation = observe(target);
        if (!observation.available()) {
            return unavailable(params.sessionId(), params.runId(), observation.reasonCode(), observation.explanation());
        }
        Optional<HostedPullRequest> existing = observation
            .requests()
            .stream()
            .filter(request -> request.state().equals("OPEN") || request.commitOid().equals(target.commitOid()))
            .max(Comparator.comparingLong(HostedPullRequest::number));
        if (existing.isPresent()) {
            // A preview can show any open request for this branch. Only an original post-preview
            // request at the requested commit can settle a create operation.
            if (original != null) {
                existing = newlyCreated(original, observation);
                if (existing.isEmpty()) {
                    return unavailable(params.sessionId(), params.runId(), "git.pull-request-preview-stale",
                            "The existing hosted request does not confirm the original creation");
                }
            }
            AppProtocol.GitPullRequestReceipt receipt = receipt(target, existing.orElseThrow());
            return new AppProtocol.GitPullRequestPreviewResult(AppProtocol.GitPullRequestPreviewOutcome.ALREADY_EXISTS,
                    params.sessionId(), params.runId(), target.repository().host(), target.repository().name(),
                    target.baseBranch(), target.headBranch(), target.commitOid(), observation.latestNumber(), "", "", "",
                    List.of(receipt), "", "");
        }
        String title = suggestedTitle(target.commit());
        String body = suggestedBody(params.sessionId(), target.commit());
        String digest = previewDigest(params.sessionId(), params.runId(), target, observation.latestNumber());
        return new AppProtocol.GitPullRequestPreviewResult(AppProtocol.GitPullRequestPreviewOutcome.READY,
                params.sessionId(), params.runId(), target.repository().host(), target.repository().name(),
                target.baseBranch(), target.headBranch(), target.commitOid(), observation.latestNumber(), title, body,
                digest, List.of(), "", "");
    }

    AppProtocol.GitPullRequestResult create(AppProtocol.GitPullRequestParams params) {
        Objects.requireNonNull(params, "params");
        AppProtocol.GitPullRequestPreviewResult preview =
                preview(new AppProtocol.GitPullRequestPreviewParams(params.sessionId(), params.runId()), params);
        if (preview.outcome() == AppProtocol.GitPullRequestPreviewOutcome.ALREADY_EXISTS) {
            return success(AppProtocol.GitPullRequestOutcome.ALREADY_CREATED, params, preview.receipt().get(0));
        }
        if (preview.outcome() != AppProtocol.GitPullRequestPreviewOutcome.READY || !matches(preview, params)) {
            return failure(AppProtocol.GitPullRequestOutcome.STALE, params, "git.pull-request-preview-stale",
                    preview.outcome() == AppProtocol.GitPullRequestPreviewOutcome.UNAVAILABLE
                    ? preview.explanation()
                    : "The pushed branch or hosted target changed after the pull-request preview was created");
        }
        PullRequestTarget target = targetFrom(params);
        CommandResult dispatched = createHostedPullRequest(target, params);
        Observation observed = observe(target);
        Optional<HostedPullRequest> created = newlyCreated(params, observed,
                dispatched.success() && !dispatched.truncated() ? new String(dispatched.stdout(), StandardCharsets.UTF_8).strip() : "");
        if (dispatched.started() && created.isPresent()) {
            return success(AppProtocol.GitPullRequestOutcome.CREATED, params, receipt(target, created.orElseThrow()));
        }
        if (!dispatched.started()) {
            return failure(AppProtocol.GitPullRequestOutcome.NOT_CREATED, params, "git.pull-request-create-rejected",
                    "Pull-request creation was not dispatched");
        }
        return failure(AppProtocol.GitPullRequestOutcome.UNKNOWN, params, "git.pull-request-outcome-unknown",
                "Pull-request creation was dispatched, but its exact hosted outcome could not be confirmed");
    }

    AppProtocol.GitPullRequestResult reconcile(AppProtocol.GitPullRequestParams params) {
        Objects.requireNonNull(params, "params");
        TargetDiscovery discovery = discoverTarget(params.sessionId(), params.runId());
        if (!discovery.available()) {
            return failure(AppProtocol.GitPullRequestOutcome.UNKNOWN, params, "git.pull-request-outcome-unknown",
                    "The hosted target can no longer be inspected safely; do not retry creation automatically");
        }
        PullRequestTarget target = discovery.target().orElseThrow();
        if (!matches(target, params)) {
            return failure(AppProtocol.GitPullRequestOutcome.UNKNOWN, params, "git.pull-request-target-changed",
                    "The hosted target changed after dispatch; inspect GitHub before taking another action");
        }
        Observation observed = observe(target);
        Optional<HostedPullRequest> created = newlyCreated(params, observed);
        if (created.isPresent()) {
            return success(AppProtocol.GitPullRequestOutcome.ALREADY_CREATED, params,
                    receipt(target, created.orElseThrow()));
        }
        return failure(AppProtocol.GitPullRequestOutcome.UNKNOWN, params, "git.pull-request-outcome-unknown",
                "The exact hosted outcome is not confirmed; do not retry pull-request creation automatically");
    }

    private TargetDiscovery discoverTarget(String sessionId, String runId) {
        AppProtocol.GitPushPreviewResult push =
                pushPreview.apply(new AppProtocol.GitPushPreviewParams(sessionId, runId));
        if (push.outcome() != AppProtocol.GitPushPreviewOutcome.ALREADY_PUSHED || push.receipt().isEmpty()) {
            return TargetDiscovery.unavailable("git.pull-request-push-required",
                    "Push the exact task commit before creating a pull request");
        }
        AppProtocol.GitPushReceipt pushed = push.receipt().get(0);
        Optional<GitHubRepository> parsed = GitHubRepository.parse(pushed.remoteLocation());
        if (parsed.isEmpty()) {
            return TargetDiscovery.unavailable("git.pull-request-host-unsupported",
                    "The pushed remote is not a supported GitHub repository URL");
        }
        Optional<AppProtocol.GitCommitReceipt> commit = commitLookup.find(sessionId, runId);
        if (commit.isEmpty() || !commit.orElseThrow().commitOid().equals(pushed.commitOid())) {
            return TargetDiscovery.unavailable("git.pull-request-commit-missing",
                    "The exact Longo commit receipt is no longer available");
        }
        String head = pushed.remoteRef().substring("refs/heads/".length());
        if (head.length() > 512) {
            return TargetDiscovery.unavailable("git.pull-request-head-branch-unavailable",
                    "The pushed branch name exceeds the pull-request protocol limit");
        }
        GitHubRepository hosted = parsed.orElseThrow();
        CommandResult defaultBranch =
                commands.run(repository, List.of("gh", "repo", "view", hosted.selector(), "--json", "defaultBranchRef"));
        if (!defaultBranch.success()) {
            return TargetDiscovery.unavailable("git.pull-request-github-unavailable",
                    "GitHub CLI could not read this repository; install it and sign in before creating a pull request");
        }
        String base = parseDefaultBranch(defaultBranch.stdout());
        if (base.isEmpty()) {
            return TargetDiscovery.unavailable("git.pull-request-default-branch-unavailable",
                    "GitHub did not report one default branch for this repository");
        }
        if (base.equals(head)) {
            return TargetDiscovery.unavailable("git.pull-request-default-branch",
                    "The pushed branch is the repository default branch and cannot open a pull request against itself");
        }
        return TargetDiscovery.available(
                new PullRequestTarget(hosted, base, head, pushed.commitOid(), commit.orElseThrow()));
    }

    private Observation observe(PullRequestTarget target) {
        CommandResult listed = commands.run(repository,
                List.of("gh", "pr", "list", "--repo", target.repository().selector(), "--state", "all", "--base",
                        target.baseBranch(), "--head", target.headBranch(), "--limit",
                        Integer.toString(MAX_OBSERVED_REQUESTS + 1), "--json",
                        "number,url,title,isDraft,state,baseRefName,headRefName,headRefOid,isCrossRepository"));
        if (!listed.success() || listed.truncated()) {
            return Observation.unavailable("git.pull-request-github-unavailable",
                    "GitHub CLI could not inspect pull requests for this exact branch");
        }
        try {
            JsonNode root = JSON.readTree(listed.stdout());
            if (!root.isArray()) {
                return Observation.unavailable("git.pull-request-response-invalid",
                        "GitHub returned an invalid pull-request listing");
            }
            if (root.size() > MAX_OBSERVED_REQUESTS) {
                return Observation.unavailable("git.pull-request-list-incomplete",
                        "The bounded pull-request listing cannot establish this exact head");
            }
            List<HostedPullRequest> requests = new ArrayList<>();
            long latest = 0;
            for (JsonNode item : root) {
                // gh --head matches branch names across forks. Only a typed same-repository fact
                // binds this observation to the repository that received the reviewed push.
                JsonNode crossRepository = item.path("isCrossRepository");
                if (!crossRepository.isBoolean()) {
                    throw new IllegalArgumentException("Pull-request head repository identity is unavailable");
                }
                if (crossRepository.booleanValue()) {
                    continue;
                }
                HostedPullRequest request = parseRequest(target, item);
                requests.add(request);
                latest = Math.max(latest, request.number());
            }
            return Observation.available(List.copyOf(requests), latest);
        } catch (RuntimeException invalid) {
            return Observation.unavailable("git.pull-request-response-invalid",
                    "GitHub returned an invalid pull-request listing");
        }
    }

    private HostedPullRequest parseRequest(PullRequestTarget target, JsonNode item) {
        long number = item.path("number").asLong(0);
        String url = item.path("url").asString("");
        String title = item.path("title").asString("").strip();
        boolean draft = item.path("isDraft").asBoolean(false);
        String state = item.path("state").asString("").toUpperCase(Locale.ROOT);
        String base = item.path("baseRefName").asString("");
        String head = item.path("headRefName").asString("");
        String oid = item.path("headRefOid").asString("");
        if (number < 1 || title.isEmpty() || title.length() > 256 || containsUnsafe(title)
                || !Set.of("OPEN", "CLOSED", "MERGED").contains(state) || !base.equals(target.baseBranch())
                || !head.equals(target.headBranch()) || !oid.matches("(?:[a-f0-9]{40}|[a-f0-9]{64})")
                || !validPullRequestUrl(target.repository(), number, url)) {
            throw new IllegalArgumentException("Invalid pull-request observation");
        }
        return new HostedPullRequest(number, url, title, draft, state, oid);
    }

    private CommandResult createHostedPullRequest(PullRequestTarget target, AppProtocol.GitPullRequestParams params) {
        Path bodyFile = null;
        try {
            bodyFile = Files.createTempFile("compileflow-pull-request-", ".md");
            try {
                Files.setPosixFilePermissions(bodyFile,
                        Set.of(PosixFilePermission.OWNER_READ, PosixFilePermission.OWNER_WRITE));
            } catch (UnsupportedOperationException ignored) {
                // Windows temporary-file ACLs are owned by the current user.
            }
            Files.writeString(bodyFile, params.body(), StandardCharsets.UTF_8, StandardOpenOption.TRUNCATE_EXISTING);
            List<String> command = new ArrayList<>(List.of("gh", "pr", "create", "--repo",
                    target.repository().selector(), "--base", target.baseBranch(), "--head", target.headBranch(),
                    "--title", params.title(), "--body-file", bodyFile.toString()));
            if (params.draft()) {
                command.add("--draft");
            }
            return commands.run(repository, List.copyOf(command));
        } catch (IOException failure) {
            return CommandResult.notStarted("Pull-request body could not be staged");
        } finally {
            if (bodyFile != null) {
                try {
                    Files.deleteIfExists(bodyFile);
                } catch (IOException ignored) {
                    // The private temporary file carries no Product authority.
                }
            }
        }
    }

    private Optional<HostedPullRequest> newlyCreated(AppProtocol.GitPullRequestParams params, Observation observation) {
        return newlyCreated(params, observation, "");
    }

    private Optional<HostedPullRequest> newlyCreated(AppProtocol.GitPullRequestParams params, Observation observation,
            String createdUrl) {
        if (!observation.available()) return Optional.empty();
        // The original command URL narrows the hosted observation. Recovery must establish
        // a unique match from its frozen preview and current listing alone.
        var matches = observation.requests().stream()
                .filter(request -> request.number() > params.expectedPreviousRequestNumber()
                        && request.commitOid().equals(params.expectedCommitOid())
                        && (createdUrl.isEmpty() || request.url().equals(createdUrl)))
                .limit(2).toList();
        return matches.size() == 1 ? Optional.of(matches.get(0)) : Optional.empty();
    }

    private boolean matches(AppProtocol.GitPullRequestPreviewResult preview, AppProtocol.GitPullRequestParams params) {
        return preview.host().equals(params.host()) && preview.repository().equals(params.repository())
                && preview.baseBranch().equals(params.baseBranch()) && preview
                    .headBranch()
                    .equals(params.headBranch()) && preview.commitOid().equals(params.expectedCommitOid())
                && preview.previousRequestNumber() == params.expectedPreviousRequestNumber()
                && preview.previewDigest().equals(params.previewDigest());
    }

    private boolean matches(PullRequestTarget target, AppProtocol.GitPullRequestParams params) {
        return target.repository().host().equals(params.host())
                && target.repository().name().equals(params.repository())
                && target.baseBranch().equals(params.baseBranch()) && target.headBranch().equals(params.headBranch())
                && target.commitOid().equals(params.expectedCommitOid())
                && previewDigest(params.sessionId(), params.runId(), target, params.expectedPreviousRequestNumber())
                    .equals(params.previewDigest());
    }

    private PullRequestTarget targetFrom(AppProtocol.GitPullRequestParams params) {
        AppProtocol.GitCommitReceipt commit = commitLookup.find(params.sessionId(), params.runId()).orElseThrow();
        return new PullRequestTarget(new GitHubRepository(params.host(), params.repository()), params.baseBranch(),
                params.headBranch(), params.expectedCommitOid(), commit);
    }

    private String suggestedTitle(AppProtocol.GitCommitReceipt commit) {
        return commit
            .message()
            .lines()
            .map(String::strip)
            .filter(line -> !line.isEmpty())
            .findFirst()
            .map(line -> line.length() <= 120 ? line : line.substring(0, 119).stripTrailing() + "…")
            .orElse("Review " + commit.branch());
    }

    private String suggestedBody(String sessionId, AppProtocol.GitCommitReceipt commit) {
        String summary = taskBriefStore
            .map(store -> store.read(sessionId).objective())
            .orElse("")
            .strip();
        if (summary.isEmpty()) {
            summary = commit.message().strip();
        }
        return "## Summary\n\n" + summary + "\n\n## Verification\n\n- Reviewed and verified in Longo Code\n";
    }

    private String previewDigest(String sessionId, String runId, PullRequestTarget target, long previousNumber) {
        MessageDigest digest = sha256Digest();
        for (String value :
                List.of(sessionId, runId, target.repository().host(), target.repository().name(), target.baseBranch(),
                        target.headBranch(), target.commitOid(), Long.toString(previousNumber))) {
            digest.update(value.getBytes(StandardCharsets.UTF_8));
            digest.update((byte) 0);
        }
        return HexFormat.of().formatHex(digest.digest());
    }

    private AppProtocol.GitPullRequestReceipt receipt(PullRequestTarget target, HostedPullRequest request) {
        return new AppProtocol.GitPullRequestReceipt(request.number(), request.url(), target.repository().host(),
                target.repository().name(), target.baseBranch(), target.headBranch(), request.commitOid(),
                request.title(), request.draft(), request.state(), Instant.now().toString());
    }

    private AppProtocol.GitPullRequestPreviewResult unavailable(String sessionId, String runId, String reasonCode,
            String explanation) {
        return new AppProtocol.GitPullRequestPreviewResult(AppProtocol.GitPullRequestPreviewOutcome.UNAVAILABLE,
                sessionId, runId, "", "", "", "", "", 0, "", "", "", List.of(), reasonCode, explanation);
    }

    private AppProtocol.GitPullRequestResult success(AppProtocol.GitPullRequestOutcome outcome,
            AppProtocol.GitPullRequestParams params, AppProtocol.GitPullRequestReceipt receipt) {
        return new AppProtocol.GitPullRequestResult(outcome, params.operationId(), params.sessionId(), params.runId(),
                List.of(receipt), "", "");
    }

    private AppProtocol.GitPullRequestResult failure(AppProtocol.GitPullRequestOutcome outcome,
            AppProtocol.GitPullRequestParams params, String reasonCode, String explanation) {
        return new AppProtocol.GitPullRequestResult(outcome, params.operationId(), params.sessionId(), params.runId(),
                List.of(), reasonCode, explanation);
    }

    private static String parseDefaultBranch(byte[] bytes) {
        try {
            JsonNode root = JSON.readTree(bytes);
            String value = root.path("defaultBranchRef").path("name").asString("").strip();
            return value.length() <= 512 && !containsUnsafe(value) ? value : "";
        } catch (RuntimeException invalid) {
            return "";
        }
    }

    private static boolean validPullRequestUrl(GitHubRepository repository, long number, String value) {
        try {
            URI uri = URI.create(value);
            return "https".equalsIgnoreCase(uri.getScheme()) && uri.getUserInfo() == null
                    && repository.host().equalsIgnoreCase(uri.getHost()) && uri.getQuery() == null
                    && uri.getFragment() == null && uri.getPath().equals("/" + repository.name() + "/pull/" + number);
        } catch (IllegalArgumentException invalid) {
            return false;
        }
    }

    private static boolean containsUnsafe(String value) {
        return value
            .codePoints()
            .anyMatch(codePoint -> Character.isISOControl(codePoint) || Character.getType(codePoint) == Character.FORMAT
                    || Character.getType(codePoint) == Character.LINE_SEPARATOR
                    || Character.getType(codePoint) == Character.PARAGRAPH_SEPARATOR);
    }

    private static MessageDigest sha256Digest() {
        try {
            return MessageDigest.getInstance("SHA-256");
        } catch (NoSuchAlgorithmException impossible) {
            throw new IllegalStateException("SHA-256 is required by Java", impossible);
        }
    }

    private static CommandResult runCommand(Path directory, List<String> command) {
        Process process = null;
        ExecutorService readers = Executors.newFixedThreadPool(2, runnable -> {
            Thread thread = new Thread(runnable, "longo-product-github");
            thread.setDaemon(true);
            return thread;
        });
        try {
            ProcessBuilder builder = new ProcessBuilder(command);
            builder.directory(directory.toFile());
            GitProcessBoundary.isolate(builder);
            process = builder.start();
            process.getOutputStream().close();
            Process running = process;
            Future<Captured> stdout = readers.submit(() -> drain(running.getInputStream()));
            Future<Captured> stderr = readers.submit(() -> drain(running.getErrorStream()));
            if (!process.waitFor(COMMAND_TIMEOUT.toMillis(), TimeUnit.MILLISECONDS)) {
                terminate(process);
                return CommandResult.failed("GitHub CLI timed out");
            }
            Captured capturedOut = stdout.get(1, TimeUnit.SECONDS);
            Captured capturedErr = stderr.get(1, TimeUnit.SECONDS);
            return new CommandResult(process.exitValue(), capturedOut.bytes(), capturedErr.bytes(),
                    capturedOut.truncated() || capturedErr.truncated());
        } catch (InterruptedException interrupted) {
            Thread.currentThread().interrupt();
            if (process != null) {
                terminate(process);
            }
            return CommandResult.failed("GitHub CLI was interrupted");
        } catch (Exception failure) {
            if (process != null) {
                terminate(process);
            }
            return process == null
                    ? CommandResult.notStarted(failure.getClass().getSimpleName())
                    : CommandResult.failed(failure.getClass().getSimpleName());
        } finally {
            readers.shutdownNow();
        }
    }

    private static Captured drain(InputStream input) throws IOException {
        ByteArrayOutputStream retained = new ByteArrayOutputStream(64 * 1_024);
        byte[] buffer = new byte[16 * 1_024];
        long observed = 0;
        int read;
        while ((read = input.read(buffer)) >= 0) {
            if (read == 0) {
                continue;
            }
            observed += read;
            int remaining = Math.max(0, MAX_OUTPUT_BYTES - retained.size());
            if (remaining > 0) {
                retained.write(buffer, 0, Math.min(read, remaining));
            }
        }
        return new Captured(retained.toByteArray(), observed > MAX_OUTPUT_BYTES);
    }

    private static void terminate(Process process) {
        process.descendants().forEach(ProcessHandle::destroy);
        process.destroy();
        try {
            if (!process.waitFor(200, TimeUnit.MILLISECONDS)) {
                process.descendants().forEach(ProcessHandle::destroyForcibly);
                process.destroyForcibly();
            }
        } catch (InterruptedException interrupted) {
            Thread.currentThread().interrupt();
            process.destroyForcibly();
        }
    }

    @FunctionalInterface
    interface CommitReceiptLookup {
        Optional<AppProtocol.GitCommitReceipt> find(String sessionId, String runId);
    }

    @FunctionalInterface
    interface CommandRunner {
        CommandResult run(Path directory, List<String> command);
    }

    record CommandResult(int exitCode, byte[] stdout, byte[] stderr, boolean truncated, boolean started) {
        CommandResult {
            stdout = stdout.clone();
            stderr = stderr.clone();
        }

        CommandResult(int exitCode, byte[] stdout, byte[] stderr, boolean truncated) {
            this(exitCode, stdout, stderr, truncated, true);
        }

        static CommandResult success(String stdout) {
            return new CommandResult(0, stdout.getBytes(StandardCharsets.UTF_8), new byte[0], false);
        }

        static CommandResult failed(String stderr) {
            return new CommandResult(-1, new byte[0], stderr.getBytes(StandardCharsets.UTF_8), false);
        }

        static CommandResult notStarted(String stderr) {
            return new CommandResult(-1, new byte[0], stderr.getBytes(StandardCharsets.UTF_8), false, false);
        }

        boolean success() {
            return exitCode == 0 && !truncated;
        }

        @Override
        public byte[] stdout() {
            return stdout.clone();
        }

        @Override
        public byte[] stderr() {
            return stderr.clone();
        }
    }

    private record GitHubRepository(String host, String name) {
        private GitHubRepository {
            host = host.toLowerCase(Locale.ROOT);
        }

        private String selector() {
            return host.equals("github.com") ? name : host + "/" + name;
        }

        private static Optional<GitHubRepository> parse(String value) {
            String host;
            String path;
            try {
                if (value.contains("://")) {
                    URI uri = URI.create(value);
                    String scheme = Optional.ofNullable(uri.getScheme()).orElse("").toLowerCase(Locale.ROOT);
                    if (!Set.of("https", "ssh").contains(scheme) || uri.getUserInfo() != null || uri.getQuery() != null
                            || uri.getFragment() != null || uri.getPort() != -1) {
                        return Optional.empty();
                    }
                    host = Optional.ofNullable(uri.getHost()).orElse("");
                    path = Optional.ofNullable(uri.getPath()).orElse("");
                } else {
                    if (value.indexOf('@') >= 0 || value.indexOf('?') >= 0 || value.indexOf('#') >= 0) {
                        return Optional.empty();
                    }
                    int separator = value.indexOf(':');
                    if (separator < 1) {
                        return Optional.empty();
                    }
                    host = value.substring(0, separator);
                    path = value.substring(separator + 1);
                }
            } catch (IllegalArgumentException invalid) {
                return Optional.empty();
            }
            path = path.replaceFirst("^/+", "").replaceFirst("\\.git$", "");
            String[] parts = path.split("/", -1);
            if (!host.matches("(?i)[a-z0-9](?:[a-z0-9.-]{0,251}[a-z0-9])?") || parts.length != 2
                    || !parts[0].matches("[A-Za-z0-9_.-]+") || !parts[1].matches("[A-Za-z0-9_.-]+")) {
                return Optional.empty();
            }
            return Optional.of(new GitHubRepository(host, parts[0] + "/" + parts[1]));
        }
    }

    private record PullRequestTarget(GitHubRepository repository, String baseBranch, String headBranch, String commitOid,
            AppProtocol.GitCommitReceipt commit) {}

    private record HostedPullRequest(long number, String url, String title, boolean draft, String state,
            String commitOid) {}

    private record Observation(boolean available, List<HostedPullRequest> requests, long latestNumber, String reasonCode,
            String explanation) {
        private static Observation available(List<HostedPullRequest> requests, long latestNumber) {
            return new Observation(true, requests, latestNumber, "", "");
        }

        private static Observation unavailable(String reasonCode, String explanation) {
            return new Observation(false, List.of(), 0, reasonCode, explanation);
        }
    }

    private record TargetDiscovery(boolean available, Optional<PullRequestTarget> target, String reasonCode,
            String explanation) {
        private static TargetDiscovery available(PullRequestTarget target) {
            return new TargetDiscovery(true, Optional.of(target), "", "");
        }

        private static TargetDiscovery unavailable(String reasonCode, String explanation) {
            return new TargetDiscovery(false, Optional.empty(), reasonCode, explanation);
        }
    }

    private record Captured(byte[] bytes, boolean truncated) {
        private Captured {
            bytes = bytes.clone();
        }

        @Override
        public byte[] bytes() {
            return bytes.clone();
        }
    }
}
