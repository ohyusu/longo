package io.github.ohyusu.longo.producthost;

import io.github.ohyusu.longo.api.identity.MessageId;
import io.github.ohyusu.longo.api.identity.ToolCallId;
import io.github.ohyusu.longo.api.message.AgentMessage;
import io.github.ohyusu.longo.api.model.ModelResponse;
import io.github.ohyusu.longo.api.tool.ToolCall;
import io.github.ohyusu.longo.testkit.ScriptedModel;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;
import java.io.UncheckedIOException;
import io.github.ohyusu.longo.appserver.task.CodeApprovalPolicy;
import java.util.concurrent.atomic.AtomicInteger;
import io.github.ohyusu.longo.appserver.LongoAppServer;
import io.github.ohyusu.longo.appserver.task.CodeCollaborationMode;
import io.github.ohyusu.longo.appserver.task.CodeQuestionProvider;
import io.github.ohyusu.longo.appserver.task.CodeRunIntent;
import io.github.ohyusu.longo.appserver.task.CodeTask;
import io.github.ohyusu.longo.appserver.task.CodeTaskRequest;
import io.github.ohyusu.longo.api.message.MessageRole;
import io.github.ohyusu.longo.code.execution.CommandRunner;
import io.github.ohyusu.longo.harness.session.SessionId;
import io.github.ohyusu.longo.producthost.configuration.ProductHostConfiguration;
import okhttp3.mockwebserver.MockResponse;
import okhttp3.mockwebserver.MockWebServer;
import okhttp3.mockwebserver.RecordedRequest;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.api.condition.EnabledOnOs;
import org.junit.jupiter.api.condition.OS;
import org.junit.jupiter.api.parallel.ResourceLock;
import org.junit.jupiter.api.parallel.Resources;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.json.JsonMapper;
import java.io.BufferedReader;
import java.io.BufferedWriter;
import java.io.IOException;
import java.io.File;
import java.io.InputStreamReader;
import java.io.OutputStreamWriter;
import java.io.PipedInputStream;
import java.io.PipedOutputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.NoSuchFileException;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.junit.jupiter.api.Assumptions.assumeFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;

class ProductCredentialAppProtocolTest {
    private static final ObjectMapper JSON = JsonMapper.builder().build();
    private static final String CREDENTIAL_CANARY = "sk-app-protocol-secret-canary-never-persist";
    @TempDir
    Path workspace;
    @TempDir
    Path runtimeRoot;

