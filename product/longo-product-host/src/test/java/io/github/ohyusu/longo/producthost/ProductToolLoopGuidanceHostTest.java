package io.github.ohyusu.longo.producthost;

import io.github.ohyusu.longo.api.identity.MessageId;
import io.github.ohyusu.longo.api.identity.ToolCallId;
import io.github.ohyusu.longo.api.message.AgentMessage;
import io.github.ohyusu.longo.api.message.MessageRole;
import io.github.ohyusu.longo.api.model.ModelRequest;
import io.github.ohyusu.longo.api.model.ModelResponse;
import io.github.ohyusu.longo.api.model.ModelTool;
import io.github.ohyusu.longo.api.runtime.AgentRequest;
import io.github.ohyusu.longo.api.tool.ToolCall;
import io.github.ohyusu.longo.api.tool.ToolInputContract;
import io.github.ohyusu.longo.appserver.task.CodeTaskRequest;
import io.github.ohyusu.longo.governance.approval.ApprovalDecision;
import io.github.ohyusu.longo.producthost.configuration.ProductHostConfiguration;
import io.github.ohyusu.longo.producthost.provider.ProductModelCapabilityProfile;
import io.github.ohyusu.longo.producthost.provider.ProductModelHandle;
import io.github.ohyusu.longo.testkit.ScriptedModel;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import static org.assertj.core.api.Assertions.assertThat;

class ProductToolLoopGuidanceHostTest {
    @TempDir
    Path workspace;
    @TempDir
    Path runtimeRoot;

    @Test
    void larkRecoveryUsesOnlyTheAdvertisedFreeformEditor() throws Exception {
        ProductModelCapabilityProfile lark = new ProductModelCapabilityProfile(0,
                ProductModelCapabilityProfile.ContextWindowMode.UNKNOWN,
                ProductModelCapabilityProfile.PromptCacheMode.UNKNOWN,
                Set.of(ProductModelCapabilityProfile.InputModality.TEXT),
                Set.of(ProductModelCapabilityProfile.ToolInputMode.JSON_SCHEMA,
                        ProductModelCapabilityProfile.ToolInputMode.FREEFORM_TEXT,
                        ProductModelCapabilityProfile.ToolInputMode.LARK_GRAMMAR));
        ModelRequest request = recoveryRequest(lark);

        assertThat(request.tools()).extracting(ModelTool::name).doesNotContain("write_file", "edit_file");
        assertThat(request.tools()).filteredOn(tool -> tool.name().equals("apply_patch"))
            .singleElement()
            .satisfies(tool -> assertThat(tool.inputContract()).isInstanceOf(ToolInputContract.FreeForm.class));
        assertThat(recoveryGuidance(request)).doesNotContain("write_file").contains("free-form", "apply_patch");
    }

    @Test
    void jsonFullReplacementRecoveryRequiresCurrentCompleteContentEvidence() throws Exception {
        ModelRequest request = recoveryRequest(ProductModelCapabilityProfile.unknown());

        assertThat(request.tools()).filteredOn(tool -> tool.name().equals("write_file"))
            .singleElement()
            .satisfies(tool -> assertThat(tool.inputContract()).isInstanceOf(ToolInputContract.JsonSchema.class));
        assertThat(recoveryGuidance(request))
            .contains("switch to ", "write_file")
            .contains("complete current content", "this model request")
            .contains("full read_file/read_files", "successful complete write")
            .contains("Partial windows and search matches");
    }

    private ModelRequest recoveryRequest(ProductModelCapabilityProfile profile) throws Exception {
        Files.writeString(workspace.resolve("Main.java"), "keep\n");
        ProductHostConfiguration configuration = ProductHostConfiguration.fromEnvironment(
                Map.of("LONGO_PROVIDER", "openai", "LONGO_MODEL", "fixture-model",
                        "OPENAI_API_KEY", "fixture-secret", "LONGO_WORKSPACE", workspace.toString(),
                        "LONGO_SESSION_DIRECTORY", runtimeRoot.resolve("sessions").toString()), workspace);
        ScriptedModel model = new ScriptedModel("tool-loop-guidance-fixture")
            .enqueue(invalidPatchTurn("invalid-1"))
            .enqueue(invalidPatchTurn("invalid-2"))
            .enqueue(ModelResponse.completed(AgentMessage.assistant(MessageId.of("guidance-final"),
                    "No workspace change was made.", List.of())));
        LongoCodeProductHost host = new LongoCodeProductHost(configuration,
                selected -> ProductModelHandle.borrowed(model, profile), selected -> profile, Optional.empty());

        try (var task = host.open(CodeTaskRequest.normal(request -> CompletableFuture.completedFuture(
                new ApprovalDecision(ApprovalDecision.Outcome.REJECTED, "test", "No valid mutation expected",
                        Instant.now()))))) {
            task.service().run(AgentRequest.text("Update Main.java using the available workspace editor."));
        }

        assertThat(model.requests()).hasSize(3);
        ModelRequest request = model.requests().get(2);
        assertThat(request.messages()).filteredOn(message -> message.role() == MessageRole.TOOL)
            .hasSize(2)
            .allSatisfy(message -> assertThat(message.toolResult().orElseThrow().errorCode())
                .isEqualTo("TOOL_ARGUMENTS_INVALID"));
        assertThat(Files.readString(workspace.resolve("Main.java"))).isEqualTo("keep\n");
        return request;
    }

    private static String recoveryGuidance(ModelRequest request) {
        List<AgentMessage> guidance = request.messages().stream()
            .filter(message -> "tool-loop-guidance".equals(message.metadata().get("context.kind")))
            .toList();
        assertThat(guidance).hasSize(1);
        return guidance.get(0).requireTextOnly();
    }

    private static ModelResponse invalidPatchTurn(String id) {
        return ModelResponse.completed(AgentMessage.assistant(MessageId.of(id), "",
                List.of(new ToolCall(ToolCallId.of(id + "-call"), "apply_patch",
                        "{\"arguments\":\"wrapped patch input\"}"))));
    }
}
