package io.github.ohyusu.longo.appserver.protocol;

import java.lang.reflect.Modifier;
import java.util.HexFormat;
import java.io.FileNotFoundException;
import java.io.IOException;
import java.io.InputStream;
import java.net.URL;
import java.lang.reflect.ParameterizedType;
import java.lang.reflect.RecordComponent;
import java.lang.reflect.Type;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Base64;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;

/**
 * Generates client artifacts from the Java app-protocol source of truth.
 */
public final class AppProtocolSchema {
    private static final List<MethodSpec> METHODS = List.of(new MethodSpec("initialize",
                    AppProtocol.InitializeParams.class, AppProtocol.InitializeResult.class),
            new MethodSpec("session/authority", AppSessionProtocol.SessionAuthorityParams.class, AppSessionProtocol.SessionAuthorityInfo.class),
            new MethodSpec("session/creationScope", AppSessionProtocol.SessionAuthorityParams.class, AppSessionProtocol.SessionReadResult.class),
            new MethodSpec("session/create", AppSessionProtocol.SessionCreateParams.class, AppSessionProtocol.SessionCommandResult.class),
            new MethodSpec("session/submit", AppSessionProtocol.SessionSubmitParams.class, AppSessionProtocol.SessionCommandResult.class),
            new MethodSpec("session/creationCommand", AppSessionProtocol.SessionCreationLookupParams.class, AppSessionProtocol.SessionReadResult.class),
            new MethodSpec("session/creationReceipt", AppSessionProtocol.SessionTargetParams.class, AppSessionProtocol.SessionReadResult.class),
            new MethodSpec("session/command", AppSessionProtocol.SessionCommandLookupParams.class, AppSessionProtocol.SessionReadResult.class),
            new MethodSpec("session/workspaceReadiness", AppSessionProtocol.SessionTargetParams.class, AppSessionProtocol.SessionWorkspaceReadinessResult.class),
            new MethodSpec("session/workspaceReview", AppSessionProtocol.SessionTargetParams.class, AppSessionProtocol.SessionWorkspaceReviewResult.class),
            new MethodSpec("session/deliveryPreview", AppSessionProtocol.SessionDeliveryPreviewParams.class, AppSessionProtocol.SessionDeliveryPreviewResult.class),
            new MethodSpec("session/deliveryCommit", AppSessionProtocol.SessionDeliveryCommitParams.class, AppSessionProtocol.SessionDeliveryCommitResult.class),
            new MethodSpec("session/deliveryReconcile", AppSessionProtocol.SessionDeliveryCommitParams.class, AppSessionProtocol.SessionDeliveryCommitResult.class),
            new MethodSpec("session/snapshot", AppSessionProtocol.SessionTargetParams.class, AppSessionProtocol.SessionReadResult.class),
            new MethodSpec("turn/read", AppSessionProtocol.TurnTargetParams.class, AppSessionProtocol.SessionReadResult.class),
            new MethodSpec("turn/modelProgress", AppSessionProtocol.TurnTargetParams.class, AppSessionProtocol.SessionReadResult.class),
            new MethodSpec("turn/cancel", AppSessionProtocol.TurnCancelParams.class, AppSessionProtocol.SessionCommandResult.class),
            new MethodSpec("turn/pause", AppSessionProtocol.TurnPauseParams.class, AppSessionProtocol.SessionCommandResult.class),
            new MethodSpec("turn/resume", AppSessionProtocol.TurnResumeParams.class, AppSessionProtocol.SessionCommandResult.class),
            new MethodSpec("turn/pauseState", AppSessionProtocol.TurnTargetParams.class, AppSessionProtocol.SessionReadResult.class),
            new MethodSpec("turn/outputs", AppSessionProtocol.SessionOutputsParams.class, AppSessionProtocol.SessionReadResult.class),
            new MethodSpec("session/content", AppSessionProtocol.SessionContentParams.class, AppSessionProtocol.SessionReadResult.class),
            new MethodSpec("interaction/preparedView", AppSessionProtocol.InteractionPreparedViewParams.class, AppSessionProtocol.SessionReadResult.class),
            new MethodSpec("interaction/read", AppSessionProtocol.InteractionTargetParams.class, AppSessionProtocol.SessionReadResult.class),
            new MethodSpec("interaction/respond", AppSessionProtocol.InteractionRespondParams.class, AppSessionProtocol.SessionCommandResult.class),
            new MethodSpec("runtime/snapshot", AppProtocol.RuntimeSnapshotParams.class,
                    AppProtocol.RuntimeSnapshotResult.class),
            new MethodSpec("runtime/attach", AppProtocol.RuntimeAttachParams.class, AppProtocol.InitializeResult.class),
            new MethodSpec("runtime/list", AppProtocol.RuntimeListParams.class, AppProtocol.RuntimeListResult.class),
            new MethodSpec("provider/status", AppProtocol.ProviderStatusParams.class,
                    AppProtocol.ProviderStatusResult.class),
            new MethodSpec("project/list", AppProtocol.ProjectListParams.class, AppProtocol.ProjectListResult.class),
            new MethodSpec("project/taskSearch", AppProtocol.ProjectTaskSearchParams.class,
                    AppProtocol.ProjectTaskSearchResult.class),
            new MethodSpec("session/list", AppProtocol.SessionListParams.class, AppProtocol.SessionListResult.class),
            new MethodSpec("session/rename", AppProtocol.SessionRenameParams.class,
                    AppProtocol.SessionRenameResult.class),
            new MethodSpec("session/archive", AppProtocol.SessionArchiveParams.class,
                    AppProtocol.SessionArchiveResult.class),
            new MethodSpec("session/delete", AppProtocol.SessionDeleteParams.class,
                    AppProtocol.SessionDeleteResult.class),
            new MethodSpec("session/lineage", AppProtocol.SessionLineageParams.class,
                    AppProtocol.SessionLineageResult.class),
            new MethodSpec("session/fork", AppProtocol.SessionForkParams.class, AppProtocol.SessionForkResult.class),
            new MethodSpec("session/recover", AppProtocol.SessionRecoverParams.class,
                    AppProtocol.SessionForkResult.class),
            new MethodSpec("session/open", AppProtocol.SessionOpenParams.class, AppProtocol.SessionOpenResult.class),
            new MethodSpec("session/transcript", AppProtocol.SessionTranscriptParams.class,
                    AppProtocol.SessionTranscriptResult.class),
            new MethodSpec("session/input/list", AppProtocol.SessionInputListParams.class,
                    AppProtocol.SessionInputListResult.class),
            new MethodSpec("session/input/read", AppProtocol.SessionInputReadParams.class,
                    AppProtocol.SessionInputReadResult.class),
            new MethodSpec("session/input/replace", AppProtocol.SessionInputReplaceParams.class,
                    AppProtocol.SessionInputMutationResult.class),
            new MethodSpec("session/input/discard", AppProtocol.SessionInputMutationParams.class,
                    AppProtocol.SessionInputMutationResult.class),
            new MethodSpec("session/input/promote", AppProtocol.SessionInputMutationParams.class,
                    AppProtocol.SessionInputMutationResult.class),
            new MethodSpec("session/run/evidence", AppProtocol.SessionRunEvidenceParams.class,
                    AppProtocol.SessionRunEvidenceResult.class),
            new MethodSpec("session/run/diff", AppProtocol.SessionRunDiffParams.class,
                    AppProtocol.SessionRunDiffResult.class),
            new MethodSpec("product/state/read", AppProtocol.ProductStateReadParams.class,
                    AppProtocol.ProductStateReadResult.class),
            new MethodSpec("product/state/update", AppProtocol.ProductStateUpdateParams.class,
                    AppProtocol.ProductStateUpdateResult.class),
            new MethodSpec("task/brief/read", AppProtocol.TaskBriefReadParams.class,
                    AppProtocol.TaskBriefReadResult.class),
            new MethodSpec("task/brief/update", AppProtocol.TaskBriefUpdateParams.class,
                    AppProtocol.TaskBriefUpdateResult.class),
            new MethodSpec("delivery/git/preview", AppProtocol.GitDeliveryPreviewParams.class,
                    AppProtocol.GitDeliveryPreviewResult.class),
            new MethodSpec("delivery/git/commit", AppProtocol.GitDeliveryCommitParams.class,
                    AppProtocol.GitDeliveryCommitResult.class),
            new MethodSpec("delivery/git/reconcile", AppProtocol.GitDeliveryCommitParams.class,
                    AppProtocol.GitDeliveryCommitResult.class),
            new MethodSpec("delivery/git/push/preview", AppProtocol.GitPushPreviewParams.class,
                    AppProtocol.GitPushPreviewResult.class),
            new MethodSpec("delivery/git/push", AppProtocol.GitPushParams.class, AppProtocol.GitPushResult.class),
            new MethodSpec("delivery/git/push/reconcile", AppProtocol.GitPushParams.class,
                    AppProtocol.GitPushResult.class),
            new MethodSpec("delivery/git/pull-request/preview", AppProtocol.GitPullRequestPreviewParams.class,
                    AppProtocol.GitPullRequestPreviewResult.class),
            new MethodSpec("delivery/git/pull-request/create", AppProtocol.GitPullRequestParams.class,
                    AppProtocol.GitPullRequestResult.class),
            new MethodSpec("delivery/git/pull-request/reconcile", AppProtocol.GitPullRequestParams.class,
                    AppProtocol.GitPullRequestResult.class),
            new MethodSpec("workspace/revert/preview", AppProtocol.WorkspaceRevertPreviewParams.class,
                    AppProtocol.WorkspaceRevertPreviewResult.class),
            new MethodSpec("workspace/revert/apply", AppProtocol.WorkspaceRevertParams.class,
                    AppProtocol.WorkspaceRevertResult.class),
            new MethodSpec("workspace/revert/reconcile", AppProtocol.WorkspaceRevertParams.class,
                    AppProtocol.WorkspaceRevertResult.class),
            new MethodSpec("product/artifact/stage", AppProtocol.ProductArtifactStageParams.class,
                    AppProtocol.ProductArtifactStageResult.class),
            new MethodSpec("product/artifact/read", AppProtocol.ProductArtifactReadParams.class,
                    AppProtocol.ProductArtifactPageResult.class),
            new MethodSpec("product/artifact/delete", AppProtocol.ProductArtifactDeleteParams.class,
                    AppProtocol.ProductArtifactDeleteResult.class),
            new MethodSpec("workspace/reference/search", AppProtocol.WorkspaceReferenceSearchParams.class,
                    AppProtocol.WorkspaceReferenceSearchResult.class),
            new MethodSpec("workspace/reference/searchSession", AppProtocol.WorkspaceReferenceSearchSessionParams.class,
                    AppProtocol.WorkspaceReferenceSearchResult.class),
            new MethodSpec("workspace/reference/searchSession/stop",
                    AppProtocol.WorkspaceReferenceSearchSessionStopParams.class,
                    AppProtocol.WorkspaceReferenceSearchSessionStopResult.class),
            new MethodSpec("workspace/file/preview", AppProtocol.WorkspaceFilePreviewParams.class,
                    AppProtocol.WorkspaceFilePreviewResult.class),
            new MethodSpec("workspace/file/open", AppProtocol.WorkspaceFileOpenParams.class,
                    AppProtocol.WorkspaceFilePreviewResult.class),
            new MethodSpec("workspace/worktree/create", AppProtocol.ManagedWorktreeCreateParams.class,
                    AppProtocol.ManagedWorktreeCreateResult.class),
            new MethodSpec("terminal/list", AppProtocol.TerminalListParams.class, AppProtocol.TerminalListResult.class),
            new MethodSpec("terminal/open", AppProtocol.TerminalOpenParams.class, AppProtocol.TerminalOpenResult.class),
            new MethodSpec("terminal/read", AppProtocol.TerminalReadParams.class, AppProtocol.TerminalReadResult.class),
            new MethodSpec("terminal/write", AppProtocol.TerminalWriteParams.class,
                    AppProtocol.TerminalWriteResult.class),
            new MethodSpec("terminal/resize", AppProtocol.TerminalResizeParams.class,
                    AppProtocol.TerminalResizeResult.class),
            new MethodSpec("terminal/close", AppProtocol.TerminalCloseParams.class,
                    AppProtocol.TerminalCloseResult.class),
            new MethodSpec("skill/catalog/search", AppProtocol.SkillCatalogSearchParams.class,
                    AppProtocol.SkillCatalogSearchResult.class),
            new MethodSpec("run/start", AppProtocol.RunStartParams.class, AppProtocol.RunStartedResult.class),
            new MethodSpec("run/cancel", AppProtocol.RunCancelParams.class, AppProtocol.Acknowledgement.class),
            new MethodSpec("run/steer", AppProtocol.RunTextControlParams.class, AppProtocol.RunInputReceipt.class),
            new MethodSpec("run/followUp", AppProtocol.RunTextControlParams.class, AppProtocol.RunInputReceipt.class),
            new MethodSpec("approval/respond", AppProtocol.ApprovalRespondParams.class,
                    AppProtocol.Acknowledgement.class),
            new MethodSpec("question/answer", AppProtocol.QuestionAnswerParams.class, AppProtocol.Acknowledgement.class),
            new MethodSpec("approval/grant/list", AppProtocol.ApprovalGrantListParams.class,
                    AppProtocol.ApprovalGrantListResult.class),
            new MethodSpec("approval/grant/revoke", AppProtocol.ApprovalGrantRevokeParams.class,
                    AppProtocol.ApprovalGrantRevokeResult.class),
            new MethodSpec("artifact/read", AppProtocol.ArtifactReadParams.class, AppProtocol.ArtifactPageResult.class),
            new MethodSpec("workspace/diff", AppProtocol.WorkspaceDiffParams.class,
                    AppProtocol.WorkspaceDiffResult.class),
            new MethodSpec("runtime/shutdown", AppProtocol.ShutdownParams.class, AppProtocol.ShutdownResult.class));