    @Test
    @Timeout(30)
    void sendsCredentialOnlyAsProviderAuthorizationAndNeverProjectsOrPersistsIt() throws Exception {
        try (MockWebServer provider = new MockWebServer()) {
            provider.enqueue(new MockResponse()
                .setResponseCode(200)
                .setHeader("Content-Type", "text/event-stream")
                .setBody(
                        """
                        data: {"id":"credential-gate","object":"chat.completion.chunk","created":1786320000,"model":"deepseek-v4-flash","choices":[{"index":0,"delta":{"role":"assistant","reasoning_content":"confirm boundary"},"finish_reason":null}]}

                        data: {"id":"credential-gate","object":"chat.completion.chunk","created":1786320000,"model":"deepseek-v4-flash","choices":[{"index":0,"delta":{"role":"assistant","content":"Credential boundary verified"},"finish_reason":null}]}

                        data: {"id":"credential-gate","object":"chat.completion.chunk","created":1786320000,"model":"deepseek-v4-flash","choices":[{"index":0,"delta":{},"finish_reason":"stop"}]}

                        data: {"id":"credential-gate","object":"chat.completion.chunk","created":1786320000,"model":"deepseek-v4-flash","choices":[],"usage":{"prompt_tokens":8,"completion_tokens":3,"total_tokens":11,"prompt_cache_hit_tokens":5,"prompt_cache_miss_tokens":3,"completion_tokens_details":{"reasoning_tokens":2}}}

                        data: [DONE]

                        """));
            Path sessions = runtimeRoot.resolve("sessions");
            ProductHostConfiguration configuration = ProductHostConfiguration.fromEnvironment(Map.of("LONGO_PROVIDER", "deepseek", "LONGO_MODEL", "deepseek-v4-flash",
                            "LONGO_DEEPSEEK_REASONING_EFFORT", "high", "DEEPSEEK_API_KEY", CREDENTIAL_CANARY,
                            "LONGO_BASE_URL", provider.url("/v1").toString(), "LONGO_WORKSPACE",
                            workspace.toString(), "LONGO_SESSION_DIRECTORY", sessions.toString()), workspace);
            LongoAppServer server =
                    new LongoAppServer("credential-gate-runtime",
                            new LongoCodeProductHost(configuration));

            try (Connection connection = new Connection(server)) {
                connection.send(
                        request("init", "initialize",
                                "{\"protocolVersion\":\"2\"," + "\"clientVersion\":\"credential-gate\",\"capabilities\":{" + capabilities() + "}}"));
                connection.response("init");
                connection.event("initialized");

                connection.send(
                        request("start", "run/start",
                                "{\"prompt\":" + promptJson("Reply with a short confirmation")
                                + ",\"inputId\":\"credential-gate-input\",\"sessionId\":\"\",\"intent\":\"NORMAL\","
                                + "\"approvalPolicy\":\"REQUEST_APPROVAL\",\"collaborationMode\":\"DEFAULT\","
                                + "\"modelProfileId\":\"\",\"metadata\":{}}"));
                JsonNode started = connection.response("start");
                assertThat(started.get("error")).isNull();
                assertThat(started.at("/result/runId").stringValue()).isNotBlank();
                RecordedRequest providerRequest = provider.takeRequest(5, TimeUnit.SECONDS);
                assertThat(providerRequest).isNotNull();
                assertThat(providerRequest.getHeader("Authorization")).isEqualTo("Bearer " + CREDENTIAL_CANARY);
                assertThat(providerRequest.getBody().readUtf8()).doesNotContain(CREDENTIAL_CANARY);
                JsonNode terminal = connection.terminalEvent();
                assertThat(terminal.at("/params/type").stringValue()).isEqualTo("run/completed");
                assertThat(terminal.at("/params/data/status").stringValue()).isEqualTo("ANSWERED");
                JsonNode usage = terminal.at("/params/data/usage");
                assertThat(usage.get("cacheReadInputTokens").stringValue()).isEqualTo("5");
                assertThat(usage.get("cacheReadInputTokensReported").booleanValue()).isTrue();
                assertThat(usage.get("reasoningOutputTokens").stringValue()).isEqualTo("2");
                assertThat(usage.get("reasoningOutputTokensReported").booleanValue()).isTrue();
                assertThat(usage.get("providerCalls").longValue()).isEqualTo(1);
                assertThat(usage.get("settledProviderCalls").longValue()).isEqualTo(1);

                connection.send(
                        request("snapshot", "runtime/snapshot",
                                "{\"snapshotSequence\":0,\"cursor\":0,\"maxEvents\":128}"));
                connection.response("snapshot");
                connection.send(request("shutdown", "runtime/shutdown", "{}"));
                connection.response("shutdown");

                assertThat(String.join("\n", connection.frames())).doesNotContain(CREDENTIAL_CANARY);
            }

            assertThat(configuration.toString()).doesNotContain(CREDENTIAL_CANARY);

            try (var paths = Files.walk(runtimeRoot)) {
                List<String> persisted = paths
                    .filter(Files::isRegularFile)
                    .map(path -> {
                        try {
                            return Files.readString(path);
                        } catch (IOException failure) {
                            throw new UncheckedIOException(failure);
                        }
                    })
                    .toList();
                assertThat(persisted)
                    .isNotEmpty()
                    .allSatisfy(content -> assertThat(content).doesNotContain(CREDENTIAL_CANARY));
            }
        }
    }


