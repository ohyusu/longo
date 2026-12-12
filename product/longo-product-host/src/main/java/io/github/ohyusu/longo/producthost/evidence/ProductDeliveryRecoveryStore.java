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
    private static final int SCHEMA_VERSION = 3;
    // One path per changed file, at most six JSON bytes per UTF-16 unit. A row also
    // contains two digests, two modes, field names, separators and Base64 padding.
    private static final int MAX_PATH_UNITS = 4_096;
    private static final int MAX_STATE_BYTES = 65_536
            + CodeDeliveryRecoveryState.MAX_FILES * (6 * MAX_PATH_UNITS + 320)
            + 4 * ((CodeDeliveryRecoveryState.MAX_DISPLAY_TEXT_BYTES + 2) / 3);
    private static final Set<String> ROOT_FIELDS = Set.of("schemaVersion", "workspace", "sessionId",
            "expectedWorkspaceDigest", "files");
    private static final Set<String> FILE_FIELDS = Set.of("path", "before", "after", "originalMode",
            "expectedMode", "display");
    private static final Set<String> LEGACY_FIELDS = Set.of("schemaVersion", "workspace", "sessionId",
            "expectedWorkspaceDigest", "originalFiles", "expectedFiles", "originalDisplayTexts");
    private static final JsonFactory JSON = JsonFactory
        .builder()
        .enable(StreamReadFeature.STRICT_DUPLICATE_DETECTION)
        .streamReadConstraints(StreamReadConstraints
            .builder()
            .maxNestingDepth(5)
            .maxDocumentLength(MAX_STATE_BYTES)
            .maxTokenCount(16 * CodeDeliveryRecoveryState.MAX_FILES + 128)
            .maxNumberLength(16)
            .maxStringLength(6 * 1_024 * 1_024)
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
            boolean legacy = root != null && root.path("schemaVersion").isInt()
                    && root.path("schemaVersion").intValue() == 2;
            if (root == null || !root.isObject() || !fieldNames(root).equals(legacy ? LEGACY_FIELDS : ROOT_FIELDS)
                    || !root.path("schemaVersion").isInt() || (!legacy && root.path("schemaVersion").intValue() != SCHEMA_VERSION)
                    || !root.path("workspace").isString() || !root.path("workspace").stringValue().equals(workspace)
                    || !root.path("sessionId").isString()
                    || !root.path("sessionId").stringValue().equals(sessionId.value())
                    || !root.path("expectedWorkspaceDigest").isString()) {
                throw failure("Delivery-recovery state failed schema or ownership binding", null);
            }
            String digest = root.path("expectedWorkspaceDigest").stringValue();
            if (legacy) {
                return Optional.of(new CodeDeliveryRecoveryState(fileStates(root.path("originalFiles")),
                        fileStates(root.path("expectedFiles")), optionalStrings(root.path("originalDisplayTexts")),
                        digest));
            }
            return Optional.of(readFiles(root.path("files"), digest));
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
            var files = root.putArray("files");
            for (var entry : state.originalFiles().entrySet()) {
                String path = checkedPath(entry.getKey());
                ObjectNode row = files.addObject();
                row.put("path", path);
                row.put("before", entry.getValue());
                row.put("after", state.expectedFiles().get(path));
                if (state.originalModes().containsKey(path)) row.put("originalMode", state.originalModes().get(path));
                if (state.expectedModes().containsKey(path)) row.put("expectedMode", state.expectedModes().get(path));
                String text = state.originalDisplayTexts().get(path);
                if (text != null) {
                    row.put("display", java.util.Base64.getEncoder().encodeToString(text.getBytes(StandardCharsets.UTF_8)));
                }
            }
            byte[] payload = MAPPER.writeValueAsBytes(root);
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

    private static String checkedPath(String path) {
        if (path.length() > MAX_PATH_UNITS) throw failure("Recovery path exceeds its bound", null);
        return path;
    }

    private static CodeDeliveryRecoveryState readFiles(JsonNode rows, String digest) throws IOException {
        if (!rows.isArray() || rows.isEmpty() || rows.size() > CodeDeliveryRecoveryState.MAX_FILES) {
            throw failure("Delivery-recovery file count is invalid", null);
        }
        var originals = new LinkedHashMap<String, String>();
        var expected = new LinkedHashMap<String, String>();
        var beforeModes = new LinkedHashMap<String, String>();
        var afterModes = new LinkedHashMap<String, String>();
        var texts = new LinkedHashMap<String, String>();
        int remaining = CodeDeliveryRecoveryState.MAX_DISPLAY_TEXT_BYTES;
        for (JsonNode row : rows) {
            if (!row.isObject() || !FILE_FIELDS.containsAll(fieldNames(row))
                    || !row.path("path").isString() || !row.path("before").isString() || !row.path("after").isString()
                    || row.properties().stream().anyMatch(field -> !field.getValue().isString())) {
                throw failure("Delivery-recovery file row is malformed", null);
            }
            String path = checkedPath(row.get("path").stringValue());
            if (originals.putIfAbsent(path, row.get("before").stringValue()) != null) {
                throw failure("Duplicate delivery-recovery path", null);
            }
            expected.put(path, row.get("after").stringValue());
            if (row.has("originalMode")) beforeModes.put(path, row.get("originalMode").stringValue());
            if (row.has("expectedMode")) afterModes.put(path, row.get("expectedMode").stringValue());
            if (row.has("display")) {
                byte[] bytes = java.util.Base64.getDecoder().decode(row.get("display").stringValue());
                remaining -= bytes.length;
                if (remaining < 0) throw failure("Delivery-recovery texts exceed their bound", null);
                texts.put(path, StandardCharsets.UTF_8.newDecoder().decode(java.nio.ByteBuffer.wrap(bytes)).toString());
            }
        }
        return new CodeDeliveryRecoveryState(originals, expected, texts, digest, beforeModes, afterModes);
    }

    private static Map<String, String> optionalStrings(JsonNode node) {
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
