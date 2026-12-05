package io.github.ohyusu.longo.producthost;

import io.github.ohyusu.longo.producthost.configuration.ProductHostConfiguration;
import io.github.ohyusu.longo.governance.approval.ApprovalDecision;
import io.github.ohyusu.longo.governance.approval.ApprovalRequest;
import io.github.ohyusu.longo.api.identity.MessageId;
import io.github.ohyusu.longo.api.identity.ToolCallId;
import io.github.ohyusu.longo.api.message.AgentMessage;
import io.github.ohyusu.longo.api.message.MessageRole;
import io.github.ohyusu.longo.api.model.ModelResponse;
import io.github.ohyusu.longo.api.runtime.AgentRequest;
import io.github.ohyusu.longo.api.runtime.RunTermination;
import io.github.ohyusu.longo.api.tool.ToolCall;
import io.github.ohyusu.longo.appserver.task.CodeTask;
import io.github.ohyusu.longo.appserver.task.CodeTaskRequest;
import io.github.ohyusu.longo.code.evidence.CodeRunOutcome;
import io.github.ohyusu.longo.testkit.ScriptedModel;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.json.JsonMapper;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.security.MessageDigest;
import java.time.Instant;
import java.util.ArrayList;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeSet;
import java.util.concurrent.CompletableFuture;
import static org.assertj.core.api.Assertions.assertThat;

/**
 * Explicit real-engine Product Host probe; excluded from default Surefire discovery by its IT suffix.
 *
 * <p>This is infrastructure evidence only. The scripted model performs no Provider request and the
 * probe must continue to report {@code modelResults=0} and a non-success product outcome.</p>
 */
final class RealOciProductProbeIT {
    private static final ObjectMapper JSON = JsonMapper.builder().build();