    private AppProtocolSchema() {
    }

    /**
     * @return immutable version-two method registry used by server and generator
     */
    public static List<MethodSpec> methods() {
        return METHODS;
    }

    /**
     * Resolves one exact protocol method.
     *
     * @param name wire method name
     * @return registered method, if version two defines it
     */
    public static Optional<MethodSpec> method(String name) {
        Objects.requireNonNull(name, "name");
        return METHODS
            .stream()
            .filter(value -> value.name().equals(name))
            .findFirst();
    }

    /**
     * @return deterministic Draft 2020-12 client-request schema
     */
    public static String jsonSchema() {
        Map<String, Object> root = new LinkedHashMap<>();
        root.put("$schema", "https://json-schema.org/draft/2020-12/schema");
        root.put("$id", "https://raw.githubusercontent.com/ohyusu/longo/main/docs/protocol/app-protocol-v2.schema.json");
        root.put("title", "Longo App Protocol v2 client request");
        root.put("description", "Generated from Java records. Runtime performs final validation.");
        root.put("oneOf", METHODS.stream().map(AppProtocolSchema::requestSchema).toList());
        root.put("x-protocol-version", AppProtocol.VERSION);
        root.put("x-methods",
                METHODS
                    .stream()
                    .map(method -> map("name", method.name(), "params", method.paramsType().getSimpleName(), "result",
                            method.resultType().getSimpleName()))
                    .toList());
        root.put("x-notifications",
                List.of(map("name", "run/event", "params", AppProtocol.AppEvent.class.getSimpleName())));
        root.put("x-error-reasons", errorReasonCodes());
        Map<String, Object> definitions = new LinkedHashMap<>();
        definitions.put("JsonValue", jsonValueSchema());
        definitions.put("SessionJsonValue", map("oneOf", List.of(map("type", "null"), map("type", "string"),
                map("type", "boolean"), map("type", "number"),
                map("type", "object", "additionalProperties", map("$ref", "#/$defs/SessionJsonValue")),
                map("type", "array", "items", map("$ref", "#/$defs/SessionJsonValue")))));
        for (Class<?> type : wireTypes()) {
            definitions.put(type.getSimpleName(), schema(type));
        }
        root.put("$defs", definitions);
        return json(root, 0) + "\n";
    }