    @ParameterizedTest
    @ValueSource(strings = {"REQUEST_APPROVAL", "AUTO_REVIEW", "FULL_ACCESS"})
    @Timeout(30)
    @ResourceLock(Resources.SYSTEM_PROPERTIES)
    void windowsPlanReadsWorkspaceWithoutCommandSandbox(String policy) throws Exception {
        Files.writeString(workspace.resolve("plan.txt"), "Read-only planning input\n");
        var model = new ScriptedModel("plan-read")
            .enqueue(ModelResponse.completed(
                    AgentMessage.assistant(
                            MessageId.of("plan-read"), "",
                            List.of(new ToolCall(
                                    ToolCallId.of("plan-read-call"),
                                    "read_file", "{\"path\":\"plan.txt\"}")))))
            .enqueue(ModelResponse.completed(
                    AgentMessage.assistant(
                            MessageId.of("plan-answer"),
                            "The plan preserves the existing input.", List.of())));
        ProductHostConfiguration configuration = ProductHostConfiguration.fromEnvironment(Map.of(
                "LONGO_PROVIDER", "openai", "LONGO_MODEL", "fixture-model", "OPENAI_API_KEY", CREDENTIAL_CANARY,
                "LONGO_WORKSPACE", workspace.toString(),
                "LONGO_SESSION_DIRECTORY", runtimeRoot.resolve("sessions").toString()), workspace);
        LongoCodeProductHost host = new LongoCodeProductHost(configuration, model);
        try (Connection connection = new Connection(new LongoAppServer("windows-plan", host))) {
            connection.send(request("init", "initialize",
                    "{\"protocolVersion\":\"2\",\"clientVersion\":\"plan-admission\",\"capabilities\":{" + capabilities() + "}}"));
            connection.response("init");
            connection.event("initialized");
            String platform = System.getProperty("os.name");
            boolean emulate = !platform.startsWith("Windows");
            try {
                if (emulate) System.setProperty("os.name", "Windows");
                String plan = "{\"prompt\":" + promptJson("Inspect plan.txt and explain a plan")
                        + ",\"inputId\":\"plan-input\",\"sessionId\":\"plan-session\",\"intent\":\"NORMAL\","
                        + "\"approvalPolicy\":\"" + policy + "\",\"collaborationMode\":\"PLAN\","
                        + "\"modelProfileId\":\"\",\"metadata\":{}}";
                connection.send(request("plan", "run/start", plan));
                JsonNode admitted = connection.response("plan");
                assertThat(admitted.get("error")).describedAs(admitted.toString()).isNull();
                assertThat(connection.terminalEvent().at("/params/type").stringValue()).isEqualTo("run/completed");
                assertThat(model.requests()).hasSize(2);
                assertThat(model.requests().get(1).messages())
                    .anySatisfy(message -> assertThat(message.toolResultPayload()
                        .map(value -> value.requireTextOnly()).orElse("")).contains("Read-only planning input"));
                assertThat(Files.readString(workspace.resolve("plan.txt"))).isEqualTo("Read-only planning input\n");

                connection.send(request("replay", "run/start", plan));
                assertThat(connection.response("replay").at("/result/outcome").stringValue()).isEqualTo("ALREADY_COMMITTED");
                assertThat(model.requests()).hasSize(2);

                long briefRevision = host.taskBriefStore().orElseThrow().read("plan-session").revision();
                connection.send(request("default", "run/start", plan
                        .replace("\"plan-input\"", "\"default-input\"")
                        .replace("\"PLAN\"", "\"DEFAULT\"")
                        .replace("\"approvalPolicy\":\"" + policy + "\"", "\"approvalPolicy\":\"REQUEST_APPROVAL\"")));
                JsonNode rejected = connection.response("default");
                assertThat(rejected.at("/error/code").intValue()).isEqualTo(-32005);
                assertThat(rejected.at("/error/message").stringValue()).contains("native Windows");
                assertThat(host.taskBriefStore().orElseThrow().read("plan-session").revision()).isEqualTo(briefRevision);
                assertThat(model.requests()).hasSize(2);
            } finally {
                if (emulate) System.setProperty("os.name", platform);
            }
        }
    }

    @ParameterizedTest
    @CsvSource({
        "REQUEST_APPROVAL,run_command", "REQUEST_APPROVAL,write_file",
        "AUTO_REVIEW,run_command", "AUTO_REVIEW,write_file",
        "FULL_ACCESS,run_command", "FULL_ACCESS,write_file"
    })
    @Timeout(30)
    @ResourceLock(Resources.SYSTEM_PROPERTIES)
    void windowsPlanRejectsForgedMutationWithoutCommandSandbox(String policy, String tool) throws Exception {
        Files.writeString(workspace.resolve("unchanged.txt"), "Original content\n");
        String arguments = tool.equals("write_file")
                ? "{\"path\":\"forbidden.txt\",\"expectedSha256\":\"absent\",\"content\":\"must not write\"}"
                : "{\"argv\":[\"longo-plan-forbidden-executable\"]}";
        var model = new ScriptedModel("plan-forged-effect")
            .enqueue(ModelResponse.completed(
                    AgentMessage.assistant(
                            MessageId.of("forged-effect"), "",
                            List.of(new ToolCall(
                                    ToolCallId.of("forged-effect-call"), tool, arguments)))));
        ProductHostConfiguration configuration = ProductHostConfiguration.fromEnvironment(Map.of(
                "LONGO_PROVIDER", "openai", "LONGO_MODEL", "fixture-model", "OPENAI_API_KEY", CREDENTIAL_CANARY,
                "LONGO_WORKSPACE", workspace.toString(),
                "LONGO_SESSION_DIRECTORY", runtimeRoot.resolve("sessions").toString()), workspace);
        try (Connection connection = new Connection(new LongoAppServer("windows-plan-forged",
                new LongoCodeProductHost(configuration, model)))) {
            connection.send(request("init", "initialize",
                    "{\"protocolVersion\":\"2\",\"clientVersion\":\"plan-admission\",\"capabilities\":{" + capabilities() + "}}"));
            connection.response("init");
            connection.event("initialized");
            String platform = System.getProperty("os.name");
            boolean emulate = !platform.startsWith("Windows");
            try {
                if (emulate) System.setProperty("os.name", "Windows");
                connection.send(request("plan", "run/start", "{\"prompt\":" + promptJson("Inspect the workspace and propose a plan")
                        + ",\"inputId\":\"forged-input\",\"sessionId\":\"\",\"intent\":\"NORMAL\","
                        + "\"approvalPolicy\":\"" + policy + "\",\"collaborationMode\":\"PLAN\","
                        + "\"modelProfileId\":\"\",\"metadata\":{}}"));
                JsonNode admitted = connection.response("plan");
                assertThat(admitted.get("error")).describedAs(admitted.toString()).isNull();
                JsonNode terminal = connection.terminalEvent();
                assertThat(terminal.at("/params/type").stringValue()).isEqualTo("run/failed");
                assertThat(terminal.at("/params/data/runtimeTermination").stringValue()).isEqualTo("REJECTED");
                assertThat(model.requests()).hasSize(1);
                assertThat(String.join("\n", connection.frames())).doesNotContain("approval/requested");
                assertThat(workspace.resolve("forbidden.txt")).doesNotExist();
                assertThat(Files.readString(workspace.resolve("unchanged.txt"))).isEqualTo("Original content\n");
            } finally {
                if (emulate) System.setProperty("os.name", platform);
            }
        }
    }

