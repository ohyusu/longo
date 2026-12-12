package io.github.ohyusu.longo.code.execution;

import java.io.IOException;
import java.nio.file.Path;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;

/**
 * Product-private command mechanism facade.
 *
 * <p>This is deliberately a closed facade rather than a Framework execution SPI. It represents
 * the mechanisms the Coding Product actually owns: an explicitly unconfined host process, a
 * same-host operating-system sandbox, and the specialized OCI command environment.</p>
 */
public final class CommandRunner {
    private final Dispatcher dispatcher;
    private volatile boolean recoverableExecutionDomainRequired;

    private CommandRunner(Dispatcher dispatcher) {
        this.dispatcher = Objects.requireNonNull(dispatcher, "dispatcher");
    }

    /**
     * Creates a boundary that rejects every command before process dispatch.
     * It cannot stand in for recovery of a previously retained execution domain.
     */
    public static CommandRunner disabled() {
        return new CommandRunner(new DisabledDispatcher(null));
    }

    /**
     * Removes command dispatch while retaining this mechanism's recovery obligations.
     * Read-only workspaces must still reclaim any original OCI execution domain.
     */
    public CommandRunner withoutDispatch() {
        return dispatcher instanceof DisabledDispatcher ? this : new CommandRunner(new DisabledDispatcher(dispatcher));
    }

    /**
     * Creates the explicitly unconfined local command path.
     */
    public static CommandRunner unconfinedHost() {
        return new CommandRunner(new HostDispatcher());
    }

    /**
     * Checks the local sandbox launcher before creating task state. Constructing the runner
     * independently rechecks the launcher and verifies the workspace and execution directories.
     *
     * @throws IOException when this platform or its installed launcher is unavailable
     */
    public static void requireLocalSandboxLauncher() throws IOException {
        LocalSandboxCommandRunner.installedLauncher();
    }

    /**
     * Checks the OCI host filesystem and configured runtime executable without launching a process.
     *
     * @param runtimeExecutable configured Docker or Podman executable
     * @throws IOException when the host filesystem or configured executable is unsupported
     */
    public static void requireOciRuntimeExecutable(Path runtimeExecutable) throws IOException {
        OciContainerCommandRunner.runtimeExecutable(runtimeExecutable);
    }

    /**
     * Creates the platform-native, network-denied local command sandbox.
     */
    public static CommandRunner localSandbox(Path workspace, Path executionHome, Path executionTemporaryDirectory,
            Path executionControlDirectory) throws IOException {
        return new CommandRunner(LocalSandboxCommandRunner.create(workspace, executionHome, executionTemporaryDirectory,
                executionControlDirectory));
    }

    /**
     * Creates the specialized digest-pinned OCI command environment.
     */
    public static CommandRunner oci(Path runtimeExecutable, String imageDigestReference, String platform,
            String containerWorkspacePath, Path workspace, Path executionHome, Path executionTemporaryDirectory,
            Path executionControlDirectory) throws IOException {
        return new CommandRunner(OciContainerCommandRunner.create(runtimeExecutable, imageDigestReference, platform,
                containerWorkspacePath, workspace, executionHome, executionTemporaryDirectory, executionControlDirectory));
    }

    /**
     * Creates an OCI command environment with the exact caller resource budget.
     */
    public static CommandRunner oci(Path runtimeExecutable, String imageDigestReference, String platform,
            String containerWorkspacePath, Path workspace, Path executionHome, Path executionTemporaryDirectory,
            Path executionControlDirectory, OciResourceLimits resources) throws IOException {
        return new CommandRunner(OciContainerCommandRunner.create(runtimeExecutable, imageDigestReference, platform,
                containerWorkspacePath, workspace, executionHome, executionTemporaryDirectory, executionControlDirectory,
                resources));
    }

    /** Exact deployment-owned inputs for one prepared OCI Workspace mechanism. @hidden */
    public record OciConfiguration(Path runtimeExecutable, String imageDigestReference, String platform,
            String containerWorkspacePath, Path workspace, Path executionHome, Path executionTemporaryDirectory,
            Path executionControlDirectory, OciResourceLimits resources) {
        public OciConfiguration {
            Objects.requireNonNull(imageDigestReference); Objects.requireNonNull(platform);
            Objects.requireNonNull(containerWorkspacePath); Objects.requireNonNull(resources);
            for (Path path : List.of(runtimeExecutable, workspace, executionHome, executionTemporaryDirectory,
                    executionControlDirectory)) {
                if (!path.isAbsolute() || !path.normalize().equals(path))
                    throw new IllegalArgumentException("Prepared OCI paths must be absolute and normalized");
            }
        }
        @Override public String toString() { return "OciConfiguration[redacted]"; }
    }