    /**
     * @return lowercase SHA-256 of the exact generated wire schema
     */
    public static String sha256() {
        return sha256(jsonSchema());
    }

    /**
     * Returns the fingerprint generated from this artifact's compiled records.
     * Loose development classes and JARs without a build-time digest derive it directly.
     *
     * @return lowercase SHA-256 of this runtime's wire schema
     */
    public static String runtimeSha256() {
        URL owner = AppProtocolSchema.class.getResource("AppProtocolSchema.class");
        if (owner == null || !"jar".equals(owner.getProtocol())) {
            return sha256();
        }
        // Resolve relative to the defining JAR, not an independently searched classpath resource.
        try (InputStream input = new URL(owner, "app-protocol.sha256").openStream()) {
            byte[] digest = input.readNBytes(33);
            if (digest.length != 32) throw new IllegalStateException("Invalid bundled app protocol fingerprint");
            return HexFormat.of().formatHex(digest);
        } catch (FileNotFoundException absent) {
            return sha256();
        } catch (IOException failure) {
            throw new IllegalStateException("Cannot read the bundled app protocol fingerprint", failure);
        }
    }

    /**
     * @return deterministic dependency-free TypeScript wire declarations
     */
    public static String typeScript() {
        StringBuilder result = new StringBuilder();
        result.append("// Generated by AppProtocolSchema. Do not edit by hand.\n");
        result
            .append("export const APP_PROTOCOL_VERSION = \"")
            .append(AppProtocol.VERSION)
            .append('"')
            .append(" as const;")
            .append('\n')
            .append('\n');
        result.append("export const APP_PROTOCOL_SHA256 = \"").append(sha256()).append("\" as const;\n\n");
        result.append("export const WINDOWS_LOCAL_SANDBOX_UNAVAILABLE_RPC_CODE = ")
            .append(AppProtocol.WINDOWS_LOCAL_SANDBOX_UNAVAILABLE_RPC_CODE).append(" as const;\n\n");
        result
            .append("export type JsonValue = string | boolean | number")
            .append(" | { readonly [key: string]: JsonValue }")
            .append(" | readonly JsonValue[];\n\n");
        result.append("export type SessionJsonValue = null | string | boolean | number | { readonly [key: string]: SessionJsonValue } | readonly SessionJsonValue[];\n\n");
        for (Class<?> type : wireTypes()) {
            if (type.isEnum()) {
                if (type == AppProtocol.AppErrorReason.class) {
                    result.append("export const APP_ERROR_REASONS = [");
                    Object[] constants = type.getEnumConstants();
                    for (int index = 0; index < constants.length; index++) {
                        if (index > 0) {
                            result.append(", ");
                        }
                        result.append('"').append(constants[index]).append('"');
                    }
                    result
                        .append("] as const;\n")
                        .append("export type AppErrorReason = ")
                        .append("typeof APP_ERROR_REASONS[number];\n\n");
                    continue;
                }
                result.append("export type ").append(type.getSimpleName()).append(" = ");
                Object[] constants = type.getEnumConstants();
                for (int index = 0; index < constants.length; index++) {
                    if (index > 0) {
                        result.append(" | ");
                    }
                    result.append('"').append(constants[index]).append('"');
                }
                result.append(";\n\n");
                continue;
            }
            result.append("export interface ").append(type.getSimpleName()).append(" {\n");
            for (RecordComponent component : type.getRecordComponents()) {
                result
                    .append("  readonly ")
                    .append(component.getName())
                    .append(component.getType() == Optional.class ? "?: " : ": ")
                    .append(sessionJson(type, component) ? "Readonly<Record<string, SessionJsonValue>>" : tsType(component.getGenericType()))
                    .append(";\n");
            }
            result.append("}\n\n");
        }
        result.append("export interface AppProtocolMethodMap {\n");
        for (MethodSpec method : METHODS) {
            result
                .append("  readonly \"")
                .append(method.name())
                .append("\": { readonly params: ")
                .append(method.paramsType().getSimpleName())
                .append("; readonly result: ")
                .append(method.resultType().getSimpleName())
                .append(" };\n");
        }
        result.append("}\n\n");
        result
            .append("export interface AppProtocolNotificationMap {\n")
            .append("  readonly \"run/event\": AppEvent;\n")
            .append("}\n\n");
        result
            .append("export type AppProtocolMethod = keyof AppProtocolMethodMap;\n")
            .append("export type AppProtocolNotification = ")
            .append("keyof AppProtocolNotificationMap;\n")
            .append("export type AppRequest<M extends AppProtocolMethod> = {\n")
            .append("  readonly jsonrpc: \"2.0\";\n")
            .append("  readonly id: string;\n")
            .append("  readonly method: M;\n")
            .append("  readonly params: AppProtocolMethodMap[M][\"params\"];\n")
            .append("};\n")
            .append("export type AppResult<M extends AppProtocolMethod> = ")
            .append("AppProtocolMethodMap[M][\"result\"];\n\n")
            .append("export interface AppErrorData {\n")
            .append("  readonly reasonCode: AppErrorReason;\n")
            .append("}\n\n")
            .append("export interface AppError {\n")
            .append("  readonly code: number;\n")
            .append("  readonly message: string;\n")
            .append("  readonly data: AppErrorData;\n")
            .append("}\n\n")
            .append("export type AppSuccessResponse<M extends AppProtocolMethod> = {\n")
            .append("  readonly jsonrpc: \"2.0\";\n")
            .append("  readonly id: string;\n")
            .append("  readonly result: AppResult<M>;\n")
            .append("};\n")
            .append("export type AppErrorResponse = {\n")
            .append("  readonly jsonrpc: \"2.0\";\n")
            .append("  readonly id: string | null;\n")
            .append("  readonly error: AppError;\n")
            .append("};\n")
            .append("export type AppResponse<M extends AppProtocolMethod> = ")
            .append("AppSuccessResponse<M> | AppErrorResponse;\n")
            .append("export type AppNotification<N extends AppProtocolNotification> = {\n")
            .append("  readonly jsonrpc: \"2.0\";\n")
            .append("  readonly method: N;\n")
            .append("  readonly params: AppProtocolNotificationMap[N];\n")
            .append("};\n");
        return result.toString();
    }

