package io.github.ohyusu.longo.producthost.evidence;

import io.github.ohyusu.longo.api.identity.ExactTextDigests;
import io.github.ohyusu.longo.producthost.statefile.OwnerPrivateStateFiles;
import static io.github.ohyusu.longo.producthost.statefile.OwnerPrivateStateFiles.atomicReplace;
import static io.github.ohyusu.longo.producthost.statefile.OwnerPrivateStateFiles.forceDirectory;
import static io.github.ohyusu.longo.producthost.statefile.OwnerPrivateStateFiles.privateDirectory;
import static io.github.ohyusu.longo.producthost.statefile.OwnerPrivateStateFiles.prospectiveRealPath;
import static io.github.ohyusu.longo.producthost.statefile.OwnerPrivateStateFiles.requirePrivateRegularFile;
import io.github.ohyusu.longo.harness.session.SessionId;
import io.github.ohyusu.longo.code.evidence.CodeDeliveryRecoveryState;
import tools.jackson.core.JacksonException;
import tools.jackson.core.StreamReadConstraints;
import tools.jackson.core.StreamReadFeature;
import tools.jackson.core.json.JsonFactory;
import tools.jackson.core.json.JsonWriteFeature;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.json.JsonMapper;
import tools.jackson.databind.node.ObjectNode;
import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.AtomicMoveNotSupportedException;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.nio.file.StandardOpenOption;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;

/**
 * Owner-private, restart-safe evidence for outstanding task delivery and explicit recovery.
 *
 * <p>Each Session has an independently atomic state file bound to the canonical workspace and
 * exact Session identity. The record may include bounded source text needed for an exact cumulative
 * Diff, so repository-controlled storage, links, permissive files, malformed data, and non-atomic
 * publication all fail closed.</p>
 */
public final class ProductDeliveryRecoveryStore {
    private static final int SCHEMA_VERSION = 2;
    private static final int MAX_STATE_BYTES = 6 * 1_024 * 1_024;
    private static final Set<String> ROOT_FIELDS = Set.of("schemaVersion", "workspace", "sessionId",
            "expectedWorkspaceDigest", "originalFiles", "expectedFiles", "originalDisplayTexts");
    private static final JsonFactory JSON = JsonFactory
        .builder()
        .enable(StreamReadFeature.STRICT_DUPLICATE_DETECTION)
        .streamReadConstraints(StreamReadConstraints
            .builder()
            .maxNestingDepth(5)
            .maxDocumentLength(MAX_STATE_BYTES)
            .maxTokenCount(25_000)
            .maxNumberLength(16)
            .maxStringLength(CodeDeliveryRecoveryState.MAX_DISPLAY_TEXT_BYTES)
            .maxNameLength(4_096)
            .build())
        .build();
    private static final ObjectMapper MAPPER = JsonMapper.builder(JSON)
            // Preserve exact Session code units before encoding the JSON text as UTF-8.
            .enable(JsonWriteFeature.ESCAPE_NON_ASCII)
            .build();
    private final String workspace;
    private final Path directory;
    private final Path lockFile;

    public ProductDeliveryRecoveryStore(Path stateDirectory, Path workspace) {
        Objects.requireNonNull(stateDirectory, "stateDirectory");
        Objects.requireNonNull(workspace, "workspace");
        try {
            Path canonicalWorkspace = workspace.toRealPath();
            this.workspace = canonicalWorkspace.toString();
            Path requestedRoot = prospectiveRealPath(stateDirectory);
            if (requestedRoot.startsWith(canonicalWorkspace)) {
                throw failure("Delivery-recovery state must remain outside the workspace", null);
            }
            Path root = privateDirectory(requestedRoot, "Longo state");
            if (root.startsWith(canonicalWorkspace)) {
                throw failure("Delivery-recovery state must remain outside the workspace", null);
            }
            Path recoveryRoot = privateDirectory(root.resolve("delivery-recovery-v1"), "Delivery-recovery state");
            this.directory = privateDirectory(recoveryRoot.resolve(ExactTextDigests.sha256(this.workspace)),
                    "Workspace delivery-recovery state");
            this.lockFile = directory.resolve("recovery.lock");
        } catch (IOException cause) {
            throw failure("Could not initialize delivery-recovery state", cause);
        }
    }