    @Test
    @Timeout(30)
    void defaultAdmissionHonorsProductHostPolicyOverrides() throws Exception {
        ProductHostConfiguration configuration = ProductHostConfiguration.fromEnvironment(Map.of(
                "LONGO_PROVIDER", "openai", "LONGO_MODEL", "fixture-model", "OPENAI_API_KEY", CREDENTIAL_CANARY,
                "LONGO_WORKSPACE", workspace.toString(),
                "LONGO_SESSION_DIRECTORY", runtimeRoot.resolve("sessions").toString()), workspace);
        var checks = new AtomicInteger();
        ScriptedModel model = new ScriptedModel("custom-admission");
        LongoCodeProductHost host = new LongoCodeProductHost(configuration, model) {
            @Override
            public void requireRunPolicy(CodeApprovalPolicy policy, CodeCollaborationMode mode) {
                checks.incrementAndGet();
                throw new IllegalStateException("Custom Host rejected the run policy");
            }
        };
        try (Connection connection = new Connection(new LongoAppServer("custom-admission", host))) {
            connection.send(request("init", "initialize",
                    "{\"protocolVersion\":\"2\",\"clientVersion\":\"custom-admission\",\"capabilities\":{" + capabilities() + "}}"));
            connection.response("init");
            connection.event("initialized");
            connection.send(request("default", "run/start", "{\"prompt\":" + promptJson("Read the workspace")
                    + ",\"inputId\":\"custom-input\",\"sessionId\":\"custom-session\",\"intent\":\"NORMAL\","
                    + "\"approvalPolicy\":\"REQUEST_APPROVAL\",\"collaborationMode\":\"DEFAULT\","
                    + "\"modelProfileId\":\"\",\"metadata\":{}}"));
            assertThat(connection.response("default").get("error")).isNotNull();
            assertThat(checks).hasValue(1);
            assertThat(model.requests()).isEmpty();
            assertThat(host.sessionStore().containsActive(SessionId.of("custom-session"))).isFalse();
            assertThat(host.taskBriefStore().orElseThrow().read("custom-session").revision()).isZero();
        }
    }

    @Test
    @Timeout(30)
    @ResourceLock(Resources.SYSTEM_PROPERTIES)
    void unavailableLocalSandboxDoesNotCreateEmptyTasks() throws Exception {
        assertAdmissionRejectedBeforePublishing("Windows", Map.of(), List.of("REQUEST_APPROVAL", "AUTO_REVIEW"), -32005, "DEFAULT");
    }

    @Test
    @Timeout(30)
    @EnabledOnOs({OS.MAC, OS.LINUX})
    @ResourceLock(Resources.SYSTEM_PROPERTIES)
    void missingLinuxLauncherDoesNotCreateEmptyTasks() throws Exception {
        assumeFalse(Files.isExecutable(Path.of("/usr/bin/bwrap")) || Files.isExecutable(Path.of("/bin/bwrap")));
        assertAdmissionRejectedBeforePublishing("Linux", Map.of(), List.of("REQUEST_APPROVAL", "AUTO_REVIEW"), -32603, "DEFAULT");
    }

    @ParameterizedTest
    @ValueSource(strings = {"DEFAULT", "PLAN"})
    @Timeout(30)
    @ResourceLock(Resources.SYSTEM_PROPERTIES)
    void unavailableConfiguredOciRuntimeDoesNotCreateEmptyTasks(String collaborationMode) throws Exception {
        Path executable = runtimeRoot.resolve("missing").resolve("docker.exe");
        IOException unavailable = assertThrows(IOException.class, () -> CommandRunner.requireOciRuntimeExecutable(executable));
        if (File.separatorChar == '/') {
            assertThat(unavailable).isInstanceOf(NoSuchFileException.class);
        } else {
            assertThat(unavailable).hasMessage("The OCI command boundary currently requires a POSIX host filesystem");
        }
        Map<String, String> container = Map.of(
                "LONGO_COMMAND_CONTAINER_RUNTIME", executable.toString(),
                "LONGO_COMMAND_CONTAINER_IMAGE", "example.invalid/runtime@sha256:" + "a".repeat(64),
                "LONGO_COMMAND_CONTAINER_PLATFORM", "linux/amd64");
        assertAdmissionRejectedBeforePublishing(System.getProperty("os.name"), container,
                List.of("REQUEST_APPROVAL", "AUTO_REVIEW", "FULL_ACCESS"), -32603, collaborationMode);
    }