    /**
     * Returns the deterministic corpus consumed by both Java and TypeScript
     * protocol tests.
     *
     * @return committed version-two cross-language corpus
     */
    public static String goldenCorpus() {
        String initialize =
                "{\"jsonrpc\":\"2.0\"," + "\"id\":\" exact identity \",\"method\":\"initialize\","
                + "\"params\":{\"protocolVersion\":\"2\"," + "\"clientVersion\":\"golden-😀\",\"capabilities\":{"
                + "\"assistantDeltas\":true,\"approvalRequests\":true,\"questionRequests\":false,"
                + "\"artifactRanges\":true,\"workspaceDiffPages\":true}}}";
        AppProtocol.AppEvent unicodeEvent = new AppProtocol.AppEvent(1, "appevt_golden_unicode", "", "", "", "", 1,
                "2026-08-09T00:00:00Z", "initialized", true, Map.of("text", "A😀B"));
        String notification = new String(ProtocolJson.notification("run/event", unicodeEvent), StandardCharsets.UTF_8);
        String approvalArguments = "{\"path\":\"src/Main.java\"}";
        AppProtocol.AppEvent approvalEvent = new AppProtocol.AppEvent(1, "appevt_golden_approval", "session-golden",
                "run-golden", "turn-golden", "call-golden", 1, "2026-08-09T00:00:01Z", "approval/requested", false,
                map("approvalId", "approval-golden", "policy", "human-exact-call", "expiresAt", "2026-08-09T00:01:01Z",
                        "representable", true, "autoApproved", false, "call",
                        map("callId", "call-golden", "toolName", "write_file", "argumentsSha256",
                                sha256(approvalArguments), "argumentsJson", approvalArguments), "tool",
                        map("name", "write_file", "description", "Writes an exact file", "effect",
                                map("kind", "WRITE", "timeout", "PT30S"))));
        String approvalNotification =
                new String(ProtocolJson.notification("run/event", approvalEvent), StandardCharsets.UTF_8);
        String unknownServerEnvelope = notification.substring(0, notification.length() - 1) + ",\"unknown\":true}";
        List<Map<String, Object>> errors = Arrays
            .stream(AppProtocol.AppErrorReason.values())
            .map(reason -> map("reasonCode", reason.code(), "frame",
                    new String(ProtocolJson.error("golden-error", -32000, reason, "Golden protocol error"),
                            StandardCharsets.UTF_8)))
            .toList();
        Map<String, Object> root = map("formatVersion", 1, "protocolVersion", AppProtocol.VERSION, "maxFrameBytes",
                AppProtocolLimits.MAX_FRAME_BYTES, "methods", METHODS.stream().map(MethodSpec::name).toList(), "errorReasons",
                errorReasonCodes(), "frames",
                map("validInitializeRequest", initialize, "validUnicodeNotification", notification,
                        "validApprovalNotification", approvalNotification, "duplicateKeyRequest",
                        "{\"jsonrpc\":\"2.0\",\"id\":\"one\"," + "\"id\":\"two\",\"method\":\"initialize\"," + "\"params\":{}}",
                        "unknownRequestField",
                        "{\"jsonrpc\":\"2.0\",\"id\":\"one\"," + "\"method\":\"initialize\",\"params\":{}," + "\"unknown\":true}",
                        "unknownInitializeParam",
                        "{\"jsonrpc\":\"2.0\",\"id\":\"one\"," + "\"method\":\"initialize\",\"params\":{"
                        + "\"protocolVersion\":\"2\"," + "\"clientVersion\":\"golden\","
                        + "\"capabilities\":{\"assistantDeltas\":true," + "\"approvalRequests\":true,\"questionRequests\":false,"
                        + "\"artifactRanges\":true," + "\"workspaceDiffPages\":true}," + "\"unknown\":true}}",
                        "invalidUtf8Base64", Base64.getEncoder().encodeToString(new byte[] {(byte) 0xff}),
                        "unknownServerEnvelope", unknownServerEnvelope), "errorFrames", errors);
        return json(root, 0) + "\n";
    }

