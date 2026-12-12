package io.github.ohyusu.longo.code.execution;

import java.util.Locale;
import java.util.concurrent.CompletableFuture;
import java.util.stream.Collectors;
import io.github.ohyusu.longo.code.evidence.CodeJson;
import io.github.ohyusu.longo.code.evidence.CodeDigests;
import io.github.ohyusu.longo.code.workspace.WorkspaceEvidence;
import io.github.ohyusu.longo.code.workspace.ProjectBaseline;
import io.github.ohyusu.longo.code.workspace.ArtifactStore;
import io.github.ohyusu.longo.code.workspace.CodeWorkspace;
import io.github.ohyusu.longo.code.workspace.WorkspacePaths;
import io.github.ohyusu.longo.code.workspace.WorkspaceEvidenceCheckpoint;
import io.github.ohyusu.longo.api.tool.ToolInput;
import java.time.Clock;
import java.util.Objects;
import io.github.ohyusu.longo.api.Tool;
import io.github.ohyusu.longo.code.CodeVerificationGuidance;
import io.github.ohyusu.longo.api.runtime.AgentCancellationException;
import io.github.ohyusu.longo.api.tool.EffectKind;
import io.github.ohyusu.longo.api.tool.ToolExecutionContext;
import io.github.ohyusu.longo.api.tool.ToolInvocation;
import io.github.ohyusu.longo.api.tool.ToolProgress;
import io.github.ohyusu.longo.api.tool.ToolResult;
import io.github.ohyusu.longo.code.workspace.ArtifactStore.ArtifactKind;
import io.github.ohyusu.longo.code.workspace.ArtifactStore.ArtifactProvenance;
import io.github.ohyusu.longo.code.workspace.ArtifactStore.ArtifactRef;
import io.github.ohyusu.longo.code.workspace.ArtifactStore.ArtifactWriter;
import io.github.ohyusu.longo.code.execution.CommandRunner.CommandOccurrence;
import io.github.ohyusu.longo.code.execution.CommandRunner.DispatchOutcomeUnknownException;
import io.github.ohyusu.longo.code.execution.FaultInjector.FaultPoint;
import tools.jackson.databind.JsonNode;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.nio.ByteBuffer;
import java.nio.CharBuffer;
import java.nio.charset.CharacterCodingException;
import java.nio.charset.CodingErrorAction;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.OptionalInt;
import java.util.Set;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;

/**
 * Bounded argument-vector or explicitly enabled shell command execution. Every result distinguishes
 * configured mechanism facts from evidence about the exact dispatched occurrence.
 *
 * <p>Local descendant sampling is evidence about observed processes, not a
 * complete process-group fence. Reparented background children may outlive a
 * local command even when its root exits and both output streams reach EOF.</p>
 */
public final class CommandTool {
    private static final int MAX_ARGUMENTS = 64;
    private static final int MAX_ARGUMENT_CHARACTERS = 8_192;
    private static final int MAX_COMMAND_CHARACTERS = 65_536;
    private static final int MAX_STDIN_BYTES = 262_144;
    private static final int PREVIEW_HEAD_BYTES = 64 * 1_024;
    private static final int PREVIEW_TAIL_BYTES = 64 * 1_024;
    private static final int LIVE_TAIL_BYTES = 1_536;
    private static final int LIVE_TAIL_CHARACTERS = 1_400;
    private static final Duration DEFAULT_TIMEOUT = Duration.ofMinutes(2);
    /**
     * Tool-boundary time reserved after the process runtime budget for termination,
     * output capture, workspace observation and restart-safe checkpoint publication.
     * The enclosing Run deadline remains authoritative and may still end this grace.
     */
    private static final Duration SETTLEMENT_GRACE = Duration.ofSeconds(10);
    private static final long ARTIFACT_PUBLICATION_WAIT_SECONDS = 2L;
    private static final String ARGV_INPUT_SCHEMA =
            """
            {"type":"object","additionalProperties":false,
             "required":["argv"],
             "properties":{
               "argv":{"type":"array","minItems":1,"maxItems":64,
                 "items":{"type":"string","minLength":1,"maxLength":8192}},
               "stdin":{"type":"string","maxLength":262144},
               "cwd":{"type":"string","maxLength":4096,
                 "pattern":"^(?:|\\\\.|(?![/\\\\\\\\]|[A-Za-z]:).+)$",
                 "description":"Existing workspace-relative directory. Omit it or use . for the workspace root; absolute paths such as /testbed and traversal outside the workspace are rejected."},
               "timeoutSeconds":{"type":"integer","minimum":1,"maximum":3600,
                 "description":"Runtime budget for non-build commands. Recognized Maven and Gradle project commands use the Host maximum so model guesses cannot truncate validation."}
             }
            }
            """;
    private static final String SHELL_INPUT_SCHEMA =
            """
            {"type":"object","additionalProperties":false,
             "properties":{
               "argv":{"type":"array","minItems":1,"maxItems":64,
                 "items":{"type":"string","minLength":1,"maxLength":8192}},
               "shell":{"type":"string","minLength":1,"maxLength":65536},
               "stdin":{"type":"string","maxLength":262144},
               "cwd":{"type":"string","maxLength":4096,
                 "pattern":"^(?:|\\\\.|(?![/\\\\\\\\]|[A-Za-z]:).+)$",
                 "description":"Existing workspace-relative directory. Omit it or use . for the workspace root; absolute paths such as /testbed and traversal outside the workspace are rejected."},
               "timeoutSeconds":{"type":"integer","minimum":1,"maximum":3600,
                 "description":"Runtime budget for non-build commands. Recognized Maven and Gradle project commands use the Host maximum so model guesses cannot truncate validation."}
             },
             "oneOf":[
               {"required":["argv"],"not":{"required":["shell"]}},
               {"required":["shell"],"not":{"required":["argv"]}}
             ]}
            """;
    private static final String OUTPUT_SCHEMA =
            """
            {"type":"object","additionalProperties":false,
             "required":["exitCode","durationMillis","commandDigest","stdout","stderr","settlement","execution","verification"],
             "properties":{
               "exitCode":{"type":"integer"},"durationMillis":{"type":"integer"},
               "commandDigest":{"type":"string"},
               "stdout":{"$ref":"#/$defs/output"},
               "stderr":{"$ref":"#/$defs/output"},"verification":{"$ref":"#/$defs/verification"},
               "settlement":{"type":"object"},
               "execution":{"type":"object"}
             },
             "$defs":{"output":{"type":"object","additionalProperties":false,
               "required":["content","bytes","truncated","truncationReason","artifact","artifactDigest","artifactSizeBytes","artifactTruncated","captureComplete"],
               "properties":{"content":{"type":"string"},"bytes":{"type":"integer"},
                 "truncated":{"type":"boolean"},"truncationReason":{"type":"string"},
                 "artifact":{"type":"string"},"artifactDigest":{"type":"string"},
                 "artifactSizeBytes":{"type":"integer"},
                 "artifactTruncated":{"type":"boolean"},
                 "captureComplete":{"type":"boolean"}}},
               "verification":{"type":"object","additionalProperties":false,
                 "required":["candidate","accepted","kind","scopePaths","reasonCode","explanation"],
                 "properties":{"candidate":{"type":"boolean"},"accepted":{"type":"boolean"},
                   "kind":{"type":"string"},"scopePaths":{"type":"array","items":{"type":"string"}},
                   "reasonCode":{"type":"string"},"explanation":{"type":"string"}}}}}
            """;

    private CommandTool() {
    }

    /** Trusted values captured before preparation; no runner construction or environment lookup occurs here. @hidden */
    public record PreparationPolicy(boolean shellEnabled, String projectBuildSystem, Duration maximumDuration,
            Map<String, String> environment, String runnerFingerprint, Map<String, Object> runnerConfiguration) {
        public PreparationPolicy {
            Objects.requireNonNull(projectBuildSystem); Objects.requireNonNull(maximumDuration);
            Objects.requireNonNull(runnerFingerprint);
            if (maximumDuration.isNegative() || maximumDuration.isZero() || maximumDuration.compareTo(Duration.ofDays(1)) > 0)
                throw new IllegalArgumentException("Invalid command duration");
            environment = Map.copyOf(environment); runnerConfiguration = Map.copyOf(runnerConfiguration);
        }
    }

    /** Pure parsing and existing-path observation. This never constructs CodeWorkspace or starts any process. @hidden */
    public static TrustedVerifierSpec prepare(WorkspacePaths paths, ToolInput.Json input, PreparationPolicy policy)
            throws IOException {
        Objects.requireNonNull(paths); Objects.requireNonNull(input); Objects.requireNonNull(policy);
        var request = parse(policy.shellEnabled(), policy.projectBuildSystem(), policy.maximumDuration(), CodeJson.object(input.raw()));
        Path cwd = paths.existingDirectory(request.cwd());
        return new TrustedVerifierSpec(commandDigest(policy.runnerFingerprint(), request, cwd, policy.environment()),
                paths.root().toString(), request.mode(), request.command(), paths.relative(cwd), request.requestedTimeout(),
                request.timeout(), request.timeoutSource(), java.util.Base64.getEncoder().encodeToString(request.stdin()),
                policy.environment(), policy.runnerFingerprint(), policy.runnerConfiguration());
    }