    private void assertAdmissionRejectedBeforePublishing(String platform, Map<String, String> commandEnvironment,
            List<String> policies, int errorCode, String collaborationMode) throws Exception {
        Path artifacts = Files.createDirectory(runtimeRoot.resolve("artifacts"));
        Map<String, String> environment = new HashMap<>(Map.of(
                "LONGO_PROVIDER", "deepseek", "LONGO_MODEL", "deepseek-v4-flash", "DEEPSEEK_API_KEY", CREDENTIAL_CANARY,
                "LONGO_WORKSPACE", workspace.toString(), "LONGO_SESSION_DIRECTORY", runtimeRoot.resolve("sessions").toString(),
                "LONGO_PRODUCT_STATE_FILE", runtimeRoot.resolve("state/ui.json").toString(),
                "LONGO_ARTIFACT_DIRECTORY", artifacts.toString()));
        environment.putAll(commandEnvironment);
        LongoCodeProductHost host = new LongoCodeProductHost(ProductHostConfiguration.fromEnvironment(environment, workspace));
        try (Connection connection = new Connection(new LongoAppServer("unavailable-command-runtime", host))) {
            connection.send(request("init", "initialize",
                    "{\"protocolVersion\":\"2\",\"clientVersion\":\"sandbox-admission\",\"capabilities\":{" + capabilities() + "}}"));
            connection.response("init");
            connection.event("initialized");
            String originalPlatform = System.getProperty("os.name");
            boolean emulate = !originalPlatform.startsWith(platform);
            try {
                if (emulate) System.setProperty("os.name", platform);
                for (String policy : policies) {
                    connection.send(request(policy, "run/start", "{\"prompt\":" + promptJson("Original objective")
                            + ",\"inputId\":\"input-" + policy + "\",\"sessionId\":\"session-" + policy + "\","
                            + "\"intent\":\"NORMAL\",\"approvalPolicy\":\"" + policy + "\","
                            + "\"collaborationMode\":\"" + collaborationMode + "\",\"modelProfileId\":\"\",\"metadata\":{}}"));
                    assertThat(connection.response(policy).at("/error/code").intValue()).isEqualTo(errorCode);
                }
            } finally {
                if (emulate) System.setProperty("os.name", originalPlatform);
            }
            for (String policy : policies) {
                SessionId session = SessionId.of("session-" + policy);
                assertThat(host.sessionStore().containsActive(session)).isFalse();
                assertThat(host.taskBriefStore().orElseThrow().read(session.value()).revision()).isZero();
            }
            assertThat(artifacts).isEmptyDirectory();
        }
    }