    public Optional<CodeDeliveryRecoveryState> read(SessionId sessionId) {
        SessionId exact = Objects.requireNonNull(sessionId, "sessionId");
        return withLock(() -> readLocked(exact));
    }

    public void write(SessionId sessionId, CodeDeliveryRecoveryState state) {
        SessionId exact = Objects.requireNonNull(sessionId, "sessionId");
        CodeDeliveryRecoveryState value = Objects.requireNonNull(state, "state");
        withLock(() -> {
            writeLocked(exact, value);
            return null;
        });
    }

    public boolean clear(SessionId sessionId) {
        SessionId exact = Objects.requireNonNull(sessionId, "sessionId");
        return withLock(() -> clearLocked(exact));
    }

    /** Retires only the complete record that the caller proved delivered. */
    public boolean clearIfMatches(SessionId sessionId, CodeDeliveryRecoveryState expected) {
        SessionId exact = Objects.requireNonNull(sessionId, "sessionId");
        CodeDeliveryRecoveryState value = Objects.requireNonNull(expected, "expected");
        return withLock(() -> readLocked(exact).filter(value::equals).isPresent() && clearLocked(exact));
    }

    /**
     * Moves exact recovery evidence onto a freshly published recovery branch.
     *
     * <p>The two state files cannot be renamed directly because each payload is
     * bound to its Session identity. Publishing the target before retiring the
     * source makes the transition restart-safe: a retry accepts an already
     * published target and finishes source retirement. The target wins when a
     * previous recovery attempt has already published newer merged evidence.</p>
     */
    public Optional<CodeDeliveryRecoveryState> transfer(SessionId sourceSessionId, SessionId targetSessionId) {
        SessionId source = Objects.requireNonNull(sourceSessionId, "sourceSessionId");
        SessionId target = Objects.requireNonNull(targetSessionId, "targetSessionId");
        if (source.equals(target)) {
            throw new IllegalArgumentException("Recovery-evidence source and target must differ");
        }
        return withLock(() -> {
            Optional<CodeDeliveryRecoveryState> targetState = readLocked(target);
            Optional<CodeDeliveryRecoveryState> sourceState = readLocked(source);
            if (targetState.isPresent()) {
                if (sourceState.isPresent()) {
                    clearLocked(source);
                }
                return targetState;
            }
            if (sourceState.isEmpty()) {
                return Optional.empty();
            }
            CodeDeliveryRecoveryState state = sourceState.orElseThrow();
            writeLocked(target, state);
            clearLocked(source);
            return Optional.of(state);
        });
    }

    private Optional<CodeDeliveryRecoveryState> readLocked(SessionId sessionId) {
        Path stateFile = stateFile(sessionId);
        if (!Files.exists(stateFile, LinkOption.NOFOLLOW_LINKS)) {
            return Optional.empty();
        }
        try {
            requirePrivateRegularFile(stateFile, "Delivery-recovery state");
            long size = Files.size(stateFile);
            if (size < 1 || size > MAX_STATE_BYTES) {
                throw failure("Delivery-recovery state has an invalid bounded size", null);
            }
            JsonNode root;
            try (InputStream input = Files.newInputStream(stateFile, StandardOpenOption.READ, LinkOption.NOFOLLOW_LINKS)) {
                root = MAPPER.readTree(input);
            }
            if (root == null || !root.isObject() || !fieldNames(root).equals(ROOT_FIELDS)
                    || !root.path("schemaVersion").isInt() || root.path("schemaVersion").intValue() != SCHEMA_VERSION
                    || !root.path("workspace").isString() || !root.path("workspace").stringValue().equals(workspace)
                    || !root.path("sessionId").isString()
                    || !root.path("sessionId").stringValue().equals(sessionId.value())
                    || !root.path("expectedWorkspaceDigest").isString()) {
                throw failure("Delivery-recovery state failed schema or ownership binding", null);
            }
            return Optional.of(
                    new CodeDeliveryRecoveryState(fileStates(root.path("originalFiles")),
                            fileStates(root.path("expectedFiles")), displayTexts(root.path("originalDisplayTexts")),
                            root.path("expectedWorkspaceDigest").stringValue()));
        } catch (JacksonException | IOException | IllegalArgumentException cause) {
            throw failure("Could not read delivery-recovery state", cause);
        }
    }