    @Test
    void executesPreparedTaskCommandsThroughTheRealProductBoundary() throws Exception {
        Path runtime = requiredPath("longo.real.product.runtime", true);
        Path workspace = requiredPath("longo.real.product.workspace", false);
        Path artifacts = requiredPath("longo.real.product.artifacts", false);
        Path output = outputPath("longo.real.product.output");
        String image = requiredText("longo.real.product.image");
        String platform = requiredText("longo.real.product.platform");
        String baseCommit = requiredText("longo.real.product.baseCommit");
        String expectedMavenSettingsSha256 = requiredText("longo.real.product.mavenSettingsSha256");
        assertThat(expectedMavenSettingsSha256).matches("[0-9a-f]{64}");
        Path mavenSettings = artifacts.resolve("execution-home/.m2/settings.xml");
        assertThat(mavenSettings).isRegularFile();
        String mavenSettingsSha256 =
                HexFormat
            .of()
            .formatHex(MessageDigest.getInstance("SHA-256").digest(Files.readAllBytes(mavenSettings)));
        assertThat(mavenSettingsSha256).isEqualTo(expectedMavenSettingsSha256);

        String gitArguments = JSON.writeValueAsString(Map.of("argv", List.of("git", "rev-parse", "--verify", "HEAD"),
                "timeoutSeconds", 60));
        String environmentArguments =
                JSON.writeValueAsString(Map.of("argv", List.of("/usr/bin/env"), "timeoutSeconds", 60));
        String cacheArguments = JSON.writeValueAsString(Map.of("argv",
                List.of("/usr/bin/find", "/home/longo/.m2/repository", "-type", "f", "-print", "-quit"),
                "timeoutSeconds", 60));
        String mavenPolicyArguments = JSON.writeValueAsString(Map.of("argv",
                List.of("mvn", "-B", "-ntp", "-N", "org.apache.maven.plugins:maven-surefire-report-plugin:3.5.3:report",
                        "-DoutputDirectory=/tmp/compileflow/surefire-report"), "timeoutSeconds", 180));
        ScriptedModel model = new ScriptedModel("model-free-real-oci-product-probe")
            .enqueue(toolTurn("git", "git-call", gitArguments))
            .enqueue(toolTurn("environment", "environment-call", environmentArguments))
            .enqueue(toolTurn("cache", "cache-call", cacheArguments))
            .enqueue(toolTurn("maven-policy", "maven-policy-call", mavenPolicyArguments))
            .enqueue(ModelResponse.completed(AgentMessage.assistant(MessageId.of("final"),
                    "Infrastructure probe complete", List.of())));
        ProductHostConfiguration configuration = ProductHostConfiguration.fromEnvironment(Map.of("LONGO_"
                        + "PROVIDER", "openai", "LONGO_MODEL", "model-free-probe", "OPENAI_API_KEY",
                        "probe-secret-must-not-reach-workload", "LONGO_WORKSPACE", workspace.toString(),
                        "LONGO_ARTIFACT_DIRECTORY", artifacts.toString(),
                        "LONGO_SESSION_DIRECTORY", artifacts.resolve("product-sessions").toString(),
                        "LONGO_COMMAND_CONTAINER_RUNTIME", runtime.toString(),
                        "LONGO_COMMAND_CONTAINER_IMAGE", image,
                        "LONGO_COMMAND_CONTAINER_PLATFORM", platform,
                        "LONGO_COMMAND_CONTAINER_WORKSPACE_PATH", "/testbed"), workspace);
        List<ApprovalRequest> approvals = new ArrayList<>();
        LongoCodeProductHost host = new LongoCodeProductHost(configuration, model);

        CodeRunOutcome outcome;
        try (CodeTask task = host.open(CodeTaskRequest.normal(request -> {
            approvals.add(request);
            return CompletableFuture.completedFuture(
                    new ApprovalDecision(ApprovalDecision.Outcome.APPROVED, "real-oci-product-probe",
                            "Approved the exact model-free infrastructure probe call", Instant.now()));
        }))) {
            outcome = task
                .service()
                .run(AgentRequest.text("Run the fixed model-free Product Host infrastructure probe"));
        }

        assertThat(outcome.runtimeResult().termination()).isEqualTo(RunTermination.COMPLETED);
        assertThat(outcome.status()).isEqualTo(CodeRunOutcome.Status.ANSWERED);
        assertThat(outcome.reasonCode()).isEqualTo("code.answered");
        assertThat(outcome.changes().present()).isFalse();
        assertThat(outcome.execution().workspaceAuthority()).isEqualTo("WORKSPACE_WRITE");
        assertThat(outcome.execution().complete()).isTrue();
        assertThat(outcome.execution().commandOccurrences())
            .hasSize(4)
            .allSatisfy(occurrence -> {
                assertThat(occurrence)
                    .containsEntry("mechanism", "OCI_CONTAINER_COMMAND")
                    .containsEntry("workspaceBinding", "PROVEN")
                    .containsEntry("networkBoundary", "DENIED");
                assertThat(occurrence.get("runtimeFamily")).isEqualTo("podman");
                assertThat(occurrence.get("platform")).isEqualTo(platform);
                assertThat(occurrence.get("workspacePath")).isEqualTo("/testbed");
            });
        assertThat(approvals)
            .extracting(request -> request.call().toolName())
            .containsExactly("run_command", "run_command", "run_command", "run_command");
        assertThat(approvals).allSatisfy(request -> assertThat(request.policy())
            .startsWith("compileflow.product.command/v1/"));

        String gitOutput = stdout(outcome.runtimeResult().messages(), "git-call");
        String environmentOutput = stdout(outcome.runtimeResult().messages(), "environment-call");
        String cacheOutput = stdout(outcome.runtimeResult().messages(), "cache-call");
        String mavenPolicyOutput = stdout(outcome.runtimeResult().messages(), "maven-policy-call");
        assertThat(gitOutput.trim()).isEqualTo(baseCommit);
        assertThat(environmentOutput)
            .contains("HOME=/home/longo")
            .contains("MAVEN_OPTS=-Duser.home=/home/longo")
            .doesNotContain("OPENAI_API_KEY")
            .doesNotContain("probe-secret-must-not-reach-workload");
        assertThat(cacheOutput.trim()).startsWith("/home/longo/.m2/repository/");
        assertThat(mavenPolicyOutput)
            .contains("surefire-report:3.5.3:report")
            .contains("BUILD SUCCESS")
            .doesNotContain("Downloading from")
            .doesNotContain("3.6.0-M1")
            .doesNotContain("Could not transfer artifact");

        Map<String, Object> evidence = new LinkedHashMap<>();
        evidence.put("schemaVersion", 1);
        evidence.put("probe", "compileflow-real-oci-product-v2");
        evidence.put("recordedAt", Instant.now().toString());
        evidence.put("runtime", runtime.toRealPath().toString());
        evidence.put("image", image);
        evidence.put("platform", platform);
        evidence.put("containerWorkspacePath", "/testbed");
        evidence.put("baseCommit", baseCommit);
        evidence.put("runtimeTermination", outcome.runtimeResult().termination().name());
        evidence.put("productStatus", outcome.status().name());
        evidence.put("productReasonCode", outcome.reasonCode());
        evidence.put("executionComplete", outcome.execution().complete());
        evidence.put("commandOccurrences", outcome.execution().commandOccurrences().size());
        evidence.put("workspaceAuthority", outcome.execution().workspaceAuthority());
        evidence.put("approvals", approvals.size());
        evidence.put("approvedToolNames", approvals
            .stream()
            .map(request -> request.call().toolName())
            .toList());
        evidence.put("gitHead", gitOutput.trim());
        evidence.put("environmentNames", environmentNames(environmentOutput));
        evidence.put("providerCredentialForwarded", false);
        evidence.put("workspaceChangesPresent", outcome.changes().present());
        evidence.put("gitTrackedProductChangesPresent", outcome.changes().present());
        evidence.put("mavenCacheSample", cacheOutput.trim());
        evidence.put("mavenSettingsSha256", mavenSettingsSha256);
        evidence.put("mavenUserHome", "/home/longo");
        evidence.put("mavenPolicyProbe",
                Map.of("network", "none", "pluginVersion", "3.5.3", "buildSuccess", true, "downloadAttempted", false));
        evidence.put("retainedArtifacts", outcome.artifacts().size());
        evidence.put("taskSuccessEvaluated", false);
        evidence.put("modelResults", 0);
        Files.writeString(output, JSON.writerWithDefaultPrettyPrinter().writeValueAsString(evidence) + "\n",
                StandardOpenOption.CREATE_NEW, StandardOpenOption.WRITE);
        System.out.println(JSON.writeValueAsString(evidence));
    }

