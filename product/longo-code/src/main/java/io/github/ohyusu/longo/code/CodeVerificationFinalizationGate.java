package io.github.ohyusu.longo.code;

import java.util.List;
import io.github.ohyusu.longo.api.admission.FinalizationContext;
import io.github.ohyusu.longo.api.admission.FinalizationDecision;
import io.github.ohyusu.longo.api.admission.FinalizationGate;
import io.github.ohyusu.longo.api.message.AgentMessage;
import io.github.ohyusu.longo.api.message.MessageRole;
import io.github.ohyusu.longo.api.runtime.AgentRequest;
import io.github.ohyusu.longo.api.tool.ToolResult;
import io.github.ohyusu.longo.api.tool.ToolResultFact;
import io.github.ohyusu.longo.code.evidence.CodeDeliveryRecoveryState;
import io.github.ohyusu.longo.code.workspace.CodeWorkspace;
import io.github.ohyusu.longo.code.workspace.WorkspaceEvidence.ProductSnapshot;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Locale;
import java.util.Objects;
import java.util.Optional;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionStage;

/**
 * Gives a changed workspace a bounded verification turn. A caller can also request one delivery
 * reminder for an unchanged workspace using {@code code.delivery=workspace-change} as request
 * metadata when starting a {@link CodeAgentService}. Neither request grants Tool authority.
 */
public final class CodeVerificationFinalizationGate implements FinalizationGate {
    public static final String REASON_CODE = "code.verification-before-final";
    public static final String DELIVERY_METADATA = "code.delivery";
    public static final String WORKSPACE_CHANGE = "workspace-change";
    public static final String WORKSPACE_CHANGE_REASON = "code.workspace-change-before-final";
    private static final String DELIVERY_INPUT_ID = "code.delivery.input-id";
    private static final String CONTINUATION_KIND = "finalization-continuation";
    private final CodeWorkspace workspace;
    private final CodeDeliveryRecoveryState recovery;
    private final boolean workspaceChangesAllowed;

    public CodeVerificationFinalizationGate(CodeWorkspace workspace, Optional<CodeDeliveryRecoveryState> recovery) {
        this(workspace, recovery, true);
    }

    /** The Host may disable change reminders for a read-only task regardless of request metadata. */
    public CodeVerificationFinalizationGate(CodeWorkspace workspace, Optional<CodeDeliveryRecoveryState> recovery,
            boolean workspaceChangesAllowed) {
        this.workspaceChangesAllowed = workspaceChangesAllowed;
        this.workspace = Objects.requireNonNull(workspace, "workspace");
        this.recovery = Objects.requireNonNull(recovery, "recovery").orElse(null);
    }

    // Bind this request's expectation to its actual user input. A later steering/follow-up
    // message can replace that request, even when the same runtime run remains active.
    static String requestedChangeInput(AgentRequest request) {
        if (WORKSPACE_CHANGE.equals(request.metadata().get(DELIVERY_METADATA))) {
            for (int i = request.messages().size() - 1; i >= 0; i--) {
                AgentMessage message = request.messages().get(i);
                if (message.role() == MessageRole.USER) {
                    return message.id().value();
                }
            }
        }
        return null;
    }

    static AgentRequest bindDeliveryInput(AgentRequest request, String inputId) {
        if (!WORKSPACE_CHANGE.equals(request.metadata().get(DELIVERY_METADATA))) {
            return request;
        }
        var metadata = new LinkedHashMap<>(request.metadata());
        if (inputId == null) {
            metadata.remove(DELIVERY_INPUT_ID);
        } else {
            metadata.put(DELIVERY_INPUT_ID, inputId);
        }
        return new AgentRequest(request.messages(), metadata, request.limits());
    }

    static boolean currentChangeInput(List<AgentMessage> transcript, String inputId) {
        if (inputId != null) {
            for (int i = transcript.size() - 1; i >= 0; i--) {
                AgentMessage message = transcript.get(i);
                if (isUserInput(message)) {
                    return inputId.equals(message.id().value());
                }
            }
        }
        return false;
    }