    /** Inputs supplied only after the trusted Product Host retains the complete original W claim. @hidden */
    public record PreparedExecution(WorkspacePaths paths, Path artifactDirectory, CommandRunner runner,
            Path executionHome, Path executionTemporaryDirectory, boolean shellEnabled, Duration maximumDuration,
            String projectBuildSystem, String expectedWorkspaceDigest, String occurrenceDigest, String preparedCallRef,
            Clock clock, Duration retention, FaultInjector faults) {
        public PreparedExecution {
            Objects.requireNonNull(paths); Objects.requireNonNull(runner); Objects.requireNonNull(clock);
            Objects.requireNonNull(retention); Objects.requireNonNull(faults); Objects.requireNonNull(projectBuildSystem);
            artifactDirectory = Objects.requireNonNull(artifactDirectory).toAbsolutePath().normalize();
            executionHome = Objects.requireNonNull(executionHome).toAbsolutePath().normalize();
            executionTemporaryDirectory = Objects.requireNonNull(executionTemporaryDirectory).toAbsolutePath().normalize();
            if (maximumDuration == null || maximumDuration.isZero() || maximumDuration.isNegative()
                    || maximumDuration.compareTo(Duration.ofDays(1)) > 0
                    || expectedWorkspaceDigest == null || !expectedWorkspaceDigest.matches("sha256:[a-f0-9]{64}"))
                throw new IllegalArgumentException("Invalid prepared command execution bounds");
            new CommandSettlement.PreparedIdentity(occurrenceDigest, preparedCallRef, "0".repeat(64));
        }
    }

    /** Executes the retained specification once, without remapping its environment or interpreting new input. @hidden */
    public static CommandSettlement.PreparedObservation executePrepared(PreparedExecution execution,
            TrustedVerifierSpec spec, ToolInvocation invocation, ToolExecutionContext context, Runnable beforeDispatch)
            throws IOException {
        Objects.requireNonNull(execution); Objects.requireNonNull(spec); Objects.requireNonNull(invocation);
        Objects.requireNonNull(context); Objects.requireNonNull(beforeDispatch);
        var identity = new CommandSettlement.PreparedIdentity(execution.occurrenceDigest(), execution.preparedCallRef(), spec.originalCommandDigest());
        var prior = observePrepared(execution.paths(), execution.artifactDirectory(), identity.occurrenceDigest(),
                identity.preparedCallRef(), identity.commandDigest());
        if (!prior.checkpointState().equals("ABSENT")) return prior;
        if (!spec.originalWorkspace().equals(execution.paths().root().toString())
                || !spec.runnerFingerprint().equals(execution.runner().fingerprint())
                || !spec.runnerConfiguration().equals(execution.runner().configuredEvidence())
                || !spec.environment().equals(execution.runner().effectiveEnvironment(spec.environment()))
                || spec.effectiveTimeout().compareTo(execution.maximumDuration()) > 0)
            throw new IllegalStateException("Original command workspace, runner, environment or budget changed");
        validateCommandPolicy(execution.shellEnabled(), spec.argv(), spec.mode());
        if (spec.mode().equals("shell") && !execution.shellEnabled()) throw new IllegalStateException("Original shell permission was revoked");
        Path cwd = execution.paths().existingDirectory(spec.cwd());
        if (cwd.startsWith(execution.artifactDirectory())) throw new IllegalArgumentException("Command cwd is an evidence directory");
        context.cancellationToken().throwIfCancellationRequested();
        if (!execution.clock().instant().isBefore(context.deadline())) throw new IllegalStateException("Original command deadline expired");
        beforeDispatch.run();
        ArtifactStore artifacts = ArtifactStore.openPreparedWriter(execution.artifactDirectory(), execution.clock(), execution.retention(), execution.faults());
        WorkspaceEvidence evidence = WorkspaceEvidenceCheckpoint.openPreparedWriter(execution.paths(), execution.artifactDirectory(), execution.faults());
        evidence.beginPreparedCommand(identity);
        var workspace = new PreparedRunWorkspace(execution, artifacts, evidence, spec.environment(), beforeDispatch);
        var request = new CommandRequest(spec.argv(), spec.mode(), spec.cwd(), spec.requestedTimeout(), spec.effectiveTimeout(), spec.timeoutSource(), spec.stdin());
        ToolResult result;
        try {
            result = run(workspace, invocation, request, cwd, context, spec.environment());
        } catch (RuntimeException interruptedOrUncertain) {
            result = workspace.dispatched
                    ? ToolResult.unknown("code.command-settlement-outcome-unknown", "Original command attempt requires observation")
                    : ToolResult.terminalFailure("code.command-not-dispatched", "Original command was refused before dispatch");
        }
        var observed = new CommandSettlement.PreparedObservation(identity.occurrenceDigest(), identity.preparedCallRef(),
                identity.commandDigest(), "FINISHED", Optional.of(result), !workspace.dispatched || workspace.settled);
        evidence.finishPreparedCommand(observed, workspace.commandEvidence);
        return observePrepared(execution.paths(), execution.artifactDirectory(), identity.occurrenceDigest(),
                identity.preparedCallRef(), identity.commandDigest());
    }

    /** Bounded original checkpoint read only; missing or STARTED records never authorize execution. @hidden */
    public static CommandSettlement.PreparedObservation observePrepared(WorkspacePaths paths, Path artifacts,
            String occurrenceDigest, String preparedCallRef, String commandDigest) throws IOException {
        return WorkspaceEvidenceCheckpoint.observePreparedCommand(paths, artifacts,
                new CommandSettlement.PreparedIdentity(occurrenceDigest, preparedCallRef, commandDigest));
    }

    public static Tool create(CodeWorkspace workspace) {
        return create(workspace, CodeVerificationGuidance.PRODUCT_SCOPE);
    }

    public static Tool create(CodeWorkspace workspace, CodeVerificationGuidance verificationGuidance) {
        boolean shellEnabled = workspace.shellEnabled();
        return declaration(shellEnabled, workspace.maximumCommandDuration(), description(verificationGuidance, shellEnabled),
                (invocation, context) -> execute(workspace, invocation, context));
    }

    /** Same command schema with execution owned by the registered Durable adapter; constructs no workspace or runner. @hidden */
    public static Tool preparedDeclaration(boolean shellEnabled, Duration maximumDuration) {
        if (maximumDuration == null || maximumDuration.isNegative() || maximumDuration.isZero()
                || maximumDuration.compareTo(Duration.ofDays(1)) > 0) throw new IllegalArgumentException("Invalid command duration");
        return declaration(shellEnabled, maximumDuration,
                "Propose one bounded command for approval with its exact argv, cwd, stdin and timeout. "
                        + (shellEnabled ? "Shell input is enabled. " : "Only argv is enabled. ")
                        + "Execution uses the original approved material; an unknown result never permits a repeated command.",
                (invocation, context) -> { throw new IllegalStateException("Registered prepared command executor required"); });
    }

    private static Tool declaration(boolean shellEnabled, Duration maximumDuration, String description,
            java.util.function.BiFunction<ToolInvocation, ToolExecutionContext, ToolResult> handler) {
        return Tool
            .builder("run_command")
            .description(description)
            .inputSchema(shellEnabled ? SHELL_INPUT_SCHEMA : ARGV_INPUT_SCHEMA)
            .outputSchema(OUTPUT_SCHEMA)
            .effect(EffectKind.WRITE)
            .timeout(maximumDuration.plus(SETTLEMENT_GRACE))
            .synchronous(handler)
            .build();
    }

    /** Execute an accepted Host-retained specification; no display text or model input is interpreted. */
    public static ToolResult replayTrusted(CodeWorkspace workspace, TrustedVerifierSpec spec,
            ToolInvocation invocation, ToolExecutionContext context) {
        synchronized (workspace.mutationLock()) {
            workspace.requireMutationOpen();
            if (workspace.readOnly() || workspace.hasUnknownRecovery()) throw new IllegalStateException("Target workspace is not executable");
            requireCompatibleRunner(workspace, spec);
            try {
                Path cwd=workspace.paths().existingDirectory(spec.cwd());
                var environment=new LinkedHashMap<>(spec.environment());
                Map<String,String> target=environment(workspace);
                // These values are generated by the Host, not user-supplied environment. Their complete original values remain in spec.
                for(String key:List.of("HOME","TMPDIR","GRADLE_USER_HOME","XDG_CONFIG_HOME","XDG_CACHE_HOME","JAVA_TOOL_OPTIONS"))
                    environment.put(key,target.get(key));
                var request=new CommandRequest(spec.argv(),spec.mode(),spec.cwd(),spec.requestedTimeout(),
                        spec.effectiveTimeout(),spec.timeoutSource(),spec.stdin());
                return run(new LocalRunWorkspace(workspace),invocation,request,cwd,context,environment);
            } catch(IOException invalid){throw new IllegalStateException("Target verifier cwd is unavailable",invalid);}
        }
    }

