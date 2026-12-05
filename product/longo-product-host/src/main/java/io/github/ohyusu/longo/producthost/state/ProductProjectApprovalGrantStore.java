package io.github.ohyusu.longo.producthost.state;

import io.github.ohyusu.longo.producthost.statefile.OwnerPrivateStateFiles;
import static io.github.ohyusu.longo.producthost.statefile.OwnerPrivateStateFiles.atomicReplace;
import static io.github.ohyusu.longo.producthost.statefile.OwnerPrivateStateFiles.privateDirectory;
import static io.github.ohyusu.longo.producthost.statefile.OwnerPrivateStateFiles.prospectiveRealPath;
import static io.github.ohyusu.longo.producthost.statefile.OwnerPrivateStateFiles.requirePrivateRegularFile;
import io.github.ohyusu.longo.appserver.store.ProjectApprovalGrantStore;
import tools.jackson.core.JacksonException;
import tools.jackson.core.StreamReadConstraints;
import tools.jackson.core.StreamReadFeature;
import tools.jackson.core.json.JsonFactory;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.json.JsonMapper;
import tools.jackson.databind.node.ArrayNode;
import tools.jackson.databind.node.ObjectNode;
import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.Instant;
import java.time.format.DateTimeParseException;
import java.util.HashSet;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;

/**
 * Private, canonical-workspace-bound project approval store.
 *
 * <p>The repository cannot author this file: it lives below the Host's
 * owner-only state directory. Every read reloads under a cross-process lock,
 * and every mutation publishes one fsync'd file by atomic rename. Only opaque
 * argument digests and display-safe receipts are persisted.</p>
 */
public final class ProductProjectApprovalGrantStore implements ProjectApprovalGrantStore {
    private static final int SCHEMA_VERSION = 2;
    private static final int MAX_STATE_BYTES = 131_072;
    private static final String STATE_FILE = "grants.json";
    private static final String LOCK_FILE = "grants.lock";
    private static final Set<String> ROOT_FIELDS = Set.of("schemaVersion", "workspace", "grants");
    private static final Set<String> GRANT_FIELDS = Set.of("key", "scopeId", "kind", "label", "actor", "grantedAt");
    private static final JsonFactory JSON = JsonFactory
        .builder()
        .enable(StreamReadFeature.STRICT_DUPLICATE_DETECTION)
        .streamReadConstraints(StreamReadConstraints
            .builder()
            .maxNestingDepth(6)
            .maxDocumentLength(MAX_STATE_BYTES)
            .maxTokenCount(1_024)
            .maxNumberLength(16)
            .maxStringLength(4_096)
            .maxNameLength(64)
            .build())
        .build();
    private static final ObjectMapper MAPPER = JsonMapper.builder(JSON).build();
    private final String workspace;
    private final String namespace;
    private final Path directory;
    private final Path stateFile;
    private final Path lockFile;

    public ProductProjectApprovalGrantStore(Path stateDirectory, Path workspace) {
        Objects.requireNonNull(stateDirectory, "stateDirectory");
        Objects.requireNonNull(workspace, "workspace");
        try {
            Path canonicalWorkspace = workspace.toRealPath();
            this.workspace = canonicalWorkspace.toString();
            this.namespace = sha256(this.workspace);
            Path requestedStateRoot = prospectiveRealPath(stateDirectory);
            if (requestedStateRoot.startsWith(canonicalWorkspace)) {
                throw storeFailure("Project approval state must remain outside the workspace", null);
            }
            Path root = privateDirectory(requestedStateRoot, "Longo state");
            if (root.startsWith(canonicalWorkspace)) {
                throw storeFailure("Project approval state must remain outside the workspace", null);
            }
            Path grants = privateDirectory(root.resolve("approval-grants-v2"), "Project approval grants");
            this.directory = privateDirectory(grants.resolve(namespace), "Workspace approval grants");
            this.stateFile = directory.resolve(STATE_FILE);
            this.lockFile = directory.resolve(LOCK_FILE);
            withLock(() -> {
                readLocked();
                return null;
            });
        } catch (IOException failure) {
            throw storeFailure("Could not initialize private project approval state", failure);
        }
    }

    public static boolean isWorkspaceControlled(Path stateDirectory, Path workspace) {
        Objects.requireNonNull(stateDirectory, "stateDirectory");
        Objects.requireNonNull(workspace, "workspace");
        try {
            return prospectiveRealPath(stateDirectory).startsWith(workspace.toRealPath());
        } catch (IOException failure) {
            throw storeFailure("Could not resolve the project approval state boundary", failure);
        }
    }

    @Override
    public String namespace() {
        return namespace;
    }

    @Override
    public boolean contains(String key) {
        String exact = Objects.requireNonNull(key, "key");
        return withLock(() -> readLocked().containsKey(exact));
    }

    @Override
    public List<Grant> list() {
        return withLock(() -> List.copyOf(readLocked().values()));
    }

    @Override
    public boolean grant(Grant grant) {
        Grant exact = requireWorkspaceKey(Objects.requireNonNull(grant, "grant"));
        return withLock(() -> {
            LinkedHashMap<String, Grant> active = readLocked();
            Grant existing = active.get(exact.key());
            if (existing != null) {
                if (!existing.scopeId().equals(exact.scopeId()) || existing.kind() != exact.kind()) {
                    throw storeFailure("Project approval identity conflicts with persisted state", null);
                }
                return false;
            }
            if (active.size() >= MAX_GRANTS) {
                throw new ProjectApprovalGrantStore.CapacityExceededException();
            }
            if (active
                .values()
                .stream()
                .anyMatch(value -> value.scopeId().equals(exact.scopeId()))) {
                throw storeFailure("Project approval scope identity is duplicated", null);
            }
            active.put(exact.key(), exact);
            writeLocked(active.values());
            return true;
        });
    }