    private static ModelResponse toolTurn(String messageId, String callId, String arguments) {
        return ModelResponse.completed(AgentMessage.assistant(MessageId.of(messageId), "",
                List.of(new ToolCall(ToolCallId.of(callId), "run_command", arguments))));
    }

    private static String stdout(List<AgentMessage> messages, String callId) throws Exception {
        AgentMessage observation = messages
            .stream()
            .filter(message -> message.role() == MessageRole.TOOL)
            .filter(message -> message
                .inResponseTo()
                .map(value -> value.value().equals(callId))
                .orElse(false))
            .findFirst()
            .orElseThrow(() -> new AssertionError("Missing tool observation for " + callId));
        var payload = observation.toolResultPayload().orElseThrow();
        if (payload.structuredJson().isEmpty()) {
            return payload.requireTextOnly();
        }
        JsonNode result = JSON.readTree(payload.structuredJson().orElseThrow());
        assertThat(result.get("exitCode").intValue()).isZero();
        assertThat(result.get("execution").get("networkBoundary").stringValue()).isEqualTo("DENIED");
        assertThat(result.get("execution").get("workspaceBinding").stringValue()).isEqualTo("PROVEN");
        assertThat(result.get("settlement").get("cleanupProven").booleanValue()).isTrue();
        return result.get("stdout").get("content").stringValue();
    }

    private static Set<String> environmentNames(String output) {
        Set<String> result = new TreeSet<>();
        output.lines().forEach(line -> {
            int separator = line.indexOf('=');
            if (separator > 0) {
                result.add(line.substring(0, separator));
            }
        });
        return result;
    }

    private static Path requiredPath(String name, boolean executable) {
        Path path = Path.of(requiredText(name)).toAbsolutePath().normalize();
        if (!Files.isDirectory(path) && !Files.isRegularFile(path)) {
            throw new IllegalArgumentException(name + " must already exist");
        }
        if (executable && (!Files.isRegularFile(path) || !Files.isExecutable(path))) {
            throw new IllegalArgumentException(name + " must be an executable file");
        }
        return path;
    }

    private static Path outputPath(String name) {
        Path path = Path.of(requiredText(name)).toAbsolutePath().normalize();
        if (path.getParent() == null || !Files.isDirectory(path.getParent())) {
            throw new IllegalArgumentException(name + " parent must already exist");
        }
        if (Files.exists(path)) {
            throw new IllegalArgumentException(name + " must not already exist");
        }
        return path;
    }

    private static String requiredText(String name) {
        String value = System.getProperty(name);
        if (value == null || value.isBlank() || value.indexOf('\0') >= 0) {
            throw new IllegalArgumentException(name + " is required");
        }
        return value.trim();
    }
}