    public static void requireCompatibleRunner(CodeWorkspace workspace, TrustedVerifierSpec spec) {
        if(spec.mode().equals("shell")&&!workspace.shellEnabled())throw new IllegalStateException("Target shell policy no longer permits the original verifier");
        validateCommandPolicy(workspace.shellEnabled(),spec.argv(),spec.mode());
        if(spec.effectiveTimeout().compareTo(workspace.maximumCommandDuration())>0)
            throw new IllegalStateException("Target command budget is smaller than the original verifier budget");
        var current=workspace.commandRunner().configuredEvidence();
        for(String field:List.of("mechanism","boundary","filesystemEnforcement","networkEnforcement","descendantsConfined",
                "runtimeFamily","runtimeDigest","imageDigest","platform","resources","connectionDigest"))
            if(!java.util.Objects.equals(spec.runnerConfiguration().get(field),current.get(field)))
                throw new IllegalStateException("Target verifier execution policy changed");
        if(spec.runnerFingerprint().startsWith("local-os-sandbox-v2:")
                && !spec.runnerFingerprint().replace(spec.originalWorkspace(),"<workspace>").equals(
                        workspace.commandRunner().fingerprint().replace(workspace.root().toString(),"<workspace>")))
            throw new IllegalStateException("Target verifier sandbox changed");
    }

    private static String description(CodeVerificationGuidance guidance, boolean shellEnabled) {
        String evidenceGuidance = switch (guidance) {
            case ACCEPTED_EVIDENCE -> " Results include verification.accepted; after changes, the system"
                    + " instructions require accepted=true.";
            case PRODUCT_SCOPE, EVIDENCE_CONVERGENCE, EVIDENCE_CONVERGENCE_STRICT -> " Results include"
                    + " verification.accepted for recognized evidence. Product finalization separately decides"
                    + " whether it covers the changes. MAVEN_COMPILE cannot cover JVM source changes;"
                    + " GRADLE_COMPILE cannot cover JVM source changes.";
        };
        String commandGuidance = shellEnabled
                ? " Prefer argv; shell input is enabled for this workspace."
                : " Only argv is available in this workspace; shell input and shell executables are not accepted.";
        return "Run one bounded command in a workspace cwd." + commandGuidance
                + " Use bounded stdin instead of temporary probe files." + evidenceGuidance
                + " Recognized Maven and Gradle project commands receive the full Host-configured runtime budget;"
                + " timeoutSeconds only narrows non-build commands. Local execution is not an OS sandbox; use the"
                + " fixed OCI boundary when containment is required.";
    }

    private static ToolResult execute(CodeWorkspace workspace, ToolInvocation invocation, ToolExecutionContext context) {
        synchronized (workspace.mutationLock()) {
            workspace.requireMutationOpen();
            if (workspace.readOnly()) {
                return ToolResult.failure("code.workspace-authority-denied",
                        "Read-only workspace authority does not allow run_command");
            }
            if (workspace.hasUnknownRecovery()) {
                return ToolResult.unknown("code.command-recovery-unresolved",
                        "An earlier patch has UNKNOWN recovery state; command execution remains" + " blocked");
            }
            context.cancellationToken().throwIfCancellationRequested();
            final CommandRequest request;
            final Path cwd;
            try {
                request = parse(workspace.shellEnabled(), workspace.projectBuildSystem(), workspace.maximumCommandDuration(),
                        CodeJson.object(invocation.input().raw()));
                cwd = workspace.paths().existingDirectory(request.cwd());
                if (workspace.isArtifactPath(cwd)) {
                    throw new IllegalArgumentException("Command cwd cannot be the evidence artifact directory");
                }
            } catch (IllegalArgumentException | IOException invalid) {
                return ToolResult.failure("code.command-rejected", safeMessage(new LocalRunWorkspace(workspace), invalid));
            }
            return run(new LocalRunWorkspace(workspace), invocation, request, cwd, context, environment(workspace));
        }
    }

    private static CommandRequest parse(boolean shellEnabled, String projectBuildSystem, Duration maximumDuration, JsonNode input) {
        if (input.properties().stream().anyMatch(entry -> !Set.of("argv", "shell", "cwd", "stdin", "timeoutSeconds").contains(entry.getKey())))
            throw new IllegalArgumentException("Unknown command input field");
        boolean hasArgv = input.has("argv");
        boolean hasShell = input.has("shell");
        if (hasArgv == hasShell) {
            throw new IllegalArgumentException("Exactly one of argv or shell is required");
        }
        List<String> command;
        String mode;
        if (hasArgv) {
            JsonNode arguments = input.get("argv");
            if (!arguments.isArray() || arguments.isEmpty() || arguments.size() > MAX_ARGUMENTS) {
                throw new IllegalArgumentException("argv must contain 1-" + MAX_ARGUMENTS + " entries");
            }
            command = new ArrayList<>(arguments.size());
            int total = 0;
            for (JsonNode argument : arguments) {
                if (!argument.isString() || argument.stringValue().isEmpty()
                        || argument.stringValue().length() > MAX_ARGUMENT_CHARACTERS) {
                    throw new IllegalArgumentException(
                            "Each argv entry must contain 1-" + MAX_ARGUMENT_CHARACTERS + " characters");
                }
                total = Math.addExact(total, argument.stringValue().length());
                command.add(argument.stringValue());
            }
            if (total > MAX_COMMAND_CHARACTERS) {
                throw new IllegalArgumentException("Combined argv exceeds " + MAX_COMMAND_CHARACTERS + " characters");
            }
            mode = "argv";
        } else {
            if (!shellEnabled) {
                throw new IllegalArgumentException("Shell mode is disabled; use argv or enable it explicitly");
            }
            String shell = CodeJson.requiredText(input, "shell", MAX_COMMAND_CHARACTERS);
            command = shellCommand(shell);
            mode = "shell";
        }
        validateCommandPolicy(shellEnabled, command, mode);
        JsonNode cwdNode = input.get("cwd");
        String cwd = cwdNode == null || cwdNode.isString() && cwdNode.stringValue().isEmpty()
                ? "."
                : CodeJson.requiredText(input, "cwd", 4_096);
        OptionalInt requestedSeconds = input.has("timeoutSeconds")
                ? OptionalInt.of(CodeJson.optionalInt(input, "timeoutSeconds",
                        Math.toIntExact(DEFAULT_TIMEOUT.toSeconds()), 1, 3_600))
                : OptionalInt.empty();
        CommandTimeoutPolicy.Resolution timeout = CommandTimeoutPolicy.resolve(projectBuildSystem, command,
                mode, DEFAULT_TIMEOUT, maximumDuration, requestedSeconds);
        byte[] stdin = new byte[0];
        if (input.has("stdin")) {
            JsonNode supplied = input.get("stdin");
            if (!supplied.isString() || supplied.stringValue().length() > MAX_STDIN_BYTES) {
                throw new IllegalArgumentException("stdin must be text up to 262144 characters");
            }
            stdin = encodeStdin(supplied.stringValue());
        }
        if (stdin.length > MAX_STDIN_BYTES) {
            throw new IllegalArgumentException("stdin exceeds 262144 UTF-8 bytes");
        }
        return new CommandRequest(List.copyOf(command), mode, cwd, timeout.requested(), timeout.effective(),
                timeout.source(), stdin);
    }

    private static byte[] encodeStdin(String value) {
        try {
            ByteBuffer encoded = StandardCharsets.UTF_8.newEncoder()
                .onMalformedInput(CodingErrorAction.REPORT)
                .onUnmappableCharacter(CodingErrorAction.REPORT)
                .encode(CharBuffer.wrap(value));
            byte[] bytes = new byte[encoded.remaining()];
            encoded.get(bytes);
            return bytes;
        } catch (CharacterCodingException invalid) {
            throw new IllegalArgumentException("stdin must be valid UTF-8 text", invalid);
        }
    }

    private static void validateCommandPolicy(boolean shellEnabled, List<String> command, String mode) {
        String executable = Path.of(command.get(0)).getFileName().toString().toLowerCase(Locale.ROOT);
        Set<String> shells = Set.of("sh", "bash", "zsh", "ksh", "fish", "cmd", "cmd.exe", "powershell", "powershell.exe",
                "pwsh", "pwsh.exe");
        if (mode.equals("argv") && shells.contains(executable) && !shellEnabled) {
            throw new IllegalArgumentException("Shell executables require explicitly enabled shell mode");
        }
        if (executable.equals("git") || executable.equals("git.exe")) {
            for (int index = 1; index < command.size(); index++) {
                String argument = command.get(index).toLowerCase(Locale.ROOT);
                if (argument.equals("add") || argument.equals("commit") || argument.equals("push")) {
                    throw new IllegalArgumentException("Git add, commit and push are outside CodeWorkspace authority");
                }
            }
        }
        if (mode.equals("shell")) {
            String script = command.get(command.size() - 1).toLowerCase(Locale.ROOT);
            if (script.matches("(?s).*\\bgit\\b.*\\b(add|commit|push)\\b.*")) {
                throw new IllegalArgumentException("Git add, commit and push are outside CodeWorkspace authority");
            }
        }
    }

    private static List<String> shellCommand(String command) {
        if (System.getProperty("os.name", "").toLowerCase(Locale.ROOT).contains("win")) {
            return List.of("cmd.exe", "/d", "/s", "/c", command);
        }
        return List.of("/bin/sh", "-lc", command);
    }