    /** The original resource owner durably binds this mechanism context before any probe can dispatch. @hidden */
    @FunctionalInterface
    public interface OciSetupSink {
        void persist(byte[] fixedMechanismContext) throws IOException;
    }

    /** Requires the original complete retained Workspace claim; prepares exactly one new setup attempt. @hidden */
    public static byte[] prepareOci(OciConfiguration configuration, OciSetupSink beforeProbe) throws IOException {
        return OciContainerCommandRunner.prepare(configuration, beforeProbe);
    }

    /** Checks that a completed proof adds only probe facts to its original saved context. @hidden */
    public static void requireMatchingOciSetup(byte[] originalContext, byte[] receipt) throws IOException {
        OciContainerCommandRunner.requireMatchingSetup(originalContext, receipt);
    }

    /** Purely reopens the original setup proof; no process, directory creation, probe or recovery. @hidden */
    public static CommandRunner openPreparedOci(OciConfiguration configuration, byte[] originalSetup) throws IOException {
        return new CommandRunner(OciContainerCommandRunner.openPrepared(configuration, originalSetup));
    }

    /** Under the original retained W, settles only domains of the saved mechanism; never repeats its probe. @hidden */
    public static void recoverPreparedOci(OciConfiguration configuration, byte[] fixedMechanismContext) throws IOException {
        OciContainerCommandRunner.recoverPrepared(configuration, fixedMechanismContext);
    }

    /**
     * Reclaims only previously registered OCI domains under exclusive workspace authority.
     * This path never creates a container or runs a workspace-binding probe.
     */
    public static void recoverOciExecutionDomains(Path runtimeExecutable, Path workspace, Path artifactDirectory)
            throws IOException {
        OciContainerCommandRunner.recover(runtimeExecutable, workspace, artifactDirectory.resolve("execution-home"),
                artifactDirectory.resolve("execution-tmp"), artifactDirectory.resolve("execution-control"));
    }

    /**
     * Whether the prepared control directory still carries a domain or probe requiring settlement.
     * A missing directory is not evidence of settlement.
     */
    public static boolean hasPendingOciExecutionDomains(Path artifactDirectory) throws IOException {
        return OciContainerCommandRunner.hasPendingDomains(artifactDirectory.resolve("execution-control"));
    }

    public CommandOccurrence dispatch(List<String> command, Path cwd, Map<String, String> environment)
            throws IOException {
        return dispatcher.dispatch(command, cwd, environment);
    }

    CommandOccurrence dispatch(List<String> command, Path cwd, Map<String, String> environment,
            java.util.function.BooleanSupplier admitted) throws IOException {
        if (!admitted.getAsBoolean()) throw new IOException("Command admission expired before dispatch");
        if (dispatcher instanceof OciContainerCommandRunner container) {
            return container.dispatch(command, cwd, environment, admitted);
        }
        return dispatcher.dispatch(command, cwd, environment);
    }

    /**
     * Pure projection of the environment passed to this mechanism. This starts no process and
     * performs no filesystem observation. Prepared commands retain this exact, idempotent map;
     * digest-pinned image defaults remain part of the OCI runner identity.
     */
    public Map<String, String> effectiveEnvironment(Map<String, String> requested) throws IOException {
        return dispatcher.effectiveEnvironment(Map.copyOf(Objects.requireNonNull(requested, "requested")));
    }

    /**
     * Stable mechanism facts bound into the command occurrence digest.
     */
    public String fingerprint() {
        return dispatcher.fingerprint();
    }

    /**
     * Prepared mechanism facts. OCI setup may include a completed workspace-binding proof, but
     * these facts never claim that a command launched or that its cleanup happened.
     */
    public Map<String, Object> configuredEvidence() {
        return dispatcher.configuredEvidence();
    }

    /**
     * Requires a persistent execution-domain identity that survives Host failure.
     * Currently only the OCI backend provides this contract. Seatbelt and
     * unconfined processes do not; bubblewrap's parent-death signal is not a
     * durable receipt that its PID namespace is empty.
     */
    public void requireRecoverableExecutionDomain() throws IOException {
        dispatcher.requireRecoverableExecutionDomain();
        recoverableExecutionDomainRequired = true;
    }

    public boolean recoverableExecutionDomainRequired() {
        return recoverableExecutionDomainRequired;
    }

    /**
     * Reclaims persisted domains before workspace ownership is reused. The caller
     * must hold exclusive workspace recovery authority; no command may be active.
     * Failure never authorizes workspace release.
     */
    public void recoverExecutionDomains() throws IOException {
        dispatcher.recoverExecutionDomains();
    }

    interface Dispatcher {
        CommandOccurrence dispatch(List<String> command, Path cwd, Map<String, String> environment) throws IOException;