    private static String sha256(String value) {
        try {
            return HexFormat
                .of()
                .formatHex(MessageDigest.getInstance("SHA-256").digest(value.getBytes(StandardCharsets.UTF_8)));
        } catch (NoSuchAlgorithmException impossible) {
            throw new IllegalStateException("SHA-256 is unavailable", impossible);
        }
    }

    /**
     * Regenerates the three committed client artifacts below a repository root.
     *
     * @param repositoryRoot Longo repository root
     * @throws IOException when an artifact cannot be written
     */
    public static void writeArtifacts(Path repositoryRoot) throws IOException {
        Objects.requireNonNull(repositoryRoot, "repositoryRoot");
        Path schema = repositoryRoot.resolve("docs/protocol/app-protocol-v2.schema.json");
        Path types = repositoryRoot.resolve("product/clients/protocol/generated/app-protocol.ts");
        Path corpus = repositoryRoot.resolve("product/clients/protocol/golden/app-protocol-v2-corpus.json");
        Files.createDirectories(schema.getParent());
        Files.createDirectories(types.getParent());
        Files.createDirectories(corpus.getParent());
        Files.writeString(schema, jsonSchema(), StandardCharsets.UTF_8);
        Files.writeString(types, typeScript(), StandardCharsets.UTF_8);
        Files.writeString(corpus, goldenCorpus(), StandardCharsets.UTF_8);
    }