    @Override
    public boolean revoke(String scopeId) {
        String exact = Objects.requireNonNull(scopeId, "scopeId");
        return withLock(() -> {
            LinkedHashMap<String, Grant> active = readLocked();
            String key = active
                .entrySet()
                .stream()
                .filter(entry -> entry.getValue().scopeId().equals(exact))
                .map(Map.Entry::getKey)
                .findFirst()
                .orElse(null);
            if (key == null) {
                return false;
            }
            active.remove(key);
            writeLocked(active.values());
            return true;
        });
    }

    private LinkedHashMap<String, Grant> readLocked() {
        if (!Files.exists(stateFile, LinkOption.NOFOLLOW_LINKS)) {
            return new LinkedHashMap<>();
        }
        try {
            requirePrivateRegularFile(stateFile, "Project approval state");
            long size = Files.size(stateFile);
            if (size < 1 || size > MAX_STATE_BYTES) {
                throw storeFailure("Project approval state has an invalid bounded size", null);
            }
            JsonNode root;
            try (InputStream input = Files.newInputStream(stateFile, StandardOpenOption.READ, LinkOption.NOFOLLOW_LINKS)) {
                root = MAPPER.readTree(input);
            }
            if (root == null || !root.isObject() || !fieldNames(root).equals(ROOT_FIELDS)
                    || !root.path("schemaVersion").isInt() || root.path("schemaVersion").intValue() != SCHEMA_VERSION
                    || !root.path("workspace").isString() || !root.path("workspace").stringValue().equals(workspace)
                    || !root.path("grants").isArray() || root.path("grants").size() > MAX_GRANTS) {
                throw storeFailure("Project approval state failed schema or workspace binding", null);
            }
            LinkedHashMap<String, Grant> active = new LinkedHashMap<>();
            HashSet<String> scopeIds = new HashSet<>();
            for (JsonNode node : root.path("grants")) {
                Grant grant = parseGrant(node);
                if (active.putIfAbsent(grant.key(), grant) != null || !scopeIds.add(grant.scopeId())) {
                    throw storeFailure("Project approval state contains duplicate grants", null);
                }
            }
            return active;
        } catch (JacksonException | IOException failure) {
            throw storeFailure("Could not read project approval state", failure);
        }
    }

    private Grant parseGrant(JsonNode node) {
        if (!node.isObject() || !fieldNames(node).equals(GRANT_FIELDS) || !node.path("key").isString()
                || !node.path("scopeId").isString() || !node.path("kind").isString() || !node.path("label").isString()
                || !node.path("actor").isString() || !node.path("grantedAt").isString()) {
            throw storeFailure("Project approval state contains a malformed grant", null);
        }
        try {
            return requireWorkspaceKey(
                    new Grant(node.path("key").stringValue(), node.path("scopeId").stringValue(),
                            Kind.valueOf(node.path("kind").stringValue()), node.path("label").stringValue(),
                            node.path("actor").stringValue(), Instant.parse(node.path("grantedAt").stringValue())));
        } catch (IllegalArgumentException | DateTimeParseException invalid) {
            throw storeFailure("Project approval state contains an invalid grant", invalid);
        }
    }

    private Grant requireWorkspaceKey(Grant grant) {
        String prefix = "compileflow/project-grant/v2/" + namespace + "/";
        if (!grant.key().startsWith(prefix)) {
            throw storeFailure("Project approval grant belongs to another workspace", null);
        }
        return grant;
    }

    private void writeLocked(Iterable<Grant> grants) {
        try {
            ObjectNode root = MAPPER.createObjectNode();
            root.put("schemaVersion", SCHEMA_VERSION);
            root.put("workspace", workspace);
            ArrayNode values = root.putArray("grants");
            for (Grant grant : grants) {
                ObjectNode value = values.addObject();
                value.put("key", grant.key());
                value.put("scopeId", grant.scopeId());
                value.put("kind", grant.kind().name());
                value.put("label", grant.label());
                value.put("actor", grant.actor());
                value.put("grantedAt", grant.grantedAt().toString());
            }
            byte[] payload = (MAPPER.writeValueAsString(root) + "\n").getBytes(StandardCharsets.UTF_8);
            if (payload.length > MAX_STATE_BYTES) {
                throw storeFailure("Project approval state exceeds its byte bound", null);
            }
            atomicReplace(stateFile, "Project approval state", output -> output.write(payload));
        } catch (JacksonException | IOException failure) {
            throw storeFailure("Could not persist project approval state", failure);
        }
    }

    private <T> T withLock(LockedOperation<T> operation) {
        try {
            return OwnerPrivateStateFiles.withLock(lockFile,
                    "Project approval lock", operation::run);
        } catch (IOException failure) {
            throw storeFailure("Could not lock project approval state", failure);
        }
    }

    private static Set<String> fieldNames(JsonNode node) {
        return Set.copyOf(node.propertyNames());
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

    private static IllegalStateException storeFailure(String message, Throwable cause) {
        return cause == null ? new IllegalStateException(message) : new IllegalStateException(message, cause);
    }

    @FunctionalInterface
    private interface LockedOperation<T> {
        T run();
    }
}