    private static ToolResult run(RunWorkspace workspace, ToolInvocation invocation, CommandRequest request, Path cwd,
            ToolExecutionContext context, Map<String, String> environment) {
        String digest = commandDigest(workspace.commandRunner().fingerprint(), request, cwd, environment);
        TrustedVerifierSpec retainedSpec = new TrustedVerifierSpec(digest, workspace.root().toString(), request.mode(),
                request.command(), workspace.paths().relative(cwd), request.requestedTimeout(), request.timeout(),
                request.timeoutSource(), java.util.Base64.getEncoder().encodeToString(request.stdin()), environment,
                workspace.commandRunner().fingerprint(), workspace.commandRunner().configuredEvidence());
        long operationStartedAtNanos = System.nanoTime();
        CommandSettlement settlement = new CommandSettlement();
        settlement.advance(CommandSettlement.Stage.PREPARING);
        WorkspaceEvidence.TreeSnapshot before =
                workspace.captureTree(FaultInjector.NONE);
        if (!before.complete() || !workspace.acceptsBefore(before)) {
            settlement.failedBeforeDispatch("workspace baseline could not be captured");
            recordStartFailure(workspace, invocation, request, cwd, digest, operationStartedAtNanos,
                    new IOException("Workspace evidence is incomplete"), settlement);
            return ToolResult.failure("code.command-workspace-evidence-unavailable",
                    "Command was not dispatched because workspace evidence is incomplete");
        }
        final OutputArtifacts outputArtifacts;
        try {
            ArtifactProvenance provenance = new ArtifactProvenance("run_command", invocation.runId().value(),
                    invocation.turnId().value(), invocation.callId().value(), digest, before.digest());
            outputArtifacts = openOutputArtifacts(workspace, provenance);
        } catch (IOException | SecurityException unavailable) {
            settlement.failedBeforeDispatch("artifact evidence unavailable");
            recordStartFailure(workspace, invocation, request, cwd, digest, operationStartedAtNanos, unavailable,
                    settlement);
            return ToolResult.failure("code.command-evidence-unavailable", safeMessage(workspace, unavailable));
        }
        ArtifactWriter stdoutArtifact = outputArtifacts.stdout();
        ArtifactWriter stderrArtifact = outputArtifacts.stderr();
        CommandOccurrence occurrence;
        Process process;
        if (context.cancellationToken().isCancellationRequested()) {
            closeArtifact(stdoutArtifact);
            closeArtifact(stderrArtifact);
            throw new AgentCancellationException("Command was cancelled before process dispatch");
        }
        if (!Instant.now().isBefore(context.deadline())) {
            closeArtifact(stdoutArtifact);
            closeArtifact(stderrArtifact);
            settlement.failedBeforeDispatch("runtime deadline expired");
            return ToolResult.terminalFailure("code.command-deadline-expired",
                    "Runtime deadline expired before command dispatch");
        }
        var originalVerification = ProjectBaseline.classifyVerification(workspace.projectBuildSystem(),
                workspace.root(), cwd, request.command(), request.mode());
        List<String> checkedPaths = originalVerification.kind().equals("GIT_DIFF_CHECK")
                ? WorkspaceEvidence.checkedGitPaths(workspace.root(), cwd) : List.of();
        var failsafe = MavenFailsafeEvidence.observe(workspace.paths(), originalVerification, request.command());
        if (context.cancellationToken().isCancellationRequested()) {
            closeArtifact(stdoutArtifact);
            closeArtifact(stderrArtifact);
            throw new AgentCancellationException("Command was cancelled before process dispatch");
        }
        if (!Instant.now().isBefore(context.deadline())) {
            closeArtifact(stdoutArtifact);
            closeArtifact(stderrArtifact);
            settlement.failedBeforeDispatch("runtime deadline expired");
            return ToolResult.terminalFailure("code.command-deadline-expired",
                    "Runtime deadline expired before command dispatch");
        }
        try {
            settlement.advance(CommandSettlement.Stage.DISPATCHING);
            workspace.commandDispatchStarted();
            occurrence = workspace.commandRunner().dispatch(request.command(), cwd, environment,
                    () -> !context.cancellationToken().isCancellationRequested()
                            && Instant.now().isBefore(context.deadline()));
            process = occurrence.process();
            settlement.dispatched();
        } catch (DispatchOutcomeUnknownException dispatchUnknown) {
            closeArtifact(stdoutArtifact);
            closeArtifact(stderrArtifact);
            return unknownDispatchResult(workspace, invocation, request, cwd, digest, operationStartedAtNanos, before,
                    dispatchUnknown, settlement);
        } catch (IOException | SecurityException startFailure) {
            workspace.commandSettlementConfirmed();
            closeArtifact(stdoutArtifact);
            closeArtifact(stderrArtifact);
            settlement.failedBeforeDispatch("process start failed");
            recordStartFailure(workspace, invocation, request, cwd, digest, operationStartedAtNanos, startFailure,
                    settlement);
            return ToolResult.failure("code.command-start-failed", safeMessage(workspace, startFailure));
        } catch (RuntimeException dispatchUnknown) {
            closeArtifact(stdoutArtifact);
            closeArtifact(stderrArtifact);
            return unknownDispatchResult(workspace, invocation, request, cwd, digest, operationStartedAtNanos, before,
                    dispatchUnknown, settlement);
        }

        try (CommandSettlementInterruptions interruptions = new CommandSettlementInterruptions()) {
            // All three pipe workers may still be blocked when a truncated artifact needs publication.
            ExecutorService readers = Executors.newFixedThreadPool(4, runnable -> {
                Thread thread = new Thread(runnable, "longo-code-output");
                thread.setDaemon(true);
                return thread;
            });
            long dispatchedAtNanos = occurrence.dispatchedAtNanos();
            CommandProgress progress = new CommandProgress(workspace, context, dispatchedAtNanos);
            progress.started();
            OutputCapture stdout = new OutputCapture(workspace, process.getInputStream(), stdoutArtifact,
                    FaultPoint.STDOUT_READ, progress, "stdout", failsafe != null);
            OutputCapture stderr = new OutputCapture(workspace, process.getErrorStream(), stderrArtifact,
                    FaultPoint.STDERR_READ, progress, "stderr", failsafe != null);
            Future<Void> stdoutFuture = readers.submit(stdout::capture);
            Future<Void> stderrFuture = readers.submit(stderr::capture);
            Future<Void> stdinFuture = readers.submit(() -> deliverStdin(process.getOutputStream(), request.stdin()));
            settlement.advance(CommandSettlement.Stage.CAPTURING);
            Set<ProcessHandle> descendants = new HashSet<>();
            boolean timedOut = false;
            boolean cancelled = false;
            boolean stdinDeliveryFailed = false;
            boolean injectedAfterDispatch = false;
            boolean readerFailed = false;
            int exitCode = -1;
            try {
                workspace.faults().hit(FaultPoint.COMMAND_AFTER_DISPATCH, 0);
            } catch (IOException postDispatchFailure) {
                injectedAfterDispatch = true;
                terminate(process, descendants, interruptions);
            }
            try {
                long runtimeWaitStartedAtNanos = System.nanoTime();
                long runtimeBudgetNanos = remainingNanos(context.deadline());
                long commandBudgetNanos = request.timeout().toNanos();
                while (!process.waitFor(25, TimeUnit.MILLISECONDS)) {
                    progress.heartbeat();
                    process.descendants().forEach(descendants::add);
                    if (failed(stdoutFuture) || failed(stderrFuture)) {
                        readerFailed = true;
                        terminate(process, descendants, interruptions);
                        break;
                    }
                    if (failed(stdinFuture)) {
                        stdinDeliveryFailed = true;
                        terminate(process, descendants, interruptions);
                        break;
                    }
                    if (context.cancellationToken().isCancellationRequested()) {
                        cancelled = true;
                        terminate(process, descendants, interruptions);
                        break;
                    }
                    long nowNanos = System.nanoTime();
                    if (elapsed(dispatchedAtNanos, nowNanos, commandBudgetNanos)
                            || elapsed(runtimeWaitStartedAtNanos, nowNanos, runtimeBudgetNanos)) {
                        timedOut = true;
                        terminate(process, descendants, interruptions);
                        break;
                    }
                }
                // A successful wait also consumes both budgets, including its final polling interval.
                long observedAt = System.nanoTime();
                timedOut |= elapsed(dispatchedAtNanos, observedAt, commandBudgetNanos)
                        || elapsed(runtimeWaitStartedAtNanos, observedAt, runtimeBudgetNanos)
                        || !Instant.now().isBefore(context.deadline());
                cancelled |= context.cancellationToken().isCancellationRequested();
                if (!process.isAlive()) {
                    exitCode = process.exitValue();
                } else {
                    terminate(process, descendants, interruptions);
                    if (!process.isAlive()) {
                        exitCode = process.exitValue();
                    }
                }
            } catch (InterruptedException waitInterrupted) {
                interruptions.recordInterruption();
                cancelled = context.cancellationToken().isCancellationRequested();
                terminate(process, descendants, interruptions);
            }
            process.descendants().forEach(descendants::add);
            boolean liveDescendants = descendants.stream().anyMatch(ProcessHandle::isAlive);
            if (liveDescendants) {
                terminate(process, descendants, interruptions);
            }
            boolean rootExited = !process.isAlive();
            boolean treeSettled = rootExited && descendants.stream().noneMatch(ProcessHandle::isAlive);
            stdinDeliveryFailed = stdinDeliveryFailed
                    || !finishStdin(stdinFuture, process.getOutputStream(), interruptions);
            if (!timedOut && !cancelled && !interruptions.wasInterrupted() && !stdinDeliveryFailed && !injectedAfterDispatch
                    && !readerFailed) {
                settlement.processExited(liveDescendants, descendants.size());
            } else {
                settlement.terminationRequested(rootExited, treeSettled, descendants.size());
            }
            if (treeSettled) {
                settlement.treeSettled();
            }
            CapturedOutput out = finishCapture(stdoutFuture, stdout, process.getInputStream(), readers, interruptions);
            CapturedOutput err = finishCapture(stderrFuture, stderr, process.getErrorStream(), readers, interruptions);
            boolean domainSettled =
                    !workspace.requiresBackendSettlement()
                    || occurrence.backendCleanupVerified();
            if (treeSettled && domainSettled && out.captureComplete() && err.captureComplete()) {
                workspace.commandSettlementConfirmed();
            }
            progress.settling();
            readerFailed = readerFailed || !out.captureComplete() || !err.captureComplete();
            readers.shutdownNow();
            WorkspaceEvidence.TreeSnapshot after =
                    workspace.captureTree(workspace.faults());
            settlement.workspaceCaptured(before, after);
            long durationMillis = elapsedMillis(operationStartedAtNanos);
            Map<String, Object> result =
                    result(workspace, request, occurrence, exitCode, durationMillis, digest, out, err, settlement);
            String unknownReason = unknownReason(injectedAfterDispatch, readerFailed, stdinDeliveryFailed, timedOut,
                    cancelled, interruptions.wasInterrupted(), liveDescendants, treeSettled, after.complete());
            if (unknownReason.isEmpty() && !domainSettled) unknownReason = "EXECUTION_DOMAIN_UNSETTLED";
            if (unknownReason.isEmpty()) {
                settlement.settled();
                result = result(workspace, request, occurrence, exitCode, durationMillis, digest, out, err, settlement);
            } else {
                settlement.unknown(unknownReason);
                result = result(workspace, request, occurrence, exitCode, durationMillis, digest, out, err, settlement);
            }
            var verification = ProjectBaseline.classifyVerification(workspace.projectBuildSystem(),
                    workspace.root(), cwd, request.command(), request.mode());
            boolean succeeded = unknownReason.isEmpty() && exitCode == 0;
            String testFailure = succeeded && failsafe != null && verification.equals(originalVerification)
                    ? failsafe.failure(stdout.mavenOutput, stderr.mavenOutput) : "";
            if (!testFailure.isEmpty()) {
                verification = new ProjectBaseline.VerificationCandidate(true, false, verification.kind(),
                        "MAVEN_FAILSAFE_TEST_FAILURE", testFailure, verification.scopePaths());
            }
            if (verification.qualified() && (!verification.equals(originalVerification) || !after.complete()
                    || !stableVerificationInputs(verification, before, after))) {
                verification = new ProjectBaseline.VerificationCandidate(true, false, verification.kind(),
                        "VERIFICATION_INPUT_CHANGED", "Workspace inputs changed during verification. Verify again.",
                        verification.scopePaths());
            } else if (verification.qualified() && verification.kind().equals("GIT_DIFF_CHECK")) {
                boolean checked = !checkedPaths.isEmpty()
                        && checkedPaths.equals(WorkspaceEvidence.checkedGitPaths(workspace.root(), cwd));
                verification = new ProjectBaseline.VerificationCandidate(true, checked, verification.kind(),
                        checked ? verification.reasonCode() : "GIT_DIFF_SCOPE_UNAVAILABLE",
                        checked ? verification.explanation() : "No stable unstaged paths could be verified",
                        checked ? checkedPaths : List.of());
            }
            boolean verificationAccepted = succeeded && verification.qualified();
            result.put("verification", verification.toMap(verificationAccepted));
            record(workspace, invocation, request, cwd, retainedSpec, result, timedOut, cancelled, interruptions.wasInterrupted(),
                    stdinDeliveryFailed, after, verification, verificationAccepted, testFailure);

            try {
                workspace.checkpointDeliveryRecovery();
            } catch (RuntimeException checkpointFailure) {
                return ToolResult.unknown("code.delivery-checkpoint-failed",
                        "Command effects were observed, but restart-safe delivery evidence could not be published: "
                        + safeMessage(workspace, checkpointFailure));
            }

            if (cancelled) {
                throw new AgentCancellationException("Command was cancelled after process dispatch");
            }
            if (!unknownReason.isEmpty()) {
                String code = timedOut
                        ? "code.command-timeout-outcome-unknown"
                        : interruptions.wasInterrupted()
                        ? "code.command-interrupted-outcome-unknown"
                        : stdinDeliveryFailed
                        ? "code.command-stdin-delivery-outcome-unknown"
                        : "code.command-settlement-outcome-unknown";
                return ToolResult.unknown(code,
                        "Command outcome is UNKNOWN after dispatch: " + unknownReason + ". Evidence: " + CodeJson.write(
                                result));
            }
            if (exitCode != 0) {
                return ToolResult.failure("code.command-exit-" + Math.max(0, exitCode),
                        "Command exited with " + exitCode + ". Evidence: " + CodeJson.write(result));
            }
            if (!testFailure.isEmpty()) {
                return ToolResult.failure("code.command-verification-failed", testFailure + ". Evidence: " + CodeJson.write(result));
            }
            return ToolResult.successJson(CodeJson.write(result));
        }
    }