    /**
     * Command-line generator used by maintainers and drift tests.
     *
     * @param args a repository-root path, or --write-fingerprint and the output file
     * @throws IOException when generated artifacts cannot be written
     */
    public static void main(String[] args) throws IOException {
        if (args.length == 2 && "--write-fingerprint".equals(args[0])) {
            // Always derive from the current classes, including after an incremental build.
            Files.write(Path.of(args[1]), HexFormat.of().parseHex(sha256()));
            return;
        }
        if (args.length != 1) {
            throw new IllegalArgumentException("Expected one repository-root argument");
        }
        writeArtifacts(Path.of(args[0]).toAbsolutePath().normalize());
    }

    /**
     * Exact method-to-record binding for protocol version two.
     */
    public record MethodSpec(String name, Class<?> paramsType, Class<?> resultType) {
        /**
         * Validates one method registry entry.
         *
         * @param name exact wire method name
         * @param paramsType Java record used for request params
         * @param resultType Java record used for the result
         */
        public MethodSpec {
            name = Objects.requireNonNull(name, "name");
            paramsType = requireRecord(paramsType, "paramsType");
            resultType = requireRecord(resultType, "resultType");
        }

        private static Class<?> requireRecord(Class<?> type, String name) {
            Class<?> result = Objects.requireNonNull(type, name);
            if (!result.isRecord()) {
                throw new IllegalArgumentException(name + " must be a record");
            }
            return result;
        }
    }