    @ParameterizedTest
    @CsvSource({
            "REQUEST_APPROVAL, read_file", "AUTO_REVIEW, read_file", "FULL_ACCESS, read_file",
            "REQUEST_APPROVAL, write_file", "AUTO_REVIEW, write_file", "FULL_ACCESS, write_file",
            "REQUEST_APPROVAL, run_command", "AUTO_REVIEW, run_command", "FULL_ACCESS, run_command"
    })
    @ResourceLock(Resources.SYSTEM_PROPERTIES)
    @Timeout(30)
    void planRunsReadWithoutASandboxAndRejectEffectsBeforeDispatch(String policy, String toolName) throws Exception {
        Files.writeString(workspace.resolve("input.txt"), "Read-only planning input\n");
        Path marker = workspace.resolve("must-not-exist.txt");
        Path program = workspace.resolve("WriteMarker.java");
        Files.writeString(program, "class WriteMarker { public static void main(String[] args) throws Exception { "
                + "java.nio.file.Files.writeString(java.nio.file.Path.of(args[0]), \"executed\"); } }");
        Map<String, Object> arguments = switch (toolName) {
            case "read_file" -> Map.of("path", "input.txt");
            case "write_file" -> Map.of("path", marker.getFileName().toString(),
                    "content", "written", "expectedSha256", "absent");
            default -> Map.of("argv", List.of(Path.of(System.getProperty("java.home"), "bin", "java").toString(),
                    program.toString(), marker.toString()));
        };
        ScriptedModel model = new ScriptedModel("plan-admission")
            .enqueue(ModelResponse.completed(AgentMessage.assistant(MessageId.of("plan-tool"), "", List.of(
                    new ToolCall(ToolCallId.of("plan-call"), toolName, JSON.writeValueAsString(arguments))))))
            .enqueue(ModelResponse.completed(AgentMessage.assistant(MessageId.of("plan-answer"),
                    "Read-only plan completed.", List.of())));
        ProductHostConfiguration configuration = ProductHostConfiguration.fromEnvironment(Map.of(
                "LONGO_PROVIDER", "openai", "LONGO_MODEL", "fixture-model", "OPENAI_API_KEY", CREDENTIAL_CANARY,
                "LONGO_WORKSPACE", workspace.toString(),
                "LONGO_SESSION_DIRECTORY", runtimeRoot.resolve("sessions").toString(),
                "LONGO_PRODUCT_STATE_FILE", runtimeRoot.resolve("state/ui.json").toString()), workspace);
        LongoCodeProductHost host = new LongoCodeProductHost(configuration, model);
        try (Connection connection = new Connection(new LongoAppServer("plan-admission", host))) {
            connection.send(request("init", "initialize", "{\"protocolVersion\":\"2\","
                    + "\"clientVersion\":\"plan-admission\",\"capabilities\":{" + capabilities() + "}}"));
            assertThat(connection.response("init").at("/result/capabilities/planRuns").booleanValue()).isTrue();
            connection.event("initialized");
            String originalPlatform = System.getProperty("os.name");
            try {
                System.setProperty("os.name", "Windows Server 2022");
                String params = JSON.writeValueAsString(Map.of("prompt", JSON.readTree(promptJson("Inspect and plan")),
                        "inputId", "plan-input", "sessionId", "plan-session", "intent", "NORMAL",
                        "approvalPolicy", policy, "collaborationMode", "PLAN", "modelProfileId", "", "metadata", Map.of()));
                connection.send(request("plan", "run/start", params));
                assertThat(connection.response("plan").get("error")).isNull();
                JsonNode terminal = connection.terminalEvent();
                assertThat(terminal.at("/params/type").stringValue())
                    .isEqualTo(toolName.equals("read_file") ? "run/completed" : "run/failed");
                assertThat(Files.exists(marker)).isFalse();
                assertThat(Files.readString(workspace.resolve("input.txt"))).isEqualTo("Read-only planning input\n");
                assertThat(model.requests()).hasSize(toolName.equals("read_file") ? 2 : 1);
                if (toolName.equals("read_file")) {
                    assertThat(model.requests().get(1).messages())
                        .filteredOn(message -> message.role() == MessageRole.TOOL)
                        .singleElement()
                        .satisfies(message -> assertThat(message.toolResultPayload().orElseThrow().requireTextOnly())
                            .contains("Read-only planning input"));
                } else {
                    assertThat(terminal.at("/params/data/runtimeTermination").stringValue()).isEqualTo("REJECTED");
                    assertThat(terminal.at("/params/data/runtimeReasonCode").stringValue())
                        .isEqualTo("product.plan-read-only");
                    assertThat(terminal.at("/params/data/execution/commandOccurrences").size()).isZero();
                }
                int completedRequests = model.requests().size();
                connection.send(request("normal", "run/start", JSON.writeValueAsString(Map.of(
                        "prompt", JSON.readTree(promptJson("Now execute")), "inputId", "normal-input",
                        "sessionId", "normal-session", "intent", "NORMAL", "approvalPolicy", "REQUEST_APPROVAL",
                        "collaborationMode", "DEFAULT", "modelProfileId", "", "metadata", Map.of()))));
                assertThat(connection.response("normal").at("/error/code").intValue()).isEqualTo(-32005);
                assertThat(model.requests()).hasSize(completedRequests);
                assertThat(host.sessionStore().containsActive(SessionId.of("normal-session"))).isFalse();
                assertThat(host.taskBriefStore().orElseThrow().read("normal-session").revision()).isZero();
            } finally {
                System.setProperty("os.name", originalPlatform);
            }
        }
    }

