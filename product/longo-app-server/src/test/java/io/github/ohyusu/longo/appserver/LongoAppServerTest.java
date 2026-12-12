package io.github.ohyusu.longo.appserver;

import io.github.ohyusu.longo.appserver.protocol.AppProtocolLimits;

import io.github.ohyusu.longo.appserver.protocol.ProtocolJson;
import io.github.ohyusu.longo.code.evidence.CodeArtifactPage;
import io.github.ohyusu.longo.code.evidence.CodeWorkspaceDiffEntry;
import java.io.UncheckedIOException;
import io.github.ohyusu.longo.code.execution.CommandRunner;
import io.github.ohyusu.longo.code.execution.WindowsLocalSandboxUnavailableException;
import org.junit.jupiter.api.parallel.ResourceLock;
import org.junit.jupiter.api.parallel.Resources;
import static org.junit.jupiter.api.Assertions.assertThrows;
import java.util.Arrays;
import java.util.stream.IntStream;
import io.github.ohyusu.longo.appserver.protocol.AppProtocol;
import io.github.ohyusu.longo.appserver.runtime.AppServerRuntime;
import io.github.ohyusu.longo.appserver.store.ProductArtifactStore;
import io.github.ohyusu.longo.appserver.store.TaskBriefStore;
import io.github.ohyusu.longo.appserver.task.CodeApprovalPolicy;
import io.github.ohyusu.longo.appserver.task.CodeCollaborationMode;
import io.github.ohyusu.longo.appserver.task.CodeTask;
import io.github.ohyusu.longo.appserver.task.CodeTaskRequest;
import io.github.ohyusu.longo.appserver.task.CodePromptResolution;
import io.github.ohyusu.longo.appserver.task.CodeProductHost;
import io.github.ohyusu.longo.appserver.task.CodeProductCapability;
import io.github.ohyusu.longo.appserver.task.CodeRunIntent;
import io.github.ohyusu.longo.appserver.session.CodeSessionTranscriptPage;
import io.github.ohyusu.longo.appserver.session.CodeSessionTranscriptItem;
import io.github.ohyusu.longo.appserver.session.CodeSessionTranscriptToolCall;
import io.github.ohyusu.longo.appserver.session.CodeSessionTranscriptPromptAttachment;
import io.github.ohyusu.longo.appserver.session.CodeSessionTranscriptPromptReference;
import io.github.ohyusu.longo.appserver.session.CodeProjectSummary;
import io.github.ohyusu.longo.appserver.session.CodeSessionSummary;
import io.github.ohyusu.longo.appserver.session.CodeSessionRunEvidencePage;
import io.github.ohyusu.longo.appserver.session.CodeSessionRunEvidence;
import io.github.ohyusu.longo.appserver.session.CodeSessionRunDiffPage;
import io.github.ohyusu.longo.appserver.session.CodeSessionLineage;
import io.github.ohyusu.longo.appserver.session.CodeSessionListPage;
import io.github.ohyusu.longo.appserver.session.CodeSessionListQuery;
import io.github.ohyusu.longo.appserver.session.CodeProjectTaskMatch;
import io.github.ohyusu.longo.appserver.session.CodeProjectTaskSearchQuery;
import io.github.ohyusu.longo.appserver.session.CodeProjectTaskSearchResult;
import io.github.ohyusu.longo.appserver.session.CodeSessionInputOccurrence;
import io.github.ohyusu.longo.appserver.session.CodeSessionInputPrompt;
import io.github.ohyusu.longo.appserver.session.CodeSessionForkModelProfile;
import io.github.ohyusu.longo.appserver.session.CodeSessionFork;
import io.github.ohyusu.longo.appserver.session.CodeSessionContinuation;
import io.github.ohyusu.longo.appserver.session.CodeSessionCompletion;
import io.github.ohyusu.longo.appserver.session.CodeExecutionEnvironmentKind;
import io.github.ohyusu.longo.appserver.session.CodeTaskOutcome;
import io.github.ohyusu.longo.api.identity.MessageId;
import io.github.ohyusu.longo.api.identity.RunId;
import io.github.ohyusu.longo.harness.session.input.InMemorySessionInputInbox;
import io.github.ohyusu.longo.harness.session.SessionId;
import io.github.ohyusu.longo.harness.session.input.SessionInputInbox;
import io.github.ohyusu.longo.harness.session.input.SessionInputPlacement;
import io.github.ohyusu.longo.api.runtime.RunTermination;
import io.github.ohyusu.longo.api.identity.ToolCallId;
import io.github.ohyusu.longo.api.message.AgentMessage;
import io.github.ohyusu.longo.api.message.MessageRole;
import io.github.ohyusu.longo.api.model.AgentModel;
import io.github.ohyusu.longo.api.model.ModelCallContext;
import io.github.ohyusu.longo.api.model.ModelCapabilities;
import io.github.ohyusu.longo.api.model.ModelRequest;
import io.github.ohyusu.longo.api.model.ModelResponse;
import io.github.ohyusu.longo.api.model.ModelResponseStatus;
import io.github.ohyusu.longo.api.model.ModelStreamEvent;
import io.github.ohyusu.longo.api.model.ModelUsage;
import io.github.ohyusu.longo.governance.policy.PolicyDecision;
import io.github.ohyusu.longo.governance.approval.ApprovalProvider;
import io.github.ohyusu.longo.api.runtime.AgentRunner;
import io.github.ohyusu.longo.api.tool.ToolCall;
import io.github.ohyusu.longo.code.CodeAgentService;
import io.github.ohyusu.longo.code.workspace.CodeWorkspace;
import io.github.ohyusu.longo.core.AgentRunners;
import io.github.ohyusu.longo.core.AgentRunnerOptions;
import io.github.ohyusu.longo.governance.policy.ToolPolicyAdmissionGate;
import io.github.ohyusu.longo.testkit.ScriptedModel;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.api.io.TempDir;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.json.JsonMapper;
import java.io.BufferedReader;
import java.io.BufferedWriter;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStreamReader;
import java.io.OutputStream;
import java.io.OutputStreamWriter;
import java.io.PipedInputStream;
import java.io.PipedOutputStream;
import java.math.BigDecimal;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.Instant;
import java.time.Clock;
import java.util.ArrayList;
import java.util.Base64;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionStage;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Consumer;
import static org.assertj.core.api.Assertions.assertThat;

class LongoAppServerTest {
    private static final ObjectMapper JSON = JsonMapper.builder().build();
    @TempDir
    Path root;

    @Test
    @ResourceLock(Resources.SYSTEM_PROPERTIES)
    void reportsOnlyTheWindowsLocalSandboxFailureAtRunStart() throws Exception {
        String originalPlatform = System.getProperty("os.name");
        IOException unavailable;
        try {
            System.setProperty("os.name", "Windows Server 2022");
            unavailable = assertThrows(WindowsLocalSandboxUnavailableException.class,
                    () -> CommandRunner.localSandbox(root, root, root, root));
        } finally {
            System.setProperty("os.name", originalPlatform);
        }
        var failures = new java.util.ArrayDeque<IOException>(List.of(unavailable,
                new IOException(unavailable.getMessage() + " private-path-or-token")));
        CodeProductHost host = request -> {
            assertThat(request.approvalPolicy()).isEqualTo(CodeApprovalPolicy.REQUEST_APPROVAL);
            throw new UncheckedIOException(failures.removeFirst());
        };
        try (Connection connection = new Connection(new LongoAppServer("admission-failure-runtime", host))) {
            connection.send(request("init", "initialize",
                    "{\"protocolVersion\":\"2\",\"clientVersion\":\"sandbox-failure\",\"capabilities\":{" + capabilities() + "}}"));
            connection.response("init");
            connection.event("initialized");
            String params = "{\"prompt\":" + promptJson("Start a task") + ",\"inputId\":\"msg-%s\","
                    + "\"sessionId\":\"\",\"intent\":\"NORMAL\",\"approvalPolicy\":\"REQUEST_APPROVAL\","
                    + "\"collaborationMode\":\"DEFAULT\",\"modelProfileId\":\"\",\"metadata\":{}}";
            connection.send(request("windows", "run/start", params.formatted("windows")));
            JsonNode error = connection.response("windows").get("error");
            assertThat(error.get("code").intValue()).isEqualTo(-32005);
            assertThat(error.get("data").get("reasonCode").stringValue()).isEqualTo("protocol.invalid-state");
            assertThat(error.get("message").stringValue())
                    .isEqualTo("The native Windows host has no local command sandbox for this task.");

            connection.send(request("other", "run/start", params.formatted("other")));
            JsonNode other = connection.response("other").get("error");
            assertThat(other.get("code").intValue()).isEqualTo(-32603);
            assertThat(other.get("data").get("reasonCode").stringValue()).isEqualTo("protocol.internal-error");
            assertThat(other.toString()).doesNotContain("private-path-or-token");
        }
    }

    @Test
    @Timeout(30)
    void admitsPlanRunsOnlyWhenTheProductHostAdvertisesTheirEnforcement() throws Exception {
        AtomicBoolean unsupportedOpened = new AtomicBoolean();
        CodeProductHost unsupportedHost =
                request -> {
            unsupportedOpened.set(true);
            throw new AssertionError("PLAN must be rejected before opening a host without PLAN_RUNS");
        };
        LongoAppServer unsupportedServer =
                new LongoAppServer("plan-unsupported-runtime", unsupportedHost);

        try (Connection connection = new Connection(unsupportedServer)) {
            connection.send(
                    request("init", "initialize",
                            "{\"protocolVersion\":\"2\",\"clientVersion\":\"plan-unsupported\",\"capabilities\":{" + capabilities() + "}}"));
            JsonNode initialized = connection.response("init").get("result").get("capabilities");
            assertThat(initialized.get("planRuns").booleanValue()).isFalse();
            connection.event("initialized");

            connection.send(
                    request("plan", "run/start",
                            "{\"prompt\":" + promptJson("Inspect and plan the change") + ","
                            + "\"inputId\":\"msg-plan-unsupported\",\"sessionId\":\"\",\"intent\":\"NORMAL\","
                            + "\"approvalPolicy\":\"FULL_ACCESS\",\"collaborationMode\":\"PLAN\","
                            + "\"modelProfileId\":\"\",\"metadata\":{}}"));
            assertThat(connection.response("plan").get("error").get("data").get("reasonCode").stringValue())
                .isEqualTo("protocol.capability-not-negotiated");
            assertThat(unsupportedOpened).isFalse();
        }

        AtomicReference<CodeTaskRequest> admitted = new AtomicReference<>();
        CodeProductHost supportedHost = new CodeProductHost() {
            @Override
            public Set<CodeProductCapability> capabilities() {
                return Set.of(CodeProductCapability.PLAN_RUNS);
            }

            @Override
            public CodeTask open(CodeTaskRequest request) {
                admitted.set(request);
                return task(new ScriptedModel("plan-model").enqueue(finalTurn("plan-answer", "Implementation plan")),
                        request.approvals());
            }
        };
        LongoAppServer supportedServer =
                new LongoAppServer("plan-supported-runtime", supportedHost);

        try (Connection connection = new Connection(supportedServer)) {
            connection.send(
                    request("init", "initialize",
                            "{\"protocolVersion\":\"2\",\"clientVersion\":\"plan-supported\",\"capabilities\":{" + capabilities() + "}}"));
            JsonNode initialized = connection.response("init").get("result").get("capabilities");
            assertThat(initialized.get("planRuns").booleanValue()).isTrue();
            connection.event("initialized");

            connection.send(
                    request("plan", "run/start",
                            "{\"prompt\":" + promptJson("Inspect and plan the change") + ","
                            + "\"inputId\":\"msg-plan-supported\",\"sessionId\":\"\",\"intent\":\"NORMAL\","
                            + "\"approvalPolicy\":\"FULL_ACCESS\",\"collaborationMode\":\"PLAN\","
                            + "\"modelProfileId\":\"\",\"metadata\":{}}"));
            connection.response("plan");
            connection.event("run/completed", 1);
            assertThat(admitted.get()).isNotNull();
            assertThat(admitted.get().collaborationMode()).isEqualTo(CodeCollaborationMode.PLAN);
            assertThat(admitted.get().approvalPolicy()).isEqualTo(CodeApprovalPolicy.FULL_ACCESS);
        }
    }

    @Test
    @Timeout(30)
    void createsOneManagedWorktreeWithoutOpeningATask() throws Exception {
        AtomicBoolean opened = new AtomicBoolean();
        CodeProductHost host = new CodeProductHost() {
            @Override
            public Set<CodeProductCapability> capabilities() {
                return Set.of(CodeProductCapability.MANAGED_WORKTREES);
            }

            @Override
            public Optional<AppProtocol.ManagedWorktreeCreateResult> createManagedWorktree(SessionId sessionId) {
                return Optional.of(
                        new AppProtocol.ManagedWorktreeCreateResult(sessionId.value(), "/private/worktrees/a1b2/project",
                                "/work/project", "main", "a".repeat(40), true));
            }

            @Override
            public CodeTask open(CodeTaskRequest request) {
                opened.set(true);
                throw new AssertionError("Managed worktree creation must not open a task");
            }
        };
        LongoAppServer server = new LongoAppServer("managed-worktree-runtime", host);

        try (Connection connection = new Connection(server)) {
            connection.send(
                    request("init", "initialize",
                            "{\"protocolVersion\":\"2\"," + "\"clientVersion\":\"managed-worktree\",\"capabilities\":{" + capabilities() + "}}"));
            JsonNode initialized = connection.response("init").get("result").get("capabilities");
            assertThat(initialized.get("managedWorktrees").booleanValue()).isTrue();
            connection.event("initialized");

            connection.send(
                    request("worktree", "workspace/worktree/create",
                            JSON.writeValueAsString(Map.of("sessionId", "session-worktree"))));
            JsonNode result = connection.response("worktree").get("result");
            assertThat(result.get("sessionId").stringValue()).isEqualTo("session-worktree");
            assertThat(result.get("workspacePath").stringValue()).isEqualTo("/private/worktrees/a1b2/project");
            assertThat(result.get("baseBranch").stringValue()).isEqualTo("main");
            assertThat(result.get("sourceDirty").booleanValue()).isTrue();
            assertThat(opened).isFalse();
        }
    }

    @Test
    @Timeout(30)
    void checksProviderStatusWithoutOpeningATaskOrGeneratingContent() throws Exception {
        AtomicBoolean opened = new AtomicBoolean();
        CodeProductHost host = new CodeProductHost() {
            @Override
            public Set<CodeProductCapability> capabilities() {
                return Set.of(CodeProductCapability.PROVIDER_STATUS);
            }

            @Override
            public AppProtocol.ProductHostInfo productHostInfo() {
                return new AppProtocol.ProductHostInfo(true, "longo", "/work/longo", true,
                        "/work/longo", "main", true, false, "deepseek", "deepseek-v4-flash", "max",
                        "profile-flash",
                        List.of(
                                new AppProtocol.ProductModelProfileOption("profile-flash", "deepseek",
                                        "deepseek-v4-flash", "max", 131_072,
                                        new AppProtocol.ProductModelCapabilities(1_000_000,
                                                AppProtocol.ProductContextWindowMode.SHARED,
                                                AppProtocol.ProductPromptCacheMode.AUTOMATIC_PREFIX),
                                        AppProtocol.ProductModelPricing.unavailable())));
            }

            @Override
            public AppProtocol.ProviderStatusResult providerStatus() {
                return new AppProtocol.ProviderStatusResult("deepseek", "deepseek-v4-flash",
                        AppProtocol.ProviderConnectionStatus.READY, "2026-08-24T04:10:00Z");
            }

            @Override
            public CodeTask open(CodeTaskRequest request) {
                opened.set(true);
                throw new AssertionError("Provider status must not open a task");
            }
        };
        LongoAppServer server = new LongoAppServer("provider-status-runtime", host);

        try (Connection connection = new Connection(server)) {
            connection.send(
                    request("init", "initialize",
                            "{\"protocolVersion\":\"2\"," + "\"clientVersion\":\"provider-status\","
                            + "\"capabilities\":{" + capabilities() + "}}"));
            JsonNode initialized = connection.response("init").get("result");
            assertThat(initialized.get("capabilities").get("providerStatus").booleanValue()).isTrue();
            connection.event("initialized");

            connection.send(request("provider", "provider/status", "{}"));
            JsonNode result = connection.response("provider").get("result");
            assertThat(result.get("provider").stringValue()).isEqualTo("deepseek");
            assertThat(result.get("model").stringValue()).isEqualTo("deepseek-v4-flash");
            assertThat(result.get("status").stringValue()).isEqualTo("READY");
            assertThat(result.get("checkedAt").stringValue()).isEqualTo("2026-08-24T04:10:00Z");
            assertThat(opened).isFalse();
        }
    }

    @Test
    @Timeout(30)
    void projectsRestartSafeSessionInputsWithoutOpeningATask() throws Exception {
        SessionId sessionId = SessionId.of("session-retained-input");
        RunId runId = RunId.of("run-retained-input");
        String content = "retained\u0000" + "界".repeat(5_000);
        AgentMessage message = AgentMessage.user(MessageId.of("message-retained-input"), content);
        InMemorySessionInputInbox inbox = new InMemorySessionInputInbox();
        inbox.offer(sessionId, runId, SessionInputPlacement.FOLLOW_UP, message);
        inbox.settleRun(sessionId, runId, RunTermination.CANCELLED);
        AtomicBoolean opened = new AtomicBoolean();
        CodeProductHost host = new CodeProductHost() {
            @Override
            public CodeTask open(CodeTaskRequest request) {
                opened.set(true);
                throw new AssertionError("Session input reads must not open a task");
            }

            @Override
            public Optional<SessionInputInbox> sessionInputInbox() {
                return Optional.of(inbox);
            }
        };
        LongoAppServer server = new LongoAppServer("session-input-runtime", host);

        try (Connection connection = new Connection(server)) {
            connection.send(
                    request("init", "initialize",
                            "{\"protocolVersion\":\"2\"," + "\"clientVersion\":\"session-input\"," + "\"capabilities\":{" + capabilities() + "}}"));
            JsonNode initialized = connection.response("init").get("result").get("capabilities");
            assertThat(initialized.get("sessionInputs").booleanValue()).isTrue();
            connection.event("initialized");

            connection.send(request("inputs", "session/input/list", "{\"sessionId\":\"session-retained-input\"}"));
            JsonNode item = connection.response("inputs").get("result").get("items").get(0);
            assertThat(item.get("inputId").stringValue()).isEqualTo(message.id().value());
            assertThat(item.get("status").stringValue()).isEqualTo("PAUSED");
            assertThat(item.get("previewTruncated").booleanValue()).isTrue();
            assertThat(item.get("unsafeCharactersReplaced").booleanValue()).isTrue();
            assertThat(item.get("preview").stringValue()).contains("retained�").doesNotContain("\u0000");

            connection.send(
                    request("input-read", "session/input/read",
                            "{\"sessionId\":\"session-retained-input\"," + "\"inputId\":\"message-retained-input\"}"));
            JsonNode read = connection.response("input-read").get("result");
            assertThat(read.get("structurePreserved").booleanValue()).isFalse();
            assertThat(read.get("prompt").get("parts").get(0).get("text").stringValue()).isEqualTo(content);

            long revision = item.get("revision").longValue();
            connection.send(
                    request("input-replace", "session/input/replace",
                            "{\"sessionId\":\"session-retained-input\"," + "\"inputId\":\"message-retained-input\","
                            + "\"expectedRevision\":" + revision + "," + "\"prompt\":" + promptJson("edited follow-up")
                            + "}"));
            JsonNode replaced = connection.response("input-replace").get("result");
            assertThat(replaced.get("outcome").stringValue()).isEqualTo("APPLIED");
            assertThat(replaced.get("current").get(0).get("preview").stringValue()).isEqualTo("edited follow-up");

            connection.send(
                    request("input-discard", "session/input/discard",
                            "{\"sessionId\":\"session-retained-input\"," + "\"inputId\":\"message-retained-input\","
                            + "\"expectedRevision\":" + (revision + 1) + "}"));
            JsonNode discarded = connection.response("input-discard").get("result");
            assertThat(discarded.get("outcome").stringValue()).isEqualTo("APPLIED");
            assertThat(discarded.get("current").get(0).get("status").stringValue()).isEqualTo("DISCARDED");
            assertThat(opened).isFalse();
        }
    }

    @Test
    @Timeout(30)
    void keepsEmptyRetainedInputManageableWithoutAnEditablePrompt() throws Exception {
        assertUneditableRetainedInputRemainsManageable("");
    }

    @Test
    @Timeout(30)
    void keepsOversizedRetainedTextManageableWithoutAnEditablePrompt() throws Exception {
        assertUneditableRetainedInputRemainsManageable("x".repeat(65_537));
    }

    @Test
    @Timeout(30)
    void readsRepresentableRetainedTextExactlyIncludingWhitespaceAndTheSinglePartLimit() throws Exception {
        for (String text : List.of(" ordinary retained input \n", " \t\n", "x".repeat(65_536))) {
            SessionId session = SessionId.of("session-input-projection");
            AgentMessage message = AgentMessage.user(MessageId.of("input-projection"), text);
            InMemorySessionInputInbox inbox = new InMemorySessionInputInbox();
            inbox.offer(session, RunId.of("run-input-projection"), SessionInputPlacement.FOLLOW_UP, message);
            try (Connection connection = new Connection(new LongoAppServer("input-projection-runtime",
                    retainedInputProjectionHost(inbox, false)))) {
                initializeRetainedInputProjection(connection);
                connection.send(request("list", "session/input/list", "{\"sessionId\":\"session-input-projection\"}"));
                JsonNode item = connection.response("list").get("result").get("items").get(0);
                assertThat(item.get("preview").stringValue()).isNotEmpty().hasSizeLessThanOrEqualTo(4_096);
                connection.send(request("read", "session/input/read",
                        "{\"sessionId\":\"session-input-projection\",\"inputId\":\"input-projection\"}"));
                JsonNode read = connection.response("read").get("result");
                assertThat(read.get("structurePreserved").booleanValue()).isFalse();
                assertThat(read.get("prompt").get("parts").get(0).get("text").stringValue()).isEqualTo(text);
                assertThat(inbox.snapshot(session).get(0).message()).isEqualTo(message);
            }
        }
    }

    @Test
    @Timeout(30)
    void keepsMissingRetainedInputDistinctFromUnsupportedProjection() throws Exception {
        InMemorySessionInputInbox inbox = new InMemorySessionInputInbox();
        try (Connection connection = new Connection(new LongoAppServer("input-projection-runtime",
                retainedInputProjectionHost(inbox, false)))) {
            initializeRetainedInputProjection(connection);
            connection.send(request("read", "session/input/read",
                    "{\"sessionId\":\"session-input-projection\",\"inputId\":\"missing-input\"}"));
            JsonNode error = connection.response("read").get("error");
            assertThat(error.get("code").intValue()).isEqualTo(-32003);
            assertThat(error.get("data").get("reasonCode").stringValue())
                    .isEqualTo("protocol.session-input-not-found");
        }
    }

    @Test
    @Timeout(30)
    void doesNotClassifyUnrelatedHostFailureAsUnsupportedInput() throws Exception {
        InMemorySessionInputInbox inbox = new InMemorySessionInputInbox();
        inbox.offer(SessionId.of("session-input-projection"), RunId.of("run-input-projection"),
                SessionInputPlacement.FOLLOW_UP, AgentMessage.user(MessageId.of("input-projection"), "ordinary"));
        try (Connection connection = new Connection(new LongoAppServer("input-projection-runtime",
                retainedInputProjectionHost(inbox, true)))) {
            initializeRetainedInputProjection(connection);
            for (String method : List.of("session/input/list", "session/input/read")) {
                String params = method.endsWith("/list")
                        ? "{\"sessionId\":\"session-input-projection\"}"
                        : "{\"sessionId\":\"session-input-projection\",\"inputId\":\"input-projection\"}";
                connection.send(request(method.endsWith("/list") ? "list" : "read", method, params));
                JsonNode error = connection.response(method.endsWith("/list") ? "list" : "read").get("error");
                assertThat(error.get("code").intValue()).isEqualTo(-32603);
                assertThat(error.get("data").get("reasonCode").stringValue()).isEqualTo("protocol.internal-error");
            }
        }
    }