    static boolean stableVerificationInputs(ProjectBaseline.VerificationCandidate candidate,
            WorkspaceEvidence.TreeSnapshot before, WorkspaceEvidence.TreeSnapshot after) {
        if (before.digest().equals(after.digest())) {
            return true;
        }
        // Plain javac emits sibling files, even without a build directory. Only its corresponding
        // newly generated binaries are outputs. Never exempt a changed input, even another .class.
        if (!candidate.kind().equals("JAVA_COMPILE")
                || !after.fileDigests().entrySet().containsAll(before.fileDigests().entrySet())
                || !after.fileMetadata().entrySet().containsAll(before.fileMetadata().entrySet())
                || after.fileDigests().size() <= before.fileDigests().size()) {
            return false;
        }
        var outputs = candidate.scopePaths().stream().filter(source -> source.endsWith(".java"))
                .map(source -> source.substring(0, source.length() - 5)).collect(java.util.stream.Collectors.toSet());
        return after.fileDigests().keySet().stream().filter(path -> !before.fileDigests().containsKey(path))
                .allMatch(path -> path.endsWith(".class") && outputs.stream().anyMatch(base ->
                        path.equals(base + ".class") || (path.startsWith(base + "$") && path.lastIndexOf('/') < base.length())));
    }

    private static String unknownReason(boolean injectedAfterDispatch, boolean readerFailed, boolean stdinDeliveryFailed,
            boolean timedOut, boolean cancelled, boolean interrupted, boolean liveDescendants, boolean treeSettled,
            boolean workspaceCaptured) {
        if (injectedAfterDispatch) {
            return "POST_DISPATCH_FAILURE";
        }
        if (readerFailed) {
            return "CAPTURE_FAILED";
        }
        if (stdinDeliveryFailed) {
            return "STDIN_DELIVERY_FAILED";
        }
        if (timedOut) {
            return "TIMEOUT_AFTER_DISPATCH";
        }
        if (cancelled) {
            return "CANCELLED_AFTER_DISPATCH";
        }
        if (interrupted) {
            return "INTERRUPTED_AFTER_DISPATCH";
        }
        if (liveDescendants) {
            return "LIVE_DESCENDANT_OBSERVED";
        }
        if (!treeSettled) {
            return "PROCESS_TREE_UNSETTLED";
        }
        if (!workspaceCaptured) {
            return "WORKSPACE_CAPTURE_FAILED";
        }
        return "";
    }

    private static boolean failed(Future<Void> future) {
        if (!future.isDone()) {
            return false;
        }
        try {
            future.get();
            return false;
        } catch (Exception failure) {
            return true;
        }
    }

    private static long remainingNanos(Instant deadline) {
        Duration remaining = Duration.between(Instant.now(), deadline);
        if (remaining.isNegative() || remaining.isZero()) {
            return 0L;
        }
        try {
            return remaining.toNanos();
        } catch (ArithmeticException tooLarge) {
            return Long.MAX_VALUE;
        }
    }

    private static boolean elapsed(long startedAtNanos, long nowNanos, long budgetNanos) {
        return budgetNanos <= 0L || nowNanos - startedAtNanos >= budgetNanos;
    }

    private static long elapsedMillis(long startedAtNanos) {
        return TimeUnit.NANOSECONDS.toMillis(Math.max(0L, System.nanoTime() - startedAtNanos));
    }

    private static Void deliverStdin(OutputStream output, byte[] stdin) throws IOException {
        try (output) {
            output.write(stdin);
            output.flush();
        }
        return null;
    }

