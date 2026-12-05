package io.github.ohyusu.longo.producthost.state;

import io.github.ohyusu.longo.producthost.statefile.OwnerPrivateStateFiles;
import io.github.ohyusu.longo.api.identity.ExactTextDigests;
import static io.github.ohyusu.longo.producthost.statefile.OwnerPrivateStateFiles.atomicReplace;
import static io.github.ohyusu.longo.producthost.statefile.OwnerPrivateStateFiles.ownerOnlyDirectory;
import static io.github.ohyusu.longo.producthost.statefile.OwnerPrivateStateFiles.prospectiveRealPath;
import static io.github.ohyusu.longo.producthost.statefile.OwnerPrivateStateFiles.requirePrivateRegularFile;
import io.github.ohyusu.longo.appserver.protocol.AppProtocol;
import io.github.ohyusu.longo.appserver.store.ProductStateStore;
import tools.jackson.core.StreamReadConstraints;
import tools.jackson.core.StreamReadFeature;
import tools.jackson.core.json.JsonFactory;
import tools.jackson.databind.DeserializationFeature;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.json.JsonMapper;
import java.io.IOException;
import java.io.InputStream;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;

/**
 * Owner-private cross-host product preferences and structured Composer drafts.
 *
 * <p>The file is intentionally product state rather than Agent/session truth.
 * Draft keys are workspace/session digests, Lexical JSON is never persisted,
 * and every update uses a revision compare-and-set under a process lock.</p>
 */
public final class ProductUiStateStore implements ProductStateStore {
    private static final int SCHEMA_VERSION = 2;
    private static final int MAX_STATE_BYTES = 16 * 1_024 * 1_024;
    private static final int MAX_DRAFTS = 64;
    private static final JsonFactory JSON = JsonFactory
        .builder()
        .enable(StreamReadFeature.STRICT_DUPLICATE_DETECTION)
        .streamReadConstraints(StreamReadConstraints
            .builder()
            .maxNestingDepth(12)
            .maxDocumentLength(MAX_STATE_BYTES)
            .maxTokenCount(200_000)
            .maxNumberLength(24)
            .maxStringLength(65_536)
            .maxNameLength(256)
            .build())
        .build();
    private static final ObjectMapper MAPPER = JsonMapper
        .builder(JSON)
        .enable(DeserializationFeature.FAIL_ON_UNKNOWN_PROPERTIES)
        .disable(DeserializationFeature.ACCEPT_FLOAT_AS_INT)
        .build();
    private final Path stateFile;
    private final Path directory;
    private final Path lockFile;
    private final String workspace;

    public ProductUiStateStore(Path configuredStateFile, Path configuredWorkspace) {
        Objects.requireNonNull(configuredStateFile, "configuredStateFile");
        Objects.requireNonNull(configuredWorkspace, "configuredWorkspace");
        try {
            workspace = configuredWorkspace.toRealPath().toString();
            stateFile = configuredStateFile.toAbsolutePath().normalize();
            directory = Objects.requireNonNull(stateFile.getParent(), "product state parent");
            lockFile = directory.resolve("ui.lock");
        } catch (IOException failure) {
            throw failure("Could not resolve product-state ownership", failure);
        }
    }

    public static boolean isWorkspaceControlled(Path stateFile, Path workspace) {
        Objects.requireNonNull(stateFile, "stateFile");
        Objects.requireNonNull(workspace, "workspace");
        try {
            return prospectiveRealPath(stateFile).startsWith(workspace.toRealPath());
        } catch (IOException failure) {
            throw failure("Could not resolve product-state boundary", failure);
        }
    }

    @Override
    public AppProtocol.ProductStateReadResult read(String sessionId) {
        String exactSession = new AppProtocol.ProductStateReadParams(sessionId).sessionId();
        return withLock(() -> result(readLocked(), exactSession));
    }

    @Override
    public AppProtocol.ProductStateUpdateResult update(AppProtocol.ProductStateUpdateParams update) {
        AppProtocol.ProductStateUpdateParams exact = Objects.requireNonNull(update, "update");
        return withLock(() -> {
            StoredState current = readLocked();
            if (current.revision() != exact.expectedRevision()) {
                return new AppProtocol.ProductStateUpdateResult(false, result(current, exact.sessionId()));
            }
            LinkedHashMap<String, AppProtocol.ProductPromptDraft> drafts = new LinkedHashMap<>(current.drafts());
            ArrayList<String> recency = new ArrayList<>(current.recency());
            String key = draftKey(exact.sessionId());
            drafts.remove(key);
            recency.remove(key);
            if (!empty(exact.draft())) {
                drafts.put(key, exact.draft());
                recency.add(0, key);
            }
            while (recency.size() > MAX_DRAFTS) {
                drafts.remove(recency.remove(recency.size() - 1));
            }
            StoredState updated =
                    new StoredState(SCHEMA_VERSION, Math.addExact(current.revision(), 1), exact.preferences(), drafts,
                            recency);
            writeLocked(updated);
            return new AppProtocol.ProductStateUpdateResult(true, result(updated, exact.sessionId()));
        });
    }

    /**
     * Removes only the task-scoped draft while preserving global preferences.
     */
    public void deleteDraft(String sessionId) {
        String exactSession = new AppProtocol.ProductStateReadParams(sessionId).sessionId();
        withLock(() -> {
            StoredState current = readLocked();
            String key = draftKey(exactSession);
            if (!current.drafts().containsKey(key)) {
                return null;
            }
            LinkedHashMap<String, AppProtocol.ProductPromptDraft> drafts = new LinkedHashMap<>(current.drafts());
            ArrayList<String> recency = new ArrayList<>(current.recency());
            drafts.remove(key);
            recency.remove(key);
            writeLocked(
                    new StoredState(SCHEMA_VERSION, Math.addExact(current.revision(), 1), current.preferences(), drafts,
                            recency));
            return null;
        });
    }