    @Test
    @Timeout(30)
    void replacesUnicodeSeparatorsOnlyInRetainedInputDisplays() throws Exception {
        for (boolean unsafe : List.of(true, false)) {
            String text = unsafe ? "left\u2028middle\u2029right 界😀\n\tend" : "left 界😀\n\tend";
            String preview = unsafe ? "left\uFFFDmiddle\uFFFDright 界😀 end" : "left 界😀 end";
            String retainedPreview = unsafe ? "left\uFFFDmiddle\uFFFDright 界😀\n\tend" : text;
            SessionId session = SessionId.of("session-input-projection");
            AgentMessage message = AgentMessage.user(MessageId.of("input-projection"), text);
            InMemorySessionInputInbox inbox = new InMemorySessionInputInbox();
            inbox.offer(session, RunId.of("run-input-projection"), SessionInputPlacement.FOLLOW_UP, message);
            try (Connection connection = new Connection(new LongoAppServer("input-projection-runtime",
                    retainedInputProjectionHost(inbox, false)))) {
                initializeRetainedInputProjection(connection);
                connection.send(request("list", "session/input/list", "{\"sessionId\":\"session-input-projection\"}"));
                JsonNode item = connection.response("list").get("result").get("items").get(0);
                assertThat(item.get("preview").stringValue()).isEqualTo(preview);
                assertThat(item.get("previewTruncated").booleanValue()).isFalse();
                assertThat(item.get("unsafeCharactersReplaced").booleanValue()).isEqualTo(unsafe);

                connection.send(request("read", "session/input/read",
                        "{\"sessionId\":\"session-input-projection\",\"inputId\":\"input-projection\"}"));
                JsonNode read = connection.response("read").get("result");
                assertThat(read.get("prompt").get("parts").get(0).get("text").stringValue()).isEqualTo(text);
                assertThat(inbox.snapshot(session).get(0).message()).isEqualTo(message);

                for (String operation : List.of("promote", "discard")) {
                    long revision = operation.equals("promote") ? 1 : 2;
                    connection.send(request(operation, "session/input/" + operation,
                            "{\"sessionId\":\"session-input-projection\",\"inputId\":\"input-projection\","
                                    + "\"expectedRevision\":" + revision + "}"));
                    JsonNode result = connection.response(operation).get("result");
                    assertThat(result.get("outcome").stringValue()).isEqualTo("APPLIED");
                    JsonNode current = result.get("current").get(0);
                    assertThat(current.get("revision").longValue()).isEqualTo(revision + 1);
                    // A discarded input has no editable prompt; its receipt projects retained text.
                    assertThat(current.get("preview").stringValue()).as("%s preview", operation)
                            .isEqualTo(operation.equals("discard") ? retainedPreview : preview);
                    assertThat(current.get("unsafeCharactersReplaced").booleanValue()).isEqualTo(unsafe);
                    assertThat(current.get(operation.equals("promote") ? "placement" : "status").stringValue())
                            .isEqualTo(operation.equals("promote") ? "STEERING" : "DISCARDED");
                    assertThat(inbox.snapshot(session).get(0).message()).isEqualTo(message);
                }
            }
        }
    }

    private static void assertUneditableRetainedInputRemainsManageable(String text) throws Exception {
        SessionId session = SessionId.of("session-input-projection");
        AgentMessage message = AgentMessage.user(MessageId.of("input-projection"), text);
        InMemorySessionInputInbox inbox = new InMemorySessionInputInbox();
        inbox.offer(session, RunId.of("run-input-projection"), SessionInputPlacement.FOLLOW_UP, message);
        try (Connection connection = new Connection(new LongoAppServer("input-projection-runtime",
                retainedInputProjectionHost(inbox, false)))) {
            initializeRetainedInputProjection(connection);
            connection.send(request("list", "session/input/list", "{\"sessionId\":\"session-input-projection\"}"));
            JsonNode listed = connection.response("list").get("result").get("items");
            assertThat(listed.size()).isEqualTo(1);
            JsonNode item = listed.get(0);
            assertThat(item.get("inputId").stringValue()).isEqualTo(message.id().value());
            assertThat(item.get("preview").stringValue()).isNotEmpty().hasSizeLessThanOrEqualTo(4_096);
            assertThat(item.get("previewTruncated").booleanValue()).isEqualTo(!text.isEmpty());
            if (text.isEmpty()) {
                assertThat(item.get("preview").stringValue()).isEqualTo("[No visible text]");
            }

            connection.send(request("read", "session/input/read",
                    "{\"sessionId\":\"session-input-projection\",\"inputId\":\"input-projection\"}"));
            JsonNode error = connection.response("read").get("error");
            assertThat(error.get("code").intValue()).isEqualTo(-32002);
            assertThat(error.get("data").get("reasonCode").stringValue()).isEqualTo("protocol.invalid-state");
            assertThat(error.get("message").stringValue())
                    .isEqualTo("The retained input is not available as an editable Product prompt");

            connection.send(request("replace", "session/input/replace",
                    "{\"sessionId\":\"session-input-projection\",\"inputId\":\"input-projection\","
                            + "\"expectedRevision\":1,\"prompt\":" + promptJson(text) + "}"));
            JsonNode invalidReplacement = connection.response("replace").get("error");
            assertThat(invalidReplacement.get("code").intValue()).isEqualTo(-32602);
            assertThat(invalidReplacement.get("data").get("reasonCode").stringValue())
                    .isEqualTo("protocol.invalid-params");
            assertThat(inbox.snapshot(session).get(0).message()).isEqualTo(message);
            assertThat(inbox.snapshot(session).get(0).revision()).isEqualTo(1);

            connection.send(request("promote", "session/input/promote",
                    "{\"sessionId\":\"session-input-projection\",\"inputId\":\"input-projection\","
                            + "\"expectedRevision\":1}"));
            JsonNode promoted = connection.response("promote").get("result");
            assertThat(promoted.get("outcome").stringValue()).isEqualTo("APPLIED");
            assertThat(promoted.get("current").get(0).get("placement").stringValue()).isEqualTo("STEERING");
            assertThat(promoted.get("current").get(0).get("revision").longValue()).isEqualTo(2);
            assertThat(inbox.snapshot(session).get(0).message()).isEqualTo(message);

            connection.send(request("discard", "session/input/discard",
                    "{\"sessionId\":\"session-input-projection\",\"inputId\":\"input-projection\","
                            + "\"expectedRevision\":2}"));
            JsonNode discarded = connection.response("discard").get("result");
            assertThat(discarded.get("outcome").stringValue()).isEqualTo("APPLIED");
            assertThat(discarded.get("current").get(0).get("status").stringValue()).isEqualTo("DISCARDED");
            assertThat(inbox.snapshot(session).get(0).message()).isEqualTo(message);
            connection.send(request("after", "session/input/list", "{\"sessionId\":\"session-input-projection\"}"));
            assertThat(connection.response("after").get("result").get("items").size()).isZero();
        }
    }

    private static CodeProductHost retainedInputProjectionHost(SessionInputInbox inbox, boolean unrelatedFailure) {
        return new CodeProductHost() {
            @Override
            public CodeTask open(CodeTaskRequest request) {
                throw new AssertionError("Session input projections must not open a task");
            }

            @Override
            public Optional<SessionInputInbox> sessionInputInbox() {
                return Optional.of(inbox);
            }

            @Override
            public Optional<CodeSessionInputPrompt> sessionInputPrompt(SessionId sessionId, MessageId inputId) {
                if (unrelatedFailure) {
                    throw new UnsupportedOperationException("Unrelated host failure");
                }
                return CodeProductHost.super.sessionInputPrompt(sessionId, inputId);
            }
        };
    }

    private static void initializeRetainedInputProjection(Connection connection) throws Exception {
        connection.send(request("init", "initialize", "{\"protocolVersion\":\"2\","
                + "\"clientVersion\":\"retained-input-projection\",\"capabilities\":{" + capabilities() + "}}"));
        assertThat(connection.response("init").get("result").get("capabilities").get("sessionInputs").booleanValue())
                .isTrue();
        connection.event("initialized");
    }

    @Test
    @Timeout(30)
    void projectsTheRetainedProductPromptInsteadOfInternalResolvedContext() throws Exception {
        SessionId sessionId = SessionId.of("session-product-input-preview");
        RunId runId = RunId.of("run-product-input-preview");
        MessageId inputId = MessageId.of("message-product-input-preview");
        InMemorySessionInputInbox inbox = new InMemorySessionInputInbox();
        inbox.offer(sessionId, runId, SessionInputPlacement.STEERING,
                AgentMessage.user(inputId,
                        "Visible guidance\n<compileflow_task_brief>internal context</compileflow_task_brief>"));
        AppProtocol.ProductPromptSubmission retained = new AppProtocol.ProductPromptSubmission(1,
                List.of(
                        new AppProtocol.ProductPromptPart(AppProtocol.ProductPromptPartKind.TEXT, "Visible guidance", "",
                                "", "", Map.of())), List.of(), Map.of());
        CodeProductHost host = new CodeProductHost() {
            @Override
            public CodeTask open(CodeTaskRequest request) {
                throw new AssertionError("Session input reads must not open a task");
            }

            @Override
            public Optional<SessionInputInbox> sessionInputInbox() {
                return Optional.of(inbox);
            }

            @Override
            public Optional<CodeSessionInputPrompt> sessionInputPrompt(SessionId exactSessionId, MessageId exactInputId) {
                assertThat(exactSessionId).isEqualTo(sessionId);
                assertThat(exactInputId).isEqualTo(inputId);
                return Optional.of(new CodeSessionInputPrompt(retained, true));
            }
        };
        LongoAppServer server = new LongoAppServer("product-input-preview-runtime", host);

        try (Connection connection = new Connection(server)) {
            connection.send(
                    request("init", "initialize",
                            "{\"protocolVersion\":\"2\",\"clientVersion\":\"product-input-preview\","
                            + "\"capabilities\":{" + capabilities() + "}}"));
            connection.response("init");
            connection.event("initialized");
            connection.send(
                    request("inputs", "session/input/list", "{\"sessionId\":\"session-product-input-preview\"}"));

            assertThat(connection
                .response("inputs")
                .get("result")
                .get("items")
                .get(0)
                .get("preview")
                .stringValue())
                .isEqualTo("Visible guidance")
                .doesNotContain("compileflow_task_brief");
        }
    }

    @Test
    @Timeout(30)
    void distinguishesExactMetadataWhenReconcilingCommittedTaskInput() throws Exception {
        SessionId sessionId = SessionId.of("session-exact-task-metadata");
        RunId runId = RunId.of("run-exact-task-metadata");
        MessageId inputId = MessageId.of("message-exact-task-metadata");
        String text = "Keep the exact task metadata.";
        var prompt = new AppProtocol.ProductPromptSubmission(1,
                List.of(new AppProtocol.ProductPromptPart(AppProtocol.ProductPromptPartKind.TEXT,
                        text, "", "", "", Map.of())), List.of(), Map.of());
        var original = new AppProtocol.RunStartParams(prompt, inputId.value(), sessionId.value(),
                AppProtocol.RunIntent.NORMAL, AppProtocol.RunApprovalPolicy.REQUEST_APPROVAL,
                AppProtocol.RunCollaborationMode.DEFAULT, "", Map.of("client", String.valueOf((char) 0xd800)));
        AgentMessage committed = AppServerRuntime.initialUserMessage(
                new CodePromptResolution(text, Map.of()), inputId, original);
        CodeProductHost host = new CodeProductHost() {
            @Override
            public CodeTask open(CodeTaskRequest request) {
                throw new AssertionError("Committed task identity must not open another task");
            }

            @Override
            public Optional<CodeSessionInputOccurrence> committedSessionInput(SessionId selectedSession,
                    MessageId selectedInput) {
                assertThat(selectedSession).isEqualTo(sessionId);
                assertThat(selectedInput).isEqualTo(inputId);
                return Optional.of(new CodeSessionInputOccurrence(runId, committed));
            }
        };
        String params = "{\"prompt\":" + promptJson(text) + ",\"inputId\":\"" + inputId.value()
                + "\",\"sessionId\":\"" + sessionId.value()
                + "\",\"intent\":\"NORMAL\",\"approvalPolicy\":\"REQUEST_APPROVAL\","
                + "\"collaborationMode\":\"DEFAULT\",\"modelProfileId\":\"\",\"metadata\":{\"client\":\"%s\"}}";
        var changed = ProtocolJson.params(
                ProtocolJson.request(
                        request("probe", "run/start", params.formatted("\\ud801")).getBytes(StandardCharsets.UTF_8)),
                AppProtocol.RunStartParams.class);
        assertThat(changed.metadata()).containsEntry("client", String.valueOf((char) 0xd801));
        assertThat(changed).isNotEqualTo(original);
        try (Connection connection = new Connection(new LongoAppServer("exact-metadata-runtime", host))) {
            connection.send(request("init", "initialize", "{\"protocolVersion\":\"2\",\"clientVersion\":\"exact-metadata\","
                    + "\"capabilities\":{" + capabilities() + "}}"));
            connection.response("init");
            connection.event("initialized");
            connection.send(request("original-retry", "run/start", params.formatted("\\ud800")));
            assertThat(connection.response("original-retry").get("result").get("outcome").stringValue())
                    .isEqualTo("ALREADY_COMMITTED");
            connection.send(request("changed-retry", "run/start", params.formatted("\\ud801")));
            JsonNode response = connection.response("changed-retry");
            assertThat(response.has("error")).isTrue();
            assertThat(response.get("error").get("data").get("reasonCode").stringValue())
                    .isEqualTo("protocol.task-input-id-reused");
        }
    }

    @Test
    @Timeout(30)
    void projectsSupplementarySessionInputWithinThePreviewBound() throws Exception {
        SessionId sessionId = SessionId.of("session-supplementary-input");
        RunId runId = RunId.of("run-supplementary-input");
        String content = "\uD83D\uDE00".repeat(3_000);
        AgentMessage message = AgentMessage.user(MessageId.of("message-supplementary-input"), content);
        InMemorySessionInputInbox inbox = new InMemorySessionInputInbox();
        inbox.offer(sessionId, runId, SessionInputPlacement.FOLLOW_UP, message);
        inbox.settleRun(sessionId, runId, RunTermination.CANCELLED);
        assertThat(inbox.snapshot(sessionId)).hasSize(1);
        CodeProductHost host = new CodeProductHost() {
            @Override
            public CodeTask open(CodeTaskRequest request) {
                throw new AssertionError("Session input projection must not open a task");
            }

            @Override
            public Optional<SessionInputInbox> sessionInputInbox() {
                return Optional.of(inbox);
            }
        };
        try (Connection connection = new Connection(new LongoAppServer("supplementary-input-runtime", host))) {
            connection.send(request("init", "initialize", "{\"protocolVersion\":\"2\",\"clientVersion\":\"supplementary-input\","
                    + "\"capabilities\":{" + capabilities() + "}}"));
            connection.response("init");
            connection.event("initialized");
            connection.send(request("inputs", "session/input/list", "{\"sessionId\":\"" + sessionId.value() + "\"}"));
            JsonNode response = connection.response("inputs");
            assertThat(response.has("result")).isTrue();
            JsonNode item = response.get("result").get("items").get(0);
            String preview = item.get("preview").stringValue();
            assertThat(preview).isNotEmpty();
            assertThat(preview.length()).isLessThanOrEqualTo(4_096);
            assertThat(preview.codePoints().allMatch(codePoint -> codePoint == 0x1f600)).isTrue();
            assertThat(item.get("previewTruncated").booleanValue()).isTrue();
            assertThat(item.get("unsafeCharactersReplaced").booleanValue()).isFalse();
            assertThat(inbox.snapshot(sessionId).get(0).message().requireTextOnly()).isEqualTo(content);
        }
    }

    @Test
    @Timeout(30)
    void preservesSupplementaryCharactersWhenSeedingTheTaskBrief() throws Exception {
        String content = new String(Character.toChars(0x1f600)).repeat(4_097);
        AtomicReference<AppProtocol.TaskBriefUpdateParams> seed = new AtomicReference<>();
        TaskBriefStore briefs = new TaskBriefStore() {
            @Override
            public AppProtocol.TaskBriefReadResult read(String sessionId) {
                return new AppProtocol.TaskBriefReadResult(sessionId, 0, "", List.of(), List.of(), "");
            }

            @Override
            public AppProtocol.TaskBriefUpdateResult update(AppProtocol.TaskBriefUpdateParams update) {
                throw new AssertionError("Starting a task must seed rather than replace its brief");
            }

            @Override
            public AppProtocol.TaskBriefReadResult ensure(String sessionId, String objective) {
                AppProtocol.TaskBriefUpdateParams validated =
                        new AppProtocol.TaskBriefUpdateParams(sessionId, 0, objective, List.of(), List.of());
                seed.set(validated);
                return new AppProtocol.TaskBriefReadResult(sessionId, 1, validated.objective(), List.of(), List.of(),
                        "2026-10-26T00:00:00Z");
            }
        };
        CodeProductHost host = new CodeProductHost() {
            @Override
            public Optional<TaskBriefStore> taskBriefStore() {
                return Optional.of(briefs);
            }

            @Override
            public CodeTask open(CodeTaskRequest request) {
                return task(new ScriptedModel("supplementary-task-brief")
                        .enqueue(finalTurn("brief-answer", "done")), request.approvals());
            }
        };
        LongoAppServer server = new LongoAppServer("supplementary-task-brief-runtime", host);

        try (Connection connection = new Connection(server)) {
            connection.send(request("init", "initialize",
                    "{\"protocolVersion\":\"2\",\"clientVersion\":\"supplementary-task-brief\","
                    + "\"capabilities\":{" + capabilities() + "}}"));
            connection.response("init");
            connection.event("initialized");
            connection.send(request("start", "run/start", "{\"prompt\":" + promptJson(content) + ","
                    + "\"inputId\":\"message-supplementary-brief\",\"sessionId\":\"session-supplementary-brief\","
                    + "\"intent\":\"NORMAL\",\"approvalPolicy\":\"REQUEST_APPROVAL\","
                    + "\"collaborationMode\":\"DEFAULT\",\"modelProfileId\":\"\",\"metadata\":{}}"));

            assertThat(connection.response("start").has("result")).isTrue();
            connection.event("run/completed", 1);
            assertThat(seed.get()).isNotNull();
            String objective = seed.get().objective();
            assertThat(objective.length()).isLessThanOrEqualTo(8_192);
            assertThat(objective).endsWith("…");
            assertThat(objective.substring(0, objective.length() - 1).codePoints()
                    .allMatch(codePoint -> codePoint == 0x1f600)).isTrue();
        }
    }

    @Test
    @Timeout(30)
    void checksTheCustomHostRunPolicyBeforeResolvingOrPreparingEveryMode() throws Exception {
        for (CodeApprovalPolicy approvalPolicy : CodeApprovalPolicy.values()) {
            for (CodeCollaborationMode collaborationMode : CodeCollaborationMode.values()) {
                AtomicReference<CodeApprovalPolicy> observedPolicy = new AtomicReference<>();
                AtomicReference<CodeCollaborationMode> observedMode = new AtomicReference<>();
                CodeProductHost host = new CodeProductHost() {
                    @Override
                    public void requireRunPolicy(CodeApprovalPolicy policy, CodeCollaborationMode mode) {
                        observedPolicy.set(policy);
                        observedMode.set(mode);
                        throw new IllegalStateException("Custom Host rejected run admission");
                    }

                    @Override
                    public CodePromptResolution resolvePrompt(AppProtocol.ProductPromptSubmission submission,
                            String targetSessionId) {
                        throw new AssertionError("A denied task must not resolve prompt context");
                    }

                    @Override
                    public void prepareSession(SessionId sessionId, CodeRunIntent intent, String modelProfileId) {
                        throw new AssertionError("A denied task must not prepare a Session");
                    }

                    @Override
                    public CodeTask open(CodeTaskRequest request) {
                        throw new AssertionError("A denied task must not open");
                    }

                    @Override
                    public Set<CodeProductCapability> capabilities() {
                        return Set.of(CodeProductCapability.PLAN_RUNS);
                    }
                };
                try (Connection connection = new Connection(new LongoAppServer("custom-host-policy", host))) {
                    connection.send(request("init", "initialize", "{\"protocolVersion\":\"2\","
                            + "\"clientVersion\":\"custom-host-policy\",\"capabilities\":{" + capabilities() + "}}"));
                    connection.response("init");
                    connection.event("initialized");
                    connection.send(request("start", "run/start", JSON.writeValueAsString(Map.of(
                            "prompt", JSON.readTree(promptJson("Inspect the workspace")),
                            "inputId", "custom-denied-input", "sessionId", "custom-denied-session", "intent", "NORMAL",
                            "approvalPolicy", approvalPolicy.name(), "collaborationMode", collaborationMode.name(),
                            "modelProfileId", "", "metadata", Map.of()))));
                    JsonNode rejection = connection.response("start").get("error");
                    assertThat(rejection).isNotNull();
                    assertThat(rejection.get("code").intValue()).isEqualTo(-32002);
                    assertThat(observedPolicy.get()).isEqualTo(approvalPolicy);
                    assertThat(observedMode.get()).isEqualTo(collaborationMode);
                }
            }
        }
    }

    @ParameterizedTest
    @CsvSource({"DEFAULT, SINGLE", "PLAN, SINGLE", "DEFAULT, DOUBLE", "PLAN, DOUBLE"})
    @Timeout(30)
    void legacyHostPolicyHooksRequireMigrationBeforeAdmission(String mode, String signature) throws Exception {
        AtomicInteger legacyCalls = new AtomicInteger();
        AtomicInteger resolutions = new AtomicInteger();
        AtomicInteger preparations = new AtomicInteger();
        AtomicInteger opens = new AtomicInteger();
        class LegacyHost implements CodeProductHost {
            @Override
            public CodePromptResolution resolvePrompt(AppProtocol.ProductPromptSubmission submission, String sessionId) {
                resolutions.incrementAndGet();
                throw new IllegalStateException("Prompt resolution must follow policy migration");
            }

            @Override
            public void prepareSession(SessionId sessionId, CodeRunIntent intent, String modelProfileId) {
                preparations.incrementAndGet();
                throw new IllegalStateException("Session preparation must follow policy migration");
            }

            @Override
            public CodeTask open(CodeTaskRequest request) {
                opens.incrementAndGet();
                throw new IllegalStateException("Task opening must follow policy migration");
            }

            @Override
            public Set<CodeProductCapability> capabilities() {
                return Set.of(CodeProductCapability.PLAN_RUNS);
            }
        }
        // No @Override: these retain the public signatures of Hosts compiled against the old API.
        CodeProductHost host = signature.equals("SINGLE") ? new LegacyHost() {
            public void requireRunApprovalPolicy(CodeApprovalPolicy policy) {
                legacyCalls.incrementAndGet();
                throw new AssertionError("The migration check must not invoke a legacy hook");
            }
        } : new LegacyHost() {
            public void requireRunApprovalPolicy(CodeApprovalPolicy policy, CodeCollaborationMode collaborationMode) {
                legacyCalls.incrementAndGet();
                throw new AssertionError("The migration check must not invoke a legacy hook");
            }
        };
        try (Connection connection = new Connection(new LongoAppServer("legacy-host-policy", host))) {
            connection.send(request("init", "initialize", "{\"protocolVersion\":\"2\","
                    + "\"clientVersion\":\"legacy-host-policy\",\"capabilities\":{" + capabilities() + "}}"));
            connection.response("init");
            connection.event("initialized");
            connection.send(request("start", "run/start", JSON.writeValueAsString(Map.of(
                    "prompt", JSON.readTree(promptJson("Inspect the workspace")), "inputId", "legacy-input",
                    "sessionId", "legacy-session", "intent", "NORMAL", "approvalPolicy", "FULL_ACCESS",
                    "collaborationMode", mode, "modelProfileId", "", "metadata", Map.of()))));
            JsonNode rejection = connection.response("start").get("error");
            assertThat(rejection).isNotNull();
            assertThat(rejection.get("code").intValue()).isEqualTo(-32002);
            assertThat(rejection.get("message").stringValue())
                .contains("remove requireRunApprovalPolicy", "requireRunPolicy(approvalPolicy, collaborationMode)");
            assertThat(legacyCalls).hasValue(0);
            assertThat(resolutions).hasValue(0);
            assertThat(preparations).hasValue(0);
            assertThat(opens).hasValue(0);
        }
    }