    private static List<Class<?>> wireTypes() {
        return java.util.stream.Stream.of(AppProtocol.class, AppSessionProtocol.class)
            .flatMap(type -> Arrays.stream(type.getDeclaredClasses()))
            .filter(type -> type.isRecord() || type.isEnum())
            .filter(type -> Modifier.isPublic(type.getModifiers()))
            .sorted(Comparator.comparing(Class::getSimpleName))
            .toList();
    }

    private static List<String> errorReasonCodes() {
        return Arrays.stream(AppProtocol.AppErrorReason.values()).map(AppProtocol.AppErrorReason::code).toList();
    }

    private static Map<String, Object> requestSchema(MethodSpec method) {
        return map("type", "object", "additionalProperties", false, "required",
                List.of("jsonrpc", "id", "method", "params"), "properties",
                map("jsonrpc", map("const", "2.0"), "id", map("type", "string", "minLength", 1, "maxLength", 160),
                        "method", map("const", method.name()), "params",
                        map("$ref", "#/$defs/" + method.paramsType().getSimpleName())));
    }

    private static Map<String, Object> schema(Class<?> type) {
        if (type.isEnum()) {
            return map("type", "string", "enum", Arrays
                .stream(type.getEnumConstants())
                .map(Object::toString)
                .toList());
        }
        List<String> required = new ArrayList<>();
        Map<String, Object> properties = new LinkedHashMap<>();
        for (RecordComponent component : type.getRecordComponents()) {
            if (component.getType() != Optional.class) {
                required.add(component.getName());
            }
            properties.put(component.getName(), sessionJson(type, component)
                    ? sessionObjectSchema(type, component) : schema(component.getGenericType()));
        }
        return map("type", "object", "additionalProperties", false, "required", required, "properties", properties);
    }

    private static boolean sessionJson(Class<?> type, RecordComponent component) {
        return component.getType() == Map.class && (type == AppSessionProtocol.SessionAuthorityInfo.class
                || type == AppSessionProtocol.SessionCreateParams.class || type == AppSessionProtocol.SessionSubmitParams.class
                || type == AppSessionProtocol.TurnPauseParams.class || type == AppSessionProtocol.TurnResumeParams.class
                || type == AppSessionProtocol.InteractionRespondParams.class || type == AppSessionProtocol.SessionCommandResult.class
                || type == AppSessionProtocol.SessionReadResult.class || type == AppSessionProtocol.SessionOutputsParams.class);
    }

    private static Map<String, Object> sessionObjectSchema(Class<?> type, RecordComponent component) {
        Map<String, Object> value = map("$ref", "#/$defs/SessionJsonValue");
        if (!component.getName().equals("request")) return map("type", "object", "additionalProperties", value);
        List<String> fields = type == AppSessionProtocol.SessionCreateParams.class
                ? List.of("releaseRef", "requiredGuarantees", "requestedLimits")
                : type == AppSessionProtocol.SessionSubmitParams.class
                ? List.of("input", "history", "expectedConfigRevision", "deadline", "memoryUse", "contextUse")
                : type == AppSessionProtocol.TurnPauseParams.class ? List.of("reason")
                : type == AppSessionProtocol.TurnResumeParams.class ? List.of("causeRef")
                : List.of("expectedRevision", "decision");
        Map<String, Object> properties = new LinkedHashMap<>();
        fields.forEach(name -> properties.put(name, value));
        List<String> required = type == AppSessionProtocol.SessionSubmitParams.class ? List.of("input")
                : type == AppSessionProtocol.InteractionRespondParams.class ? List.of("expectedRevision", "decision")
                : type == AppSessionProtocol.TurnPauseParams.class ? List.of("reason")
                : type == AppSessionProtocol.TurnResumeParams.class ? List.of("causeRef") : List.of();
        return map("type", "object", "additionalProperties", false, "properties", properties, "required", required,
                "description", "Closed original cfa.command-intent/1 request; the selected original reader validates all nested semantics.");
    }