    @ParameterizedTest
    @CsvSource({"DEFAULT, APP_PROTOCOL", "PLAN, APP_PROTOCOL", "DEFAULT, DIRECT", "PLAN, DIRECT"})
    @Timeout(30)
    void customHostRunPolicyRejectsBeforeTaskAdmission(String mode, String entryPoint) throws Exception {
        CodeCollaborationMode collaborationMode = CodeCollaborationMode.valueOf(mode);
        List<CodeApprovalPolicy> observedPolicies = new ArrayList<>();
        List<CodeCollaborationMode> observedModes = new ArrayList<>();
        ScriptedModel model = new ScriptedModel("custom-host-policy")
            .enqueue(ModelResponse.completed(AgentMessage.assistant(MessageId.of("unexpected-answer"),
                    "The custom Host should have denied this run.", List.of())));
        ProductHostConfiguration configuration = ProductHostConfiguration.fromEnvironment(Map.of(
                "LONGO_PROVIDER", "openai", "LONGO_MODEL", "fixture-model", "OPENAI_API_KEY", CREDENTIAL_CANARY,
                "LONGO_WORKSPACE", workspace.toString(),
                "LONGO_SESSION_DIRECTORY", runtimeRoot.resolve("sessions").toString(),
                "LONGO_PRODUCT_STATE_FILE", runtimeRoot.resolve("state/ui.json").toString()), workspace);
        LongoCodeProductHost host = new LongoCodeProductHost(configuration, model) {
            @Override
            public void requireRunPolicy(CodeApprovalPolicy policy, CodeCollaborationMode requestedMode) {
                super.requireRunPolicy(policy, requestedMode);
                observedPolicies.add(policy);
                observedModes.add(requestedMode);
                throw new IllegalStateException("Custom Host rejected run admission");
            }
        };
        SessionId sessionId = SessionId.of("custom-denied-session");
        if (entryPoint.equals("APP_PROTOCOL")) {
            try (Connection connection = new Connection(new LongoAppServer("custom-host-policy", host))) {
                connection.send(request("init", "initialize", "{\"protocolVersion\":\"2\","
                        + "\"clientVersion\":\"custom-host-policy\",\"capabilities\":{" + capabilities() + "}}"));
                connection.response("init");
                connection.event("initialized");
                connection.send(request("start", "run/start", JSON.writeValueAsString(Map.of(
                        "prompt", JSON.readTree(promptJson("Inspect the workspace")), "inputId", "custom-denied-input",
                        "sessionId", sessionId.value(), "intent", "NORMAL", "approvalPolicy", "FULL_ACCESS",
                        "collaborationMode", mode, "modelProfileId", "", "metadata", Map.of()))));
                JsonNode rejection = connection.response("start").get("error");
                assertThat(rejection).isNotNull();
                assertThat(rejection.get("code").intValue()).isEqualTo(-32002);
            }
        } else {
            CodeTaskRequest taskRequest = new CodeTaskRequest(approval -> {
                throw new AssertionError("A denied task must not request tool approval");
            }, CodeQuestionProvider.unavailable(), Optional.of(sessionId), CodeRunIntent.NORMAL,
                    CodeApprovalPolicy.FULL_ACCESS, collaborationMode);
            assertThatThrownBy(() -> {
                try (CodeTask task = host.open(taskRequest)) {
                    assertThat(task).isNotNull();
                }
            }).isInstanceOf(IllegalStateException.class).hasMessage("Custom Host rejected run admission");
        }
        assertThat(observedPolicies).containsExactly(CodeApprovalPolicy.FULL_ACCESS);
        assertThat(observedModes).containsExactly(collaborationMode);
        assertThat(model.requests()).isEmpty();
        assertThat(host.sessionStore().containsActive(sessionId)).isFalse();
        assertThat(host.taskBriefStore().orElseThrow().read(sessionId.value()).revision()).isZero();
    }

    @ParameterizedTest
    @CsvSource({
            "DEFAULT, APP_PROTOCOL, SINGLE", "PLAN, APP_PROTOCOL, SINGLE",
            "DEFAULT, DIRECT, SINGLE", "PLAN, DIRECT, SINGLE",
            "DEFAULT, APP_PROTOCOL, DOUBLE", "PLAN, APP_PROTOCOL, DOUBLE",
            "DEFAULT, DIRECT, DOUBLE", "PLAN, DIRECT, DOUBLE"
    })
    @Timeout(30)
    void legacyProductHostPolicyHooksRequireMigrationBeforeAdmission(String mode, String entryPoint, String signature)
            throws Exception {
        CodeCollaborationMode collaborationMode = CodeCollaborationMode.valueOf(mode);
        AtomicInteger legacyCalls = new AtomicInteger();
        ScriptedModel model = new ScriptedModel("legacy-host-policy")
            .enqueue(ModelResponse.completed(AgentMessage.assistant(MessageId.of("unexpected-answer"),
                    "The legacy Host should require policy migration.", List.of())));
        ProductHostConfiguration configuration = ProductHostConfiguration.fromEnvironment(Map.of(
                "LONGO_PROVIDER", "openai", "LONGO_MODEL", "fixture-model", "OPENAI_API_KEY", CREDENTIAL_CANARY,
                "LONGO_WORKSPACE", workspace.toString(),
                "LONGO_SESSION_DIRECTORY", runtimeRoot.resolve("sessions").toString(),
                "LONGO_PRODUCT_STATE_FILE", runtimeRoot.resolve("state/ui.json").toString()), workspace);
        // No @Override: a previously compiled subclass retains exactly these public method signatures.
        LongoCodeProductHost host = signature.equals("SINGLE") ? new LongoCodeProductHost(configuration, model) {
            public void requireRunApprovalPolicy(CodeApprovalPolicy policy) {
                legacyCalls.incrementAndGet();
                throw new AssertionError("The migration check must not invoke a legacy hook");
            }
        } : new LongoCodeProductHost(configuration, model) {
            public void requireRunApprovalPolicy(CodeApprovalPolicy policy, CodeCollaborationMode requestedMode) {
                legacyCalls.incrementAndGet();
                throw new AssertionError("The migration check must not invoke a legacy hook");
            }
        };
        SessionId sessionId = SessionId.of("legacy-denied-session");
        if (entryPoint.equals("APP_PROTOCOL")) {
            try (Connection connection = new Connection(new LongoAppServer("legacy-host-policy", host))) {
                connection.send(request("init", "initialize", "{\"protocolVersion\":\"2\","
                        + "\"clientVersion\":\"legacy-host-policy\",\"capabilities\":{" + capabilities() + "}}"));
                connection.response("init");
                connection.event("initialized");
                connection.send(request("start", "run/start", JSON.writeValueAsString(Map.of(
                        "prompt", JSON.readTree(promptJson("Inspect the workspace")), "inputId", "legacy-denied-input",
                        "sessionId", sessionId.value(), "intent", "NORMAL", "approvalPolicy", "REQUEST_APPROVAL",
                        "collaborationMode", mode, "modelProfileId", "", "metadata", Map.of()))));
                JsonNode rejection = connection.response("start").get("error");
                assertThat(rejection).isNotNull();
                assertThat(rejection.get("code").intValue()).isEqualTo(-32002);
                assertThat(rejection.get("message").stringValue())
                    .contains("remove requireRunApprovalPolicy", "requireRunPolicy(approvalPolicy, collaborationMode)");
            }
        } else {
            CodeTaskRequest taskRequest = new CodeTaskRequest(approval -> {
                throw new AssertionError("A denied task must not request tool approval");
            }, CodeQuestionProvider.unavailable(), Optional.of(sessionId), CodeRunIntent.NORMAL,
                    CodeApprovalPolicy.REQUEST_APPROVAL, collaborationMode);
            assertThatThrownBy(() -> {
                try (CodeTask task = host.open(taskRequest)) {
                    assertThat(task).isNotNull();
                }
            }).isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("remove requireRunApprovalPolicy")
                .hasMessageContaining("requireRunPolicy(approvalPolicy, collaborationMode)");
        }
        assertThat(legacyCalls).hasValue(0);
        assertThat(model.requests()).isEmpty();
        assertThat(host.sessionStore().containsActive(sessionId)).isFalse();
        assertThat(host.taskBriefStore().orElseThrow().read(sessionId.value()).revision()).isZero();
    }