    @Test
    @Timeout(30)
    void reconcilesAnExactlyCommittedTaskIdentityWithoutOpeningOrRerunning() throws Exception {
        SessionId sessionId = SessionId.of("session-committed-task");
        RunId runId = RunId.of("run-committed-task");
        MessageId inputId = MessageId.of("msg-committed-task");
        AppProtocol.RunStartParams committedParams = new AppProtocol.RunStartParams(new AppProtocol.ProductPromptSubmission(1,
                        List.of(
                                new AppProtocol.ProductPromptPart(AppProtocol.ProductPromptPartKind.TEXT,
                                        "Do the exact committed task.", "", "", "", Map.of())), List.of(), Map.of()),
                inputId.value(), sessionId.value(), AppProtocol.RunIntent.NORMAL,
                AppProtocol.RunApprovalPolicy.REQUEST_APPROVAL, AppProtocol.RunCollaborationMode.DEFAULT, "", Map.of());
        AgentMessage committed = AppServerRuntime.initialUserMessage(new CodePromptResolution("Do the exact "
                        + "committed task.", Map.of()), inputId, committedParams);
        assertThat(committed.metadata())
            .containsEntry("compileflow.product.task.intent", "NORMAL")
            .containsEntry("compileflow.product.task.model-profile", "");
        AppProtocol.RunStartParams automaticRecoveryParams = new AppProtocol.RunStartParams(committedParams.prompt(),
                inputId.value(), sessionId.value(), AppProtocol.RunIntent.RECOVERY,
                AppProtocol.RunApprovalPolicy.REQUEST_APPROVAL, AppProtocol.RunCollaborationMode.DEFAULT, "",
                Map.of("transition", "safe-recovery"));
        AgentMessage automaticRecovery = AppServerRuntime.initialUserMessage(new CodePromptResolution("Resume safely.",
                        Map.of()), MessageId.of("msg-auto-recovery"), automaticRecoveryParams);
        assertThat(automaticRecovery.metadata()).containsEntry(AppProtocol.AUTOMATIC_RECOVERY_CONTROL_METADATA, "true");
        AtomicBoolean opened = new AtomicBoolean();
        AtomicBoolean prepared = new AtomicBoolean();
        AtomicBoolean resolved = new AtomicBoolean();
        CodeProductHost host = new CodeProductHost() {
            // Committed reconciliation must precede even a legacy-hook migration failure.
            public void requireRunApprovalPolicy(CodeApprovalPolicy policy) {
                throw new AssertionError("Committed task reconciliation must not invoke a legacy hook");
            }

            @Override
            public void requireRunPolicy(CodeApprovalPolicy policy, CodeCollaborationMode mode) {
                throw new AssertionError("Committed task reconciliation must not require a new execution backend");
            }

            @Override
            public CodePromptResolution resolvePrompt(AppProtocol.ProductPromptSubmission submission,
                    String targetSessionId) {
                resolved.set(true);
                throw new AssertionError("Committed task reconciliation must not resolve dynamic prompt context");
            }

            @Override
            public void prepareSession(SessionId requestedSessionId, CodeRunIntent intent, String modelProfileId) {
                prepared.set(true);
                throw new AssertionError("Committed task reconciliation must not prepare a new run");
            }

            @Override
            public CodeTask open(CodeTaskRequest request) {
                opened.set(true);
                throw new AssertionError("Committed task reconciliation must not open a task");
            }

            @Override
            public Optional<CodeSessionInputOccurrence> committedSessionInput(SessionId requestedSessionId,
                    MessageId requestedInputId) {
                if (requestedSessionId.equals(sessionId) && requestedInputId.equals(inputId)) {
                    return Optional.of(new CodeSessionInputOccurrence(runId, committed));
                }
                return Optional.empty();
            }

            @Override
            public Set<CodeProductCapability> capabilities() {
                return Set.of();
            }
        };
        LongoAppServer server = new LongoAppServer("committed-task-runtime", host);

        try (Connection connection = new Connection(server)) {
            connection.send(
                    request("init", "initialize",
                            "{\"protocolVersion\":\"2\"," + "\"clientVersion\":\"committed-task\","
                            + "\"capabilities\":{" + capabilities() + "}}"));
            connection.response("init");
            connection.event("initialized");

            connection.send(
                    request("retry", "run/start",
                            "{\"prompt\":" + promptJson(committed.requireTextOnly()) + "," + "\"inputId\":\""
                            + inputId.value() + "\"," + "\"sessionId\":\"" + sessionId.value() + "\","
                            + "\"intent\":\"NORMAL\",\"approvalPolicy\":\"REQUEST_APPROVAL\",\"collaborationMode\":\"DEFAULT\",\"modelProfileId\":\"\","
                            + "\"metadata\":{}}"));
            JsonNode reconciled = connection.response("retry").get("result");
            assertThat(reconciled.get("runId").stringValue()).isEqualTo(runId.value());
            assertThat(reconciled.get("inputId").stringValue()).isEqualTo(inputId.value());
            assertThat(reconciled.get("outcome").stringValue()).isEqualTo("ALREADY_COMMITTED");
            assertThat(opened).isFalse();
            assertThat(prepared).isFalse();
            assertThat(resolved).isFalse();

            connection.send(
                    request("conflict", "run/start",
                            "{\"prompt\":" + promptJson("Different task content") + "," + "\"inputId\":\""
                            + inputId.value() + "\"," + "\"sessionId\":\"" + sessionId.value() + "\","
                            + "\"intent\":\"NORMAL\",\"approvalPolicy\":\"REQUEST_APPROVAL\",\"collaborationMode\":\"DEFAULT\",\"modelProfileId\":\"\","
                            + "\"metadata\":{}}"));
            assertThat(connection.response("conflict").get("error").get("data").get("reasonCode").stringValue())
                .isEqualTo("protocol.task-input-id-reused");
            assertThat(opened).isFalse();

            connection.send(
                    request("model-conflict", "run/start",
                            "{\"prompt\":" + promptJson(committed.requireTextOnly()) + "," + "\"inputId\":\""
                            + inputId.value() + "\"," + "\"sessionId\":\"" + sessionId.value() + "\","
                            + "\"intent\":\"NORMAL\",\"approvalPolicy\":\"REQUEST_APPROVAL\",\"collaborationMode\":\"DEFAULT\",\"modelProfileId\":\"profile-pro\","
                            + "\"metadata\":{}}"));
            assertThat(connection
                .response("model-conflict")
                .get("error")
                .get("data")
                .get("reasonCode")
                .stringValue())
                .isEqualTo("protocol.task-input-id-reused");
            assertThat(opened).isFalse();

            connection.send(
                    request("metadata-conflict", "run/start",
                            "{\"prompt\":" + promptJson(committed.requireTextOnly()) + "," + "\"inputId\":\""
                            + inputId.value() + "\"," + "\"sessionId\":\"" + sessionId.value() + "\","
                            + "\"intent\":\"NORMAL\",\"approvalPolicy\":\"REQUEST_APPROVAL\",\"collaborationMode\":\"DEFAULT\",\"modelProfileId\":\"\","
                            + "\"metadata\":{\"client\":\"changed\"}}"));
            assertThat(connection
                .response("metadata-conflict")
                .get("error")
                .get("data")
                .get("reasonCode")
                .stringValue())
                .isEqualTo("protocol.task-input-id-reused");
            assertThat(opened).isFalse();
        }
    }

    @Test
    @Timeout(30)
    void stagesReadsAndDeletesProductArtifactsWithoutOpeningATask() throws Exception {
        AtomicBoolean opened = new AtomicBoolean();
        byte[] payload = "large paste".getBytes(StandardCharsets.UTF_8);
        String digest = sha256(payload);
        String uploadId = "product-upload:" + "a".repeat(32);
        String artifactId = "product-artifact:" + "b".repeat(32);
        String artifactUri = "product-artifact://" + "b".repeat(32);
        AtomicBoolean deleted = new AtomicBoolean();
        ProductArtifactStore artifacts = new ProductArtifactStore() {
            @Override
            public AppProtocol.ProductArtifactStageResult stage(AppProtocol.ProductArtifactStageParams params) {
                assertThat(params.uploadId()).isEmpty();
                assertThat(params.sha256()).isEqualTo(digest);
                assertThat(Base64.getDecoder().decode(params.data())).isEqualTo(payload);
                return new AppProtocol.ProductArtifactStageResult(uploadId, payload.length, true, artifactId,
                        artifactUri, "2026-08-17T00:00:00Z", "large paste");
            }

            @Override
            public Optional<AppProtocol.ProductArtifactPageResult> read(AppProtocol.ProductArtifactReadParams params) {
                if (deleted.get() || !params.uri().equals(artifactUri)) {
                    return Optional.empty();
                }
                return Optional.of(
                        new AppProtocol.ProductArtifactPageResult(artifactUri, digest, payload.length, 0,
                                Base64.getEncoder().encodeToString(payload), true, "2026-08-17T00:00:00Z"));
            }

            @Override
            public AppProtocol.ProductArtifactDeleteResult delete(AppProtocol.ProductArtifactDeleteParams params) {
                return new AppProtocol.ProductArtifactDeleteResult(params.uri(), deleted.compareAndSet(false, true));
            }
        };
        CodeProductHost host = new CodeProductHost() {
            @Override
            public CodeTask open(CodeTaskRequest request) {
                opened.set(true);
                throw new AssertionError("Product artifact methods must not open a task");
            }

            @Override
            public Optional<ProductArtifactStore> productArtifactStore() {
                return Optional.of(artifacts);
            }
        };
        LongoAppServer server = new LongoAppServer("product-artifact-runtime", host);

        try (Connection connection = new Connection(server)) {
            connection.send(
                    request("init", "initialize",
                            "{\"protocolVersion\":\"2\"," + "\"clientVersion\":\"product-artifact\","
                            + "\"capabilities\":{" + capabilities() + "}}"));
            JsonNode initialized = connection.response("init").get("result").get("capabilities");
            assertThat(initialized.get("productArtifacts").booleanValue()).isTrue();
            assertThat(initialized.get("maxProductArtifactBytes").intValue()).isEqualTo(
                    AppProtocolLimits.MAX_PRODUCT_ARTIFACT_BYTES);
            assertThat(initialized.get("maxProductArtifactChunkBytes").intValue())
                .isEqualTo(AppProtocolLimits.MAX_PRODUCT_ARTIFACT_CHUNK_BYTES);
            connection.event("initialized");

            connection.send(
                    request("stage", "product/artifact/stage",
                            "{\"uploadId\":\"\",\"kind\":\"pasted-text\"," + "\"scope\":\"DRAFT\",\"sessionId\":\"\","
                            + "\"label\":\"large paste\"," + "\"mediaType\":\"text/plain\"," + "\"totalBytes\":"
                            + payload.length + "," + "\"sha256\":\"" + digest + "\"," + "\"offset\":0,\"data\":\""
                            + Base64.getEncoder().encodeToString(payload) + "\"}"));
            JsonNode staged = connection.response("stage").get("result");
            assertThat(staged.get("complete").booleanValue()).isTrue();
            assertThat(staged.get("artifactUri").stringValue()).isEqualTo(artifactUri);

            connection.send(
                    request("read", "product/artifact/read",
                            "{\"uri\":\"" + artifactUri + "\",\"offset\":0,\"maxBytes\":64}"));
            JsonNode page = connection.response("read").get("result");
            assertThat(Base64.getDecoder().decode(page.get("data").stringValue())).isEqualTo(payload);

            connection.send(request("delete", "product/artifact/delete", "{\"uri\":\"" + artifactUri + "\"}"));
            assertThat(connection.response("delete").get("result").get("deleted").booleanValue()).isTrue();
            assertThat(opened).isFalse();
        }
    }

    @Test
    @Timeout(30)
    void listsBoundedSessionsBeforeOpeningAProviderTask() throws Exception {
        AtomicBoolean opened = new AtomicBoolean();
        AtomicBoolean archived = new AtomicBoolean();
        AtomicReference<String> recentTitle = new AtomicReference<>("Fix the strict protocol");
        CodeProductHost host = new CodeProductHost() {
            @Override
            public CodeTask open(CodeTaskRequest request) {
                opened.set(true);
                throw new AssertionError("session/list must not open a task");
            }

            private List<CodeSessionSummary> summaries(int limit) {
                assertThat(limit).isEqualTo(2);
                return List.of(new CodeSessionSummary(SessionId.of(
                                        "recent-session"), recentTitle.get(), Instant.parse("2026-08-09T11:00:00Z"), 4,
                                "deepseek", "deepseek-v4-pro", "max", 131_072, CodeSessionCompletion.COMPLETED,
                                CodeSessionContinuation.NORMAL,
                                Optional.of(SessionId.of(
                                        "older-session")), 2, CodeTaskOutcome.UNAVAILABLE,
                                CodeExecutionEnvironmentKind.LOCAL),
                        new CodeSessionSummary(SessionId.of(
                                        "older-session"), "Inspect the workspace", Instant.parse("2026-08-09T10:00:00Z"),
                                2, "deepseek", "deepseek-v4-pro", "max", 131_072, CodeSessionCompletion.COMPLETED,
                                CodeSessionContinuation.NORMAL, Optional.empty(), 0,
                                CodeTaskOutcome.UNAVAILABLE, CodeExecutionEnvironmentKind.LOCAL));
            }

            @Override
            public CodeSessionListPage sessions(CodeSessionListQuery query) {
                assertThat(query.limit()).isEqualTo(2);
                if (query.archived() != archived.get()) {
                    return new CodeSessionListPage(List.of(), "", 0);
                }
                if (query.cursor().isEmpty()) {
                    return new CodeSessionListPage(summaries(query.limit()), "page-2", 3);
                }
                assertThat(query.cursor()).isEqualTo("page-2");
                CodeSessionSummary oldest = new CodeSessionSummary(SessionId.of(
                                "oldest-session"), "Review the model route", Instant.parse("2026-08-09T09:00:00Z"), 1,
                        "deepseek", "deepseek-v4-flash", "high", 65_536, CodeSessionCompletion.COMPLETED,
                        CodeSessionContinuation.NORMAL, Optional.empty(), 0, CodeTaskOutcome.UNAVAILABLE,
                        CodeExecutionEnvironmentKind.LOCAL);
                return new CodeSessionListPage(List.of(oldest), "", 3);
            }

            @Override
            public List<CodeProjectSummary> projects(int projectLimit, int sessionLimit) {
                assertThat(projectLimit).isEqualTo(2);
                assertThat(sessionLimit).isEqualTo(1);
                return List.of(new CodeProjectSummary("/work/current", "current", Instant.parse("2026-08-09T11:00:00Z"),
                                summaries(2).subList(0, 1)),
                        new CodeProjectSummary("/work/other", "other", Instant.parse("2026-08-08T11:00:00Z"), List.of()));
            }

            @Override
            public CodeProjectTaskSearchResult searchProjectTasks(CodeProjectTaskSearchQuery query) {
                assertThat(query.query()).isEqualTo("protocol");
                assertThat(query.limit()).isEqualTo(10);
                assertThat(query.archived()).isFalse();
                return new CodeProjectTaskSearchResult(List.of(
                                new CodeProjectTaskMatch("/work/current", "current", summaries(2).get(0))), 1, false);
            }

            @Override
            public Set<CodeProductCapability> capabilities() {
                return Set.of(CodeProductCapability.PROJECT_CATALOG, CodeProductCapability.SESSION_RENAME,
                        CodeProductCapability.SESSION_ARCHIVE, CodeProductCapability.SESSION_DELETE,
                        CodeProductCapability.SESSION_LINEAGE);
            }

            @Override
            public Optional<CodeSessionSummary> renameSession(SessionId sessionId, String title) {
                assertThat(sessionId.value()).isEqualTo("recent-session");
                recentTitle.set(title.replaceAll("\\s+", " ").trim());
                return Optional.of(summaries(2).get(0));
            }

            @Override
            public boolean archiveSession(SessionId sessionId, boolean value) {
                if (!sessionId.value().equals("recent-session")) {
                    return false;
                }
                archived.set(value);
                return true;
            }

            @Override
            public SessionDeletionOutcome deleteSession(SessionId sessionId) {
                return new SessionDeletionOutcome(sessionId.value().equals("recent-session"), false);
            }

            @Override
            public Optional<CodeSessionLineage> sessionLineage(SessionId sessionId, int limit) {
                assertThat(limit).isEqualTo(512);
                if (sessionId.value().equals("missing-session")) {
                    return Optional.empty();
                }
                CodeSessionSummary root = summaries(2).get(1);
                CodeSessionSummary branch = summaries(2).get(0);
                return Optional.of(new CodeSessionLineage(sessionId, root.sessionId(), 2, false, List.of(root, branch)));
            }
        };
        LongoAppServer server = new LongoAppServer("session-list-runtime", host);

        try (Connection connection = new Connection(server)) {
            connection.send(
                    request("init", "initialize",
                            "{\"protocolVersion\":\"2\"," + "\"clientVersion\":\"session-list\"," + "\"capabilities\":{" + capabilities() + "}}"));
            JsonNode initialized = connection.response("init");
            assertThat(initialized.get("result").get("capabilities").get("sessionList").booleanValue()).isTrue();
            assertThat(initialized.get("result").get("capabilities").get("projectCatalog").booleanValue()).isTrue();
            assertThat(initialized.get("result").get("capabilities").get("sessionRename").booleanValue()).isTrue();
            assertThat(initialized.get("result").get("capabilities").get("sessionArchive").booleanValue()).isTrue();
            assertThat(initialized.get("result").get("capabilities").get("sessionDelete").booleanValue()).isTrue();
            assertThat(initialized.get("result").get("capabilities").get("sessionFork").booleanValue()).isFalse();
            assertThat(initialized.get("result").get("capabilities").get("sessionLineage").booleanValue()).isTrue();
            assertThat(initialized.get("result").get("capabilities").get("maxSessionListEntries").intValue()).isEqualTo(
                    100);
            assertThat(initialized.get("result").get("capabilities").get("maxSessionLineageEntries").intValue()).isEqualTo(
                    512);
            connection.event("initialized");

            connection.send(request("projects", "project/list", "{\"projectLimit\":2,\"sessionLimit\":1}"));
            JsonNode projects = connection.response("projects").get("result").get("projects");
            assertThat(projects).hasSize(2);
            assertThat(projects.get(0).get("workspacePath").stringValue()).isEqualTo("/work/current");
            assertThat(projects.get(0).get("sessions")).hasSize(1);
            assertThat(projects.get(1).get("workspacePath").stringValue()).isEqualTo("/work/other");
            assertThat(opened).isFalse();

            connection.send(
                    request("task-search", "project/taskSearch",
                            "{\"query\":\"Protocol\",\"limit\":10,\"archived\":false}"));
            connection.send(request("scoped-task-search", "project/taskSearch",
                    "{\"query\":\"Protocol\",\"limit\":10,\"archived\":false,\"workspacePath\":\"/work/current\"}"));
            JsonNode search = connection.response("task-search").get("result");
            assertThat(search.get("matches")).hasSize(1);
            assertThat(search.get("matches").get(0).get("workspacePath").stringValue()).isEqualTo("/work/current");
            assertThat(search.get("matches").get(0).get("session").get("sessionId").stringValue()).isEqualTo(
                    "recent-session");
            assertThat(search.get("totalMatches").intValue()).isEqualTo(1);
            JsonNode unsupportedScope = connection.response("scoped-task-search").get("error");
            assertThat(unsupportedScope.get("code").intValue()).isEqualTo(-32004);
            assertThat(unsupportedScope.get("message").stringValue()).isEqualTo("The host does not support workspace-scoped task search");
            assertThat(search.get("truncated").booleanValue()).isFalse();
            assertThat(opened).isFalse();

            connection.send(
                    request("sessions", "session/list", "{\"limit\":2,\"archived\":false," + "\"cursor\":\"\"}"));
            JsonNode result = connection.response("sessions").get("result");
            assertThat(result.get("sessions").size()).isEqualTo(2);
            assertThat(result.get("nextCursor").stringValue()).isEqualTo("page-2");
            assertThat(result.get("totalSessions").intValue()).isEqualTo(3);
            assertThat(result.get("sessions").get(0).get("sessionId").stringValue()).isEqualTo("recent-session");
            assertThat(result.get("sessions").get(0).get("messageCount").longValue()).isEqualTo(4);
            assertThat(result.get("sessions").get(0).get("provider").stringValue()).isEqualTo("deepseek");
            assertThat(result.get("sessions").get(0).get("model").stringValue()).isEqualTo("deepseek-v4-pro");
            assertThat(result.get("sessions").get(0).get("reasoningEffort").stringValue()).isEqualTo("max");
            assertThat(result.get("sessions").get(0).get("maxOutputTokens").intValue()).isEqualTo(131_072);
            assertThat(result.get("sessions").get(0).get("continuation").stringValue()).isEqualTo("NORMAL");
            assertThat(result.get("sessions").get(0).get("forkedFromSessionId").stringValue()).isEqualTo(
                    "older-session");
            assertThat(result.get("sessions").get(0).get("forkedFromVersion").longValue()).isEqualTo(2);
            assertThat(opened).isFalse();

            connection.send(
                    request("sessions-page-2", "session/list",
                            "{\"limit\":2,\"archived\":false," + "\"cursor\":\"page-2\"}"));
            JsonNode secondPage = connection.response("sessions-page-2").get("result");
            assertThat(secondPage.get("sessions")).hasSize(1);
            assertThat(secondPage.get("sessions").get(0).get("sessionId").stringValue()).isEqualTo("oldest-session");
            assertThat(secondPage.get("nextCursor").stringValue()).isEmpty();
            assertThat(secondPage.get("totalSessions").intValue()).isEqualTo(3);

            String archiveParams = "{\"sessionId\":\"recent-session\",\"archived\":true}";
            connection.send(request("archive", "session/archive", archiveParams));
            JsonNode archive = connection.response("archive").get("result");
            assertThat(archive.get("found").booleanValue()).isTrue();
            assertThat(archive.get("archived").booleanValue()).isTrue();
            connection.send(request("archived", "session/list", "{\"limit\":2,\"archived\":true," + "\"cursor\":\"\"}"));
            assertThat(connection.response("archived").get("result").get("sessions")).hasSize(2);
            String restoreParams = "{\"sessionId\":\"recent-session\",\"archived\":false}";
            connection.send(request("restore", "session/archive", restoreParams));
            assertThat(connection.response("restore").get("result").get("archived").booleanValue()).isFalse();

            connection.send(
                    request("rename", "session/rename",
                            "{\"sessionId\":\"recent-session\"," + "\"title\":\"Review restart recovery\"}"));
            JsonNode renamed = connection.response("rename").get("result");
            assertThat(renamed.get("renamed").booleanValue()).isTrue();
            assertThat(renamed.get("sessionId").stringValue()).isEqualTo("recent-session");
            assertThat(renamed.get("title").stringValue()).isEqualTo("Review restart recovery");
            assertThat(opened).isFalse();

            connection.send(request("delete", "session/delete", "{\"sessionId\":\"recent-session\"}"));
            JsonNode deleted = connection.response("delete").get("result");
            assertThat(deleted.get("deleted").booleanValue()).isTrue();
            assertThat(deleted.get("sessionId").stringValue()).isEqualTo("recent-session");
            assertThat(deleted.get("cleanupPending").booleanValue()).isFalse();

            connection.send(
                    request("lineage", "session/lineage", """
                            {"sessionId":"recent-session","limit":512}"""));
            JsonNode lineage = connection.response("lineage").get("result");
            assertThat(lineage.get("found").booleanValue()).isTrue();
            assertThat(lineage.get("selectedSessionId").stringValue()).isEqualTo("recent-session");
            assertThat(lineage.get("rootSessionId").stringValue()).isEqualTo("older-session");
            assertThat(lineage.get("totalSessions").intValue()).isEqualTo(2);
            assertThat(lineage.get("truncated").booleanValue()).isFalse();
            assertThat(lineage.get("sessions").get(0).get("sessionId").stringValue()).isEqualTo("older-session");
            assertThat(lineage.get("sessions").get(1).get("forkedFromSessionId").stringValue()).isEqualTo(
                    "older-session");

            connection.send(
                    request("missing-lineage", "session/lineage", """
                            {"sessionId":"missing-session","limit":512}"""));
            JsonNode missing = connection.response("missing-lineage").get("result");
            assertThat(missing.get("found").booleanValue()).isFalse();
            assertThat(missing.get("sessions")).isEmpty();

            connection.send(
                    request("invalid", "session/list", "{\"limit\":101,\"archived\":false," + "\"cursor\":\"\"}"));
            assertThat(connection.response("invalid").get("error").get("data").get("reasonCode").stringValue())
                .isEqualTo("protocol.invalid-params");

            connection.send(
                    request("invalid-lineage", "session/lineage", """
                            {"sessionId":"recent-session","limit":513}"""));
            assertThat(connection
                .response("invalid-lineage")
                .get("error")
                .get("data")
                .get("reasonCode")
                .stringValue())
                .isEqualTo("protocol.invalid-params");

            connection.send(request("stop", "runtime/shutdown", "{}"));
            connection.response("stop");
        }
    }

