package io.github.ohyusu.longo.producthost.governance;

import static org.assertj.core.api.Assertions.assertThat;
import io.github.ohyusu.longo.api.Tool;
import io.github.ohyusu.longo.api.identity.AgentId;
import io.github.ohyusu.longo.api.identity.RunId;
import io.github.ohyusu.longo.api.identity.ToolCallId;
import io.github.ohyusu.longo.api.identity.TurnId;
import io.github.ohyusu.longo.api.tool.EffectKind;
import io.github.ohyusu.longo.api.tool.ToolCall;
import io.github.ohyusu.longo.api.tool.ToolResult;
import io.github.ohyusu.longo.appserver.task.CodeApprovalPolicy;
import io.github.ohyusu.longo.appserver.task.CodeCollaborationMode;
import io.github.ohyusu.longo.code.workspace.CodeWorkspace;
import io.github.ohyusu.longo.governance.policy.PolicyDecision;
import io.github.ohyusu.longo.governance.policy.PolicyOutcome;
import io.github.ohyusu.longo.governance.policy.ToolPolicyContext;
import java.time.Duration;
import java.util.Map;
import java.util.Set;
import org.junit.jupiter.api.Test;

class ProductToolPolicyTest {
    private static final String COMMAND_EXECUTION = "fixture-command-boundary-v1";

    @Test
    void rejectsUnmappedReadOnlyToolsAndMissingCapabilities() {
        ProductToolPolicy policy = new ProductToolPolicy(CodeApprovalPolicy.FULL_ACCESS, COMMAND_EXECUTION);

        PolicyDecision unmapped =
                evaluate(policy, "future_network_tool", EffectKind.READ_ONLY, ProductToolPolicy.productCapabilities());
        PolicyDecision missing = evaluate(policy, "read_file", EffectKind.READ_ONLY, Set.of());

        assertThat(unmapped.outcome()).isEqualTo(PolicyOutcome.DENY);
        assertThat(unmapped.reasonCode()).isEqualTo("product.tool-authority-unmapped");
        assertThat(missing.outcome()).isEqualTo(PolicyOutcome.DENY);
        assertThat(missing.reasonCode()).isEqualTo("product.tool-authority-denied");
    }

    @Test
    void separatesAuthorityFromApprovalPosture() {
        PolicyDecision read = evaluate(new ProductToolPolicy(CodeApprovalPolicy.REQUEST_APPROVAL, COMMAND_EXECUTION),
                "read_file", EffectKind.READ_ONLY, Set.of(CodeWorkspace.READ_CAPABILITY));
        PolicyDecision write = evaluate(new ProductToolPolicy(CodeApprovalPolicy.REQUEST_APPROVAL, COMMAND_EXECUTION),
                "edit_file", EffectKind.WRITE, Set.of(CodeWorkspace.WRITE_CAPABILITY));
        PolicyDecision reviewed = evaluate(new ProductToolPolicy(CodeApprovalPolicy.AUTO_REVIEW, COMMAND_EXECUTION),
                "apply_patch", EffectKind.WRITE, Set.of(CodeWorkspace.WRITE_CAPABILITY));
        PolicyDecision command = evaluate(new ProductToolPolicy(CodeApprovalPolicy.AUTO_REVIEW, COMMAND_EXECUTION),
                "run_command", EffectKind.WRITE, Set.of(CodeWorkspace.COMMAND_CAPABILITY));

        assertThat(read.outcome()).isEqualTo(PolicyOutcome.ALLOW);
        assertThat(write.outcome()).isEqualTo(PolicyOutcome.REQUIRE_APPROVAL);
        assertThat(reviewed.outcome()).isEqualTo(PolicyOutcome.ALLOW);
        assertThat(command.outcome()).isEqualTo(PolicyOutcome.REQUIRE_APPROVAL);
        assertThat(write.approvalPolicy()).contains(ProductToolPolicy.WORKSPACE_WRITE_APPROVAL_POLICY);
        assertThat(command.approvalPolicy())
            .hasValueSatisfying(value -> assertThat(value).startsWith(ProductToolPolicy.COMMAND_APPROVAL_POLICY_PREFIX));
        assertThat(command.approvalPolicy())
            .isNotEqualTo(evaluate(new ProductToolPolicy(CodeApprovalPolicy.AUTO_REVIEW, "different-command-boundary-v1"),
                    "run_command", EffectKind.WRITE, Set.of(CodeWorkspace.COMMAND_CAPABILITY))
                .approvalPolicy());
    }

    @Test
    void mapsEveryCurrentProductToolToAnExplicitCapability() {
        ProductToolPolicy policy = new ProductToolPolicy(CodeApprovalPolicy.FULL_ACCESS, COMMAND_EXECUTION);

        assertThat(Set.of("read_file", "read_files", "search_files", "list_files", "apply_patch", "edit_file",
                "write_file", "run_command", "context_inspect", "load_skill", "read_skill_resource", "ask_user"))
            .allSatisfy(toolName -> assertThat(evaluate(policy, toolName,
                    Set.of("apply_patch", "edit_file", "write_file", "run_command").contains(toolName)
                    ? EffectKind.WRITE
                    : EffectKind.READ_ONLY, ProductToolPolicy.productCapabilities())
                .outcome())
                .isEqualTo(PolicyOutcome.ALLOW));
    }

    @Test
    void planModeKeepsReadAndInteractionAuthorityButDeniesEffectsEvenUnderFullAccess() {
        ProductToolPolicy policy =
                new ProductToolPolicy(CodeApprovalPolicy.FULL_ACCESS, CodeCollaborationMode.PLAN, COMMAND_EXECUTION);
        Set<String> capabilities = ProductToolPolicy.productCapabilities(CodeCollaborationMode.PLAN);

        assertThat(evaluate(policy, "read_file", EffectKind.READ_ONLY, capabilities).outcome()).isEqualTo(
                PolicyOutcome.ALLOW);
        assertThat(evaluate(policy, "ask_user", EffectKind.READ_ONLY, capabilities).outcome()).isEqualTo(
                PolicyOutcome.ALLOW);
        assertThat(evaluate(policy, "edit_file", EffectKind.WRITE, Set.of(CodeWorkspace.WRITE_CAPABILITY)).reasonCode())
            .isEqualTo("product.plan-read-only");
        PolicyDecision command =
                evaluate(policy, "run_command", EffectKind.WRITE, Set.of(CodeWorkspace.COMMAND_CAPABILITY));
        assertThat(command.outcome()).isEqualTo(PolicyOutcome.DENY);
        assertThat(command.reasonCode()).isEqualTo("product.plan-read-only");
        assertThat(capabilities).doesNotContain(CodeWorkspace.WRITE_CAPABILITY, CodeWorkspace.COMMAND_CAPABILITY);
    }

    private static PolicyDecision evaluate(ProductToolPolicy policy, String toolName, EffectKind effect,
            Set<String> capabilities) {
        Tool tool = Tool
            .builder(toolName)
            .description("fixture")
            .inputSchema("{\"type\":\"object\"}")
            .effect(effect)
            .timeout(Duration.ofSeconds(5))
            .synchronous((invocation, context) -> ToolResult.success("ok"))
            .build();
        ToolPolicyContext context = new ToolPolicyContext(AgentId.of("agent"), "1", RunId.of("run"), TurnId.of("turn"),
                new ToolCall(ToolCallId.of("call"), toolName, "{}"), tool.spec(), effect, Duration.ofSeconds(5),
                capabilities, Map.of());
        return policy.evaluate(context).toCompletableFuture().join();
    }
}