    private static boolean finishStdin(Future<Void> future, OutputStream output, CommandSettlementInterruptions interruptions) {
        try {
            interruptions.get(future, 1, TimeUnit.SECONDS);
            return true;
        } catch (Exception failure) {
            // Failure after dispatch means exact stdin delivery is not known.
        }
        try {
            output.close();
        } catch (IOException ignored) {
            // The incomplete delivery already determines the outcome.
        }
        future.cancel(true);
        return false;
    }

    private static Map<String, String> environment(CodeWorkspace workspace) {
        Map<String, String> result = new LinkedHashMap<>();
        for (String name : workspace.environmentVariables().stream().sorted().toList()) {
            String value = System.getenv(name);
            if (value != null) {
                result.put(name, value);
            }
        }
        result.put("HOME", workspace.executionHome().toString());
        result.put("TMPDIR", workspace.executionTemporaryDirectory().toString());
        result.put("GRADLE_USER_HOME", workspace.executionHome().resolve(".gradle").toString());
        result.put("XDG_CONFIG_HOME", workspace.executionHome().resolve(".config").toString());
        result.put("XDG_CACHE_HOME", workspace.executionHome().resolve(".cache").toString());
        result.put("JAVA_TOOL_OPTIONS", javaExecutionOptions(
                workspace.executionHome(), workspace.executionTemporaryDirectory()));
        result.put("NO_COLOR", "1");
        result.put("TERM", "dumb");
        return result;
    }

    private static String javaExecutionOptions(Path home, Path temporary) {
        return javaPathOption("java.util.prefs.userRoot", home.resolve(".java/.userPrefs")) + " "
                + javaPathOption("java.util.prefs.systemRoot", home.resolve(".java/.systemPrefs")) + " "
                + javaPathOption("java.io.tmpdir", temporary);
    }

    private static String javaPathOption(String name, Path path) {
        String value = path.toString();
        if (value.indexOf('\n') >= 0 || value.indexOf('\r') >= 0) {
            throw new IllegalArgumentException("Java execution path contains a line break");
        }
        // JAVA_TOOL_OPTIONS joins quoted segments; it does not use shell backslash escapes.
        return "-D" + name + "=\"" + value.replace("\"", "\"'\"'\"") + "\"";
    }

    private static String commandDigest(String runnerFingerprint, CommandRequest request, Path cwd,
            Map<String, String> environment) {
        return TrustedVerifierSpec.commandDigest(request.mode(), request.command(), cwd, environment,
                request.stdin(), request.requestedTimeout(), request.timeout(), request.timeoutSource(), runnerFingerprint);
    }

    private static void closeArtifact(ArtifactWriter artifact) {
        try {
            artifact.close();
        } catch (IOException ignored) {
            // A private partial artifact is not addressable without metadata.
        }
    }

    private static OutputArtifacts openOutputArtifacts(RunWorkspace workspace, ArtifactProvenance provenance)
            throws IOException {
        ArtifactWriter stdout =
                workspace
            .artifacts()
            .create(ArtifactKind.COMMAND_OUTPUT, provenance.withProducer("run_command.stdout"));
        try {
            return new OutputArtifacts(stdout,
                    workspace.artifacts().create(ArtifactKind.COMMAND_OUTPUT,
                            provenance.withProducer("run_command.stderr")));
        } catch (IOException | RuntimeException failure) {
            closeArtifact(stdout);
            throw failure;
        }
    }

    private static CapturedOutput finishCapture(Future<Void> future, OutputCapture capture, InputStream input,
            ExecutorService readers, CommandSettlementInterruptions interruptions) {
        boolean complete = true;
        try {
            interruptions.get(future, 200, TimeUnit.MILLISECONDS);
        } catch (TimeoutException inheritedPipe) {
            complete = false;
            capture.forceTruncated();
            try {
                input.close();
            } catch (IOException ignored) {
                // Closing the local pipe is the bounded settlement barrier.
            }
            try {
                interruptions.get(future, 1, TimeUnit.SECONDS);
            } catch (Exception failure) {
                complete = false;
            }
        } catch (Exception failure) {
            complete = false;
            capture.forceTruncated();
        }
        boolean captured = complete;
        // FileChannel.force closes an artifact's channel if its thread is interrupted.
        // Publish on the command's I/O executor while retaining the caller's interruption.
        CompletableFuture<CapturedOutput> publication = CompletableFuture.supplyAsync(() -> {
            try {
                return capture.finish(captured);
            } catch (IOException artifactFailure) {
                return capture.failedArtifact();
            }
        }, readers);
        try {
            return interruptions.get(publication, ARTIFACT_PUBLICATION_WAIT_SECONDS, TimeUnit.SECONDS);
        } catch (TimeoutException unsettled) {
            // The worker may still hold the writer lock or publish later. Never wait on
            // that lock here, adopt a late reference, or claim the artifact is absent.
            return capture.unconfirmedPublication();
        } catch (ExecutionException failure) {
            if (failure.getCause() instanceof Error fatal) {
                throw fatal;
            }
            return capture.unconfirmedPublication();
        }
    }

    private static Map<String, Object> result(RunWorkspace workspace, CommandRequest request,
            CommandOccurrence occurrence, int exitCode, long durationMillis, String digest, CapturedOutput stdout,
            CapturedOutput stderr, CommandSettlement settlement) {
        Map<String, Object> result = new LinkedHashMap<>();
        result.put("exitCode", exitCode);
        result.put("durationMillis", durationMillis);
        result.put("commandDigest", digest);
        boolean failedAndSettled = exitCode != 0 && settlement.complete();
        result.put("stdout", stdout.toMap(workspace, failedAndSettled));
        result.put("stderr", stderr.toMap(workspace, failedAndSettled));
        result.put("settlement", settlement.toMap(occurrence.backendCleanupVerified()));
        Map<String, Object> execution = new LinkedHashMap<>(occurrence.executionEvidence());
        execution.put("workspaceAuthority", workspace.readOnly() ? "READ_ONLY" : "WORKSPACE_WRITE");
        execution.put("temporaryHome", workspace.temporaryHome());
        execution.put(workspace.frozenEnvironment() ? "retainedEnvironmentNames" : "inheritedEnvironmentAllowlist",
                workspace.environmentVariables().stream().sorted().toList());
        execution.put("requestedTimeout", request.requestedTimeout().toString());
        execution.put("effectiveTimeout", request.timeout().toString());
        execution.put("timeoutSource", request.timeoutSource());
        result.put("execution", execution);
        return result;
    }

    private static void record(RunWorkspace workspace, ToolInvocation invocation, CommandRequest request, Path cwd,
            TrustedVerifierSpec retainedSpec, Map<String, Object> result, boolean timedOut, boolean cancelled, boolean interrupted,
            boolean stdinDeliveryFailed, WorkspaceEvidence.TreeSnapshot settledWorkspace,
            ProjectBaseline.VerificationCandidate verification, boolean verificationAccepted, String testFailure) {
        if (verificationAccepted && settledWorkspace.complete()) workspace.evidence().retainVerifierSpec(retainedSpec);
        Map<String, Object> evidence = new LinkedHashMap<>();
        addProductCommandIdentity(evidence, invocation, request);
        evidence.put("mode", request.mode());
        evidence.put("cwd", workspace.paths().relative(cwd));
        addTimeoutEvidence(evidence, request);
        evidence.put("timedOut", timedOut);
        evidence.put("cancelled", cancelled);
        evidence.put("interrupted", interrupted);
        evidence.put("stdinBytes", request.stdin().length);
        evidence.put("stdinDigest", CodeDigests.sha256(request.stdin()));
        evidence.put("stdinDeliveryFailed", stdinDeliveryFailed);
        evidence.put("exitCode", result.get("exitCode"));
        evidence.put("durationMillis", result.get("durationMillis"));
        evidence.put("commandDigest", result.get("commandDigest"));
        evidence.put("stdout", outputEvidence(result.get("stdout")));
        evidence.put("stderr", outputEvidence(result.get("stderr")));
        evidence.put("settlement", result.get("settlement"));
        evidence.put("execution", result.get("execution"));
        evidence.put("verification", result.get("verification"));
        if (!testFailure.isEmpty()) evidence.put("failure", testFailure);
        workspace
            .recordCommand(evidence, settledWorkspace, verificationAccepted, String.valueOf(result.get("commandDigest")),
                    verification.kind(), verification.scopePaths());
    }

    private static Map<String, Object> outputEvidence(Object value) {
        if (!(value instanceof Map<?, ?> output)) {
            throw new IllegalStateException("Missing command output evidence");
        }
        Map<String, Object> evidence = new LinkedHashMap<>();
        evidence.put("bytes", output.get("bytes"));
        evidence.put("truncated", output.get("truncated"));
        evidence.put("artifact", output.get("artifact"));
        evidence.put("artifactTruncated", output.get("artifactTruncated"));
        evidence.put("artifactDigest", output.get("artifactDigest"));
        evidence.put("artifactSizeBytes", output.get("artifactSizeBytes"));
        evidence.put("captureComplete", output.get("captureComplete"));
        return evidence;
    }