    @Test
    @Timeout(30)
    void searchesAndPreviewsWorkspaceReferencesWithoutOpeningAProviderTask() throws Exception {
        AtomicBoolean opened = new AtomicBoolean();
        AtomicBoolean searchSessionStopped = new AtomicBoolean();
        String identity = "workspace-ref:" + "a".repeat(64);
        String searchSessionId = "workspace-search:" + "b".repeat(32);
        CodeProductHost host = new CodeProductHost() {
            @Override
            public CodeTask open(CodeTaskRequest request) {
                opened.set(true);
                throw new AssertionError("workspace/reference/search must not open a task");
            }

            @Override
            public Set<CodeProductCapability> capabilities() {
                return Set.of(CodeProductCapability.WORKSPACE_REFERENCES, CodeProductCapability.WORKSPACE_FILE_PREVIEW);
            }

            @Override
            public AppProtocol.WorkspaceReferenceSearchResult searchWorkspaceReferences(
                    AppProtocol.WorkspaceReferenceSearchParams params) {
                assertThat(params.query()).isEqualTo("OrderService");
                assertThat(params.limit()).isEqualTo(20);
                return new AppProtocol.WorkspaceReferenceSearchResult(params.query(),
                        AppProtocol.WorkspaceCoverage.COMPLETE, 1, false, List.of(),
                        List.of(
                                new AppProtocol.WorkspaceReferenceCandidate(identity,
                                        AppProtocol.WorkspaceReferenceKind.FILE,
                                        "src/main/java/example/OrderService.java", "OrderService.java", 128)));
            }

            @Override
            public AppProtocol.WorkspaceReferenceSearchResult searchWorkspaceReferences(
                    AppProtocol.WorkspaceReferenceSearchSessionParams params) {
                assertThat(params.searchSessionId()).isEqualTo(searchSessionId);
                assertThat(params.query()).isEqualTo("Order");
                return new AppProtocol.WorkspaceReferenceSearchResult(params.query(),
                        AppProtocol.WorkspaceCoverage.COMPLETE, 1, false, List.of(),
                        List.of(
                                new AppProtocol.WorkspaceReferenceCandidate(identity,
                                        AppProtocol.WorkspaceReferenceKind.FILE,
                                        "src/main/java/example/OrderService.java", "OrderService.java", 128)));
            }

            @Override
            public AppProtocol.WorkspaceReferenceSearchSessionStopResult stopWorkspaceReferenceSearch(
                    AppProtocol.WorkspaceReferenceSearchSessionStopParams params) {
                assertThat(params.searchSessionId()).isEqualTo(searchSessionId);
                searchSessionStopped.set(true);
                return new AppProtocol.WorkspaceReferenceSearchSessionStopResult(params.searchSessionId(), true);
            }

            @Override
            public AppProtocol.WorkspaceFilePreviewResult previewWorkspaceFile(
                    AppProtocol.WorkspaceFilePreviewParams params) {
                assertThat(params.referenceId()).isEqualTo(identity);
                assertThat(params.path()).isEqualTo("src/main/java/example/OrderService.java");
                return new AppProtocol.WorkspaceFilePreviewResult(identity, params.path(), "b".repeat(64), 28, 1, 1, 1,
                        false, "final class OrderService {}");
            }

            @Override
            public AppProtocol.WorkspaceFilePreviewResult openWorkspaceFile(AppProtocol.WorkspaceFileOpenParams params) {
                assertThat(params.sessionId()).isEqualTo("selected-task");
                assertThat(params.path()).isEqualTo("/workspace/src/OrderService.java");
                return new AppProtocol.WorkspaceFilePreviewResult(identity, "src/OrderService.java", "b".repeat(64), 28,
                        2, 2, 3, true, "void submit() {}");
            }
        };
        LongoAppServer server = new LongoAppServer("workspace-reference-runtime", host);

        try (Connection connection = new Connection(server)) {
            connection.send(
                    request("init", "initialize",
                            "{\"protocolVersion\":\"2\"," + "\"clientVersion\":\"workspace-reference\","
                            + "\"capabilities\":{" + capabilities() + "}}"));
            JsonNode initialized = connection.response("init");
            assertThat(initialized.get("result").get("capabilities").get("workspaceReferences").booleanValue()).isTrue();
            assertThat(initialized.get("result").get("capabilities").get("workspaceFilePreview").booleanValue()).isTrue();
            assertThat(initialized.get("result").get("capabilities").get("maxWorkspaceReferenceResults").intValue()).isEqualTo(
                    100);
            connection.event("initialized");

            connection.send(
                    request("search", "workspace/reference/search",
                            "{\"sessionId\":\"\",\"query\":\"OrderService\"," + "\"kinds\":[\"FILE\",\"DIRECTORY\"]," + "\"limit\":20}"));
            JsonNode searchResponse = connection.response("search");
            assertThat(searchResponse.get("error")).describedAs(searchResponse.toString()).isNull();
            JsonNode result = searchResponse.get("result");
            assertThat(result.get("query").stringValue()).isEqualTo("OrderService");
            assertThat(result.get("candidates").get(0).get("id").stringValue()).isEqualTo(identity);
            assertThat(result.get("candidates").get(0).get("path").stringValue())
                .isEqualTo("src/main/java/example/OrderService.java");

            connection.send(
                    request("session-search", "workspace/reference/searchSession",
                            "{\"sessionId\":\"\",\"searchSessionId\":\"" + searchSessionId + "\","
                            + "\"query\":\"Order\"," + "\"kinds\":[\"FILE\"],\"limit\":20}"));
            JsonNode sessionResult = connection.response("session-search").get("result");
            assertThat(sessionResult.get("query").stringValue()).isEqualTo("Order");
            assertThat(sessionResult.get("candidates").get(0).get("id").stringValue()).isEqualTo(identity);

            connection.send(
                    request("session-stop", "workspace/reference/searchSession/stop",
                            "{\"sessionId\":\"\",\"searchSessionId\":\"" + searchSessionId + "\"}"));
            JsonNode stopResult = connection.response("session-stop").get("result");
            assertThat(stopResult.get("searchSessionId").stringValue()).isEqualTo(searchSessionId);
            assertThat(stopResult.get("stopped").booleanValue()).isTrue();
            assertThat(searchSessionStopped).isTrue();

            connection.send(
                    request("preview", "workspace/file/preview",
                            "{\"sessionId\":\"\",\"referenceId\":\"" + identity + "\","
                            + "\"path\":\"src/main/java/example/OrderService.java\","
                            + "\"startLine\":1,\"maxLines\":80," + "\"maxBytes\":16384}"));
            JsonNode preview = connection.response("preview").get("result");
            assertThat(preview.get("sha256").stringValue()).isEqualTo("b".repeat(64));
            assertThat(preview.get("content").stringValue()).contains("OrderService");
            connection.send(
                    request("open-file", "workspace/file/open",
                            JSON.writeValueAsString(Map.of("sessionId", "selected-task", "path",
                                    "/workspace/src/OrderService.java", "startLine", 2, "maxLines", 80, "maxBytes",
                                    16384))));
            JsonNode file = connection.response("open-file").get("result");
            assertThat(file.get("path").stringValue()).isEqualTo("src/OrderService.java");
            assertThat(file.get("referenceId").stringValue()).isEqualTo(identity);
            assertThat(file.get("startLine").intValue()).isEqualTo(2);
            assertThat(opened).isFalse();

            connection.send(request("stop", "runtime/shutdown", "{}"));
            connection.response("stop");
        }
    }

    @Test
    @Timeout(30)
    void searchesJavaAuthoritativeAgentSkillsWithoutOpeningAProviderTask() throws Exception {
        AtomicBoolean opened = new AtomicBoolean();
        String identity = "skill-ref:" + "c".repeat(64);
        CodeProductHost host = new CodeProductHost() {
            @Override
            public CodeTask open(CodeTaskRequest request) {
                opened.set(true);
                throw new AssertionError("skill/catalog/search must not open a task");
            }

            @Override
            public Set<CodeProductCapability> capabilities() {
                return Set.of(CodeProductCapability.AGENT_SKILLS);
            }

            @Override
            public AppProtocol.SkillCatalogSearchResult searchAgentSkills(AppProtocol.SkillCatalogSearchParams params) {
                assertThat(params.query()).isEqualTo("java");
                assertThat(params.limit()).isEqualTo(20);
                return new AppProtocol.SkillCatalogSearchResult(params.query(), "d".repeat(64),
                        AppProtocol.SkillCatalogCoverage.COMPLETE, 1, false, List.of(),
                        List.of(
                                new AppProtocol.SkillCandidate(identity, "java-review", "java-review",
                                        "Review Java changes.", "1.0.0", "e".repeat(64), AppProtocol.SkillScope.PROJECT,
                                        2)));
            }
        };
        LongoAppServer server = new LongoAppServer("skill-catalog-runtime", host);

        try (Connection connection = new Connection(server)) {
            connection.send(
                    request("init", "initialize",
                            "{\"protocolVersion\":\"2\"," + "\"clientVersion\":\"skill-catalog\"," + "\"capabilities\":{" + capabilities() + "}}"));
            JsonNode initialized = connection.response("init");
            assertThat(initialized.get("result").get("capabilities").get("agentSkills").booleanValue()).isTrue();
            assertThat(initialized.get("result").get("capabilities").get("maxActiveSkills").intValue()).isEqualTo(8);
            connection.event("initialized");

            connection.send(request("skills", "skill/catalog/search", "{\"query\":\"java\",\"limit\":20}"));
            JsonNode result = connection.response("skills").get("result");
            assertThat(result.get("catalogDigest").stringValue()).isEqualTo("d".repeat(64));
            assertThat(result.get("candidates").get(0).get("id").stringValue()).isEqualTo(identity);
            assertThat(result.get("candidates").get(0).get("scope").stringValue()).isEqualTo("PROJECT");
            assertThat(opened).isFalse();

            connection.send(request("stop", "runtime/shutdown", "{}"));
            connection.response("stop");
        }
    }

    @Test
    @Timeout(30)
    void forksACommittedSessionWithoutOpeningAProviderTask() throws Exception {
        AtomicBoolean opened = new AtomicBoolean();
        AtomicInteger forks = new AtomicInteger();
        AtomicInteger recoveries = new AtomicInteger();
        CodeProductHost host = new CodeProductHost() {
            @Override
            public CodeTask open(CodeTaskRequest request) {
                opened.set(true);
                throw new AssertionError("session/fork must not open a task");
            }

            @Override
            public Set<CodeProductCapability> capabilities() {
                return Set.of(CodeProductCapability.SESSION_FORK, CodeProductCapability.SESSION_MODEL_PROFILE_FORK,
                        CodeProductCapability.SESSION_HISTORICAL_FORK, CodeProductCapability.SESSION_RECOVERY,
                        CodeProductCapability.DELIVERY_RECOVERY);
            }

            @Override
            public CodeSessionFork forkSession(SessionId sourceSessionId, SessionId targetSessionId, long sourceVersion,
                    CodeSessionForkModelProfile profile) {
                forks.incrementAndGet();
                return new CodeSessionFork(sourceSessionId, targetSessionId, sourceVersion == -1 ? 4 : sourceVersion,
                        "deepseek",
                        profile == CodeSessionForkModelProfile.CURRENT ? "deepseek-v4-flash" : "deepseek-v4-pro",
                        profile == CodeSessionForkModelProfile.CURRENT ? "high" : "max",
                        profile == CodeSessionForkModelProfile.CURRENT ? 65_536 : 131_072,
                        Instant.parse("2026-08-09T12:00:00Z"));
            }

            @Override
            public CodeSessionFork recoverSession(SessionId sourceSessionId, SessionId targetSessionId,
                    CodeSessionForkModelProfile profile) {
                recoveries.incrementAndGet();
                return new CodeSessionFork(sourceSessionId, targetSessionId, 5, "deepseek", "deepseek-v4-pro", "max",
                        131_072, Instant.parse("2026-08-11T00:00:00Z"));
            }
        };
        LongoAppServer server = new LongoAppServer("session-fork-runtime", host);

        try (Connection connection = new Connection(server)) {
            connection.send(
                    request("init", "initialize",
                            "{\"protocolVersion\":\"2\"," + "\"clientVersion\":\"session-fork\"," + "\"capabilities\":{" + capabilities() + "}}"));
            JsonNode initialized = connection.response("init");
            assertThat(initialized.get("result").get("capabilities").get("sessionFork").booleanValue()).isTrue();
            assertThat(initialized.get("result").get("capabilities").get("sessionModelProfileFork").booleanValue()).isTrue();
            assertThat(initialized.get("result").get("capabilities").get("sessionHistoricalFork").booleanValue()).isTrue();
            assertThat(initialized.get("result").get("capabilities").get("sessionRecovery").booleanValue()).isTrue();
            assertThat(initialized.get("result").get("capabilities").get("deliveryRecovery").booleanValue()).isTrue();
            connection.event("initialized");

            connection.send(
                    request("missing-intent", "run/start",
                            "{\"prompt\":" + promptJson("unsafe ambiguous admission") + ","
                            + "\"inputId\":\"msg-missing-intent\","
                            + "\"sessionId\":\"source\",\"approvalPolicy\":\"REQUEST_APPROVAL\",\"collaborationMode\":\"DEFAULT\",\"modelProfileId\":\"\","
                            + "\"metadata\":{}}"));
            assertThat(connection
                .response("missing-intent")
                .get("error")
                .get("data")
                .get("reasonCode")
                .stringValue())
                .isEqualTo("protocol.invalid-params");
            assertThat(opened).isFalse();

            connection.send(
                    request("missing-approval-policy", "run/start",
                            "{\"prompt\":" + promptJson("reject implicit security admission") + ","
                            + "\"inputId\":\"msg-missing-approval-policy\","
                            + "\"sessionId\":\"source\",\"intent\":\"NORMAL\","
                            + "\"modelProfileId\":\"\",\"metadata\":{}}"));
            assertThat(connection
                .response("missing-approval-policy")
                .get("error")
                .get("data")
                .get("reasonCode")
                .stringValue())
                .isEqualTo("protocol.invalid-params");
            assertThat(opened).isFalse();

            String forkRequest = request("fork", "session/fork",
                    "{\"sourceSessionId\":\"source\"," + "\"targetSessionId\":\"target\"," + "\"sourceVersion\":-1,"
                    + "\"modelProfile\":\"INHERIT\"}");
            connection.send(forkRequest);
            JsonNode result = connection.response("fork").get("result");
            assertThat(result.get("sourceSessionId").stringValue()).isEqualTo("source");
            assertThat(result.get("targetSessionId").stringValue()).isEqualTo("target");
            assertThat(result.get("sourceVersion").longValue()).isEqualTo(4);
            assertThat(result.get("model").stringValue()).isEqualTo("deepseek-v4-pro");

            connection.send(forkRequest);
            assertThat(connection.response("fork").get("result").get("targetSessionId").stringValue()).isEqualTo(
                    "target");
            assertThat(forks).hasValue(1);
            assertThat(opened).isFalse();

            connection.send(
                    request("current-model-profile-fork", "session/fork",
                            "{\"sourceSessionId\":\"source\"," + "\"targetSessionId\":\"target-current\","
                            + "\"sourceVersion\":-1," + "\"modelProfile\":\"CURRENT\"}"));
            JsonNode currentProfile = connection.response("current-model-profile-fork").get("result");
            assertThat(currentProfile.get("model").stringValue()).isEqualTo("deepseek-v4-flash");
            assertThat(currentProfile.get("reasoningEffort").stringValue()).isEqualTo("high");
            assertThat(currentProfile.get("maxOutputTokens").intValue()).isEqualTo(65_536);
            assertThat(forks).hasValue(2);

            connection.send(
                    request("historical-fork", "session/fork",
                            "{\"sourceSessionId\":\"source\"," + "\"targetSessionId\":\"target-history\","
                            + "\"sourceVersion\":2," + "\"modelProfile\":\"INHERIT\"}"));
            assertThat(connection.response("historical-fork").get("result").get("sourceVersion").longValue()).isEqualTo(
                    2);
            assertThat(forks).hasValue(3);

            connection.send(
                    request("recover", "session/recover",
                            "{\"sourceSessionId\":\"interrupted\"," + "\"targetSessionId\":\"recovery\"," + "\"modelProfile\":\"INHERIT\"}"));
            JsonNode recovered = connection.response("recover").get("result");
            assertThat(recovered.get("sourceVersion").longValue()).isEqualTo(5);
            assertThat(recovered.get("targetSessionId").stringValue()).isEqualTo("recovery");
            assertThat(recoveries).hasValue(1);
            assertThat(opened).isFalse();

            connection.send(request("stop", "runtime/shutdown", "{}"));
            connection.response("stop");
        }
    }

    @Test
    @Timeout(30)
    void rejectsCurrentProfileForkWithoutItsSeparateCapability() throws Exception {
        AtomicBoolean forked = new AtomicBoolean();
        CodeProductHost host = new CodeProductHost() {
            @Override
            public CodeTask open(CodeTaskRequest request) {
                throw new AssertionError("session/fork must not open a task");
            }

            @Override
            public Set<CodeProductCapability> capabilities() {
                return Set.of(CodeProductCapability.SESSION_FORK);
            }

            @Override
            public CodeSessionFork forkSession(SessionId sourceSessionId, SessionId targetSessionId) {
                forked.set(true);
                throw new AssertionError("CURRENT must be rejected before the host call");
            }
        };
        LongoAppServer server = new LongoAppServer("session-profile-capability-runtime", host);

        try (Connection connection = new Connection(server)) {
            connection.send(
                    request("init", "initialize",
                            "{\"protocolVersion\":\"2\"," + "\"clientVersion\":\"profile-capability\","
                            + "\"capabilities\":{" + capabilities() + "}}"));
            JsonNode initialized = connection.response("init");
            assertThat(initialized.get("result").get("capabilities").get("sessionFork").booleanValue()).isTrue();
            assertThat(initialized.get("result").get("capabilities").get("sessionModelProfileFork").booleanValue()).isFalse();
            assertThat(initialized.get("result").get("capabilities").get("sessionHistoricalFork").booleanValue()).isFalse();
            connection.event("initialized");

            connection.send(
                    request("current", "session/fork",
                            "{\"sourceSessionId\":\"source\"," + "\"targetSessionId\":\"target\","
                            + "\"sourceVersion\":-1," + "\"modelProfile\":\"CURRENT\"}"));
            assertThat(connection.response("current").get("error").get("data").get("reasonCode").stringValue())
                .isEqualTo("protocol.capability-not-negotiated");
            assertThat(forked).isFalse();

            connection.send(
                    request("historical", "session/fork",
                            "{\"sourceSessionId\":\"source\"," + "\"targetSessionId\":\"historical-target\","
                            + "\"sourceVersion\":2," + "\"modelProfile\":\"INHERIT\"}"));
            assertThat(connection.response("historical").get("error").get("data").get("reasonCode").stringValue())
                .isEqualTo("protocol.capability-not-negotiated");
            assertThat(forked).isFalse();

            connection.send(request("stop", "runtime/shutdown", "{}"));
            connection.response("stop");
        }
    }


    @Test
    @Timeout(30)
    void pagesStructuredTranscriptWithinTheCompleteWireBudget() throws Exception {
        String label = "目录\\\"😀".repeat(40);
        ArrayList<CodeSessionTranscriptItem> source = new ArrayList<>();
        for (int index = 1; index <= 512; index++) {
            source.add(structuredTranscriptItem(index, label, 8));
        }
        AtomicInteger reads = new AtomicInteger();
        CodeProductHost host = transcriptBudgetHost(source, new InMemorySessionInputInbox(), reads);
        LongoAppServer server = new LongoAppServer("transcript-budget", host);
        try (Connection connection = new Connection(server)) {
            initializeRetainedInputProjection(connection);
            long snapshot = -1;
            long before = 0;
            java.util.HashSet<Long> observed = new java.util.HashSet<>();
            int pages = 0;
            while (true) {
                String id = "转录\\\"-" + pages;
                String frame = request(id, "session/transcript", JSON.writeValueAsString(
                        new AppProtocol.SessionTranscriptParams("budget-session", snapshot, before, 512)));
                connection.send(frame);
                JsonNode response = connection.next();
                assertThat(response.has("error")).as(response.toPrettyString()).isFalse();
                assertThat(response.get("id").stringValue()).isEqualTo(id);
                assertThat(connection.lastFrameBytes).isLessThanOrEqualTo(AppProtocolLimits.MAX_FRAME_BYTES);
                JsonNode page = response.get("result");
                assertThat(page.get("snapshotVersion").longValue()).isEqualTo(512);
                assertThat(page.get("items").size()).isPositive();
                if (pages == 0) {
                    assertThat(page.get("items").size()).isLessThan(512);
                    source.add(structuredTranscriptItem(513, label, 8));
                    connection.send(frame);
                    assertThat(connection.response(id)).isEqualTo(response);
                    assertThat(reads).hasValue(1);
                }
                for (JsonNode item : page.get("items")) {
                    assertThat(observed.add(item.get("sequence").longValue())).isTrue();
                    assertThat(item.get("promptReferences").get(0).get("label").stringValue()).isEqualTo(label);
                    assertThat(item.get("promptAttachments").get(0).get("label").stringValue()).isEqualTo(label);
                }
                pages++;
                if (!page.get("hasMore").booleanValue()) {
                    assertThat(page.get("nextBeforeSequence").longValue()).isZero();
                    break;
                }
                long next = page.get("nextBeforeSequence").longValue();
                assertThat(next).isEqualTo(page.get("items").get(0).get("sequence").longValue());
                assertThat(next).isLessThan(page.get("beforeSequence").longValue());
                snapshot = page.get("snapshotVersion").longValue();
                before = next;
            }
            assertThat(observed).containsExactlyInAnyOrderElementsOf(
                    java.util.stream.LongStream.rangeClosed(1, 512).boxed().toList());
            assertThat(reads).hasValue(pages);
            connection.send(request("stop", "runtime/shutdown", "{}"));
            connection.response("stop");
        }
    }

    @Test
    @Timeout(30)
    void opensAnExistingEmptySessionAtItsExactZeroSnapshot() throws Exception {
        AtomicInteger reads = new AtomicInteger();
        LongoAppServer server = new LongoAppServer("empty-session",
                transcriptBudgetHost(List.of(), new InMemorySessionInputInbox(), reads));
        try (Connection connection = new Connection(server)) {
            initializeRetainedInputProjection(connection);
            connection.send(request("empty-open", "session/open",
                    "{\"sessionId\":\"budget-session\",\"maxTranscriptItems\":1,\"maxEvidenceItems\":1}"));
            JsonNode response = connection.response("empty-open");
            assertThat(response.has("error")).as(response.toPrettyString()).isFalse();
            JsonNode result = response.get("result");
            JsonNode transcript = result.get("transcript");
            assertThat(transcript.get("found").booleanValue()).isTrue();
            assertThat(transcript.get("snapshotVersion").longValue()).isZero();
            assertThat(transcript.get("beforeSequence").longValue()).isOne();
            assertThat(transcript.get("items").size()).isZero();
            JsonNode evidence = result.get("evidence");
            assertThat(evidence.get("found").booleanValue()).isTrue();
            assertThat(evidence.get("snapshotVersion").longValue()).isZero();
            assertThat(evidence.get("beforeVersion").longValue()).isOne();
            assertThat(evidence.get("items").size()).isZero();
            assertThat(evidence.get("hasMore").booleanValue()).isFalse();
            assertThat(evidence.get("nextBeforeVersion").longValue()).isZero();
            assertThat(reads).hasValue(1);
            for (long[] cursor : List.of(new long[] {-1, 0}, new long[] {0, 0}, new long[] {0, 1})) {
                String id = "empty-evidence-" + cursor[0] + "-" + cursor[1];
                connection.send(request(id, "session/run/evidence",
                        "{\"sessionId\":\"budget-session\",\"snapshotVersion\":" + cursor[0]
                        + ",\"beforeVersion\":" + cursor[1] + ",\"maxItems\":1}"));
                JsonNode page = connection.response(id);
                assertThat(page.has("error")).as(page.toPrettyString()).isFalse();
                assertThat(page.get("result")).isEqualTo(evidence);
            }
            connection.send(request("stop", "runtime/shutdown", "{}"));
            connection.response("stop");
        }
    }

    @Test
    @Timeout(30)
    void opensStructuredTranscriptWithinTheWholeFirstScreenWireBudget() throws Exception {
        ArrayList<CodeSessionTranscriptItem> source = new ArrayList<>();
        for (int index = 1; index <= 512; index++) {
            source.add(structuredTranscriptItem(index, "目录\\\"😀".repeat(40), 8));
        }
        AtomicInteger reads = new AtomicInteger();
        InMemorySessionInputInbox inbox = new InMemorySessionInputInbox();
        for (int index = 0; index < 100; index++) {
            inbox.offer(SessionId.of("budget-session"), RunId.of("pending-run"), SessionInputPlacement.FOLLOW_UP,
                    AgentMessage.user(MessageId.of("pending-" + index), "背景\\\"😀".repeat(100)));
        }
        LongoAppServer server = new LongoAppServer("open-budget",
                transcriptBudgetHost(source, inbox, reads));
        try (Connection connection = new Connection(server)) {
            initializeRetainedInputProjection(connection);
            String id = "打开\\\"预算-" + "x".repeat(100);
            connection.send(request(id, "session/open",
                    "{\"sessionId\":\"budget-session\",\"maxTranscriptItems\":512,\"maxEvidenceItems\":1}"));
            JsonNode response = connection.next();
            assertThat(response.has("error")).as(response.toPrettyString()).isFalse();
            assertThat(response.get("id").stringValue()).isEqualTo(id);
            assertThat(connection.lastFrameBytes).isLessThanOrEqualTo(AppProtocolLimits.MAX_FRAME_BYTES);
            JsonNode result = response.get("result");
            assertThat(result.get("inputs").get("items").size()).isEqualTo(100);
            assertThat(result.get("brief").get("objective").stringValue()).isEqualTo("Inspect the retained task");
            assertThat(result.get("transcript").get("items").size()).isBetween(1, 511);
            assertThat(result.get("transcript").get("hasMore").booleanValue()).isTrue();
            assertThat(result.get("transcript").get("snapshotVersion").longValue()).isEqualTo(512);
            assertThat(result.get("evidence").get("snapshotVersion").longValue()).isEqualTo(512);
            assertThat(reads).hasValue(1);
            connection.send(request("stop", "runtime/shutdown", "{}"));
            connection.response("stop");
        }
    }