    private void writeLocked(SessionId sessionId, CodeDeliveryRecoveryState state) {
        Path stateFile = stateFile(sessionId);
        try {
            ObjectNode root = MAPPER.createObjectNode();
            root.put("schemaVersion", SCHEMA_VERSION);
            root.put("workspace", workspace);
            root.put("sessionId", sessionId.value());
            root.put("expectedWorkspaceDigest", state.expectedWorkspaceDigest());
            writeFileStates(root.putObject("originalFiles"), state.originalFiles());
            writeFileStates(root.putObject("expectedFiles"), state.expectedFiles());
            writeFileStates(root.putObject("originalDisplayTexts"), state.originalDisplayTexts());
            byte[] payload = (MAPPER.writeValueAsString(root) + "\n").getBytes(StandardCharsets.UTF_8);
            if (payload.length > MAX_STATE_BYTES) {
                throw failure("Delivery-recovery state exceeds its byte bound", null);
            }
            atomicReplace(stateFile, "Delivery-recovery state", output -> output.write(payload));
        } catch (JacksonException | IOException cause) {
            throw failure("Could not persist delivery-recovery state", cause);
        }
    }

    private boolean clearLocked(SessionId sessionId) {
        Path stateFile = stateFile(sessionId);
        if (!Files.exists(stateFile, LinkOption.NOFOLLOW_LINKS)) {
            return false;
        }
        Path retired = directory.resolve(".retired." + ProcessHandle.current().pid() + "." + UUID.randomUUID() + ".tmp");
        try {
            requirePrivateRegularFile(stateFile, "Delivery-recovery state");
            try {
                Files.move(stateFile, retired, StandardCopyOption.ATOMIC_MOVE);
            } catch (AtomicMoveNotSupportedException cause) {
                throw failure("Filesystem does not support atomic delivery-recovery retirement", cause);
            }
            forceDirectory(directory);
            Files.deleteIfExists(retired);
            forceDirectory(directory);
            return true;
        } catch (IOException cause) {
            throw failure("Could not clear delivery-recovery state", cause);
        }
    }

    private Path stateFile(SessionId sessionId) {
        return directory.resolve(ExactTextDigests.sha256(sessionId.value()) + ".json");
    }

    private static Map<String, String> fileStates(JsonNode node) {
        if (!node.isObject() || node.size() < 1 || node.size() > CodeDeliveryRecoveryState.MAX_FILES) {
            throw failure("Delivery-recovery file facts are malformed", null);
        }
        LinkedHashMap<String, String> result = new LinkedHashMap<>();
        node.properties().forEach(entry -> {
            if (!entry.getValue().isString()) {
                throw failure("Delivery-recovery file digest is malformed", null);
            }
            result.put(entry.getKey(), entry.getValue().stringValue());
        });
        return Map.copyOf(result);
    }

    private static Map<String, String> displayTexts(JsonNode node) {
        if (!node.isObject() || node.size() > CodeDeliveryRecoveryState.MAX_FILES) {
            throw failure("Delivery-recovery display texts are malformed", null);
        }
        LinkedHashMap<String, String> result = new LinkedHashMap<>();
        node.properties().forEach(entry -> {
            if (!entry.getValue().isString()) {
                throw failure("Delivery-recovery display text is malformed", null);
            }
            result.put(entry.getKey(), entry.getValue().stringValue());
        });
        return Map.copyOf(result);
    }

    private static void writeFileStates(ObjectNode target, Map<String, String> states) {
        states.forEach(target::put);
    }

    private <T> T withLock(LockedOperation<T> operation) {
        try {
            return OwnerPrivateStateFiles.withLock(lockFile,
                    "Delivery-recovery lock", operation::run);
        } catch (IOException cause) {
            throw failure("Could not lock delivery-recovery state", cause);
        }
    }

    private static Set<String> fieldNames(JsonNode node) {
        return Set.copyOf(node.propertyNames());
    }

    private static IllegalStateException failure(String message, Throwable cause) {
        return cause == null ? new IllegalStateException(message) : new IllegalStateException(message, cause);
    }

    @FunctionalInterface
    private interface LockedOperation<T> {
        T run();
    }
}
