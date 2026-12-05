package io.github.ohyusu.longo.producthost.governance;

import io.github.ohyusu.longo.api.tool.EffectKind;
import io.github.ohyusu.longo.api.identity.AgentDefinitionDigests;
import io.github.ohyusu.longo.appserver.task.CodeApprovalPolicy;
import io.github.ohyusu.longo.appserver.task.CodeCollaborationMode;
import io.github.ohyusu.longo.code.workspace.CodeWorkspace;
import io.github.ohyusu.longo.governance.policy.PolicyDecision;
import io.github.ohyusu.longo.governance.policy.ToolExecutionPolicy;
import io.github.ohyusu.longo.governance.policy.ToolPolicyContext;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionStage;

/**
 * Product authority mapping followed by exact effect/approval policy.
 *
 * <p>Effect kind describes causality; it does not grant authority. Every
 * Product-visible tool must first map to one capability and the run must carry
 * that capability. Unknown tools fail closed even when they are read-only.</p>
 */
public final class ProductToolPolicy implements ToolExecutionPolicy {
    public static final String CONTEXT_READ_CAPABILITY = "product.context.read";
    public static final String SKILL_READ_CAPABILITY = "product.skill.read";
    public static final String USER_INTERACTION_CAPABILITY = "product.user.interaction";
    static final String WORKSPACE_WRITE_APPROVAL_POLICY = "compileflow.product.workspace-write/v1";
    static final String COMMAND_APPROVAL_POLICY_PREFIX = "compileflow.product.command/v1/";
    private static final Map<String, String> REQUIRED_CAPABILITIES = Map.ofEntries(Map.entry("read_file",
                    CodeWorkspace.READ_CAPABILITY), Map.entry("read_files", CodeWorkspace.READ_CAPABILITY),
            Map.entry("search_files", CodeWorkspace.READ_CAPABILITY),
            Map.entry("list_files", CodeWorkspace.READ_CAPABILITY),
            Map.entry("apply_patch", CodeWorkspace.WRITE_CAPABILITY),
            Map.entry("edit_file", CodeWorkspace.WRITE_CAPABILITY),
            Map.entry("write_file", CodeWorkspace.WRITE_CAPABILITY),
            Map.entry("run_command", CodeWorkspace.COMMAND_CAPABILITY),
            Map.entry("context_inspect", CONTEXT_READ_CAPABILITY), Map.entry("load_skill", SKILL_READ_CAPABILITY),
            Map.entry("read_skill_resource", SKILL_READ_CAPABILITY), Map.entry("ask_user", USER_INTERACTION_CAPABILITY));
    private static final Set<String> PRODUCT_CAPABILITIES = Set.of(CodeWorkspace.READ_CAPABILITY,
            CodeWorkspace.WRITE_CAPABILITY, CodeWorkspace.COMMAND_CAPABILITY, CONTEXT_READ_CAPABILITY,
            SKILL_READ_CAPABILITY, USER_INTERACTION_CAPABILITY);
    private final CodeApprovalPolicy approvalPolicy;
    private final CodeCollaborationMode collaborationMode;
    private final String commandApprovalPolicy;

    /**
     * Freezes the user-selected posture and exact command execution world for this run. The
     * fingerprint is never exposed directly; its canonical digest becomes part of any reusable
     * command-approval policy identity.
     */
    public ProductToolPolicy(CodeApprovalPolicy approvalPolicy, String commandExecutionFingerprint) {
        this(approvalPolicy, CodeCollaborationMode.DEFAULT, commandExecutionFingerprint);
    }

    /**
     * Freezes approval and collaboration posture for one run.
     */
    public ProductToolPolicy(CodeApprovalPolicy approvalPolicy, CodeCollaborationMode collaborationMode,
            String commandExecutionFingerprint) {
        this.approvalPolicy = Objects.requireNonNull(approvalPolicy, "approvalPolicy");
        this.collaborationMode = Objects.requireNonNull(collaborationMode, "collaborationMode");
        this.commandApprovalPolicy = COMMAND_APPROVAL_POLICY_PREFIX
                + AgentDefinitionDigests.text(Objects.requireNonNull(commandExecutionFingerprint,
                        "commandExecutionFingerprint"));
    }

    /**
     * @return exact Product capabilities available to a normal local run
     */
    public static Set<String> productCapabilities() {
        return PRODUCT_CAPABILITIES;
    }

    /**
     * Returns the exact capability set for one Product collaboration posture.
     */
    public static Set<String> productCapabilities(CodeCollaborationMode collaborationMode) {
        Objects.requireNonNull(collaborationMode, "collaborationMode");
        if (collaborationMode == CodeCollaborationMode.DEFAULT) {
            return PRODUCT_CAPABILITIES;
        }
        return Set.of(CodeWorkspace.READ_CAPABILITY, CONTEXT_READ_CAPABILITY, SKILL_READ_CAPABILITY,
                USER_INTERACTION_CAPABILITY);
    }

    @Override
    public CompletionStage<PolicyDecision> evaluate(ToolPolicyContext context) {
        Objects.requireNonNull(context, "context");
        String toolName = context.call().toolName();
        String required = REQUIRED_CAPABILITIES.get(toolName);
        if (required == null) {
            return decided(PolicyDecision.deny("product.tool-authority-unmapped",
                    "The Product has no authority mapping for tool '" + toolName + "'"));
        }
        if (collaborationMode == CodeCollaborationMode.PLAN
                && (required.equals(CodeWorkspace.WRITE_CAPABILITY) || required.equals(CodeWorkspace.COMMAND_CAPABILITY))) {
            return decided(PolicyDecision.deny("product.plan-read-only",
                    "Plan mode does not admit workspace mutations or commands"));
        }
        if (!context.grantedCapabilities().contains(required)) {
            return decided(PolicyDecision.deny("product.tool-authority-denied",
                    "The run does not grant capability '" + required + "' required by tool '" + toolName + "'"));
        }
        if (context.effectKind() != EffectKind.WRITE) {
            return decided(PolicyDecision.allow("product.authorized-read",
                    "The run grants the exact read or interaction capability"));
        }
        PolicyDecision decision = switch (approvalPolicy) {
            case FULL_ACCESS -> PolicyDecision.allow("product.complete-access",
                    "User selected complete access for this run");
            case AUTO_REVIEW -> switch (toolName) {
                case "edit_file", "apply_patch", "write_file" -> PolicyDecision.allow("product.auto-reviewed-"
                        + "workspace-edit", "The Host verified a structurally confined workspace edit");
                default -> PolicyDecision.requireApproval("product.detected-risk-effect",
                        "Commands and unknown mutations require exact review", commandApprovalPolicy);
            };
            case REQUEST_APPROVAL -> switch (toolName) {
                case "edit_file", "apply_patch", "write_file" -> PolicyDecision.requireApproval("product.exact-"
                        + "effect-approval", "Workspace writes require review", WORKSPACE_WRITE_APPROVAL_POLICY);
                default -> PolicyDecision.requireApproval("product.exact-effect-approval",
                        "Commands and unknown mutations require exact review", commandApprovalPolicy);
            };
        };
        return decided(decision);
    }

    private static CompletionStage<PolicyDecision> decided(PolicyDecision decision) {
        return CompletableFuture.completedFuture(decision);
    }
}