    private AppProtocol.ProductStateReadResult result(StoredState state, String sessionId) {
        return new AppProtocol.ProductStateReadResult(state.revision(), sessionId, state.preferences(),
                state.drafts().getOrDefault(draftKey(sessionId), emptyDraft()));
    }

    private StoredState readLocked() {
        if (!Files.exists(stateFile, LinkOption.NOFOLLOW_LINKS)) {
            return StoredState.empty();
        }
        try {
            requirePrivateRegularFile(stateFile, "Product state");
            long bytes = Files.size(stateFile);
            if (bytes < 1 || bytes > MAX_STATE_BYTES) {
                throw failure("Product state exceeds its bounded size", null);
            }
            try (InputStream input = Files.newInputStream(stateFile, StandardOpenOption.READ, LinkOption.NOFOLLOW_LINKS)) {
                return MAPPER.readValue(input, StoredState.class);
            }
        } catch (IOException | RuntimeException cause) {
            if (cause instanceof ProductStateException stateFailure) {
                throw stateFailure;
            }
            throw failure("Could not read product state", cause);
        }
    }

    private void writeLocked(StoredState state) {
        try {
            byte[] payload = MAPPER.writeValueAsBytes(state);
            if (payload.length < 1 || payload.length > MAX_STATE_BYTES) {
                throw failure("Product state exceeds its bounded size", null);
            }
            // The exact reader is the final authority for token, string and nesting budgets.
            // Reject before publication so a failed update leaves the previous revision readable.
            MAPPER.readValue(payload, StoredState.class);
            atomicReplace(stateFile, "Product state", output -> output.write(payload));
        } catch (IOException cause) {
            throw failure("Could not publish product state", cause);
        }
    }

    private <T> T withLock(CheckedSupplier<T> operation) {
        ensureDirectory();
        try {
            return OwnerPrivateStateFiles.withLock(lockFile,
                    "Product-state lock", operation::get);
        } catch (IOException cause) {
            throw failure("Could not lock product state", cause);
        }
    }

    private void ensureDirectory() {
        try {
            if (Files.isSymbolicLink(directory) || Files.isSymbolicLink(stateFile) || Files.isSymbolicLink(lockFile)) {
                throw failure("Product state paths must not be symbolic links", null);
            }
            if (!Files.exists(directory, LinkOption.NOFOLLOW_LINKS)) {
                Files.createDirectories(directory);
            }
            if (!Files.isDirectory(directory, LinkOption.NOFOLLOW_LINKS)) {
                throw failure("Product state parent is not a directory", null);
            }
            ownerOnlyDirectory(directory);
            if (prospectiveRealPath(stateFile).startsWith(Path.of(workspace))) {
                throw failure("Product state must remain outside the workspace", null);
            }
        } catch (IOException cause) {
            throw failure("Could not create private product-state directory", cause);
        }
    }

    private String draftKey(String sessionId) {
        return ExactTextDigests.sha256(workspace + "\u0000" + sessionId);
    }

    private static boolean empty(AppProtocol.ProductPromptDraft draft) {
        return draft.parts().isEmpty() && draft.attachments().isEmpty() && draft.metadata().isEmpty();
    }

    private static AppProtocol.ProductPromptDraft emptyDraft() {
        return new AppProtocol.ProductPromptDraft(1, List.of(), List.of(), Map.of());
    }

    private static ProductStateException failure(String message, Throwable cause) {
        return cause == null ? new ProductStateException(message) : new ProductStateException(message, cause);
    }

    private record StoredState(int schemaVersion, long revision, AppProtocol.ProductUiPreferences preferences,
            Map<String, AppProtocol.ProductPromptDraft> drafts, List<String> recency) {
        private StoredState {
            if (schemaVersion != SCHEMA_VERSION || revision < 0 || revision > 9_007_199_254_740_991L) {
                throw failure("Product state version or revision is invalid", null);
            }
            preferences = Objects.requireNonNull(preferences, "preferences");
            drafts = Map.copyOf(Objects.requireNonNull(drafts, "drafts"));
            recency = List.copyOf(Objects.requireNonNull(recency, "recency"));
            if (drafts.size() > MAX_DRAFTS || recency.size() != drafts.size()
                    || recency.stream().distinct().count() != recency.size()
                    || !drafts.keySet().equals(Set.copyOf(recency))
                    || drafts.keySet().stream().anyMatch(key -> !key.matches("[a-f0-9]{64}"))) {
                throw failure("Product draft index is invalid", null);
            }
            drafts
                .values()
                .forEach(value -> Objects.requireNonNull(value, "draft value"));
        }

        private static StoredState empty() {
            return new StoredState(SCHEMA_VERSION, 0,
                    new AppProtocol.ProductUiPreferences(AppProtocol.ProductTheme.SYSTEM, "", true, 304, 400,
                            AppProtocol.ProductDetailTab.CHANGES, AppProtocol.ProductTranscriptMode.NORMAL), Map.of(),
                    List.of());
        }
    }

    @FunctionalInterface
    private interface CheckedSupplier<T> {
        T get();
    }

    private static final class ProductStateException extends RuntimeException {
        private ProductStateException(String message) {
            super(message);
        }

        private ProductStateException(String message, Throwable cause) {
            super(message, cause);
        }
    }
}