    private static boolean isUserInput(AgentMessage message) {
        return message.role() == MessageRole.USER && !CONTINUATION_KIND.equals(message.metadata().get("runtime.input.kind"));
    }

    @Override
    public CompletionStage<FinalizationDecision> decide(FinalizationContext context) {
        Objects.requireNonNull(context, "context");
        // Delivery authority comes from workspace/verification evidence, not keywords in prose.
        // Quotes, negated historical claims and scoped statements are not execution failures.
        if (alreadyContinued(context.transcript())) {
            return CompletableFuture.completedFuture(FinalizationDecision.accept());
        }
        ProductSnapshot snapshot = workspace.productSnapshot();
        Map<String, String> changes = CodeDeliveryEvidence.mergedChanges(workspace, snapshot, recovery);
        if (!snapshot.currentTree().complete()) {
            return CompletableFuture.completedFuture(FinalizationDecision.accept());
        }
        if (changes.isEmpty()) {
            if (workspaceChangesAllowed && recovery == null && !snapshot.changedFilesTruncated()
                    && WORKSPACE_CHANGE.equals(context.requestMetadata().get(DELIVERY_METADATA))
                    && needsChangeReminder(context.transcript(), context.requestMetadata().get(DELIVERY_INPUT_ID))) {
                return CompletableFuture.completedFuture(FinalizationDecision.continueWith(WORKSPACE_CHANGE_REASON,
                        "This request asked for a workspace change. The workspace still matches its opening state. "
                        + "Use the existing reproducer or the user's requested check when available. Run the relevant "
                        + "check with the permitted tools and compare its exit status and output with the requested behavior. "
                        + "If the behavior already exists, report the observed result. If the check exposes the problem, "
                        + "make and verify the necessary change. If you cannot run the check, state the specific obstacle "
                        + "and what remains unverified. A source citation alone cannot confirm runtime behavior."));
            }
            return CompletableFuture.completedFuture(FinalizationDecision.accept());
        }
        String feedback = feedback(snapshot, changes);
        if (feedback != null && reportsVerificationGap(context.candidate().requireTextOnly())) {
            return CompletableFuture.completedFuture(FinalizationDecision.accept());
        }
        return CompletableFuture.completedFuture(
                feedback == null ? FinalizationDecision.accept() : FinalizationDecision.continueWith(REASON_CODE,
                        feedback));
    }

    private static boolean needsChangeReminder(List<AgentMessage> transcript, String inputId) {
        for (int i = transcript.size() - 1; i >= 0; i--) {
            AgentMessage message = transcript.get(i);
            if (message.role() == MessageRole.USER) {
                if (isUserInput(message)) {
                    return message.id().value().equals(inputId);
                }
                if (WORKSPACE_CHANGE_REASON.equals(message.metadata().get("finalization.reason-code"))) {
                    return false;
                }
            } else if (message.toolResult().filter(CodeVerificationFinalizationGate::unsafeEditRetry).isPresent()) {
                return false;
            }
        }
        return false;
    }

    private static boolean unsafeEditRetry(ToolResultFact fact) {
        return switch (fact.toolName()) {
            case "apply_patch", "edit_file", "write_file" -> fact.outcome() == ToolResult.Outcome.UNKNOWN
                    || fact.admission() == ToolResult.ResultAdmission.REJECTED
                    || "code.patch-journal-unavailable".equals(fact.errorCode());
            default -> false;
        };
    }

    static String feedback(ProductSnapshot snapshot, Map<String, String> changes) {
        return switch (snapshot.verificationRelation()) {
            case "NONE" -> "The workspace has changed, but no successful host-recognized verification covers the "
                    + "delivery. Run the narrowest relevant build or test command before finalizing. If verification "
                    + "cannot run or fails, state that limitation explicitly and finalize without claiming success.";
            case "STALE" -> "The last successful verification is stale because the workspace changed afterward. "
                    + "Re-run the narrowest relevant build or test command against the current workspace. If that "
                    + "cannot run or fails, state the limitation explicitly and finalize without claiming success.";
            case "CURRENT" -> CodeDeliveryEvidence.validationCoversChanges(snapshot.verifiedKind(),
                    snapshot.verifiedScopePaths(), changes.keySet())
                    ? semanticAuditFeedback(snapshot.verifiedKind(), changes)
                    : insufficientCoverageFeedback(snapshot.verifiedKind(), changes);
            default -> null;
        };
    }