    @Test
    @Timeout(30)
    void opensLargeInboxesWithBoundedPreviewsAndNoEmptyTranscriptContinuation() throws Exception {
        List<CodeSessionTranscriptItem> source =
                List.of(structuredTranscriptItem(1, "界".repeat(512), 256));
        InMemorySessionInputInbox inbox = new InMemorySessionInputInbox();
        for (int index = 0; index < 1_024; index++) {
            inbox.offer(SessionId.of("budget-session"), RunId.of("pending-run"), SessionInputPlacement.FOLLOW_UP,
                    AgentMessage.user(MessageId.of("pending-" + index), "😀".repeat(512)));
        }
        AtomicInteger reads = new AtomicInteger();
        LongoAppServer server = new LongoAppServer("unpageable-budget",
                transcriptBudgetHost(source, inbox, reads));
        try (Connection connection = new Connection(server)) {
            initializeRetainedInputProjection(connection);
            connection.send(request("too-large", "session/open",
                    "{\"sessionId\":\"budget-session\",\"maxTranscriptItems\":1,\"maxEvidenceItems\":1}"));
            JsonNode response = connection.next();
            assertThat(response.get("id").stringValue()).isEqualTo("too-large");
            assertThat(response.has("error")).isFalse();
            assertThat(connection.lastFrameBytes).isLessThanOrEqualTo(AppProtocolLimits.MAX_FRAME_BYTES);
            JsonNode result = response.get("result");
            assertThat(result.get("transcript").get("items").size()).isEqualTo(1);
            assertThat(result.get("transcript").get("hasMore").booleanValue()).isFalse();
            JsonNode inputs = result.get("inputs").get("items");
            assertThat(inputs.size()).isEqualTo(1_024);
            for (JsonNode input : inputs) {
                assertThat(input.get("previewTruncated").booleanValue()).isTrue();
                assertThat(input.get("preview").stringValue()).isNotEmpty().hasSizeLessThanOrEqualTo(64);
            }
            connection.send(request("single", "session/transcript",
                    "{\"sessionId\":\"budget-session\",\"snapshotVersion\":-1,\"beforeSequence\":0,\"maxItems\":1}"));
            JsonNode page = connection.response("single").get("result");
            assertThat(page.get("items").size()).isEqualTo(1);
            assertThat(page.get("hasMore").booleanValue()).isFalse();
            assertThat(page.get("nextBeforeSequence").longValue()).isZero();
            connection.send(request("stop", "runtime/shutdown", "{}"));
            connection.response("stop");
        }
    }

    private static CodeSessionTranscriptItem structuredTranscriptItem(long sequence, String label, int references) {
        List<CodeSessionTranscriptPromptReference> refs = IntStream.range(0, references)
                .mapToObj(index -> new CodeSessionTranscriptPromptReference("file", label)).toList();
        return new CodeSessionTranscriptItem(sequence, RunId.of("structured-run"),
                MessageId.of("structured-" + sequence), MessageRole.USER, "Inspect", false, false, refs,
                List.of(new CodeSessionTranscriptPromptAttachment("report", label, "text/plain", 42)),
                false, List.of(), false, "", "", "", "", Instant.EPOCH);
    }

    private static CodeProductHost transcriptBudgetHost(List<CodeSessionTranscriptItem> source,
            SessionInputInbox inbox, AtomicInteger reads) {
        TaskBriefStore briefs = new TaskBriefStore() {
            @Override public AppProtocol.TaskBriefReadResult read(String sessionId) {
                return new AppProtocol.TaskBriefReadResult(sessionId, 1, "Inspect the retained task",
                        List.of(), List.of(), Instant.EPOCH.toString());
            }
            @Override public AppProtocol.TaskBriefUpdateResult update(AppProtocol.TaskBriefUpdateParams params) {
                throw new AssertionError("Transcript reads cannot update the brief");
            }
            @Override public AppProtocol.TaskBriefReadResult ensure(String sessionId, String objective) {
                throw new AssertionError("Transcript reads cannot create the brief");
            }
        };
        return new CodeProductHost() {
            @Override public CodeTask open(CodeTaskRequest request) {
                throw new AssertionError("Transcript reads cannot open a task");
            }
            @Override public Set<CodeProductCapability> capabilities() {
                return Set.of(CodeProductCapability.SESSION_TRANSCRIPT, CodeProductCapability.SESSION_RUN_EVIDENCE);
            }
            @Override public Optional<SessionInputInbox> sessionInputInbox() { return Optional.of(inbox); }
            @Override public Optional<TaskBriefStore> taskBriefStore() { return Optional.of(briefs); }
            @Override public Optional<CodeSessionTranscriptPage> sessionTranscript(SessionId session, long snapshot,
                    long before, int maxItems) {
                reads.incrementAndGet();
                long cut = snapshot == -1 ? source.size() : snapshot;
                long endBefore = snapshot == -1 ? cut + 1 : before;
                int end = Math.toIntExact(endBefore - 1);
                int start = Math.max(0, end - maxItems);
                return Optional.of(new CodeSessionTranscriptPage(session, cut, endBefore,
                        List.copyOf(source.subList(start, end)), start > 0, start > 0 ? start + 1 : 0));
            }
            @Override public Optional<CodeSessionRunEvidencePage> sessionRunEvidence(SessionId session, long snapshot,
                    long before, int maxItems) {
                long resolved = snapshot == -1 ? source.size() : snapshot;
                return Optional.of(new CodeSessionRunEvidencePage(session, resolved, resolved + 1,
                        List.of(), false, 0));
            }
        };
    }

    @Test
    @Timeout(30)
    void readsASanitizedSnapshotTranscriptWithoutOpeningAProviderTask() throws Exception {
        AtomicBoolean opened = new AtomicBoolean();
        AtomicInteger reads = new AtomicInteger();
        SessionId sessionId = SessionId.of("restored-session");
        CodeProductHost host = new CodeProductHost() {
            @Override
            public CodeTask open(CodeTaskRequest request) {
                opened.set(true);
                throw new AssertionError("session/transcript must not open a task");
            }

            @Override
            public Set<CodeProductCapability> capabilities() {
                return Set.of(CodeProductCapability.SESSION_TRANSCRIPT);
            }

            @Override
            public Optional<CodeSessionTranscriptPage> sessionTranscript(SessionId requested, long snapshotVersion,
                    long beforeSequence, int maxItems) {
                reads.incrementAndGet();
                assertThat(requested).isEqualTo(sessionId);
                assertThat(snapshotVersion).isEqualTo(-1);
                assertThat(beforeSequence).isZero();
                assertThat(maxItems).isEqualTo(32);
                return Optional.of(
                        new CodeSessionTranscriptPage(sessionId, 4, 5,
                                List.of(new CodeSessionTranscriptItem(2,
                                                RunId.of(
                                                        "run-transcript-one"), MessageId.of("committed-user"),
                                                MessageRole.USER, "Original prompt", false, false,
                                                List.of(
                                                        new CodeSessionTranscriptPromptReference("file", "src/Main.java")),
                                                List.of(
                                                        new CodeSessionTranscriptPromptAttachment("report",
                                                                "failure.log", "text/plain", 42)), true, List.of(),
                                                false, "", "", "", "", Instant.parse("2026-08-09T11:00:00Z")),
                                        new CodeSessionTranscriptItem(4,
                                                RunId.of(
                                                        "run-transcript-one"), MessageId.of("committed-assistant"),
                                                MessageRole.ASSISTANT, "Safe committed answer", false, true, List.of(),
                                                List.of(), false, List.of(), false, "", "", "", "",
                                                Instant.parse("2026-08-09T11:00:03Z"))), true, 2));
            }
        };
        LongoAppServer server = new LongoAppServer("session-transcript-runtime", host);

        try (Connection connection = new Connection(server)) {
            connection.send(
                    request("init", "initialize",
                            "{\"protocolVersion\":\"2\"," + "\"clientVersion\":\"session-transcript\","
                            + "\"capabilities\":{" + capabilities() + "}}"));
            JsonNode initialized = connection.response("init");
            assertThat(initialized.get("result").get("capabilities").get("sessionTranscript").booleanValue()).isTrue();
            assertThat(initialized.get("result").get("capabilities").get("maxSessionTranscriptItems").intValue()).isEqualTo(
                    512);
            connection.event("initialized");

            String transcriptRequest = request("transcript", "session/transcript",
                    "{\"sessionId\":\"restored-session\"," + "\"snapshotVersion\":-1," + "\"beforeSequence\":0,\"maxItems\":32}");
            connection.send(transcriptRequest);
            JsonNode result = connection.response("transcript").get("result");
            assertThat(result.get("found").booleanValue()).isTrue();
            assertThat(result.get("snapshotVersion").longValue()).isEqualTo(4);
            assertThat(result.get("beforeSequence").longValue()).isEqualTo(5);
            assertThat(result.get("items").size()).isEqualTo(2);
            JsonNode restoredUser = result.get("items").get(0);
            assertThat(restoredUser.get("promptReferences").get(0).get("label").stringValue()).isEqualTo(
                    "src/Main.java");
            assertThat(restoredUser.get("promptAttachments").get(0).get("label").stringValue()).isEqualTo("failure.log");
            assertThat(restoredUser.get("structuredInputTruncated").booleanValue()).isTrue();
            assertThat(result.get("items").get(1).get("role").stringValue()).isEqualTo("ASSISTANT");
            assertThat(result.get("items").get(1).get("unsafeCharactersReplaced").booleanValue()).isTrue();
            assertThat(result.get("hasMore").booleanValue()).isTrue();
            assertThat(result.get("nextBeforeSequence").longValue()).isEqualTo(2);

            connection.send(transcriptRequest);
            assertThat(connection.response("transcript").get("result").get("snapshotVersion").longValue()).isEqualTo(4);
            assertThat(reads).hasValue(1);
            assertThat(opened).isFalse();

            connection.send(request("stop", "runtime/shutdown", "{}"));
            connection.response("stop");
        }
    }

    @Test
    @Timeout(30)
    void transcriptWireRetainsExactToolSettlementIdentities() throws Exception {
        List<String> identities = List.of("call\nline", "call\ttab", "call\u0085c1", "call\u202Eformat",
                "call-" + (char) 0xd800, "call-" + (char) 0xd801, "call-" + (char) 0xdc00,
                "\u00a0", "call-" + Character.toString(0x1f600), "x".repeat(160));
        List<CodeSessionTranscriptItem> items = new ArrayList<>();
        for (int index = 0; index < identities.size(); index++) {
            String identity = identities.get(index);
            RunId runId = RunId.of("run-transcript-tool-" + index);
            items.add(new CodeSessionTranscriptItem(index * 2L + 1, runId,
                    MessageId.of("tool-proposal-" + index), MessageRole.ASSISTANT, "", false, false,
                    List.of(), List.of(), false,
                    List.of(new CodeSessionTranscriptToolCall(ToolCallId.of(identity), "lookup", "{}", false)),
                    false, "", "", "", "", Instant.EPOCH));
            items.add(new CodeSessionTranscriptItem(index * 2L + 2, runId,
                    MessageId.of("tool-settlement-" + index), MessageRole.TOOL, "", false, false,
                    List.of(), List.of(), false, List.of(), false, identity, "lookup", "SUCCEEDED", "", Instant.EPOCH));
        }
        AtomicInteger reads = new AtomicInteger();
        LongoAppServer server = new LongoAppServer("transcript-exact-tool-runtime",
                transcriptBudgetHost(items, new InMemorySessionInputInbox(), reads));
        try (Connection connection = new Connection(server)) {
            connection.send(request("init", "initialize",
                    "{\"protocolVersion\":\"2\",\"clientVersion\":\"transcript-exact-tool\",\"capabilities\":{"
                            + capabilities() + "}}"));
            connection.response("init");
            connection.event("initialized");
            String transcriptRequest = request("transcript-identities", "session/transcript",
                    "{\"sessionId\":\"restored-tool-identities\",\"snapshotVersion\":-1,"
                            + "\"beforeSequence\":0,\"maxItems\":32}");
            connection.send(transcriptRequest);
            JsonNode result = connection.response("transcript-identities").get("result");
            assertThat(result.get("items").size()).isEqualTo(identities.size() * 2);
            for (int index = 0; index < identities.size(); index++) {
                assertThat(result.get("items").get(index * 2).get("toolCalls").get(0).get("toolCallId").stringValue())
                        .isEqualTo(identities.get(index));
                assertThat(result.get("items").get(index * 2 + 1).get("inResponseTo").stringValue())
                        .isEqualTo(identities.get(index));
            }
            connection.send(transcriptRequest);
            assertThat(connection.response("transcript-identities").get("result")).isEqualTo(result);
            assertThat(reads).hasValue(1);
            connection.send(request("stop", "runtime/shutdown", "{}"));
            connection.response("stop");
        }
    }

    @Test
    @Timeout(30)
    void opensOneCausallyBoundFirstScreenProjectionWithoutOpeningAProviderTask() throws Exception {
        AtomicBoolean opened = new AtomicBoolean();
        SessionId sessionId = SessionId.of("first-screen-session");
        InMemorySessionInputInbox inbox = new InMemorySessionInputInbox();
        TaskBriefStore briefStore = new TaskBriefStore() {
            @Override
            public AppProtocol.TaskBriefReadResult read(String requested) {
                return new AppProtocol.TaskBriefReadResult(requested, 2, "Ship the first-screen task", List.of(),
                        List.of(), "2026-08-25T08:00:00Z");
            }

            @Override
            public AppProtocol.TaskBriefUpdateResult update(AppProtocol.TaskBriefUpdateParams update) {
                throw new AssertionError("session/open must not update the task brief");
            }

            @Override
            public AppProtocol.TaskBriefReadResult ensure(String requested, String objective) {
                throw new AssertionError("session/open must not create the task brief");
            }
        };
        CodeProductHost host = new CodeProductHost() {
            @Override
            public CodeTask open(CodeTaskRequest request) {
                opened.set(true);
                throw new AssertionError("session/open must not open a task");
            }

            @Override
            public Set<CodeProductCapability> capabilities() {
                return Set.of(CodeProductCapability.SESSION_TRANSCRIPT, CodeProductCapability.SESSION_RUN_EVIDENCE);
            }

            @Override
            public Optional<SessionInputInbox> sessionInputInbox() {
                return Optional.of(inbox);
            }

            @Override
            public Optional<TaskBriefStore> taskBriefStore() {
                return Optional.of(briefStore);
            }

            @Override
            public Optional<CodeSessionTranscriptPage> sessionTranscript(SessionId requested, long snapshotVersion,
                    long beforeSequence, int maxItems) {
                assertThat(requested).isEqualTo(sessionId);
                assertThat(snapshotVersion).isEqualTo(-1);
                assertThat(beforeSequence).isZero();
                assertThat(maxItems).isEqualTo(24);
                return Optional.of(
                        new CodeSessionTranscriptPage(sessionId, 4, 5,
                                List.of(
                                        new CodeSessionTranscriptItem(4, RunId.of("run-first-screen"),
                                                MessageId.of("assistant-first-screen"), MessageRole.ASSISTANT,
                                                "Ready for review", false, false, List.of(), List.of(), false, List.of(),
                                                false, "", "", "", "", Instant.parse("2026-08-25T08:01:00Z"))), false, 0));
            }

            @Override
            public Optional<CodeSessionRunEvidencePage> sessionRunEvidence(SessionId requested, long snapshotVersion,
                    long beforeVersion, int maxItems) {
                assertThat(requested).isEqualTo(sessionId);
                assertThat(snapshotVersion).isEqualTo(4);
                assertThat(beforeVersion).isZero();
                assertThat(maxItems).isEqualTo(6);
                CodeSessionRunEvidence evidence = new CodeSessionRunEvidence(sessionId, 4, RunId.of("run-first-screen"),
                        Instant.parse("2026-08-25T08:01:00Z"), CodeSessionRunEvidence.TerminalType.COMPLETED,
                        Map.of("changeCount", 0, "changeEvidenceTruncated", false, "artifacts", List.of()), List.of());
                return Optional.of(new CodeSessionRunEvidencePage(sessionId, 4, 5, List.of(evidence), false, 0));
            }
        };
        LongoAppServer server = new LongoAppServer("session-open-runtime", host);

        try (Connection connection = new Connection(server)) {
            connection.send(
                    request("init", "initialize",
                            "{\"protocolVersion\":\"2\",\"clientVersion\":\"session-open\"," + "\"capabilities\":{" + capabilities() + "}}"));
            connection.response("init");
            connection.event("initialized");

            connection.send(
                    request("open", "session/open",
                            "{\"sessionId\":\"first-screen-session\",\"maxTranscriptItems\":24,\"maxEvidenceItems\":6}"));
            JsonNode response = connection.response("open");
            assertThat(response.has("error")).as(response.toPrettyString()).isFalse();
            JsonNode result = response.get("result");
            assertThat(result.get("sessionId").stringValue()).isEqualTo("first-screen-session");
            assertThat(result.get("transcript").get("snapshotVersion").longValue()).isEqualTo(4);
            assertThat(result.get("evidence").get("snapshotVersion").longValue()).isEqualTo(4);
            assertThat(result.get("evidence").get("items").size()).isEqualTo(1);
            assertThat(result.get("brief").get("objective").stringValue()).isEqualTo("Ship the first-screen task");
            assertThat(result.get("inputs").get("items").size()).isZero();
            assertThat(opened).isFalse();

            connection.send(request("stop", "runtime/shutdown", "{}"));
            connection.response("stop");
        }
    }

    @Test
    @Timeout(30)
    void readsRestartSafeRunEvidenceWithoutOpeningAProviderTask() throws Exception {
        AtomicBoolean opened = new AtomicBoolean();
        SessionId sessionId = SessionId.of("restored-evidence-session");
        SessionId secondSessionId = SessionId.of("second-restored-evidence-session");
        byte[] patch = "@@ -0,0 +1 @@\n+restored\n".getBytes(StandardCharsets.UTF_8);
        String patchDigest = sha256(patch);
        String patchUri = "artifact://0123456789abcdef0123456789abcdef";
        CodeWorkspaceDiffEntry diff = new CodeWorkspaceDiffEntry("s"
                + "rc/Restored.java", "absent", "a".repeat(64), 1, 0, patchUri, patchDigest, patch.length, true, "", "");
        CodeProductHost host = new CodeProductHost() {
            @Override
            public CodeTask open(CodeTaskRequest request) {
                opened.set(true);
                throw new AssertionError("session/run/evidence must not open a task");
            }

            @Override
            public Set<CodeProductCapability> capabilities() {
                return Set.of(CodeProductCapability.SESSION_RUN_EVIDENCE);
            }

            @Override
            public Optional<CodeSessionRunEvidencePage> sessionRunEvidence(SessionId requested, long snapshotVersion,
                    long beforeVersion, int maxItems) {
                if (requested.equals(secondSessionId)) {
                    assertThat(snapshotVersion).isEqualTo(-1);
                    assertThat(beforeVersion).isZero();
                    assertThat(maxItems).isEqualTo(8);
                    return Optional.empty();
                }
                assertThat(requested).isEqualTo(sessionId);
                assertThat(snapshotVersion).isEqualTo(-1);
                assertThat(beforeVersion).isZero();
                assertThat(maxItems).isEqualTo(8);
                return Optional.of(
                        new CodeSessionRunEvidencePage(sessionId, 4, 5,
                                List.of(
                                        new CodeSessionRunEvidence(sessionId, 4,
                                                RunId.of(
                                                        "run-restored-evidence"), Instant.parse("2026-08-16T09:00:00Z"),
                                                CodeSessionRunEvidence.TerminalType.COMPLETED,
                                                Map.of("status", "COMPLETED", "changeCount", 1,
                                                        "changeEvidenceTruncated", false, "artifacts", List.of()),
                                                List.of(diff))), false, 0));
            }

            @Override
            public Optional<CodeSessionRunDiffPage> sessionRunDiff(SessionId requested, long sessionVersion,
                    RunId runId, int cursor, int maxEntries) {
                assertThat(requested).isEqualTo(sessionId);
                assertThat(sessionVersion).isEqualTo(4);
                assertThat(runId.value()).isEqualTo("run-restored-evidence");
                assertThat(cursor).isZero();
                return Optional.of(new CodeSessionRunDiffPage(sessionId, 4, runId, 0, List.of(diff), -1, 1, false));
            }

            @Override
            public Optional<CodeArtifactPage> sessionRunArtifact(String uri,
                    String digest, long totalBytes, long offset, int maxBytes) {
                assertThat(uri).isEqualTo(patchUri);
                assertThat(digest).isEqualTo(patchDigest);
                assertThat(totalBytes).isEqualTo(patch.length);
                int start = Math.toIntExact(offset);
                int end = Math.min(patch.length, start + maxBytes);
                return Optional.of(
                        new CodeArtifactPage(uri, digest, totalBytes, offset,
                                Arrays.copyOfRange(patch, start, end), end == patch.length));
            }
        };
        LongoAppServer server = new LongoAppServer("session-evidence-runtime", host);

        try (Connection connection = new Connection(server)) {
            connection.send(
                    request("init", "initialize",
                            "{\"protocolVersion\":\"2\"," + "\"clientVersion\":\"session-evidence\","
                            + "\"capabilities\":{" + capabilities() + "}}"));
            JsonNode initialized = connection.response("init");
            assertThat(initialized.get("result").get("capabilities").get("sessionRunEvidence").booleanValue()).isTrue();
            connection.event("initialized");

            connection.send(
                    request("evidence", "session/run/evidence",
                            "{\"sessionId\":\"restored-evidence-session\"," + "\"snapshotVersion\":-1," + "\"beforeVersion\":0,\"maxItems\":8}"));
            JsonNode result = connection.response("evidence").get("result");
            assertThat(result.get("found").booleanValue()).isTrue();
            assertThat(result.get("snapshotVersion").longValue()).isEqualTo(4);
            assertThat(result.get("items"))
                .singleElement()
                .satisfies(item -> {
                    assertThat(item.get("runId").stringValue()).isEqualTo("run-restored-evidence");
                    assertThat(item.get("terminalType").stringValue()).isEqualTo("COMPLETED");
                    assertThat(item.get("data").get("status").stringValue()).isEqualTo("COMPLETED");
                });

            connection.send(
                    request("diff", "session/run/diff",
                            "{\"sessionId\":\"restored-evidence-session\"," + "\"sessionVersion\":4,"
                            + "\"runId\":\"run-restored-evidence\"," + "\"cursor\":0,\"maxEntries\":8}"));
            JsonNode restoredDiff = connection.response("diff").get("result");
            assertThat(restoredDiff.get("found").booleanValue()).isTrue();
            assertThat(restoredDiff.get("entries"))
                .singleElement()
                .satisfies(entry -> assertThat(entry.get("patchUri").stringValue()).isEqualTo(patchUri));

            connection.send(
                    request("second-evidence", "session/run/evidence",
                            "{\"sessionId\":\"second-restored-evidence-session\"," + "\"snapshotVersion\":-1,"
                            + "\"beforeVersion\":0,\"maxItems\":8}"));
            assertThat(connection.response("second-evidence").get("result").get("found").booleanValue()).isFalse();

            connection.send(
                    request("artifact", "artifact/read",
                            "{\"uri\":\"" + patchUri + "\"," + "\"offset\":0,\"maxBytes\":65536}"));
            JsonNode restoredArtifact = connection.response("artifact").get("result");
            assertThat(Base64.getDecoder().decode(restoredArtifact.get("data").stringValue())).isEqualTo(patch);
            assertThat(opened).isFalse();

            connection.send(request("stop", "runtime/shutdown", "{}"));
            connection.response("stop");
        }
    }

    @Test
    @Timeout(30)
    void eofWaitsForTheHostsAsynchronousResourceCleanup() throws Exception {
        CountDownLatch closeRequested = new CountDownLatch(1);
        CompletableFuture<Void> releaseCleanup = new CompletableFuture<>();
        CodeProductHost host =
                request -> {
            CodeTask delegate =
                    task(new ScriptedModel("asynchronous-close").enqueue(finalTurn("answer", "done")),
                            request.approvals());
            return new CodeTask() {
                @Override
                public CodeAgentService service() {
                    return delegate.service();
                }

                @Override
                public void close() {
                    closeAsync();
                }

                @Override
                public CompletionStage<Void> closeAsync() {
                    closeRequested.countDown();
                    return releaseCleanup.thenRun(delegate::close);
                }
            };
        };
        LongoAppServer server = new LongoAppServer("asynchronous-close-runtime", host);
        try (Connection connection = new Connection(server)) {
            try {
                connection.send(
                        request("init", "initialize",
                                "{\"protocolVersion\":\"2\",\"clientVersion\":\"cleanup-test\",\"capabilities\":{" + capabilities() + "}}"));
                connection.response("init");
                connection.event("initialized");
                connection.send(
                        request("start", "run/start",
                                "{\"prompt\":" + promptJson("Finish before EOF")
                                + ",\"inputId\":\"cleanup-input\",\"sessionId\":\"\",\"intent\":\"NORMAL\","
                                + "\"approvalPolicy\":\"REQUEST_APPROVAL\",\"collaborationMode\":\"DEFAULT\","
                                + "\"modelProfileId\":\"\",\"metadata\":{}}"));
                connection.response("start");
                connection.event("run/completed");
                connection.requestWriter.close();
                assertThat(closeRequested.await(5, TimeUnit.SECONDS)).isTrue();
                assertThat(connection.server).isNotDone();
            } finally {
                releaseCleanup.complete(null);
            }
            connection.awaitServer();
        }
    }