    private static String request(String id, String method, String params) {
        return "{\"jsonrpc\":\"2.0\",\"id\":\"" + id + "\",\"method\":\"" + method + "\",\"params\":" + params + "}\n";
    }

    private static String promptJson(String text) {
        return "{\"version\":1,\"parts\":[{\"kind\":\"TEXT\",\"text\":\"" + text
                + "\",\"referenceType\":\"\",\"referenceId\":\"\",\"referenceLabel\":\"\","
                + "\"attributes\":{}}],\"attachments\":[],\"metadata\":{}}";
    }

    private static String capabilities() {
        return "\"assistantDeltas\":true,\"approvalRequests\":true,\"questionRequests\":true,"
                + "\"artifactRanges\":true,\"workspaceDiffPages\":true";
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
        private final List<String> frames = new ArrayList<>();

        private Connection(LongoAppServer appServer) throws IOException {
            serverInput = new PipedInputStream(requests, 1_048_576);
            responses = new PipedInputStream(serverOutput, 1_048_576);
            requestWriter = new BufferedWriter(new OutputStreamWriter(requests, StandardCharsets.UTF_8));
            responseReader = new BufferedReader(new InputStreamReader(responses, StandardCharsets.UTF_8));
            server = executor.submit(() -> {
                try {
                    appServer.serve(serverInput, serverOutput);
                } catch (IOException failure) {
                    throw new UncheckedIOException(failure);
                }
            });
        }

        private void send(String frame) throws IOException {
            requestWriter.write(frame);
            requestWriter.flush();
        }

        private JsonNode response(String id) throws Exception {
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

        private JsonNode event(String type) throws Exception {
            for (int index = 0; index < 4_096; index++) {
                for (JsonNode event : events) {
                    if (event.at("/params/type").stringValue().equals(type)) {
                        return event;
                    }
                }
                observe(next());
            }
            throw new AssertionError("Event not observed: " + type);
        }

        private JsonNode terminalEvent() throws Exception {
            for (int index = 0; index < 4_096; index++) {
                for (JsonNode event : events) {
                    String type = event.at("/params/type").stringValue();
                    if (type.equals("run/completed") || type.equals("run/failed") || type.equals("run/cancelled")
                            || type.equals("run/unknown")) {
                        return event;
                    }
                }
                observe(next());
            }
            throw new AssertionError("Terminal event not observed");
        }

        private JsonNode next() throws Exception {
            String line = responseReader.readLine();
            if (line == null) {
                server.get(5, TimeUnit.SECONDS);
                throw new AssertionError("Protocol output closed unexpectedly");
            }
            frames.add(line);
            return JSON.readTree(line);
        }

        private void observe(JsonNode frame) {
            JsonNode method = frame.get("method");
            if (method != null && method.isString() && "run/event".equals(method.stringValue())) {
                events.add(frame);
            }
        }

        private List<String> frames() {
            return List.copyOf(frames);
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
}