    private static String insufficientCoverageFeedback(String kind, Map<String, String> changes) {
        if ((kind.equals("MAVEN_COMPILE") || kind.equals("GRADLE_COMPILE"))
                && changes.keySet().stream().anyMatch(CodeDeliveryEvidence::isJvmSource)) {
            return "The successful build command is current, but it only compiled the changed JVM source and did "
                    + "not execute tests. Run the narrowest relevant Maven test-running validation without test "
                    + "skips, or the equivalent Gradle test task. If tests cannot run, state that limitation explicitly and finalize without claiming "
                    + "the behavior is verified.";
        }
        return "The successful verification is current but does not cover every changed path. Run the narrowest "
                + "build or test command whose scope covers the remaining changes. If no such check is available, "
                + "state that limitation explicitly and finalize without claiming success.";
    }

    private static String semanticAuditFeedback(String kind, Map<String, String> changes) {
        if (!isBehavioralValidation(kind) || changes.keySet().stream().noneMatch(CodeDeliveryEvidence::isJvmSource)
                || changes.keySet().stream().anyMatch(CodeVerificationFinalizationGate::isTestPath)) {
            return null;
        }
        return "The current test command covers the changed paths, but this patch changes production behavior "
                + "without a changed regression test. Before delivery, perform one adversarial audit of the actual "
                + "diff against every explicit requirement and every semantic risk or compatibility case you "
                + "identified. Check intentional public factory and constructor paths rather than merely restating "
                + "the earlier conclusion. If the existing check does not exercise a claim, run one bounded probe "
                + "through run_command.stdin and correct the patch if needed. If all obligations are covered, "
                + "finalize without rerunning an equivalent successful test.";
    }

    private static boolean isBehavioralValidation(String kind) {
        return kind.equals("MAVEN") || kind.equals("GRADLE") || kind.equals("PROJECT_VERIFY_SCRIPT");
    }

    private static boolean isTestPath(String path) {
        String normalized = path.toLowerCase(Locale.ROOT);
        return normalized.contains("/src/test/") || normalized.contains("/src/it/")
                || normalized.contains("/src/integrationtest/") || normalized.endsWith("test.java")
                || normalized.endsWith("tests.java");
    }

    static boolean alreadyContinued(List<AgentMessage> transcript) {
        return alreadyContinued(transcript, REASON_CODE);
    }

    private static boolean alreadyContinued(List<AgentMessage> transcript, String reasonCode) {
        for (int index = transcript.size() - 1; index >= 0; index--) {
            AgentMessage message = transcript.get(index);
            if (CONTINUATION_KIND.equals(message.metadata().get("runtime.input.kind"))
                    && reasonCode.equals(message.metadata().get("finalization.reason-code"))) {
                return true;
            }
            if (message.role() == MessageRole.USER) {
                return false;
            }
        }
        return false;
    }

    static boolean reportsVerificationGap(String candidate) {
        String text = candidate.toLowerCase(Locale.ROOT).replaceAll("\\s+", " ");
        return text.contains("unverified") || text.contains("not verified")
                || text.contains("verification was unavailable") || text.contains("verification is unavailable")
                || text.contains("verification is still required") || text.contains("verification required")
                || text.contains("could not verify") || text.contains("couldn't verify")
                || text.contains("tests were not run") || text.contains("validation was not run")
                || text.contains("未验证") || text.contains("尚未验证") || text.contains("未经验证") || text.contains("无法验证")
                || text.contains("没有验证") || text.contains("仍需验证") || text.contains("需要验证") || text.contains("未运行测试")
                || text.contains("测试未运行");
    }
}