    @Test
    @Timeout(30)
    void retainsBoundedTerminalResourcesAcrossMultiTaskProcess() throws Exception {
        AtomicInteger opened = new AtomicInteger();
        AtomicInteger closed = new AtomicInteger();
        CodeProductHost host =
                request -> {
            int taskNumber = opened.incrementAndGet();
            CodeTask delegate = task(new ScriptedModel("repeated-model-" + taskNumber)
                        .enqueue(finalTurn("answer-" + taskNumber, "verified task " + taskNumber)), request.approvals());
            AtomicBoolean taskClosed = new AtomicBoolean();
            return new CodeTask() {
                @Override
                public CodeAgentService service() {
                    return delegate.service();
                }

                @Override
                public void close() {
                    if (taskClosed.compareAndSet(false, true)) {
                        closed.incrementAndGet();
                        delegate.close();
                    }
                }
            };
        };
        LongoAppServer server = new LongoAppServer("repeated-resource-runtime", host);

        try (Connection connection = new Connection(server)) {
            connection.send(
                    request("init", "initialize",
                            "{\"protocolVersion\":\"2\"," + "\"clientVersion\":\"repeated-resource\","
                            + "\"capabilities\":{" + capabilities() + "}}"));
            JsonNode initialized = connection.response("init");
            assertThat(initialized.get("result").get("lifecycle").stringValue()).isEqualTo("multi-task-process");
            assertThat(initialized.get("result").get("capabilities").get("parallelRuns").booleanValue()).isFalse();
            assertThat(initialized.get("result").get("capabilities").get("maxActiveRuns").intValue()).isEqualTo(1);
            assertThat(initialized.get("result").get("capabilities").get("maxProcessRuns").intValue()).isEqualTo(256);
            connection.event("initialized");

            connection.send(
                    request("first", "run/start",
                            "{\"prompt\":" + promptJson("First isolated task") + ","
                            + "\"inputId\":\"msg-first-isolated\"," + "\"sessionId\":\"\",\"intent\":\"NORMAL\","
                            + "\"approvalPolicy\":\"REQUEST_APPROVAL\",\"collaborationMode\":\"DEFAULT\",\"modelProfileId\":\"\",\"metadata\":{}}"));
            String firstRun = connection.response("first").get("result").get("runId").stringValue();
            JsonNode firstTerminal = connection.event("run/completed", 1);
            assertThat(firstTerminal.get("params").get("data").get("status").stringValue()).isEqualTo("ANSWERED");
            assertThat(opened).hasValue(1);
            assertThat(closed).hasValue(0);

            connection.send(
                    request("second", "run/start",
                            "{\"prompt\":" + promptJson("Second isolated task") + ","
                            + "\"inputId\":\"msg-second-isolated\"," + "\"sessionId\":\"\",\"intent\":\"NORMAL\","
                            + "\"approvalPolicy\":\"REQUEST_APPROVAL\",\"collaborationMode\":\"DEFAULT\",\"modelProfileId\":\"\",\"metadata\":{}}"));
            String secondRun = connection.response("second").get("result").get("runId").stringValue();
            assertThat(secondRun).isNotEqualTo(firstRun);
            assertThat(opened).hasValue(2);
            assertThat(closed).hasValue(0);
            JsonNode secondTerminal = connection.event("run/completed", 2);
            assertThat(secondTerminal.get("params").get("data").get("status").stringValue()).isEqualTo("ANSWERED");

            connection.send(request("stop", "runtime/shutdown", "{}"));
            connection.response("stop");
        }
        assertThat(closed).hasValue(2);
    }

    @Test
    @Timeout(30)
    void runsIndependentSessionsConcurrentlyAndListsBothForReattachment() throws Exception {
        BlockingModel firstModel = new BlockingModel();
        BlockingModel secondModel = new BlockingModel();
        AtomicInteger opened = new AtomicInteger();
        CodeProductHost host = new CodeProductHost() {
            @Override
            public Set<CodeProductCapability> capabilities() {
                return Set.of(CodeProductCapability.PARALLEL_RUNS);
            }

            @Override
            public CodeTask open(CodeTaskRequest request) {
                return task(opened.getAndIncrement() == 0 ? firstModel : secondModel, request.approvals());
            }
        };
        LongoAppServer server = new LongoAppServer("parallel-resource-runtime", host);

        try (Connection connection = new Connection(server)) {
            connection.send(
                    request("init", "initialize",
                            "{\"protocolVersion\":\"2\"," + "\"clientVersion\":\"parallel-resource\",\"capabilities\":{" + capabilities() + "}}"));
            JsonNode initialized = connection.response("init");
            assertThat(initialized.at("/result/capabilities/parallelRuns").booleanValue()).isTrue();
            assertThat(initialized.at("/result/capabilities/maxActiveRuns").intValue()).isEqualTo(8);
            connection.event("initialized");

            connection.send(
                    request("first", "run/start",
                            "{\"prompt\":" + promptJson("First live task") + ","
                            + "\"inputId\":\"msg-first-live\",\"sessionId\":\"session-first-live\","
                            + "\"intent\":\"NORMAL\",\"approvalPolicy\":\"REQUEST_APPROVAL\",\"collaborationMode\":\"DEFAULT\","
                            + "\"modelProfileId\":\"\",\"metadata\":{}}"));
            String firstRun = connection.response("first").at("/result/runId").stringValue();
            assertThat(firstModel.awaitEntered()).isTrue();

            connection.send(
                    request("second", "run/start",
                            "{\"prompt\":" + promptJson("Second live task") + ","
                            + "\"inputId\":\"msg-second-live\",\"sessionId\":\"session-second-live\","
                            + "\"intent\":\"NORMAL\",\"approvalPolicy\":\"REQUEST_APPROVAL\",\"collaborationMode\":\"DEFAULT\","
                            + "\"modelProfileId\":\"\",\"metadata\":{}}"));
            String secondRun = connection.response("second").at("/result/runId").stringValue();
            assertThat(secondRun).isNotEqualTo(firstRun);
            assertThat(secondModel.awaitEntered()).isTrue();

            connection.send(request("runs", "runtime/list", "{}"));
            JsonNode runs = connection.response("runs").at("/result/runs");
            assertThat(runs
                .values()
                .stream()
                .map(value -> value.get("runId").stringValue())
                .toList())
                .containsExactly(firstRun, secondRun);

            firstModel.response.complete(finalTurn("first-answer", "first complete"));
            secondModel.response.complete(finalTurn("second-answer", "second complete"));
            assertThat(List.of(connection.event("run/completed", 1), connection.event("run/completed", 2)))
                .extracting(value -> value.at("/params/runId").stringValue())
                .containsExactlyInAnyOrder(firstRun, secondRun);

            connection.send(request("stop", "runtime/shutdown", "{}"));
            connection.response("stop");
        }
    }

    @Test
    @Timeout(30)
    void approvalPatchObservedHostCommandDiffAndArtifactRoundTrip() throws Exception {
        Path source = root.resolve("Approve.java");
        Path classes = Files.createDirectories(root.resolve("target/classes"));
        Files.writeString(source, "final class Approve { int value() { return 1; } }\n");
        String originalDigest = sha256(Files.readAllBytes(source));
        String patchArguments = JSON.writeValueAsString(Map.of("files",
                List.of(Map.of("path", "Approve.java", "expectedSha256", originalDigest, "replacements",
                        List.of(Map.of("oldText", "return 1", "newText", "return 2"))))));
        byte[] retainedPatch = "@@ -1 +1 @@\n-old\n+reviewed\n".getBytes(StandardCharsets.UTF_8);
        String retainedPatchDigest = sha256(retainedPatch);
        String retainedPatchUri = "artifact://1234567890abcdef1234567890abcdef";
        CodeWorkspaceDiffEntry retainedDiff = new CodeWorkspaceDiffEntry("s"
                + "rc/Reviewed.java", "absent", "b".repeat(64), 1, 1, retainedPatchUri, retainedPatchDigest,
                retainedPatch.length, true, "", "");
        List<String> javac = List.of(Path.of(System.getProperty("java.home"), "bin", "javac").toString(), "-verbose",
                "-d", classes.toString(), source.toString());
        String providerCallId = "patch\n\tcall";
        ScriptedModel model = new ScriptedModel("app-server-e2e")
            .enqueue(
                    toolTurn("m1", new ToolCall(ToolCallId.of(providerCallId), "apply_patch", patchArguments),
                            new ModelUsage(10, 2, new BigDecimal("0.01"))))
            .enqueue(
                    toolTurn("m2",
                            new ToolCall(ToolCallId.of("compile-call"), "run_command",
                                    JSON.writeValueAsString(Map.of("argv", javac))),
                            new ModelUsage(20, 3, new BigDecimal("0.02"))))
            .enqueue(finalTurn("m3", "Approved change compiled", new ModelUsage(30, 4, new BigDecimal("0.03"))),
                    List.of(new ModelStreamEvent.OutputTextDelta("Approved "),
                            new ModelStreamEvent.OutputTextDelta("change compiled")));
        List<String> archivedSessions = new ArrayList<>();
        List<String> deletedSessions = new ArrayList<>();
        List<String> renamedSessions = new ArrayList<>();
        List<String> forkedSessions = new ArrayList<>();
        CodeProductHost productHost = new CodeProductHost() {
            @Override
            public Set<CodeProductCapability> capabilities() {
                return Set.of(CodeProductCapability.SESSION_ARCHIVE, CodeProductCapability.SESSION_DELETE,
                        CodeProductCapability.SESSION_RENAME, CodeProductCapability.SESSION_FORK,
                        CodeProductCapability.SESSION_RUN_EVIDENCE);
            }

            @Override
            public Optional<CodeSessionSummary> renameSession(SessionId sessionId, String title) {
                renamedSessions.add(sessionId.value() + ":" + title);
                return Optional.of(
                        new CodeSessionSummary(sessionId, title, Instant.parse("2026-08-09T11:00:00Z"), 1, "deepseek",
                                "deepseek-v4-flash", "high", 65_536, CodeSessionCompletion.COMPLETED,
                                CodeSessionContinuation.NORMAL, Optional.empty(), 0, CodeTaskOutcome.UNAVAILABLE,
                                CodeExecutionEnvironmentKind.LOCAL));
            }

            @Override
            public boolean archiveSession(SessionId sessionId, boolean archived) {
                archivedSessions.add(sessionId.value() + ":" + archived);
                return true;
            }

            @Override
            public SessionDeletionOutcome deleteSession(SessionId sessionId) {
                deletedSessions.add(sessionId.value());
                return new SessionDeletionOutcome(true, false);
            }

            @Override
            public CodeSessionFork forkSession(SessionId sourceSessionId, SessionId targetSessionId) {
                forkedSessions.add(sourceSessionId.value() + ":" + targetSessionId.value());
                return new CodeSessionFork(sourceSessionId, targetSessionId, 4, "deepseek", "deepseek-v4-flash", "high",
                        65_536, Instant.parse("2026-08-09T12:00:00Z"));
            }

            @Override
            public Optional<CodeSessionRunDiffPage> sessionRunDiff(SessionId sessionId, long sessionVersion,
                    RunId retainedRunId, int cursor, int maxEntries) {
                assertThat(sessionId.value()).isEqualTo("inactive-session");
                assertThat(sessionVersion).isEqualTo(4);
                assertThat(retainedRunId.value()).isEqualTo("retained-run");
                assertThat(cursor).isZero();
                return Optional.of(
                        new CodeSessionRunDiffPage(sessionId, sessionVersion, retainedRunId, cursor,
                                List.of(retainedDiff), -1, 1, false));
            }

            @Override
            public Optional<CodeArtifactPage> sessionRunArtifact(String uri,
                    String digest, long totalBytes, long offset, int maxBytes) {
                assertThat(uri).isEqualTo(retainedPatchUri);
                assertThat(digest).isEqualTo(retainedPatchDigest);
                assertThat(totalBytes).isEqualTo(retainedPatch.length);
                int start = Math.toIntExact(offset);
                int end = Math.min(retainedPatch.length, start + maxBytes);
                return Optional.of(
                        new CodeArtifactPage(uri, digest, totalBytes, offset,
                                Arrays.copyOfRange(retainedPatch, start, end), end == retainedPatch.length));
            }

            @Override
            public CodeTask open(CodeTaskRequest request) {
                return task(model, request.approvals());
            }
        };
        LongoAppServer server = new LongoAppServer("e2e-runtime", productHost);

        try (Connection connection = new Connection(server)) {
            connection.send(
                    request("init", "initialize",
                            "{\"protocolVersion\":\"2\"," + "\"clientVersion\":\"e2e\"," + "\"capabilities\":{" + capabilities() + "}}"));
            JsonNode initialized = connection.response("init");
            assertThat(initialized.get("result").get("protocolVersion").stringValue()).isEqualTo("2");
            assertThat(connection.event("initialized").get("params").get("authoritative").booleanValue()).isTrue();

            connection.send(
                    request("start", "run/start",
                            "{\"prompt\":" + promptJson("Patch and compile") + ","
                            + "\"inputId\":\"msg-patch-and-compile\","
                            + "\"sessionId\":\"active-session\",\"intent\":\"NORMAL\","
                            + "\"approvalPolicy\":\"REQUEST_APPROVAL\",\"collaborationMode\":\"DEFAULT\",\"modelProfileId\":\"\",\"metadata\":{}}"));
            JsonNode started = connection.response("start");
            String runId = started.get("result").get("runId").stringValue();
            assertThat(runId).isNotBlank();

            JsonNode approval = connection.event("approval/requested");
            JsonNode approvalData = approval.get("params").get("data");
            String approvalId = approvalData.get("approvalId").stringValue();
            assertThat(approval.get("params").get("toolCallId").stringValue()).isEqualTo(providerCallId);
            assertThat(approvalData.get("call").get("callId").stringValue()).isEqualTo(providerCallId);
            assertThat(approvalData.get("call").get("argumentsJson").stringValue()).isEqualTo(patchArguments);
            assertThat(approvalData.get("call").get("argumentsSha256").stringValue())
                .isEqualTo(sha256(patchArguments.getBytes(StandardCharsets.UTF_8)));

            connection.send(
                    request("snapshot-running", "runtime/snapshot",
                            "{\"runId\":\"" + runId + "\",\"snapshotSequence\":0,\"cursor\":0,\"maxEvents\":128}"));
            JsonNode runningSnapshot = connection.response("snapshot-running").get("result");
            assertThat(runningSnapshot.get("lifecycle").stringValue()).isEqualTo("RUNNING");
            assertThat(runningSnapshot.get("runId").stringValue()).isEqualTo(runId);
            assertThat(runningSnapshot.get("complete").booleanValue()).isTrue();
            assertThat(runningSnapshot
                .get("events")
                .values()
                .stream()
                .map(value -> value.get("type").stringValue())
                .toList())
                .contains("run/started", "approval/requested");
            assertThat(runningSnapshot.get("nextCursor").intValue()).isEqualTo(-1);

            connection.send(
                    request("rename-inactive", "session/rename",
                            "{\"sessionId\":\"inactive-session\",\"title\":\"Reviewed inactive task\"}"));
            assertThat(connection.response("rename-inactive").get("result").get("renamed").booleanValue()).isTrue();
            connection.send(
                    request("rename-active", "session/rename",
                            "{\"sessionId\":\"active-session\",\"title\":\"Running task title\"}"));
            assertThat(connection.response("rename-active").get("result").get("renamed").booleanValue()).isTrue();
            assertThat(renamedSessions)
                .containsExactly("inactive-session:Reviewed inactive task", "active-session:Running task title");

            connection.send(
                    request("fork-inactive", "session/fork",
                            "{\"sourceSessionId\":\"inactive-session\",\"targetSessionId\":\"branch-session\","
                            + "\"sourceVersion\":-1,\"modelProfile\":\"INHERIT\"}"));
            assertThat(connection.response("fork-inactive").get("result").get("targetSessionId").stringValue())
                .isEqualTo("branch-session");
            assertThat(forkedSessions).containsExactly("inactive-session:branch-session");

            connection.send(
                    request("inactive-diff", "session/run/diff",
                            "{\"sessionId\":\"inactive-session\",\"sessionVersion\":4,\"runId\":\"retained-run\","
                            + "\"cursor\":0,\"maxEntries\":8}"));
            JsonNode inactiveDiff = connection.response("inactive-diff").get("result");
            assertThat(inactiveDiff.get("found").booleanValue()).isTrue();
            assertThat(inactiveDiff.get("entries").get(0).get("patchUri").stringValue()).isEqualTo(retainedPatchUri);
            connection.send(
                    request("inactive-patch", "artifact/read",
                            "{\"uri\":\"" + retainedPatchUri + "\",\"offset\":0,\"maxBytes\":65536}"));
            assertThat(Base64
                .getDecoder()
                .decode(connection.response("inactive-patch").get("result").get("data").stringValue()))
                .isEqualTo(retainedPatch);

            connection.send(
                    request("archive-inactive", "session/archive",
                            "{\"sessionId\":\"inactive-session\",\"archived\":true}"));
            assertThat(connection.response("archive-inactive").get("result").get("archived").booleanValue()).isTrue();
            connection.send(
                    request("archive-active", "session/archive",
                            "{\"sessionId\":\"active-session\"," + "\"archived\":true}"));
            assertThat(connection
                .response("archive-active")
                .get("error")
                .get("data")
                .get("reasonCode")
                .stringValue())
                .isEqualTo("protocol.invalid-state");
            assertThat(archivedSessions).containsExactly("inactive-session:true");

            connection.send(request("delete-inactive", "session/delete", "{\"sessionId\":\"inactive-session\"}"));
            assertThat(connection.response("delete-inactive").get("result").get("deleted").booleanValue()).isTrue();
            connection.send(request("delete-active", "session/delete", "{\"sessionId\":\"active-session\"}"));
            assertThat(connection
                .response("delete-active")
                .get("error")
                .get("data")
                .get("reasonCode")
                .stringValue())
                .isEqualTo("protocol.invalid-state");
            assertThat(deletedSessions).containsExactly("inactive-session");

            connection.send(
                    request("approve-invalid-reason", "approval/respond",
                            "{\"approvalId\":\"" + approvalId + "\",\"outcome\":\"APPROVED\",\"scope\":\"ONCE\","
                            + "\"actor\":\"test-user\",\"reason\":\"Unsafe\\u202ereason\"}"));
            assertThat(connection.response("approve-invalid-reason").has("error")).isTrue();

            connection.send(
                    request("approve", "approval/respond",
                            "{\"approvalId\":\"" + approvalId + "\",\"outcome\":\"APPROVED\"," + "\"scope\":\"ONCE\","
                            + "\"actor\":\"test-user\"," + "\"reason\":\"Reviewed exact patch\\n\\tKeep audit detail\"}"));
            JsonNode accepted = connection.response("approve");
            assertThat(accepted.get("result").get("accepted").booleanValue()).isTrue();
            JsonNode resolved = connection.event("approval/resolved");
            JsonNode receipt = resolved.get("params").get("data");
            assertThat(resolved.get("params").get("toolCallId").stringValue()).isEqualTo(providerCallId);
            assertThat(receipt.get("toolCallId").stringValue()).isEqualTo(providerCallId);
            assertThat(receipt.get("outcome").stringValue()).isEqualTo("APPROVED");
            assertThat(receipt.get("scope").stringValue()).isEqualTo("ONCE");
            assertThat(receipt.get("actor").stringValue()).isEqualTo("test-user");
            assertThat(receipt.get("reason").stringValue()).isEqualTo("Reviewed exact patch\n\tKeep audit detail");
            assertThat(receipt.get("toolName").stringValue()).isEqualTo("apply_patch");
            assertThat(receipt.get("argumentsSha256").stringValue())
                .isEqualTo(sha256(patchArguments.getBytes(StandardCharsets.UTF_8)));
            assertThat(receipt.get("automatic").booleanValue()).isFalse();
            assertThat(receipt.get("grantScopeId").stringValue()).isEmpty();

            JsonNode commandProgress = connection.event("tool/progress").get("params");
            assertThat(commandProgress.get("authoritative").booleanValue()).isFalse();
            assertThat(commandProgress.get("data").get("progressKind").stringValue()).isEqualTo("command.output");
            assertThat(commandProgress.get("data").get("phase").stringValue()).isIn("running", "settling");
            assertThat(commandProgress.get("data").get("stdoutBytes").stringValue()).matches("\\d+");

            JsonNode terminal = connection.event("run/completed");
            JsonNode terminalData = terminal.get("params").get("data");
            assertThat(terminal.get("params").get("authoritative").booleanValue()).isTrue();
            assertThat(terminalData.get("status").stringValue()).isEqualTo("COMPLETED");
            assertThat(terminalData.get("verification").get("admitted").booleanValue()).isTrue();
            JsonNode verificationAttempt = terminalData.get("verification").get("attempts").get(0);
            assertThat(verificationAttempt.get("toolCallId").stringValue()).isEqualTo("compile-call");
            assertThat(verificationAttempt.get("command").stringValue()).contains("javac").contains("Approve.java");
            assertThat(verificationAttempt.get("outcome").stringValue()).isEqualTo("PASSED");
            assertThat(verificationAttempt.get("exitCodeKnown").booleanValue()).isTrue();
            assertThat(verificationAttempt.get("exitCode").intValue()).isZero();
            JsonNode execution = terminalData.get("execution");
            assertThat(execution.get("workspaceAuthority").stringValue()).isEqualTo("WORKSPACE_WRITE");
            assertThat(execution.get("commandOccurrences").get(0).get("boundary").stringValue()).isEqualTo("UNCONFINED");
            JsonNode usage = terminalData.get("usage");
            assertThat(usage.get("inputTokens").stringValue()).isEqualTo("60");
            assertThat(usage.get("outputTokens").stringValue()).isEqualTo("9");
            assertThat(usage.get("cost").stringValue()).isEqualTo("0.06");
            assertThat(usage.get("inputTokensReported").booleanValue()).isTrue();
            assertThat(usage.get("outputTokensReported").booleanValue()).isTrue();
            assertThat(usage.get("costReported").booleanValue()).isTrue();
            assertThat(usage.get("complete").booleanValue()).isTrue();
            assertThat(Files.readString(source)).contains("return 2");
            connection.assertRunSequencesIncrease(runId);

            connection.send(
                    request("snapshot-terminal", "runtime/snapshot",
                            "{\"runId\":\"" + runId + "\",\"snapshotSequence\":0,\"cursor\":0,\"maxEvents\":128}"));
            JsonNode terminalSnapshot = connection.response("snapshot-terminal").get("result");
            assertThat(terminalSnapshot.get("lifecycle").stringValue()).isEqualTo("TERMINAL");
            assertThat(terminalSnapshot.get("runId").stringValue()).isEqualTo(runId);
            assertThat(terminalSnapshot
                .get("events")
                .values()
                .stream()
                .map(value -> value.get("type").stringValue())
                .toList())
                .contains("run/completed");
            List<JsonNode> compactDeltas = terminalSnapshot
                .get("events")
                .values()
                .stream()
                .filter(value -> value.get("type").stringValue().equals("assistant/delta"))
                .toList();
            assertThat(compactDeltas).hasSize(1);
            assertThat(compactDeltas.get(0).get("data").get("text").stringValue()).isEqualTo("Approved change compiled");
            List<JsonNode> compactCommandProgress = terminalSnapshot
                .get("events")
                .values()
                .stream()
                .filter(value -> value.get("type").stringValue().equals("tool/progress"))
                .toList();
            assertThat(compactCommandProgress).hasSize(1);
            assertThat(compactCommandProgress.get(0).get("data").get("phase").stringValue()).isEqualTo("settling");

            connection.send(
                    request("diff-1", "workspace/diff", "{\"runId\":\"" + runId + "\",\"cursor\":0,\"maxEntries\":1}"));
            JsonNode firstDiff = connection.response("diff-1").get("result");
            assertThat(firstDiff.get("entries").size()).isEqualTo(1);
            assertThat(firstDiff.get("totalEntries").intValue()).isGreaterThan(0);
            JsonNode diffEntry = firstDiff.get("entries").get(0);
            assertThat(diffEntry.get("path").stringValue()).isEqualTo("Approve.java");
            assertThat(diffEntry.get("baselineDigest").stringValue()).isEqualTo(originalDigest);
            assertThat(diffEntry.get("digest").stringValue()).isEqualTo(sha256(Files.readAllBytes(source)));
            assertThat(diffEntry.get("additions").intValue()).isEqualTo(1);
            assertThat(diffEntry.get("deletions").intValue()).isEqualTo(1);
            assertThat(diffEntry.get("patchAvailable").booleanValue()).isTrue();
            assertThat(diffEntry.get("unavailableReason").stringValue()).isEmpty();
            String patchUri = diffEntry.get("patchUri").stringValue();
            String patchDigest = diffEntry.get("patchDigest").stringValue();
            int patchBytes = diffEntry.get("patchBytes").intValue();
            assertThat(patchUri).startsWith("artifact://");
            assertThat(patchDigest).hasSize(64);
            assertThat(patchBytes).isPositive();
            int nextCursor = firstDiff.get("nextCursor").intValue();
            if (nextCursor >= 0) {
                connection.send(
                        request("diff-2", "workspace/diff",
                                "{\"runId\":\"" + runId + "\",\"cursor\":" + nextCursor + ",\"maxEntries\":256,\"snapshotId\":\""
                                        + firstDiff.get("snapshotId").stringValue() + "\"}"));
                assertThat(connection.response("diff-2").get("result").get("entries").size()).isGreaterThan(0);
            }

            JsonNode artifacts = terminalData.get("artifacts");
            boolean advertisedPatch = false;
            for (int index = 0; index < artifacts.size(); index++) {
                if (patchUri.equals(artifacts.get(index).get("uri").stringValue())) {
                    advertisedPatch = true;
                }
            }
            assertThat(advertisedPatch).isTrue();
            connection.send(
                    request("artifact", "artifact/read",
                            "{\"uri\":\"" + patchUri + "\",\"offset\":0,\"maxBytes\":" + patchBytes + "}"));
            JsonNode page = connection.response("artifact").get("result");
            assertThat(page.get("encoding").stringValue()).isEqualTo("base64");
            assertThat(page.get("digest").stringValue()).isEqualTo(patchDigest);
            assertThat(page.get("totalBytes").intValue()).isEqualTo(patchBytes);
            assertThat(page.get("endOfArtifact").booleanValue()).isTrue();
            byte[] patch = Base64.getDecoder().decode(page.get("data").stringValue());
            assertThat(patch).hasSize(patchBytes);
            assertThat(sha256(patch)).isEqualTo(patchDigest);
            assertThat(new String(patch, StandardCharsets.UTF_8))
                .contains("-final class Approve { int value() { return 1; } }")
                .contains("+final class Approve { int value() { return 2; } }");

            connection.send(request("stop", "runtime/shutdown", "{}"));
            assertThat(connection.response("stop").get("result").get("accepted").booleanValue()).isTrue();
        }
    }