    private static void addProductCommandIdentity(Map<String, Object> evidence, ToolInvocation invocation,
            CommandRequest request) {
        String rendered = request.mode().equals("shell")
                ? request.command().get(request.command().size() - 1)
                : request
            .command()
            .stream()
            .map(CommandTool::displayArgument)
            .collect(Collectors.joining(" "));
        rendered = rendered.replaceAll("[\\p{Cc}\\p{Cf}\\p{Zl}\\p{Zp}]", " ").strip();
        if (rendered.isEmpty()) {
            rendered = request.command().get(0);
        }
        int end = Math.min(rendered.length(), 8_192);
        if (end < rendered.length() && end > 0 && Character.isHighSurrogate(rendered.charAt(end - 1))) {
            end--;
        }
        evidence.put("toolCallId", invocation.callId().value());
        evidence.put("command", rendered.substring(0, end));
        evidence.put("commandTruncated", end < rendered.length());
    }

    private static String displayArgument(String value) {
        if (value.matches("[A-Za-z0-9_./:@%+=,-]+")) {
            return value;
        }
        return "'" + value.replace("'", "'\"'\"'") + "'";
    }

    private static void recordStartFailure(RunWorkspace workspace, ToolInvocation invocation, CommandRequest request,
            Path cwd, String digest, long operationStartedAtNanos, Throwable failure, CommandSettlement settlement) {
        Map<String, Object> evidence = new LinkedHashMap<>();
        addProductCommandIdentity(evidence, invocation, request);
        evidence.put("mode", request.mode());
        evidence.put("cwd", workspace.paths().relative(cwd));
        addTimeoutEvidence(evidence, request);
        evidence.put("timedOut", false);
        evidence.put("cancelled", false);
        evidence.put("started", false);
        evidence.put("durationMillis", elapsedMillis(operationStartedAtNanos));
        evidence.put("commandDigest", digest);
        evidence.put("failure", safeMessage(workspace, failure));
        evidence.put("settlement", settlement.toMap(false));
        ProjectBaseline.VerificationCandidate verification = ProjectBaseline.classifyVerification(workspace.projectBuildSystem(),
                workspace.root(), cwd, request.command(), request.mode());
        evidence.put("verification", verification.toMap(false));
        workspace.recordCommand(evidence);
    }

    private static ToolResult unknownDispatchResult(RunWorkspace workspace, ToolInvocation invocation,
            CommandRequest request, Path cwd, String digest, long operationStartedAtNanos,
            WorkspaceEvidence.TreeSnapshot before, Throwable failure, CommandSettlement settlement) {
        settlement.dispatchUnknown("process dispatch outcome is unavailable");
        WorkspaceEvidence.TreeSnapshot observedAfter =
                workspace.captureTree(workspace.faults());
        settlement.workspaceCaptured(before, observedAfter);
        settlement.unknown("DISPATCH_OUTCOME_UNKNOWN");

        Map<String, Object> evidence = new LinkedHashMap<>();
        addProductCommandIdentity(evidence, invocation, request);
        evidence.put("mode", request.mode());
        evidence.put("cwd", workspace.paths().relative(cwd));
        addTimeoutEvidence(evidence, request);
        evidence.put("timedOut", false);
        evidence.put("cancelled", false);
        evidence.put("started", "UNKNOWN");
        evidence.put("durationMillis", elapsedMillis(operationStartedAtNanos));
        evidence.put("commandDigest", digest);
        evidence.put("failure", safeMessage(workspace, failure));
        evidence.put("settlement", settlement.toMap(false));
        Map<String, Object> execution = new LinkedHashMap<>(workspace.commandRunner().configuredEvidence());
        execution.put("launchStatus", "UNKNOWN");
        execution.put("backendCleanup", "UNVERIFIED");
        evidence.put("execution", Map.copyOf(execution));
        ProjectBaseline.VerificationCandidate verification = ProjectBaseline.classifyVerification(workspace.projectBuildSystem(),
                workspace.root(), cwd, request.command(), request.mode());
        evidence.put("verification", verification.toMap(false));
        workspace.recordCommand(evidence);
        try {
            workspace.checkpointDeliveryRecovery();
        } catch (RuntimeException checkpointFailure) {
            return ToolResult.unknown("code.delivery-checkpoint-failed",
                    "Command dispatch is UNKNOWN and restart-safe delivery evidence could not be published: "
                    + safeMessage(workspace, checkpointFailure));
        }
        return ToolResult.unknown("code.command-dispatch-outcome-unknown",
                "Command dispatch outcome is UNKNOWN because no trustworthy process handle was "
                + "returned. Evidence: " + CodeJson.write(evidence));
    }

    private static void terminate(Process process, Set<ProcessHandle> knownDescendants,
            CommandSettlementInterruptions interruptions) {
        process.descendants().forEach(knownDescendants::add);
        knownDescendants
            .stream()
            .sorted(Comparator.comparingLong(ProcessHandle::pid).reversed())
            .filter(ProcessHandle::isAlive)
            .forEach(ProcessHandle::destroy);
        process.destroy();
        // Root exit is not proof that an already observed child honored termination.
        // Share each phase's bounded budget across the root and its known descendants.
        if (!interruptions.waitForTree(process, knownDescendants, 300, TimeUnit.MILLISECONDS)) {
            knownDescendants.stream().filter(ProcessHandle::isAlive).forEach(ProcessHandle::destroyForcibly);
            process.destroyForcibly();
            interruptions.waitForTree(process, knownDescendants, 300, TimeUnit.MILLISECONDS);
        }
    }

    private static void addTimeoutEvidence(Map<String, Object> evidence, CommandRequest request) {
        evidence.put("timeout", request.timeout().toString());
        evidence.put("requestedTimeout", request.requestedTimeout().toString());
        evidence.put("effectiveTimeout", request.timeout().toString());
        evidence.put("timeoutSource", request.timeoutSource());
    }

    private static String safeMessage(Throwable failure) {
        String message = failure.getMessage();
        return message == null || message.isBlank() ? failure.getClass().getSimpleName() : message;
    }

    private static String safeMessage(RunWorkspace workspace, Throwable failure) {
        return redact(workspace, safeMessage(failure));
    }

    /** Only the facts and operations needed by the shared command lifecycle. */
    private interface RunWorkspace {
        WorkspacePaths paths();
        Path artifactDirectory();
        ArtifactStore artifacts();
        CommandRunner commandRunner();
        WorkspaceEvidence evidence();
        FaultInjector faults();
        String projectBuildSystem();
        Path executionHome();
        Path executionTemporaryDirectory();
        Set<String> environmentVariables();
        boolean readOnly();
        void commandDispatchStarted();
        void commandSettlementConfirmed();
        void checkpointDeliveryRecovery();
        default Path root() { return paths().root(); }
        default boolean acceptsBefore(WorkspaceEvidence.TreeSnapshot before) { return true; }
        default boolean requiresBackendSettlement() { return commandRunner().recoverableExecutionDomainRequired(); }
        default boolean temporaryHome() { return true; }
        default boolean frozenEnvironment() { return false; }
        default WorkspaceEvidence.TreeSnapshot captureTree(FaultInjector faults) {
            return WorkspaceEvidence.captureTree(paths(), artifactDirectory(), faults);
        }
        default void recordCommand(Map<String, Object> value) { evidence().command(value); }
        default void recordCommand(Map<String, Object> value, WorkspaceEvidence.TreeSnapshot tree,
                boolean verification, String digest, String kind, List<String> scope) {
            evidence().command(value, tree, verification, digest, kind, scope);
        }
    }

    private record LocalRunWorkspace(CodeWorkspace original) implements RunWorkspace {
        public WorkspacePaths paths() { return original.paths(); }
        public Path artifactDirectory() { return original.artifactDirectory(); }
        public ArtifactStore artifacts() { return original.artifacts(); }
        public CommandRunner commandRunner() { return original.commandRunner(); }
        public WorkspaceEvidence evidence() { return original.evidence(); }
        public FaultInjector faults() { return original.faults(); }
        public String projectBuildSystem() { return original.projectBuildSystem(); }
        public Path executionHome() { return original.executionHome(); }
        public Path executionTemporaryDirectory() { return original.executionTemporaryDirectory(); }
        public Set<String> environmentVariables() { return original.environmentVariables(); }
        public boolean readOnly() { return original.readOnly(); }
        public void commandDispatchStarted() { original.commandDispatchStarted(); }
        public void commandSettlementConfirmed() { original.commandSettlementConfirmed(); }
        public void checkpointDeliveryRecovery() { original.checkpointDeliveryRecovery(); }
    }

