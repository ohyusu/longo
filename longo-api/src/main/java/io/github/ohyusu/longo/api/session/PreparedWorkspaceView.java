package io.github.ohyusu.longo.api.session;

import io.github.ohyusu.longo.api.wire.WireScalars;
import java.nio.file.attribute.PosixFilePermission;
import java.time.Duration;
import java.time.Instant;
import java.util.HashSet;
import java.util.List;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;

/**
 * Public structural disclosure of a Workspace mutation or original command attempt.
 *
 * <p>Paths are relative to the registered resource, never an authority to access a filesystem.
 * Command stdin, environment, runner configuration and file bytes are represented only by
 * content identities. They cannot be resolved through this value. All disclosed text, including
 * argv and paths, requires separate producer authorization. Recovery observes the original
 * attempt; this view makes no permanent-receipt or exactly-once claim.</p>
 */
public record PreparedWorkspaceView(InteractionRef interactionRef, long interactionRevision,
        String preparedCallRef, Implementation implementation, Target target, String expectedWorkspaceDigest,
        Operation operation, Instant callExpiresAt, Instant approvalDeadline) implements PreparedOperationView {
    /** Wire schema of the prepared Workspace disclosure. */
    public static final String SCHEMA = "cfa.prepared-workspace-view/1";
    /** Recovery observes the original attempt, without authorizing a new operation. */
    public static final String RECOVERY_KIND = "OBSERVE_ORIGINAL_ATTEMPT";

    /**
     * Validates the original Workspace proposal and its approval boundary.
     * The interaction and registered target must belong to the same Session;
     * the approval deadline may not outlive the original prepared call.
     *
     * @param interactionRef original approval interaction
     * @param interactionRevision positive original interaction revision
     * @param preparedCallRef digest identifying the original prepared call
     * @param implementation fixed implementation identity disclosed for this proposal
     * @param target exact registered resource target in the interaction's Session
     * @param expectedWorkspaceDigest digest of the Workspace state expected by the proposal
     * @param operation original concrete mutation or command proposal
     * @param callExpiresAt microsecond-aligned expiry of the original prepared call
     * @param approvalDeadline microsecond-aligned approval cutoff, no later than call expiry
     * @throws IllegalArgumentException if an identity, revision, timestamp, or association is invalid
     */
    public PreparedWorkspaceView {
        Objects.requireNonNull(interactionRef, "interactionRef");
        WireScalars.positiveCount(interactionRevision, "interactionRevision");
        preparedCallRef = WireScalars.digest(preparedCallRef, "preparedCallRef");
        Objects.requireNonNull(implementation, "implementation");
        Objects.requireNonNull(target, "target");
        expectedWorkspaceDigest = WireScalars.digest(expectedWorkspaceDigest, "expectedWorkspaceDigest");
        Objects.requireNonNull(operation, "operation");
        WireScalars.microInstant(Objects.requireNonNull(callExpiresAt, "callExpiresAt"));
        WireScalars.microInstant(Objects.requireNonNull(approvalDeadline, "approvalDeadline"));
        if (!interactionRef.turnRef().sessionRef().equals(target.sessionRef())
                || approvalDeadline.isAfter(callExpiresAt)) {
            throw invalid("Workspace view association");
        }
    }

    /**
     * Returns the discriminator of the original prepared operation.
     *
     * @return WORKSPACE_MUTATION or WORKSPACE_COMMAND
     */
    public String kind() {
        return operation instanceof Mutation ? "WORKSPACE_MUTATION" : "WORKSPACE_COMMAND";
    }

    @Override
    public String toString() {
        return "PreparedWorkspaceView[redacted]";
    }

    /** Fixed implementation projection without a SQL-specific field. */
    public record Implementation(String releaseRef, String toolBindingId, String implementationArtifactRef,
            String implementationEntrypoint, String implementationAbi) {
        /**
         * Validates the fixed implementation identity disclosed with the original proposal.
         *
         * @param releaseRef release digest
         * @param toolBindingId opaque tool binding identity
         * @param implementationArtifactRef implementation artifact digest
         * @param implementationEntrypoint nonempty implementation entry point, at most 512 Unicode code units
         * @param implementationAbi opaque implementation ABI identity
         * @throws IllegalArgumentException if an identity or entry point is malformed
         */
        public Implementation {
            releaseRef = WireScalars.digest(releaseRef, "releaseRef");
            toolBindingId = WireScalars.opaqueRef(toolBindingId, "toolBindingId");
            implementationArtifactRef = WireScalars.digest(implementationArtifactRef, "implementationArtifactRef");
            implementationEntrypoint = text(implementationEntrypoint, 512, "implementationEntrypoint");
            implementationAbi = WireScalars.opaqueRef(implementationAbi, "implementationAbi");
        }

        @Override
        public String toString() {
            return "Implementation[redacted]";
        }
    }

    /** Exact registered target identity, with no client-selected absolute path. */
    public record Target(SessionRef sessionRef, String storeId, String resourceOperationId,
            String planDigest, String executionDomainRef) {
        /**
         * Validates the registered target identity without resolving or granting access to it.
         *
         * @param sessionRef original target Session
         * @param storeId canonical UUID of the registered Store
         * @param resourceOperationId canonical UUID of the original resource operation
         * @param planDigest digest of the original resource plan
         * @param executionDomainRef digest identifying the execution domain
         * @throws IllegalArgumentException if a UUID or digest is malformed
         */
        public Target {
            Objects.requireNonNull(sessionRef, "sessionRef");
            storeId = uuid(storeId);
            resourceOperationId = uuid(resourceOperationId);
            planDigest = WireScalars.digest(planDigest, "planDigest");
            executionDomainRef = WireScalars.digest(executionDomainRef, "executionDomainRef");
        }

        @Override
        public String toString() {
            return "Target[redacted]";
        }
    }

    /** Identity of content; it does not authorize reading the referenced bytes. */
    public record ContentReference(String digest, long byteLength) {
        /**
         * Identifies exact content by digest and declared length, without carrying the bytes.
         *
         * @param digest content digest
         * @param byteLength unsigned declared content length
         * @throws IllegalArgumentException if the digest or length is invalid
         */
        public ContentReference {
            digest = WireScalars.digest(digest, "digest");
            WireScalars.wideUInt(byteLength, "byteLength");
        }

        @Override
        public String toString() {
            return "ContentReference[redacted]";
        }
    }

    /** Closed concrete Workspace proposals; there is no generic payload or plugin dispatch. */
    public sealed interface Operation permits Mutation, Command {
    }

    /**
     * Kinds disclosed by an exact file-state proposal.
     */
    public enum FileKind {
        /** The path does not contain a file in this state. */
        ABSENT,
        /** The state describes regular-file content and exact POSIX permissions. */
        REGULAR
    }

    /** Empty REGULAR permissions mean exact mode 000, not unknown or default permissions. */
    public record FileState(FileKind kind, Optional<ContentReference> content, Set<PosixFilePermission> permissions) {
        /**
         * Validates a file-state declaration and copies its exact permission set.
         * An absent state has no content or permissions; a regular state has content,
         * including a known empty permission set for mode 000.
         *
         * @param kind file kind at this boundary
         * @param content content identity, present exactly for a regular file and bounded to 64 MiB
         * @param permissions exact POSIX permissions, empty for an absent path
         * @throws IllegalArgumentException if kind, content, or permissions are inconsistent or content is too large
         */
        public FileState {
            Objects.requireNonNull(kind, "kind");
            Objects.requireNonNull(content, "content");
            permissions = Set.copyOf(permissions);
            if ((kind == FileKind.REGULAR) != content.isPresent()
                    || kind == FileKind.ABSENT && !permissions.isEmpty()) {
                throw invalid("file state");
            }
            content.ifPresent(value -> bounded(value, 64L * 1024 * 1024));
        }

        @Override
        public String toString() {
            return "FileState[redacted]";
        }
    }

    /**
     * One nonempty change between exact states at a normalized resource-relative file path.
     */
    public record FileChange(String path, FileState before, FileState after) {
        /**
         * Validates the relative path and rejects identical before and after states.
         *
         * @param path normalized resource-relative path, excluding root, parent traversal, and .git segments
         * @param before original file state
         * @param after proposed file state, different from before
         * @throws IllegalArgumentException if the path is invalid or the change is empty
         */
        public FileChange {
            path = PreparedWorkspaceView.path(path, false);
            Objects.requireNonNull(before, "before");
            Objects.requireNonNull(after, "after");
            if (before.equals(after)) {
                throw invalid("empty file change");
            }
        }

        @Override
        public String toString() {
            return "FileChange[redacted]";
        }
    }

    /** Ordered exact changes and the canonical set of directories to be created. */
    public record Mutation(List<FileChange> changes, List<String> createdDirectories) implements Operation {
        /**
         * Copies the ordered changes and canonicalizes the directories that those changes require.
         * File paths must be distinct and cannot be ancestors of other changed file paths;
         * each created directory must be a distinct ancestor of a changed file.
         *
         * @param changes one through 32 exact file changes in their original order
         * @param createdDirectories zero through 128 distinct normalized relative directory paths
         * @throws IllegalArgumentException if bounds, path relationships, or uniqueness checks fail
         */
        public Mutation {
            changes = boundedList(changes, 1, 32);
            createdDirectories = boundedList(createdDirectories, 0, 128).stream()
                    .map(value -> path(value, false)).sorted().toList();
            if (new HashSet<>(createdDirectories).size() != createdDirectories.size()) {
                throw invalid("duplicate created directory");
            }
            Set<String> paths = new HashSet<>();
            for (FileChange change : changes) {
                if (!paths.add(change.path())) {
                    throw invalid("duplicate file path");
                }
            }
            for (String file : paths) {
                if (paths.stream().anyMatch(other -> other.startsWith(file + "/"))) {
                    throw invalid("file path ancestry");
                }
            }
            for (String directory : createdDirectories) {
                if (paths.contains(directory) || paths.stream().noneMatch(file -> file.startsWith(directory + "/"))) {
                    throw invalid("unrelated created directory");
                }
            }
        }

        @Override
        public String toString() {
            return "Mutation[redacted]";
        }
    }

    /**
     * Exact command display. Private inputs retain their identities without exposing values.
     * Durations retain nanosecond precision. Only the explicit Host build-tool maximum may widen the request;
     * both original durations remain visible and bounded to one day.
     */
    public record Command(String mode, List<String> argv, String cwd, ContentReference stdin,
            ContentReference environment, ContentReference runner, Duration requestedTimeout,
            Duration effectiveTimeout, String timeoutSource) implements Operation {
        /**
         * Validates the original command disclosure while retaining private inputs as content identities.
         * Only HOST_BUILD_TOOL_MAXIMUM may explain an effective timeout larger than the request.
         *
         * @param mode argv or shell command mode
         * @param argv one through 64 original arguments; shell mode requires a recognized shell invocation
         * @param cwd normalized resource-relative working directory, or . for the resource root
         * @param stdin stdin content identity, at most 256 KiB
         * @param environment environment content identity, at most 1 MiB
         * @param runner runner configuration identity, at most 64 KiB
         * @param requestedTimeout positive original timeout, at most one day
         * @param effectiveTimeout positive effective timeout, at most one day
         * @param timeoutSource opaque source explaining the effective timeout
         * @throws IllegalArgumentException if the command form, content bounds, path, or timeout relationship is invalid
         */
        public Command {
            if (!Set.of("argv", "shell").contains(mode)) {
                throw invalid("command mode");
            }
            boolean shell = mode.equals("shell");
            argv = boundedList(argv, 1, 64).stream()
                    .map(value -> text(value, shell ? 65536 : 8192, "argument")).toList();
            if (argv.stream().mapToLong(String::length).sum() > 65536) {
                throw invalid("argument bound");
            }
            if (shell && !(argv.size() == 3 && argv.subList(0, 2).equals(List.of("/bin/sh", "-lc"))
                    || argv.size() == 5 && argv.subList(0, 4).equals(List.of("cmd.exe", "/d", "/s", "/c")))) {
                throw invalid("shell invocation");
            }
            if (shell && argv.get(argv.size() - 1).isBlank()) {
                throw invalid("shell script");
            }
            cwd = path(cwd, true);
            bounded(stdin, 262144);
            bounded(environment, 1024 * 1024);
            bounded(runner, 65536);
            positiveDuration(requestedTimeout);
            positiveDuration(effectiveTimeout);
            if (effectiveTimeout.compareTo(requestedTimeout) > 0 && !"HOST_BUILD_TOOL_MAXIMUM".equals(timeoutSource)) {
                throw invalid("effective timeout");
            }
            timeoutSource = WireScalars.opaqueRef(timeoutSource, "timeoutSource");
        }

        @Override
        public String toString() {
            return "Command[redacted]";
        }
    }

    private static String text(String value, int max, String field) {
        WireScalars.unicode(value, field, max);
        if (value.isEmpty() || value.indexOf('\0') >= 0) {
            throw invalid(field);
        }
        return value;
    }

    private static String path(String value, boolean allowRoot) {
        text(value, 4096, "relative path");
        if (allowRoot && value.equals(".")) {
            return value;
        }
        if (value.indexOf('\\') >= 0 || value.indexOf(':') >= 0 || value.startsWith("/")) {
            throw invalid("relative path");
        }
        for (String segment : value.split("/", -1)) {
            if (segment.isEmpty() || segment.equals(".") || segment.equals("..") || segment.equalsIgnoreCase(".git")) {
                throw invalid("relative path");
            }
        }
        return value;
    }

    private static String uuid(String value) {
        if (!UUID.fromString(value).toString().equals(value)) {
            throw invalid("resource identity");
        }
        return value;
    }

    private static <T> List<T> boundedList(List<T> value, int min, int max) {
        Objects.requireNonNull(value, "list");
        if (value.size() < min || value.size() > max) {
            throw invalid("list bound");
        }
        return List.copyOf(value);
    }

    private static void bounded(ContentReference value, long max) {
        if (Objects.requireNonNull(value, "content reference").byteLength() > max) {
            throw invalid("content bound");
        }
    }

    private static void positiveDuration(Duration value) {
        if (Objects.requireNonNull(value, "timeout").isZero() || value.isNegative()
                || value.compareTo(Duration.ofDays(1)) > 0) {
            throw invalid("timeout");
        }
    }

    private static IllegalArgumentException invalid(String field) {
        return new IllegalArgumentException("Invalid " + field);
    }
}