    @Test
    @Timeout(30)
    void replaysDuplicateRequestsAndStreamsTerminalTextBeyondWriterQueue() throws Exception {
        int prefixCharacters = 48 * 1_024 - 1;
        int targetCharacters = 4_190_000;
        String text =
                "x".repeat(prefixCharacters) + "\uD83D\uDE00" + "y".repeat(targetCharacters - prefixCharacters - 2);
        assertThat(text).hasSize(targetCharacters);
        ScriptedModel model = new ScriptedModel("app-server-large-final").enqueue(finalTurn("m1", text));
        LongoAppServer server =
                new LongoAppServer("large-final-runtime", request -> task(model, request.approvals()));

        try (Connection connection = new Connection(server)) {
            String initialize = request("init", "initialize",
                    "{\"protocolVersion\":\"2\"," + "\"clientVersion\":\"large-final\"," + "\"capabilities\":{" + capabilities() + "}}");
            connection.send(initialize);
            JsonNode first = connection.response("init");
            connection.send(
                    request("init", "initialize",
                            "{\"capabilities\":{" + "\"workspaceDiffPages\":true," + "\"artifactRanges\":true,"
                            + "\"approvalRequests\":true,\"questionRequests\":false," + "\"assistantDeltas\":true},"
                            + "\"clientVersion\":\"large-final\"," + "\"protocolVersion\":\"2\"}"));
            assertThat(connection.response("init")).isEqualTo(first);

            connection.send(
                    request("start", "run/start",
                            "{\"prompt\":" + promptJson("Return a large answer") + ","
                            + "\"inputId\":\"msg-large-answer\"," + "\"sessionId\":\"\",\"intent\":\"NORMAL\","
                            + "\"approvalPolicy\":\"REQUEST_APPROVAL\",\"collaborationMode\":\"DEFAULT\",\"modelProfileId\":\"\",\"metadata\":{}}"));
            String runId = connection.response("start").get("result").get("runId").stringValue();
            JsonNode terminal = connection.event("run/completed");
            assertThat(terminal.get("params").get("data").get("status").stringValue()).isEqualTo("ANSWERED");
            assertThat(terminal.get("params").get("data").get("eventProjectionComplete").booleanValue()).isTrue();

            StringBuilder reconstructed = new StringBuilder();
            connection
                .events("assistant/final-chunk")
                .forEach(event -> reconstructed.append(event.get("params").get("data").get("text").stringValue()));
            assertThat(reconstructed.toString()).isEqualTo(text);
            JsonNode finalMarker = connection.event("assistant/final");
            assertThat(finalMarker.get("params").get("data").get("sha256").stringValue())
                .isEqualTo(sha256(text.getBytes(StandardCharsets.UTF_8)));
            connection.assertRunSequencesIncrease(runId);

            connection.send(request("stop", "runtime/shutdown", "{}"));
            assertThat(connection.response("stop").get("result").get("accepted").booleanValue()).isTrue();
        }
    }

    @Test
    @Timeout(30)
    void preservesExactFinalTextDigestsAcrossLiveAndTerminalEvidence() throws Exception {
        List<Map.Entry<String, String>> fixtures = List.of(
                Map.entry("CompileFlow \uD83D\uDE00", "109a327649b4f2c86600559e12c03b964885f5cef94d937e370a87e1bda3b94d"),
                Map.entry("?", "8a8de823d5ed3e12746a62ef169bcf372be0ca44f0a1236abc35df05d96928e1"),
                Map.entry("\uFFFD", "83d544ccc223c057d2bf80d3f2a32982c32c3c0db8e2674820da5064783fb097"),
                Map.entry("\uD800", "9ec23d79a7430da182d3a7b64c4d53e69a0512b3f0288cbf9cedaca5ab0792d3"),
                Map.entry("\uD801", "df2fec7a8910ce9bb0c3ab7e3de0ad9c5d3a69297128440e2a3a9a17c61a144f"),
                Map.entry("\uDC00", "ff7a7ebda783f049b6bc1e4efdf72a2f377ddc4b741c868a0c0442ddce6d1f56"),
                Map.entry("prefix \uD800 suffix \uD83D\uDE00", "12e0e18bce133055c8e8329e03b72011611b115f6319c1525c6cd5805b0973db"));
        for (Map.Entry<String, String> fixture : fixtures) {
            String text = fixture.getKey();
            ScriptedModel model = new ScriptedModel("exact-final").enqueue(finalTurn("answer", text));
            LongoAppServer server =
                    new LongoAppServer("exact-final", request -> task(model, request.approvals()));
            try (Connection connection = new Connection(server)) {
                connection.send(request("init", "initialize",
                        "{\"protocolVersion\":\"2\",\"clientVersion\":\"exact-final\","
                        + "\"capabilities\":{" + capabilities() + "}}"));
                connection.response("init");
                connection.send(request("start", "run/start",
                        "{\"prompt\":" + promptJson("Preserve the exact answer")
                        + ",\"inputId\":\"msg-exact-answer\",\"sessionId\":\"\",\"intent\":\"NORMAL\","
                        + "\"approvalPolicy\":\"REQUEST_APPROVAL\",\"collaborationMode\":\"DEFAULT\","
                        + "\"modelProfileId\":\"\",\"metadata\":{}}"));
                String runId = connection.response("start").get("result").get("runId").stringValue();
                JsonNode terminal = connection.event("run/completed").get("params").get("data");
                assertThat(terminal.get("status").stringValue()).isEqualTo("ANSWERED");
                assertThat(terminal.get("eventProjectionComplete").booleanValue()).isTrue();
                StringBuilder reconstructed = new StringBuilder();
                connection.events("assistant/final-chunk").forEach(event ->
                        reconstructed.append(event.get("params").get("data").get("text").stringValue()));
                assertThat(reconstructed.toString()).isEqualTo(text);
                JsonNode marker = connection.event("assistant/final").get("params").get("data");
                assertThat(marker.get("sha256").stringValue()).isEqualTo(fixture.getValue());
                assertThat(terminal.get("finalTextSha256").stringValue()).isEqualTo(fixture.getValue());
                assertThat(marker.get("characters").intValue()).isEqualTo(text.length());
                connection.assertRunSequencesIncrease(runId);
            }
        }
    }

    @Test
    @Timeout(30)
    void projectsProductProviderEvidenceWithoutExposingModelContent() throws Exception {
        ModelStreamEvent providerEvidence = new ModelStreamEvent.ProviderEvent("product.provider-call-v1",
                Map.ofEntries(Map.entry("call", "1"), Map.entry("outcome", "SETTLED"), Map.entry("inputTokens", "1200"),
                        Map.entry("cacheReadInputTokens", "900"), Map.entry("cacheWriteInputTokens", "0"),
                        Map.entry("outputTokens", "340"), Map.entry("reasoningOutputTokens", "120"),
                        Map.entry("inputTokensReported", "true"), Map.entry("cacheReadInputTokensReported", "true"),
                        Map.entry("cacheWriteInputTokensReported", "false"), Map.entry("outputTokensReported", "true"),
                        Map.entry("reasoningOutputTokensReported", "true"), Map.entry("firstEventMillis", "710"),
                        Map.entry("completionMillis", "2450"), Map.entry("normalized", "true")));
        ScriptedModel model =
                new ScriptedModel("provider-evidence").enqueue(finalTurn("m1", "done"), List.of(providerEvidence));
        LongoAppServer server =
                new LongoAppServer("provider-evidence", request -> task(model, request.approvals()));

        try (Connection connection = new Connection(server)) {
            connection.send(
                    request("init", "initialize",
                            "{\"protocolVersion\":\"2\",\"clientVersion\":\"provider-evidence\"," + "\"capabilities\":{" + capabilities() + "}}"));
            connection.response("init");
            connection.send(
                    request("start", "run/start",
                            "{\"prompt\":" + promptJson("Measure one Provider call")
                            + ",\"inputId\":\"msg-provider-evidence\"," + "\"sessionId\":\"\",\"intent\":\"NORMAL\","
                            + "\"approvalPolicy\":\"REQUEST_APPROVAL\",\"collaborationMode\":\"DEFAULT\",\"modelProfileId\":\"\",\"metadata\":{}}"));
            connection.response("start");

            JsonNode event = connection.event("provider/call");
            JsonNode data = event.get("params").get("data");
            assertThat(event.get("params").get("authoritative").booleanValue()).isTrue();
            assertThat(data.get("providerCode").stringValue()).isEqualTo("product.provider-call-v1");
            assertThat(data.get("cacheReadInputTokens").stringValue()).isEqualTo("900");
            assertThat(data.get("reasoningOutputTokens").stringValue()).isEqualTo("120");
            assertThat(data.toString()).doesNotContain("done").doesNotContain("Measure one Provider call");
            JsonNode accepted = connection.event("assistant/end").get("params").get("data");
            assertThat(accepted.get("contentDigestVersion").stringValue()).isEqualTo("compileflow.message-content.v2");
            assertThat(accepted.get("contentSha256").stringValue())
                .isEqualTo("a977e0a2440b89a25730a1ae36dcce5b66e4a7355b905fc79a1683121f118f81");
            assertThat(accepted.toString()).doesNotContain("done").doesNotContain("Measure one Provider call");
            connection.event("run/completed");
        }
    }

    @Test
    @Timeout(30)
    void projectsBoundedProviderRetryProgressWithoutExposingDiagnostics() throws Exception {
        ModelStreamEvent retry = new ModelStreamEvent.ProviderEvent("product.provider-retry-v1",
                Map.of("phase", "BACKOFF", "failureCode", "DEEPSEEK_HTTP_429", "failedAttempt", "1", "nextAttempt", "2",
                        "maxAttempts", "3", "delayMillis", "500", "privateDiagnostic",
                        "provider response body must stay local"));
        ScriptedModel model = new ScriptedModel("provider-retry").enqueue(finalTurn("m1", "done"), List.of(retry));
        LongoAppServer server =
                new LongoAppServer("provider-retry", request -> task(model, request.approvals()));

        try (Connection connection = new Connection(server)) {
            connection.send(
                    request("init", "initialize",
                            "{\"protocolVersion\":\"2\",\"clientVersion\":\"provider-retry\"," + "\"capabilities\":{" + capabilities() + "}}"));
            connection.response("init");
            connection.send(
                    request("start", "run/start",
                            "{\"prompt\":" + promptJson("Retry one known failure")
                            + ",\"inputId\":\"msg-provider-retry\",\"sessionId\":\"\",\"intent\":\"NORMAL\","
                            + "\"approvalPolicy\":\"REQUEST_APPROVAL\",\"collaborationMode\":\"DEFAULT\",\"modelProfileId\":\"\",\"metadata\":{}}"));
            connection.response("start");

            JsonNode event = connection.event("provider/retry");
            JsonNode data = event.get("params").get("data");
            assertThat(event.get("params").get("authoritative").booleanValue()).isFalse();
            assertThat(data.get("providerCode").stringValue()).isEqualTo("product.provider-retry-v1");
            assertThat(data.get("phase").stringValue()).isEqualTo("BACKOFF");
            assertThat(data.get("nextAttempt").stringValue()).isEqualTo("2");
            assertThat(data.get("maxAttempts").stringValue()).isEqualTo("3");
            assertThat(data.toString()).doesNotContain("provider response body must stay local");
            connection.event("run/completed");
        }
    }

    @Test
    @Timeout(30)
    void projectsDeepSeekReasoningActivityWithoutExposingReasoningContent() throws Exception {
        List<ModelStreamEvent> activity = List.of(new ModelStreamEvent.ProviderEvent("deepseek.reasoning.started",
                        Map.of()),
                new ModelStreamEvent.ProviderEvent("deepseek.reasoning.progress",
                        Map.of("characters", "4096", "secretReasoning", "must-not-cross-app-protocol")));
        ScriptedModel model = new ScriptedModel("reasoning-activity").enqueue(finalTurn("m1", "done"), activity);
        LongoAppServer server =
                new LongoAppServer("reasoning-activity", request -> task(model, request.approvals()));

        try (Connection connection = new Connection(server)) {
            connection.send(
                    request("init", "initialize",
                            "{\"protocolVersion\":\"2\",\"clientVersion\":\"reasoning-activity\"," + "\"capabilities\":{" + capabilities() + "}}"));
            connection.response("init");
            connection.send(
                    request("start", "run/start",
                            "{\"prompt\":" + promptJson("Observe model activity")
                            + ",\"inputId\":\"msg-reasoning-activity\"," + "\"sessionId\":\"\",\"intent\":\"NORMAL\","
                            + "\"approvalPolicy\":\"REQUEST_APPROVAL\",\"collaborationMode\":\"DEFAULT\",\"modelProfileId\":\"\",\"metadata\":{}}"));
            connection.response("start");

            JsonNode started = connection.event("provider/progress", 1).get("params").get("data");
            JsonNode progressed = connection.event("provider/progress", 2).get("params").get("data");
            assertThat(started.get("providerCode").stringValue()).isEqualTo("deepseek.reasoning.started");
            assertThat(progressed.get("providerCode").stringValue()).isEqualTo("deepseek.reasoning.progress");
            assertThat(progressed.get("characters").stringValue()).isEqualTo("4096");
            assertThat(progressed.toString()).doesNotContain("must-not-cross-app-protocol");
            connection.event("run/completed");
        }
    }

    @Test
    @Timeout(30)
    void terminalDisclosesAnIncompleteRuntimeEventProjection() throws Exception {
        List<ModelStreamEvent> deltas = IntStream
            .range(0, 10)
            .mapToObj(index -> (ModelStreamEvent) new ModelStreamEvent.OutputTextDelta("x"))
            .toList();
        ScriptedModel model = new ScriptedModel("bounded-runtime-events").enqueue(finalTurn("m1", "done"), deltas);
        LongoAppServer server =
                new LongoAppServer("bounded-runtime-events", request -> task(model, request.approvals(), 8));

        try (Connection connection = new Connection(server)) {
            connection.send(
                    request("init", "initialize",
                            "{\"protocolVersion\":\"2\",\"clientVersion\":\"bounded-runtime-events\","
                            + "\"capabilities\":{" + capabilities() + "}}"));
            connection.response("init");
            connection.send(
                    request("start", "run/start",
                            "{\"prompt\":" + promptJson("Return a bounded answer") + ","
                            + "\"inputId\":\"msg-bounded-runtime-events\",\"sessionId\":\"\","
                            + "\"intent\":\"NORMAL\",\"approvalPolicy\":\"REQUEST_APPROVAL\",\"collaborationMode\":\"DEFAULT\",\"modelProfileId\":\"\","
                            + "\"metadata\":{}}"));
            connection.response("start");

            JsonNode terminal = connection.event("run/completed");
            assertThat(terminal.get("params").get("data").get("eventProjectionComplete").booleanValue()).isFalse();
        }
    }

    @Test
    @Timeout(30)
    void missingApprovalCapabilityFailsClosedWithoutStallingEvents() throws Exception {
        Path source = root.resolve("Denied.java");
        Files.writeString(source, "final class Denied { int value() { return 1; } }\n");
        String original = Files.readString(source);
        String arguments = JSON.writeValueAsString(Map.of("files",
                List.of(Map.of("path", "Denied.java", "expectedSha256", sha256(Files.readAllBytes(source)),
                        "replacements", List.of(Map.of("oldText", "return 1", "newText", "return 2"))))));
        ScriptedModel model = new ScriptedModel("approval-fail-closed")
            .enqueue(toolTurn("m1", new ToolCall(ToolCallId.of("denied-patch"), "apply_patch", arguments)));
        LongoAppServer server =
                new LongoAppServer("approval-fail-closed-runtime", request -> task(model, request.approvals()));

        try (Connection connection = new Connection(server)) {
            connection.send(
                    request("init", "initialize",
                            "{\"protocolVersion\":\"2\"," + "\"clientVersion\":\"no-approval\"," + "\"capabilities\":{"
                            + "\"assistantDeltas\":true," + "\"approvalRequests\":false,\"questionRequests\":false," + "\"artifactRanges\":true,"
                            + "\"workspaceDiffPages\":true}}"));
            connection.response("init");
            connection.event("initialized");
            connection.send(
                    request("start", "run/start",
                            "{\"prompt\":" + promptJson("Attempt a governed patch") + ","
                            + "\"inputId\":\"msg-governed-patch\"," + "\"sessionId\":\"\",\"intent\":\"NORMAL\","
                            + "\"approvalPolicy\":\"REQUEST_APPROVAL\",\"collaborationMode\":\"DEFAULT\",\"modelProfileId\":\"\",\"metadata\":{}}"));
            connection.response("start");

            JsonNode warning = connection.event("warning/protocol-bound");
            assertThat(warning.get("params").get("data").get("representable").booleanValue()).isFalse();
            JsonNode resolved = connection.event("approval/resolved");
            assertThat(resolved.get("params").get("data").get("outcome").stringValue()).isEqualTo("REJECTED");
            JsonNode terminal = connection.event("run/failed");
            assertThat(terminal.get("params").get("data").get("runtimeTermination").stringValue()).isEqualTo("REJECTED");
            assertThat(Files.readString(source)).isEqualTo(original);

            connection.send(request("stop", "runtime/shutdown", "{}"));
            connection.response("stop");
        }
    }

    @Test
    @Timeout(30)
    void readsAnAuthoritativeWorkspaceDiffWhileTheRunIsStillActive() throws Exception {
        Path source = root.resolve("LiveReview.java");
        Path later = root.resolve("ZLiveReview.java");
        Files.writeString(source, "final class LiveReview { int value() { return 1; } }\n");
        Files.writeString(later, "final class ZLiveReview { int value() { return 1; } }\n");
        String openingDigest = sha256(Files.readAllBytes(source));
        BlockingModel model = new BlockingModel();
        LongoAppServer server =
                new LongoAppServer("live-review-runtime", request -> task(model, request.approvals()));

        try (Connection connection = new Connection(server)) {
            connection.send(
                    request("init", "initialize",
                            "{\"protocolVersion\":\"2\"," + "\"clientVersion\":\"live-review\"," + "\"capabilities\":{" + capabilities() + "}}"));
            connection.response("init");
            connection.event("initialized");
            connection.send(
                    request("start", "run/start",
                            "{\"prompt\":" + promptJson("Keep the task active for live Review") + ","
                            + "\"inputId\":\"msg-live-review\"," + "\"sessionId\":\"\",\"intent\":\"NORMAL\","
                            + "\"approvalPolicy\":\"REQUEST_APPROVAL\",\"collaborationMode\":\"DEFAULT\",\"modelProfileId\":\"\",\"metadata\":{}}"));
            String runId = connection.response("start").get("result").get("runId").stringValue();
            connection.event("assistant/start");
            assertThat(model.awaitEntered()).isTrue();

            Files.writeString(source, "final class LiveReview { int value() { return 2; } }\n");
            Files.writeString(later, "final class ZLiveReview { int value() { return 2; } }\n");
            String laterSnapshotDigest = sha256(Files.readAllBytes(later));
            connection.send(
                    request("live-diff", "workspace/diff", "{\"runId\":\"" + runId + "\",\"cursor\":0,\"maxEntries\":1}"));
            JsonNode liveDiff = connection.response("live-diff").get("result");

            assertThat(liveDiff.get("entries").size()).isEqualTo(1);
            assertThat(liveDiff.get("totalEntries").intValue()).isEqualTo(2);
            assertThat(liveDiff.get("nextCursor").intValue()).isEqualTo(1);
            JsonNode entry = liveDiff.get("entries").get(0);
            assertThat(entry.get("path").stringValue()).isEqualTo("LiveReview.java");
            assertThat(entry.get("baselineDigest").stringValue()).isEqualTo(openingDigest);
            assertThat(entry.get("digest").stringValue()).isEqualTo(sha256(Files.readAllBytes(source)));
            assertThat(entry.get("patchAvailable").booleanValue()).isTrue();
            connection.send(
                    request("live-patch", "artifact/read",
                            "{\"uri\":\"" + entry.get("patchUri").stringValue() + "\",\"offset\":0,\"maxBytes\":"
                            + entry.get("patchBytes").intValue() + "}"));
            assertThat(connection.response("live-patch").get("result").get("endOfArtifact").booleanValue()).isTrue();
            // Active workspace state may advance between page reads. Cursor 1
            // must remain bound to cursor 0 instead of silently splicing in a
            // newer tree.
            Files.writeString(later, "final class ZLiveReview { int value() { return 3; } }\n");
            connection.send(
                    request("live-diff-next", "workspace/diff",
                            "{\"runId\":\"" + runId + "\",\"cursor\":1,\"maxEntries\":1,\"snapshotId\":\""
                                    + liveDiff.get("snapshotId").stringValue() + "\"}"));
            JsonNode laterEntry = connection.response("live-diff-next").get("result").get("entries").get(0);
            assertThat(laterEntry.get("path").stringValue()).isEqualTo("ZLiveReview.java");
            assertThat(laterEntry.get("digest").stringValue()).isEqualTo(laterSnapshotDigest);
            assertThat(laterEntry.get("digest").stringValue()).isNotEqualTo(sha256(Files.readAllBytes(later)));
            connection.send(request("refresh", "workspace/diff",
                    "{\"runId\":\"" + runId + "\",\"cursor\":0,\"maxEntries\":1}"));
            var refreshed = connection.response("refresh").get("result");
            assertThat(refreshed.get("snapshotId")).isNotEqualTo(liveDiff.get("snapshotId"));
            connection.send(request("stale-page", "workspace/diff",
                    "{\"runId\":\"" + runId + "\",\"cursor\":1,\"maxEntries\":1,\"snapshotId\":\""
                            + liveDiff.get("snapshotId").stringValue() + "\"}"));
            assertThat(connection.response("stale-page").has("error")).isTrue();

            connection.send(
                    request("cancel", "run/cancel", "{\"runId\":\"" + runId + "\",\"reason\":\"Test complete\"}"));
            connection.response("cancel");
            connection.event("run/failed");
            connection.send(request("stop", "runtime/shutdown", "{}"));
            connection.response("stop");
        }
    }

    @Test
    @Timeout(30)
    void cancellationMarksAnInFlightModelUnknownAndProducesOneTaskFinal() throws Exception {
        BlockingModel model = new BlockingModel();
        LongoAppServer server =
                new LongoAppServer("cancel-runtime", request -> task(model, request.approvals()));

        try (Connection connection = new Connection(server)) {
            connection.send(
                    request("init", "initialize",
                            "{\"protocolVersion\":\"2\"," + "\"clientVersion\":\"cancel\"," + "\"capabilities\":{" + capabilities() + "}}"));
            connection.response("init");
            connection.event("initialized");
            connection.send(
                    request("start", "run/start",
                            "{\"prompt\":" + promptJson("Wait for cancellation") + ","
                            + "\"inputId\":\"msg-wait-cancel\"," + "\"sessionId\":\"\",\"intent\":\"NORMAL\","
                            + "\"approvalPolicy\":\"REQUEST_APPROVAL\",\"collaborationMode\":\"DEFAULT\",\"modelProfileId\":\"\",\"metadata\":{}}"));
            String runId = connection.response("start").get("result").get("runId").stringValue();
            connection.event("assistant/start");
            assertThat(model.awaitEntered()).isTrue();

            connection.send(
                    request("cancel", "run/cancel", "{\"runId\":\"" + runId + "\",\"reason\":\"User cancelled\"}"));
            assertThat(connection.response("cancel").get("result").get("accepted").booleanValue()).isTrue();
            JsonNode terminal = connection.event("run/failed");
            assertThat(terminal.get("params").get("data").get("runtimeTermination").stringValue())
                .isEqualTo("MODEL_OUTCOME_UNKNOWN");
            assertThat(connection.events("run/completed")).isEmpty();
            assertThat(connection.events("run/failed")).hasSize(1);

            connection.send(request("stop", "runtime/shutdown", "{}"));
            connection.response("stop");
        }
    }