        default Map<String, String> effectiveEnvironment(Map<String, String> requested) throws IOException {
            return Map.copyOf(requested);
        }

        String fingerprint();

        Map<String, Object> configuredEvidence();

        default void requireRecoverableExecutionDomain() throws IOException {
            throw new IOException("This command boundary has no recoverable execution domain; configure OCI");
        }

        default void recoverExecutionDomains() throws IOException {
            requireRecoverableExecutionDomain();
        }
    }

    /**
     * One dispatched process handle plus evidence scoped to that exact occurrence.
     */
    public static final class CommandOccurrence {
        private final Process process;
        private final long dispatchedAtNanos;
        private final Evidence evidence;

        CommandOccurrence(Process process, long dispatchedAtNanos, Evidence evidence) {
            this.process = Objects.requireNonNull(process, "process");
            this.dispatchedAtNanos = dispatchedAtNanos;
            this.evidence = Objects.requireNonNull(evidence, "evidence");
        }

        public Process process() {
            return process;
        }

        /**
         * Monotonic tick captured by the mechanism immediately after process creation. This is
         * deliberately package-private: it is only a local timeout/progress anchor and must never
         * be persisted or treated as portable evidence.
         */
        long dispatchedAtNanos() {
            return dispatchedAtNanos;
        }

        public Map<String, Object> executionEvidence() {
            return evidence.snapshot();
        }

        public boolean backendCleanupVerified() {
            return evidence.backendCleanupVerified();
        }
    }

    interface Evidence {
        Map<String, Object> snapshot();

        boolean backendCleanupVerified();
    }

    /**
     * A launch boundary was crossed, but no trustworthy process handle was returned.
     */
    public static final class DispatchOutcomeUnknownException extends IOException {
        DispatchOutcomeUnknownException(String message, Throwable cause) {
            super(message, cause);
        }

        DispatchOutcomeUnknownException(String message) {
            super(message);
        }
    }

    private static final class DisabledDispatcher implements Dispatcher {
        private final Dispatcher recovery;

        private DisabledDispatcher(Dispatcher recovery) {
            this.recovery = recovery;
        }

        @Override
        public CommandOccurrence dispatch(List<String> command, Path cwd, Map<String, String> environment)
                throws IOException {
            throw new IOException("Command execution is disabled for this workspace");
        }

        @Override
        public String fingerprint() {
            return "command-dispatch-disabled-v1" + (recovery == null ? "" : ":" + recovery.fingerprint());
        }

        @Override
        public Map<String, Object> configuredEvidence() {
            return Map.of("mechanism", "DISABLED", "boundary", "NO_COMMANDS", "launchStatus", "DISABLED");
        }

        @Override
        public void requireRecoverableExecutionDomain() throws IOException {
            if (recovery == null) {
                Dispatcher.super.requireRecoverableExecutionDomain();
            } else {
                recovery.requireRecoverableExecutionDomain();
            }
        }

        @Override
        public void recoverExecutionDomains() throws IOException {
            if (recovery == null) {
                Dispatcher.super.recoverExecutionDomains();
            } else {
                recovery.recoverExecutionDomains();
            }
        }
    }

    private static final class HostDispatcher implements Dispatcher {
        private static final Map<String, Object> CONFIGURED_EVIDENCE = hostEvidence();

        @Override
        public CommandOccurrence dispatch(List<String> command, Path cwd, Map<String, String> environment)
                throws IOException {
            ProcessBuilder builder = new ProcessBuilder(command).directory(cwd.toFile());
            builder.environment().clear();
            builder.environment().putAll(environment);
            Process process = builder.start();
            long dispatchedAtNanos = System.nanoTime();
            return new CommandOccurrence(process, dispatchedAtNanos, new Evidence() {
                @Override
                public Map<String, Object> snapshot() {
                    Map<String, Object> result = new LinkedHashMap<>(CONFIGURED_EVIDENCE);
                    result.put("launchStatus", "STARTED");
                    result.put("backendCleanup", "NOT_APPLICABLE");
                    return Map.copyOf(result);
                }

                @Override
                public boolean backendCleanupVerified() {
                    return false;
                }
            });
        }

        @Override
        public String fingerprint() {
            return "host-process-unconfined-v1";
        }

        @Override
        public Map<String, Object> configuredEvidence() {
            return CONFIGURED_EVIDENCE;
        }

        private static Map<String, Object> hostEvidence() {
            Map<String, Object> result = new LinkedHashMap<>();
            result.put("mechanism", "HOST_PROCESS");
            result.put("boundary", "UNCONFINED");
            result.put("filesystemEnforcement", "NONE");
            result.put("networkEnforcement", "NONE");
            result.put("descendantsConfined", "FALSE");
            return Map.copyOf(result);
        }
    }
}