    private static final class PreparedRunWorkspace implements RunWorkspace {
        private final PreparedExecution original;
        private final ArtifactStore artifacts;
        private final WorkspaceEvidence evidence;
        private final Map<String, String> environment;
        private final Runnable guard;
        private Map<String, Object> commandEvidence = Map.of();
        private boolean dispatched;
        private boolean settled;
        private PreparedRunWorkspace(PreparedExecution original, ArtifactStore artifacts,
                WorkspaceEvidence evidence, Map<String, String> environment, Runnable guard) {
            this.original = original; this.artifacts = artifacts; this.evidence = evidence;
            this.environment = environment; this.guard = guard;
        }
        public WorkspacePaths paths() { return original.paths(); }
        public Path artifactDirectory() { return original.artifactDirectory(); }
        public ArtifactStore artifacts() { return artifacts; }
        public CommandRunner commandRunner() { return original.runner(); }
        public WorkspaceEvidence evidence() { return evidence; }
        public FaultInjector faults() { return original.faults(); }
        public String projectBuildSystem() { return original.projectBuildSystem(); }
        public Path executionHome() { return original.executionHome(); }
        public Path executionTemporaryDirectory() { return original.executionTemporaryDirectory(); }
        public Set<String> environmentVariables() { return environment.keySet(); }
        public boolean temporaryHome() { return executionHome().toString().equals(environment.get("HOME")); }
        public boolean frozenEnvironment() { return true; }
        public boolean readOnly() { return false; }
        public boolean requiresBackendSettlement() { return true; }
        public boolean acceptsBefore(WorkspaceEvidence.TreeSnapshot before) {
            return original.expectedWorkspaceDigest().equals("sha256:" + before.digest());
        }
        public void commandDispatchStarted() {
            guard.run();
            dispatched = true;
        }
        public void commandSettlementConfirmed() { settled = true; }
        public void checkpointDeliveryRecovery() { /* Final original row is persisted by executePrepared. */ }
        public void recordCommand(Map<String, Object> value) { commandEvidence = Map.copyOf(value); }
        public void recordCommand(Map<String, Object> value, WorkspaceEvidence.TreeSnapshot tree,
                boolean verification, String digest, String kind, List<String> scope) {
            recordCommand(value);
        }
    }

    private record CommandRequest(List<String> command, String mode, String cwd, Duration requestedTimeout,
            Duration timeout, String timeoutSource, byte[] stdin) {
        private CommandRequest {
            stdin = stdin.clone();
        }

        @Override
        public byte[] stdin() {
            return stdin.clone();
        }
    }

    private record OutputArtifacts(ArtifactWriter stdout, ArtifactWriter stderr) {}

    private static final class OutputCapture {
        private final RunWorkspace workspace;
        private final InputStream input;
        private final ArtifactWriter artifact;
        private final FaultPoint faultPoint;
        private final CommandProgress progress;
        private final String stream;
        private final CommandOutputPreview visible = new CommandOutputPreview(PREVIEW_HEAD_BYTES, PREVIEW_TAIL_BYTES);
        private final MavenFailsafeEvidence.Output mavenOutput;
        private volatile boolean forcedTruncated;
        private volatile long observedBytes;
        private int chunkIndex;

        private OutputCapture(RunWorkspace workspace, InputStream input, ArtifactWriter artifact, FaultPoint faultPoint,
                CommandProgress progress, String stream, boolean observeMaven) {
            mavenOutput = observeMaven ? new MavenFailsafeEvidence.Output() : null;
            this.workspace = workspace;
            this.input = input;
            this.artifact = artifact;
            this.faultPoint = faultPoint;
            this.progress = progress;
            this.stream = stream;
        }

        private Void capture() throws IOException {
            byte[] buffer = new byte[8_192];
            int read;
            while (true) {
                workspace.faults().hit(faultPoint, chunkIndex++);
                read = input.read(buffer);
                if (read < 0) {
                    if (mavenOutput != null) mavenOutput.finishLine();
                    break;
                }
                observedBytes += read;
                if (mavenOutput != null) mavenOutput.append(buffer, read);
                visible.append(buffer, 0, read);
                artifact.write(buffer, 0, read);
                progress.output(stream, buffer, 0, read);
            }
            return null;
        }

        private void forceTruncated() {
            forcedTruncated = true;
        }

        private CapturedOutput finish(boolean complete) throws IOException {
            ArtifactRef ref = artifact.finish();
            return new CapturedOutput(visible.render(ref, forcedTruncated || !complete),
                    visible.omittedCompilerDiagnostic(), artifact.totalBytes(),
                    visible.truncated() || forcedTruncated || !complete,
                    truncationReason(complete, artifact.truncated()), ref, artifact.truncated(), complete);
        }

        private CapturedOutput unconfirmedPublication() {
            return new CapturedOutput("[command output publication is unconfirmed]", "", observedBytes,
                    true, "ARTIFACT_PUBLICATION_UNCONFIRMED", null, true, false);
        }

        private CapturedOutput failedArtifact() {
            closeArtifact(artifact);
            return new CapturedOutput("[command output capture failed; no artifact was committed]", "",
                    artifact.totalBytes(), true, "ARTIFACT_COMMIT_FAILED", null, true, false);
        }

        private String truncationReason(boolean captureComplete, boolean artifactTruncated) {
            if (!captureComplete) {
                return "CAPTURE_FAILED";
            }
            if (artifactTruncated) {
                return "ARTIFACT_LIMIT";
            }
            if (visible.truncated()) {
                return "MODEL_CONTEXT_LIMIT";
            }
            return "NONE";
        }
    }

    /**
     * Coalesces command output into small replaceable snapshots. Full bytes
     * continue to flow only to ArtifactStore; these tails are UX hints and
     * never participate in command settlement.
     */
    private static final class CommandProgress {
        private static final int MAX_REPORTS = 128;
        private final RunWorkspace workspace;
        private final ToolExecutionContext context;
        private final long startedAtNanos;
        private final CommandProgressTail stdout = new CommandProgressTail(LIVE_TAIL_BYTES);
        private final CommandProgressTail stderr = new CommandProgressTail(LIVE_TAIL_BYTES);
        private long lastReportNanos;
        private int reports;

        private CommandProgress(RunWorkspace workspace, ToolExecutionContext context, long startedAtNanos) {
            this.workspace = workspace;
            this.context = context;
            this.startedAtNanos = startedAtNanos;
        }

        private synchronized void started() {
            report("running", true, false);
        }

        private synchronized void output(String stream, byte[] value, int offset, int length) {
            if (stream.equals("stdout")) {
                stdout.append(value, offset, length);
            } else {
                stderr.append(value, offset, length);
            }
            report("running", false, false);
        }

        private synchronized void heartbeat() {
            report("running", false, false);
        }

        private synchronized void settling() {
            report("settling", true, true);
        }

        private void report(String phase, boolean force, boolean terminal) {
            int limit = terminal ? MAX_REPORTS : MAX_REPORTS - 1;
            if (reports >= limit) {
                return;
            }
            long now = System.nanoTime();
            long elapsedMillis = TimeUnit.NANOSECONDS.toMillis(Math.max(0L, now - startedAtNanos));
            long intervalMillis = elapsedMillis < 5_000L
                    ? 250L
                    : elapsedMillis < 30_000L ? 1_000L : elapsedMillis < 300_000L ? 5_000L : 30_000L;
            if (!force && lastReportNanos != 0L && now - lastReportNanos < TimeUnit.MILLISECONDS.toNanos(intervalMillis)) {
                return;
            }
            Map<String, String> facts = new LinkedHashMap<>();
            facts.put("phase", phase);
            facts.put("elapsedMillis", Long.toString(elapsedMillis));
            facts.put("stdoutBytes", Long.toString(stdout.totalBytes()));
            facts.put("stderrBytes", Long.toString(stderr.totalBytes()));
            String stdoutText = redact(workspace, stdout.render());
            String stderrText = redact(workspace, stderr.render());
            facts.put("stdoutTail", liveText(stdoutText));
            facts.put("stderrTail", liveText(stderrText));
            facts.put("stdoutTruncated", Boolean.toString(stdout.truncated() || stdoutText.length() > LIVE_TAIL_CHARACTERS));
            facts.put("stderrTruncated", Boolean.toString(stderr.truncated() || stderrText.length() > LIVE_TAIL_CHARACTERS));
            context.reportProgress(new ToolProgress("command.output", Map.copyOf(facts)));
            lastReportNanos = now;
            reports++;
        }
    }

    private static String liveText(String redacted) {
        if (redacted.length() <= LIVE_TAIL_CHARACTERS) {
            return redacted;
        }
        int start = redacted.length() - LIVE_TAIL_CHARACTERS;
        if (Character.isLowSurrogate(redacted.charAt(start))) {
            start++;
        }
        return redacted.substring(start);
    }

    private record CapturedOutput(String content, String omittedDiagnostic, long bytes, boolean truncated, String truncationReason,
            ArtifactRef artifact, boolean artifactTruncated, boolean captureComplete) {
        private Map<String, Object> toMap(RunWorkspace workspace, boolean failedAndSettled) {
            Map<String, Object> result = new LinkedHashMap<>();
            String preview = failedAndSettled && !omittedDiagnostic.isEmpty()
                    ? "[Compiler diagnostic from omitted output]\n" + omittedDiagnostic + "\n\n" + content
                    : content;
            result.put("content", redact(workspace, preview));
            result.put("bytes", bytes);
            result.put("truncated", truncated);
            result.put("truncationReason", truncationReason);
            result.put("artifact", artifact == null ? "" : artifact.uri());
            result.put("artifactDigest", artifact == null ? "" : artifact.digest());
            result.put("artifactSizeBytes", artifact == null ? 0L : artifact.sizeBytes());
            result.put("artifactTruncated", artifactTruncated);
            result.put("captureComplete", captureComplete);
            return result;
        }
    }

    private static String redact(RunWorkspace workspace, String value) {
        return value
            .replace(workspace.executionHome().toString(), "<execution-home>")
            .replace(workspace.executionTemporaryDirectory().toString(), "<execution-tmp>")
            .replace(workspace.artifactDirectory().toString(), "<artifact-store>")
            .replace(workspace.root().toString(), "<workspace>");
    }
}