    @Test
    @Timeout(30)
    void cancellationAfterCommandDispatchSettlesUnknownAndPreservesWorkspaceEvidence() throws Exception {
        Path dispatched = root.resolve("command-dispatched.txt");
        Path late = root.resolve("command-late.txt");
        List<String> command = List.of(Path.of(System.getProperty("java.home"), "bin", "java").toString(), "-cp",
                System.getProperty("java.class.path"), CancelledCommandFixture.class.getName(), dispatched.toString(),
                late.toString());
        ScriptedModel model = new ScriptedModel("cancel-command")
            .enqueue(
                    toolTurn("cancel-command-turn",
                            new ToolCall(ToolCallId.of("cancel-command-call"), "run_command",
                                    JSON.writeValueAsString(Map.of("argv", command, "timeoutSeconds", 20)))));
        LongoAppServer server =
                new LongoAppServer("cancel-command-runtime", request -> task(model, request.approvals()));

        try (Connection connection = new Connection(server)) {
            connection.send(
                    request("init", "initialize",
                            "{\"protocolVersion\":\"2\"," + "\"clientVersion\":\"cancel-command\","
                            + "\"capabilities\":{" + capabilities() + "}}"));
            connection.response("init");
            connection.event("initialized");
            connection.send(
                    request("start", "run/start",
                            "{\"prompt\":" + promptJson("Run a cancellable workspace command") + ","
                            + "\"inputId\":\"msg-cancel-command\",\"sessionId\":\"\",\"intent\":\"NORMAL\","
                            + "\"approvalPolicy\":\"REQUEST_APPROVAL\",\"collaborationMode\":\"DEFAULT\",\"modelProfileId\":\"\",\"metadata\":{}}"));
            String runId = connection.response("start").get("result").get("runId").stringValue();
            assertThat(awaitContent(dispatched, "dispatched\n", 5, TimeUnit.SECONDS)).isTrue();

            connection.send(
                    request("cancel", "run/cancel", "{\"runId\":\"" + runId + "\",\"reason\":\"User cancelled\"}"));
            assertThat(connection.response("cancel").get("result").get("accepted").booleanValue()).isTrue();
            JsonNode terminal = connection.event("run/failed");
            JsonNode terminalData = terminal.get("params").get("data");
            assertThat(terminalData.get("status").stringValue()).isEqualTo("UNKNOWN");
            assertThat(terminalData.get("runtimeTermination").stringValue()).isEqualTo("TOOL_OUTCOME_UNKNOWN");
            assertThat(terminalData.get("runtimeReasonCode").stringValue()).isEqualTo("TOOL_CANCELLED_OUTCOME_UNKNOWN");
            assertThat(terminalData.get("changeCount").intValue()).isEqualTo(1);
            assertThat(terminalData.get("execution").get("commandOccurrences").size()).isEqualTo(1);
            assertThat(terminalData.get("execution").get("complete").booleanValue()).isTrue();
            JsonNode occurrence = terminalData.get("execution").get("commandOccurrences").get(0);
            assertThat(occurrence.get("toolCallId").stringValue()).isEqualTo("cancel-command-call");
            assertThat(occurrence.get("settlement").get("stage").stringValue()).isEqualTo("UNKNOWN_AFTER_DISPATCH");
            assertThat(occurrence.get("settlement").get("reason").stringValue()).isEqualTo("CANCELLED_AFTER_DISPATCH");
            assertThat(occurrence.get("settlement").get("workspaceStatus").stringValue()).isEqualTo("CAPTURED");
            assertThat(connection.events("operation/unknown")).anySatisfy(event -> {
                assertThat(event.get("params").get("toolCallId").stringValue()).isEqualTo("cancel-command-call");
                assertThat(event.get("params").get("data").get("errorCode").stringValue()).isEqualTo(
                        "TOOL_CANCELLED_OUTCOME_UNKNOWN");
            });
            assertThat(connection.events("run/completed")).isEmpty();
            assertThat(connection.events("run/failed")).hasSize(1);

            connection.send(
                    request("diff", "workspace/diff", "{\"runId\":\"" + runId + "\",\"cursor\":0,\"maxEntries\":16}"));
            JsonNode diff = connection.response("diff").get("result");
            assertThat(diff.get("totalEntries").intValue()).isEqualTo(1);
            assertThat(diff.get("entries").get(0).get("path").stringValue()).isEqualTo("command-dispatched.txt");
            assertThat(Files.readString(dispatched)).isEqualTo("dispatched\n");
            assertThat(awaitExists(late, 3, TimeUnit.SECONDS)).isFalse();

            connection.send(request("stop", "runtime/shutdown", "{}"));
            connection.response("stop");
        }
    }

    @Test
    @Timeout(30)
    void commandTimeoutPreservesExactUnknownEvidenceAndTerminatesTheProcessTree() throws Exception {
        Path dispatched = root.resolve("timeout-dispatched.txt");
        Path late = root.resolve("timeout-late.txt");
        List<String> command = List.of(Path.of(System.getProperty("java.home"), "bin", "java").toString(), "-cp",
                System.getProperty("java.class.path"), CancelledCommandFixture.class.getName(), dispatched.toString(),
                late.toString());
        ScriptedModel model = new ScriptedModel("timeout-command")
            .enqueue(
                    toolTurn("timeout-command-turn",
                            new ToolCall(ToolCallId.of("timeout-command-call"), "run_command",
                                    JSON.writeValueAsString(Map.of("argv", command, "timeoutSeconds", 1)))));
        LongoAppServer server =
                new LongoAppServer("timeout-command-runtime", request -> task(model, request.approvals()));

        try (Connection connection = new Connection(server)) {
            connection.send(
                    request("init", "initialize",
                            "{\"protocolVersion\":\"2\"," + "\"clientVersion\":\"timeout-command\","
                            + "\"capabilities\":{" + capabilities() + "}}"));
            connection.response("init");
            connection.event("initialized");
            connection.send(
                    request("start", "run/start",
                            "{\"prompt\":" + promptJson("Run a time-bounded workspace command") + ","
                            + "\"inputId\":\"msg-timeout-command\",\"sessionId\":\"\",\"intent\":\"NORMAL\","
                            + "\"approvalPolicy\":\"REQUEST_APPROVAL\",\"collaborationMode\":\"DEFAULT\",\"modelProfileId\":\"\",\"metadata\":{}}"));
            String runId = connection.response("start").get("result").get("runId").stringValue();
            JsonNode terminal = connection.event("run/failed");
            JsonNode terminalData = terminal.get("params").get("data");

            assertThat(Files.readString(dispatched)).isEqualTo("dispatched\n");
            assertThat(terminalData.get("status").stringValue()).isEqualTo("UNKNOWN");
            assertThat(terminalData.get("runtimeTermination").stringValue()).isEqualTo("TOOL_OUTCOME_UNKNOWN");
            assertThat(terminalData.get("runtimeReasonCode").stringValue()).isEqualTo(
                    "code.command-timeout-outcome-unknown");
            assertThat(terminalData.get("changeCount").intValue()).isEqualTo(1);
            assertThat(terminalData.get("execution").get("complete").booleanValue()).isTrue();
            JsonNode occurrence = terminalData.get("execution").get("commandOccurrences").get(0);
            assertThat(occurrence.get("toolCallId").stringValue()).isEqualTo("timeout-command-call");
            assertThat(occurrence.get("settlement").get("stage").stringValue()).isEqualTo("UNKNOWN_AFTER_DISPATCH");
            assertThat(occurrence.get("settlement").get("reason").stringValue()).isEqualTo("TIMEOUT_AFTER_DISPATCH");
            assertThat(occurrence.get("settlement").get("workspaceStatus").stringValue()).isEqualTo("CAPTURED");
            assertThat(terminalData.get("artifacts").size()).isGreaterThanOrEqualTo(2);
            assertThat(connection.events("operation/unknown")).anySatisfy(event -> {
                assertThat(event.get("params").get("toolCallId").stringValue()).isEqualTo("timeout-command-call");
                assertThat(event.get("params").get("data").get("errorCode").stringValue())
                    .isEqualTo("code.command-timeout-outcome-unknown");
            });
            assertThat(connection.events("run/completed")).isEmpty();
            assertThat(connection.events("run/failed")).hasSize(1);

            connection.send(
                    request("diff", "workspace/diff", "{\"runId\":\"" + runId + "\",\"cursor\":0,\"maxEntries\":16}"));
            JsonNode diff = connection.response("diff").get("result");
            assertThat(diff.get("totalEntries").intValue()).isEqualTo(1);
            assertThat(diff.get("entries").get(0).get("path").stringValue()).isEqualTo("timeout-dispatched.txt");
            assertThat(awaitExists(late, 3, TimeUnit.SECONDS)).isFalse();

            connection.send(request("stop", "runtime/shutdown", "{}"));
            connection.response("stop");
        }
    }

    @Test
    @Timeout(30)
    void disconnectBeforeApprovalAcknowledgementCannotApplyThePatch() throws Exception {
        Path source = root.resolve("Disconnect.java");
        Files.writeString(source, "final class Disconnect { int value() { return 1; } }\n");
        String original = Files.readString(source);
        String arguments = JSON.writeValueAsString(Map.of("files",
                List.of(Map.of("path", "Disconnect.java", "expectedSha256", sha256(Files.readAllBytes(source)),
                        "replacements", List.of(Map.of("oldText", "return 1", "newText", "return 2"))))));
        ScriptedModel model = new ScriptedModel("disconnect-approval")
            .enqueue(toolTurn("m1", new ToolCall(ToolCallId.of("disconnect-patch"), "apply_patch", arguments)));
        LongoAppServer server =
                new LongoAppServer("disconnect-runtime", request -> task(model, request.approvals()));

        Connection connection = new Connection(server);
        try {
            connection.send(
                    request("init", "initialize",
                            "{\"protocolVersion\":\"2\"," + "\"clientVersion\":\"disconnect\"," + "\"capabilities\":{" + capabilities() + "}}"));
            connection.response("init");
            connection.event("initialized");
            connection.send(
                    request("start", "run/start",
                            "{\"prompt\":" + promptJson("Patch only with approval") + ","
                            + "\"inputId\":\"msg-patch-approval\"," + "\"sessionId\":\"\",\"intent\":\"NORMAL\","
                            + "\"approvalPolicy\":\"REQUEST_APPROVAL\",\"collaborationMode\":\"DEFAULT\",\"modelProfileId\":\"\",\"metadata\":{}}"));
            connection.response("start");
            connection.event("approval/requested");
        } finally {
            connection.close();
        }

        assertThat(Files.readString(source)).isEqualTo(original);
    }

    @Test
    @Timeout(30)
    void shutdownAcknowledgesBeforeCancellingAnActiveRun() throws Exception {
        AtomicBoolean shutdownResponseWritten = new AtomicBoolean();
        ShutdownOrderingModel model = new ShutdownOrderingModel(shutdownResponseWritten);
        LongoAppServer server =
                new LongoAppServer("shutdown-order-runtime", request -> task(model, request.approvals()));

        try (Connection connection = new Connection(server, shutdownResponseWritten)) {
            connection.send(
                    request("init", "initialize",
                            "{\"protocolVersion\":\"2\"," + "\"clientVersion\":\"shutdown-order\","
                            + "\"capabilities\":{" + capabilities() + "}}"));
            connection.response("init");
            connection.event("initialized");
            connection.send(
                    request("start", "run/start",
                            "{\"prompt\":" + promptJson("Wait for orderly shutdown") + ","
                            + "\"inputId\":\"msg-orderly-shutdown\"," + "\"sessionId\":\"\",\"intent\":\"NORMAL\","
                            + "\"approvalPolicy\":\"REQUEST_APPROVAL\",\"collaborationMode\":\"DEFAULT\",\"modelProfileId\":\"\",\"metadata\":{}}"));
            connection.response("start");
            connection.event("assistant/start");
            model.awaitEntered();

            connection.send(request("stop", "runtime/shutdown", "{}"));
            assertThat(connection.response("stop").get("result").get("accepted").booleanValue()).isTrue();
            model.awaitCancellation();
            assertThat(shutdownResponseWritten).isTrue();
            assertThat(model.cancelledBeforeAcknowledgement()).isFalse();
            connection.awaitServer();
        }
    }

    private CodeTask task(AgentModel model,
            ApprovalProvider approvals) {
        return task(model, approvals, 10_000);
    }

    private CodeTask task(AgentModel model, ApprovalProvider approvals,
            int maxReplayEvents) {
        try {
            CodeWorkspace workspace = CodeWorkspace
                .builder(root)
                .artifactDirectory(root.resolve(".artifacts"))
                .build();
            AgentRunner runner = AgentRunners.create(AgentRunnerOptions
                .builder()
                .maxReplayEvents(maxReplayEvents)
                .toolAdmissionGate(
                        new ToolPolicyAdmissionGate(context -> CompletableFuture.completedFuture(
                                        context.call().toolName().equals("apply_patch")
                                        ? PolicyDecision.requireApproval("test.patch-approval",
                                                "Patch requires exact review", "test.patch")
                                        : PolicyDecision.allow("test.allow", "Test permits this tool")), approvals,
                                Set.of(CodeWorkspace.READ_CAPABILITY, CodeWorkspace.WRITE_CAPABILITY,
                                        CodeWorkspace.COMMAND_CAPABILITY), Clock.systemUTC()))
                .build());
            CodeAgentService service = new CodeAgentService(runner, model, workspace);
            return new CodeTask() {
                @Override
                public CodeAgentService service() {
                    return service;
                }

                @Override
                public void close() {
                    runner.close();
                    workspace.close();
                }
            };
        } catch (IOException failure) {
            throw new UncheckedIOException(failure);
        }
    }

    private static ModelResponse toolTurn(String id, ToolCall call) {
        return ModelResponse.completed(AgentMessage.assistant(MessageId.of(id), "", List.of(call)));
    }

    private static ModelResponse toolTurn(String id, ToolCall call, ModelUsage usage) {
        return completed(AgentMessage.assistant(MessageId.of(id), "", List.of(call)), usage);
    }

    private static ModelResponse finalTurn(String id, String text) {
        return ModelResponse.completed(AgentMessage.assistant(MessageId.of(id), text, List.of()));
    }

    private static ModelResponse finalTurn(String id, String text, ModelUsage usage) {
        return completed(AgentMessage.assistant(MessageId.of(id), text, List.of()), usage);
    }

    private static ModelResponse completed(AgentMessage message, ModelUsage usage) {
        return new ModelResponse(message, Optional.empty(), ModelResponseStatus.COMPLETE, "stop", usage, Map.of());
    }

    private static String sha256(byte[] value) {
        try {
            return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(value));
        } catch (NoSuchAlgorithmException impossible) {
            throw new IllegalStateException("SHA-256 is required", impossible);
        }
    }

    private static String request(String id, String method, String params) {
        return "{\"jsonrpc\":\"2.0\",\"id\":" + JSON.writeValueAsString(id) + ",\"method\":"
                + JSON.writeValueAsString(method) + ",\"params\":" + params + "}\n";
    }

    private static String promptJson(String text) {
        return "{\"version\":1,\"parts\":[{\"kind\":\"TEXT\"," + "\"text\":\"" + text + "\",\"referenceType\":\"\","
                + "\"referenceId\":\"\",\"referenceLabel\":\"\","
                + "\"attributes\":{}}],\"attachments\":[],\"metadata\":{}}";
    }

    private static String capabilities() {
        return "\"assistantDeltas\":true,\"approvalRequests\":true,\"questionRequests\":false,"
                + "\"artifactRanges\":true,\"workspaceDiffPages\":true";
    }

    private static boolean awaitContent(Path path, String expected, long timeout, TimeUnit unit)
            throws IOException, InterruptedException {
        long deadline = System.nanoTime() + unit.toNanos(timeout);
        while (System.nanoTime() < deadline) {
            if (Files.exists(path) && Files.readString(path).equals(expected)) {
                return true;
            }
            Thread.sleep(10);
        }
        return Files.exists(path) && Files.readString(path).equals(expected);
    }

    private static boolean awaitExists(Path path, long timeout, TimeUnit unit) throws InterruptedException {
        long deadline = System.nanoTime() + unit.toNanos(timeout);
        while (System.nanoTime() < deadline) {
            if (Files.exists(path)) {
                return true;
            }
            Thread.sleep(10);
        }
        return Files.exists(path);
    }

    private static final class Connection implements AutoCloseable {
        private final PipedOutputStream requests = new PipedOutputStream();
        private final PipedInputStream serverInput;
        private final PipedOutputStream serverOutput = new PipedOutputStream();
        private final PipedInputStream responses;
        private final BufferedWriter requestWriter;
        private final BufferedReader responseReader;
        private final ExecutorService executor = Executors.newSingleThreadExecutor();
        private final Future<?> server;
        private final List<JsonNode> events = new ArrayList<>();
        private int lastFrameBytes;

        private Connection(LongoAppServer appServer) throws IOException {
            this(appServer, null);
        }

        private Connection(LongoAppServer appServer, AtomicBoolean shutdownResponseWritten)
                throws IOException {
            serverInput = new PipedInputStream(requests, 1_048_576);
            responses = new PipedInputStream(serverOutput, 1_048_576);
            requestWriter = new BufferedWriter(new OutputStreamWriter(requests, StandardCharsets.UTF_8));
            responseReader = new BufferedReader(new InputStreamReader(responses, StandardCharsets.UTF_8));
            OutputStream sink = shutdownResponseWritten == null
                    ? serverOutput
                    : new ShutdownResponseTrackingOutputStream(serverOutput, shutdownResponseWritten);
            server = executor.submit(() -> {
                try {
                    appServer.serve(serverInput, sink);
                } catch (IOException failure) {
                    throw new UncheckedIOException(failure);
                }
            });
        }

        void send(String frame) throws IOException {
            requestWriter.write(frame);
            requestWriter.flush();
        }

        JsonNode response(String id) throws Exception {
            for (int index = 0; index < 2_048; index++) {
                JsonNode frame = next();
                observe(frame);
                JsonNode frameId = frame.get("id");
                if (frameId != null && frameId.isString() && frameId.stringValue().equals(id)) {
                    return frame;
                }
            }
            throw new AssertionError("Response not observed: " + id);
        }

        JsonNode event(String type) throws Exception {
            return event(type, 1);
        }

        JsonNode event(String type, int occurrence) throws Exception {
            if (occurrence < 1) {
                throw new IllegalArgumentException("occurrence must be positive");
            }
            for (int index = 0; index < 4_096; index++) {
                List<JsonNode> matches = events(type);
                if (matches.size() >= occurrence) {
                    return matches.get(occurrence - 1);
                }
                JsonNode frame = next();
                observe(frame);
            }
            throw new AssertionError("Event occurrence not observed: " + type + " #" + occurrence);
        }

        void assertRunSequencesIncrease(String runId) {
            long previous = 0;
            for (JsonNode event : events) {
                JsonNode params = event.get("params");
                if (!params.get("runId").stringValue().equals(runId)) {
                    continue;
                }
                long sequence = params.get("sequence").longValue();
                assertThat(sequence).isGreaterThan(previous);
                previous = sequence;
            }
        }

        List<JsonNode> events(String type) {
            return events
                .stream()
                .filter(event -> event.get("params").get("type").stringValue().equals(type))
                .toList();
        }

        private JsonNode next() throws Exception {
            String line = responseReader.readLine();
            if (line == null) {
                server.get(5, TimeUnit.SECONDS);
                throw new AssertionError("Protocol output closed unexpectedly");
            }
            lastFrameBytes = line.getBytes(StandardCharsets.UTF_8).length;
            return JSON.readTree(line);
        }

        private void observe(JsonNode frame) {
            if (isEvent(frame) && !events.contains(frame)) {
                events.add(frame);
            }
        }

        private static boolean isEvent(JsonNode frame) {
            JsonNode method = frame.get("method");
            return method != null && method.isString() && method.stringValue().equals("run/event");
        }

        @Override
        public void close() throws IOException {
            try {
                requestWriter.close();
                responses.close();
                awaitServer();
            } finally {
                serverInput.close();
                serverOutput.close();
                executor.shutdownNow();
                try {
                    if (!executor.awaitTermination(5, TimeUnit.SECONDS)) {
                        throw new IOException("Protocol server executor did not terminate");
                    }
                } catch (InterruptedException interrupted) {
                    Thread.currentThread().interrupt();
                    throw new IOException("Interrupted while closing test connection", interrupted);
                }
            }
        }

        private void awaitServer() throws IOException {
            try {
                server.get(5, TimeUnit.SECONDS);
            } catch (InterruptedException interrupted) {
                Thread.currentThread().interrupt();
                throw new IOException("Interrupted while awaiting protocol server", interrupted);
            } catch (ExecutionException | TimeoutException failure) {
                throw new IOException("Protocol server did not close cleanly", failure);
            }
        }
    }

    private static final class BlockingModel implements AgentModel {
        private final CountDownLatch entered = new CountDownLatch(1);
        private final CompletableFuture<ModelResponse> response = new CompletableFuture<>();

        @Override
        public String id() {
            return "blocking-model";
        }

        @Override
        public ModelCapabilities capabilities() {
            return ModelCapabilities.toolCallingModel();
        }

        @Override
        public CompletionStage<ModelResponse> generate(ModelRequest request, ModelCallContext context,
                Consumer<ModelStreamEvent> eventSink) {
            entered.countDown();
            return response;
        }

        private boolean awaitEntered() throws InterruptedException {
            return entered.await(5, TimeUnit.SECONDS);
        }
    }

    public static final class CancelledCommandFixture {
        private CancelledCommandFixture() {
        }

        public static void main(String[] arguments) throws Exception {
            Files.writeString(Path.of(arguments[0]), "dispatched\n", StandardCharsets.UTF_8);
            Thread.sleep(2_000);
            Files.writeString(Path.of(arguments[1]), "late\n", StandardCharsets.UTF_8);
        }
    }

    private static final class ShutdownOrderingModel implements AgentModel {
        private final AtomicBoolean shutdownResponseWritten;
        private final AtomicBoolean cancelledBeforeAcknowledgement = new AtomicBoolean();
        private final CountDownLatch entered = new CountDownLatch(1);
        private final CountDownLatch cancelled = new CountDownLatch(1);
        private final CompletableFuture<ModelResponse> response = new CompletableFuture<>() {
            @Override
            public boolean cancel(boolean mayInterruptIfRunning) {
                if (!ShutdownOrderingModel.this.shutdownResponseWritten.get()) {
                    cancelledBeforeAcknowledgement.set(true);
                }
                cancelled.countDown();
                return super.cancel(mayInterruptIfRunning);
            }
        };

        private ShutdownOrderingModel(AtomicBoolean shutdownResponseWritten) {
            this.shutdownResponseWritten = shutdownResponseWritten;
        }

        @Override
        public String id() {
            return "shutdown-ordering-model";
        }

        @Override
        public ModelCapabilities capabilities() {
            return ModelCapabilities.toolCallingModel();
        }

        @Override
        public CompletionStage<ModelResponse> generate(ModelRequest request, ModelCallContext context,
                Consumer<ModelStreamEvent> eventSink) {
            entered.countDown();
            return response;
        }

        private void awaitEntered() throws InterruptedException {
            assertThat(entered.await(5, TimeUnit.SECONDS)).isTrue();
        }

        private void awaitCancellation() throws InterruptedException {
            assertThat(cancelled.await(5, TimeUnit.SECONDS)).isTrue();
        }

        private boolean cancelledBeforeAcknowledgement() {
            return cancelledBeforeAcknowledgement.get();
        }
    }

    private static final class ShutdownResponseTrackingOutputStream extends OutputStream {
        private final OutputStream delegate;
        private final AtomicBoolean written;
        private final ByteArrayOutputStream frame = new ByteArrayOutputStream();
        private boolean pendingAcknowledgement;

        private ShutdownResponseTrackingOutputStream(OutputStream delegate, AtomicBoolean written) {
            this.delegate = delegate;
            this.written = written;
        }

        @Override
        public void write(int value) throws IOException {
            delegate.write(value);
            observe(value);
        }

        @Override
        public void write(byte[] bytes, int offset, int length) throws IOException {
            delegate.write(bytes, offset, length);
            for (int index = offset; index < offset + length; index++) {
                observe(bytes[index] & 0xff);
            }
        }

        private void observe(int value) {
            if (value == '\n') {
                String json = frame.toString(StandardCharsets.UTF_8);
                pendingAcknowledgement |= json.contains("\"id\":\"stop\"") && json.contains("\"result\"");
                frame.reset();
            } else {
                frame.write(value);
            }
        }

        @Override
        public void flush() throws IOException {
            delegate.flush();
            if (pendingAcknowledgement) {
                written.set(true);
                pendingAcknowledgement = false;
            }
        }
    }
}
