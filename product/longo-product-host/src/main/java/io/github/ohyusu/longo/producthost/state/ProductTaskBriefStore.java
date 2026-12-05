package io.github.ohyusu.longo.producthost.state;

import io.github.ohyusu.longo.producthost.statefile.OwnerPrivateStateFiles;
import io.github.ohyusu.longo.api.identity.ExactTextDigests;
import static io.github.ohyusu.longo.producthost.statefile.OwnerPrivateStateFiles.atomicReplace;
import static io.github.ohyusu.longo.producthost.statefile.OwnerPrivateStateFiles.ownerOnlyDirectory;
import static io.github.ohyusu.longo.producthost.statefile.OwnerPrivateStateFiles.prospectiveRealPath;
import static io.github.ohyusu.longo.producthost.statefile.OwnerPrivateStateFiles.requirePrivateRegularFile;
import io.github.ohyusu.longo.appserver.protocol.AppProtocol;
import io.github.ohyusu.longo.appserver.store.TaskBriefStore;
import tools.jackson.core.JacksonException;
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
import java.time.Clock;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;

/**
 * Owner-private, workspace-bound task contracts shared by Browser and Desktop hosts.
 */
public final class ProductTaskBriefStore implements TaskBriefStore {
    private static final int SCHEMA_VERSION = 1;
    private static final int MAX_STATE_BYTES = 4 * 1_024 * 1_024;
    private static final int MAX_BRIEFS = 4_096;
    private static final JsonFactory JSON = JsonFactory
        .builder()
        .enable(StreamReadFeature.STRICT_DUPLICATE_DETECTION)
        .streamReadConstraints(StreamReadConstraints
            .builder()
            .maxNestingDepth(10)
            .maxDocumentLength(MAX_STATE_BYTES)
            .maxTokenCount(200_000)
            .maxNumberLength(24)
            .maxStringLength(8_192)
            .maxNameLength(128)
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
    private final Clock clock;

    public ProductTaskBriefStore(Path configuredProductStateFile, Path configuredWorkspace) {
        this(configuredProductStateFile, configuredWorkspace, Clock.systemUTC());
    }

    ProductTaskBriefStore(Path configuredProductStateFile, Path configuredWorkspace, Clock clock) {
        Objects.requireNonNull(configuredProductStateFile, "configuredProductStateFile");
        Objects.requireNonNull(configuredWorkspace, "configuredWorkspace");
        this.clock = Objects.requireNonNull(clock, "clock");
        try {
            workspace = configuredWorkspace.toRealPath().toString();
            Path base = configuredProductStateFile.toAbsolutePath().normalize();
            directory = Objects.requireNonNull(base.getParent(), "product state parent");
            stateFile = directory.resolve("task-briefs-v1.json");
            lockFile = directory.resolve("task-briefs.lock");
        } catch (IOException failure) {
            throw failure("Could not resolve task-brief ownership", failure);
        }
    }

    @Override
    public AppProtocol.TaskBriefReadResult read(String sessionId) {
        String exactSession = new AppProtocol.TaskBriefReadParams(sessionId).sessionId();
        return withLock(() -> result(exactSession, readLocked().briefs().get(briefKey(exactSession))));
    }

    @Override
    public AppProtocol.TaskBriefUpdateResult update(AppProtocol.TaskBriefUpdateParams update) {
        AppProtocol.TaskBriefUpdateParams exact = Objects.requireNonNull(update, "update");
        return withLock(() -> {
            StoredState current = readLocked();
            String key = briefKey(exact.sessionId());
            StoredBrief existing = current.briefs().get(key);
            long revision = existing == null ? 0 : existing.revision();
            if (revision != exact.expectedRevision()) {
                return new AppProtocol.TaskBriefUpdateResult(false, result(exact.sessionId(), existing));
            }
            StoredBrief updated = new StoredBrief(Math.addExact(revision, 1), exact.objective(), exact.successCriteria(),
                    exact.constraints(), clock.instant().toString());
            writeLocked(current.with(key, updated));
            return new AppProtocol.TaskBriefUpdateResult(true, result(exact.sessionId(), updated));
        });
    }

    @Override
    public AppProtocol.TaskBriefReadResult ensure(String sessionId, String objective) {
        AppProtocol.TaskBriefUpdateParams seed =
                new AppProtocol.TaskBriefUpdateParams(sessionId, 0, objective, List.of(), List.of());
        return withLock(() -> {
            StoredState current = readLocked();
            String key = briefKey(seed.sessionId());
            StoredBrief existing = current.briefs().get(key);
            if (existing != null) {
                return result(seed.sessionId(), existing);
            }
            StoredBrief created = new StoredBrief(1, seed.objective(), List.of(), List.of(), clock
                .instant()
                .toString());
            writeLocked(current.with(key, created));
            return result(seed.sessionId(), created);
        });
    }

    /**
     * Copies the immutable task contract into a freshly published recovery
     * branch when that branch has no brief yet. Recovery instructions must not
     * replace the original task objective.
     */
    public AppProtocol.TaskBriefReadResult inherit(String targetSessionId, String sourceSessionId) {
        String target = new AppProtocol.TaskBriefReadParams(targetSessionId).sessionId();
        String source = new AppProtocol.TaskBriefReadParams(sourceSessionId).sessionId();
        return withLock(() -> {
            StoredState current = readLocked();
            String targetKey = briefKey(target);
            StoredBrief existing = current.briefs().get(targetKey);
            if (existing != null) {
                return result(target, existing);
            }
            StoredBrief sourceBrief = current.briefs().get(briefKey(source));
            if (sourceBrief == null) {
                return result(target, null);
            }
            writeLocked(current.with(targetKey, sourceBrief));
            return result(target, sourceBrief);
        });
    }

    /**
     * Permanently removes one task-scoped product contract.
     */
    public void delete(String sessionId) {
        String exactSession = new AppProtocol.TaskBriefReadParams(sessionId).sessionId();
        withLock(() -> {
            StoredState current = readLocked();
            String key = briefKey(exactSession);
            if (!current.briefs().containsKey(key)) {
                return null;
            }
            LinkedHashMap<String, StoredBrief> briefs = new LinkedHashMap<>(current.briefs());
            briefs.remove(key);
            writeLocked(new StoredState(SCHEMA_VERSION, briefs));
            return null;
        });
    }

    private AppProtocol.TaskBriefReadResult result(String sessionId, StoredBrief brief) {
        if (brief == null) {
            return new AppProtocol.TaskBriefReadResult(sessionId, 0, "", List.of(), List.of(), "");
        }
        return new AppProtocol.TaskBriefReadResult(sessionId, brief.revision(), brief.objective(),
                brief.successCriteria(), brief.constraints(), brief.updatedAt());
    }

    private StoredState readLocked() {
        if (!Files.exists(stateFile, LinkOption.NOFOLLOW_LINKS)) {
            return StoredState.empty();
        }
        try {
            requirePrivateRegularFile(stateFile, "Task briefs");
            long bytes = Files.size(stateFile);
            if (bytes < 1 || bytes > MAX_STATE_BYTES) {
                throw failure("Task briefs exceed their bounded size", null);
            }
            try (InputStream input = Files.newInputStream(stateFile, StandardOpenOption.READ, LinkOption.NOFOLLOW_LINKS)) {
                return MAPPER.readValue(input, StoredState.class);
            }
        } catch (IOException | RuntimeException cause) {
            if (cause instanceof TaskBriefException exact) {
                throw exact;
            }
            throw failure("Could not read task briefs", cause);
        }
    }

    private void writeLocked(StoredState state) {
        try {
            byte[] payload = MAPPER.writeValueAsBytes(state);
            if (payload.length < 1 || payload.length > MAX_STATE_BYTES) {
                throw failure("Task briefs exceed their bounded size", null);
            }
            // Every published snapshot must satisfy the same bounded reader used after restart.
            MAPPER.readValue(payload, StoredState.class);
            atomicReplace(stateFile, "Task briefs", output -> output.write(payload));
        } catch (IOException | JacksonException cause) {
            throw failure("Could not publish task briefs", cause);
        }
    }

    private <T> T withLock(CheckedSupplier<T> operation) {
        ensureDirectory();
        try {
            return OwnerPrivateStateFiles.withLock(lockFile,
                    "Task-brief lock", operation::get);
        } catch (IOException cause) {
            throw failure("Could not lock task briefs", cause);
        }
    }

    private void ensureDirectory() {
        try {
            if (Files.isSymbolicLink(directory) || Files.isSymbolicLink(stateFile) || Files.isSymbolicLink(lockFile)) {
                throw failure("Task-brief paths must not be symbolic links", null);
            }
            if (!Files.exists(directory, LinkOption.NOFOLLOW_LINKS)) {
                Files.createDirectories(directory);
            }
            if (!Files.isDirectory(directory, LinkOption.NOFOLLOW_LINKS)) {
                throw failure("Task-brief parent is not a directory", null);
            }
            ownerOnlyDirectory(directory);
            if (prospectiveRealPath(stateFile).startsWith(Path.of(workspace))) {
                throw failure("Task briefs must remain outside the workspace", null);
            }
        } catch (IOException cause) {
            throw failure("Could not create private task-brief directory", cause);
        }
    }

    private String briefKey(String sessionId) {
        return ExactTextDigests.sha256(workspace + "\u0000" + sessionId);
    }

    private static TaskBriefException failure(String message, Throwable cause) {
        return cause == null ? new TaskBriefException(message) : new TaskBriefException(message, cause);
    }

    private record StoredBrief(long revision, String objective, List<AppProtocol.TaskBriefItem> successCriteria,
            List<AppProtocol.TaskBriefItem> constraints, String updatedAt) {
        private StoredBrief {
            AppProtocol.TaskBriefReadResult validated = new AppProtocol.TaskBriefReadResult("validation", revision,
                    objective, successCriteria, constraints, updatedAt);
            revision = validated.revision();
            objective = validated.objective();
            successCriteria = validated.successCriteria();
            constraints = validated.constraints();
            updatedAt = validated.updatedAt();
        }
    }

    private record StoredState(int schemaVersion, Map<String, StoredBrief> briefs) {
        private StoredState {
            if (schemaVersion != SCHEMA_VERSION) {
                throw failure("Task-brief schema version is invalid", null);
            }
            briefs = Map.copyOf(Objects.requireNonNull(briefs, "briefs"));
            if (briefs.size() > MAX_BRIEFS || briefs.keySet().stream().anyMatch(key -> !key.matches("[a-f0-9]{64}"))
                    || briefs.values().stream().anyMatch(Objects::isNull)) {
                throw failure("Task-brief index is invalid", null);
            }
        }

        private static StoredState empty() {
            return new StoredState(SCHEMA_VERSION, Map.of());
        }

        private StoredState with(String key, StoredBrief brief) {
            LinkedHashMap<String, StoredBrief> updated = new LinkedHashMap<>(briefs);
            updated.put(key, brief);
            if (updated.size() > MAX_BRIEFS) {
                throw failure("Task-brief capacity is exhausted", null);
            }
            return new StoredState(SCHEMA_VERSION, updated);
        }
    }

    @FunctionalInterface
    private interface CheckedSupplier<T> {
        T get();
    }

    private static final class TaskBriefException extends RuntimeException {
        private TaskBriefException(String message) {
            super(message);
        }

        private TaskBriefException(String message, Throwable cause) {
            super(message, cause);
        }
    }
}