    private static Map<String, Object> schema(Type type) {
        if (type instanceof Class<?> raw) {
            if (raw == String.class) {
                return map("type", "string");
            }
            if (raw == boolean.class || raw == Boolean.class) {
                return map("type", "boolean");
            }
            if (raw == int.class || raw == long.class || raw == Integer.class || raw == Long.class) {
                return map("type", "integer");
            }
            if (raw.isRecord() || raw.isEnum()) {
                return map("$ref", "#/$defs/" + raw.getSimpleName());
            }
        }
        if (type instanceof ParameterizedType parameterized) {
            Type raw = parameterized.getRawType();
            if (raw == Optional.class) {
                return schema(parameterized.getActualTypeArguments()[0]);
            }
            if (raw == List.class) {
                return map("type", "array", "items", schema(parameterized.getActualTypeArguments()[0]));
            }
            if (raw == Map.class) {
                Type value = parameterized.getActualTypeArguments()[1];
                return map("type", "object", "additionalProperties",
                        value == Object.class ? map("$ref", "#/$defs/JsonValue") : schema(value));
            }
        }
        throw new IllegalArgumentException("Unsupported wire type: " + type);
    }

    private static Map<String, Object> jsonValueSchema() {
        return map("oneOf",
                List.of(map("type", "string"), map("type", "boolean"), map("type", "integer"),
                        map("type", "object", "additionalProperties", map("$ref", "#/$defs/JsonValue")),
                        map("type", "array", "items", map("$ref", "#/$defs/JsonValue"))));
    }

    private static String tsType(Type type) {
        if (type instanceof Class<?> raw) {
            if (raw == String.class) {
                return "string";
            }
            if (raw == boolean.class || raw == Boolean.class) {
                return "boolean";
            }
            if (raw == int.class || raw == long.class || raw == Integer.class || raw == Long.class) {
                return "number";
            }
            if (raw.isRecord() || raw.isEnum()) {
                return raw.getSimpleName();
            }
        }
        if (type instanceof ParameterizedType parameterized) {
            Type raw = parameterized.getRawType();
            if (raw == Optional.class) {
                return tsType(parameterized.getActualTypeArguments()[0]);
            }
            if (raw == List.class) {
                return "readonly " + tsType(parameterized.getActualTypeArguments()[0]) + "[]";
            }
            if (raw == Map.class) {
                Type value = parameterized.getActualTypeArguments()[1];
                return "Readonly<Record<string, " + (value == Object.class ? "JsonValue" : tsType(value)) + ">>";
            }
        }
        throw new IllegalArgumentException("Unsupported wire type: " + type);
    }

    private static Map<String, Object> map(Object... entries) {
        if (entries.length % 2 != 0) {
            throw new IllegalArgumentException("Map entries must be key/value pairs");
        }
        Map<String, Object> result = new LinkedHashMap<>();
        for (int index = 0; index < entries.length; index += 2) {
            result.put((String) entries[index], entries[index + 1]);
        }
        return result;
    }

    private static String json(Object value, int depth) {
        if (value instanceof String text) {
            return '"' + escape(text) + '"';
        }
        if (value instanceof Boolean || value instanceof Number) {
            return value.toString();
        }
        String indent = "  ".repeat(depth);
        String child = "  ".repeat(depth + 1);
        if (value instanceof Map<?, ?> values) {
            if (values.isEmpty()) {
                return "{}";
            }
            StringBuilder result = new StringBuilder("{\n");
            int index = 0;
            for (Map.Entry<?, ?> entry : values.entrySet()) {
                if (index++ > 0) {
                    result.append(",\n");
                }
                result
                    .append(child)
                    .append('"')
                    .append(escape((String) entry.getKey()))
                    .append("\": ")
                    .append(json(entry.getValue(), depth + 1));
            }
            return result.append('\n').append(indent).append('}').toString();
        }
        if (value instanceof List<?> values) {
            if (values.isEmpty()) {
                return "[]";
            }
            StringBuilder result = new StringBuilder("[\n");
            for (int index = 0; index < values.size(); index++) {
                if (index > 0) {
                    result.append(",\n");
                }
                result.append(child).append(json(values.get(index), depth + 1));
            }
            return result.append('\n').append(indent).append(']').toString();
        }
        throw new IllegalArgumentException("Unsupported JSON value: " + value);
    }

    private static String escape(String value) {
        StringBuilder result = new StringBuilder(value.length() + 16);
        for (int index = 0; index < value.length(); index++) {
            char character = value.charAt(index);
            switch (character) {
                case '"' -> result.append("\\\"");
                case '\\' -> result.append("\\\\");
                case '\b' -> result.append("\\b");
                case '\f' -> result.append("\\f");
                case '\n' -> result.append("\\n");
                case '\r' -> result.append("\\r");
                case '\t' -> result.append("\\t");
                default -> {
                    if (character < 0x20) {
                        result.append(String.format("\\u%04x", (int) character));
                    } else {
                        result.append(character);
                    }
                }
            }
        }
        return result.toString();
    }
}
