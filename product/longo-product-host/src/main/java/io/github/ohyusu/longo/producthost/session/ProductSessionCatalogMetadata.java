package io.github.ohyusu.longo.producthost.session;

import static io.github.ohyusu.longo.producthost.session.ProductCatalogFiles.failure;
import static io.github.ohyusu.longo.producthost.session.ProductCatalogFiles.forcePublishedDirectory;
import static io.github.ohyusu.longo.producthost.session.ProductCatalogFiles.propertyNames;
import static io.github.ohyusu.longo.producthost.session.ProductCatalogFiles.regularAttributes;
import static io.github.ohyusu.longo.producthost.session.ProductCatalogFiles.sameFile;
import static io.github.ohyusu.longo.producthost.statefile.OwnerPrivateStateFiles.ownerOnlyFile;

import io.github.ohyusu.longo.producthost.configuration.ProductModelProfile;
import io.github.ohyusu.longo.producthost.workspace.ProductExecutionEnvironment;
import io.github.ohyusu.longo.harness.session.SessionId;
import io.github.ohyusu.longo.harness.session.SessionStore;
import java.io.IOException;
import java.io.InputStream;
import java.nio.ByteBuffer;
import java.nio.channels.FileChannel;
import java.nio.file.AtomicMoveNotSupportedException;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.nio.file.StandardOpenOption;
import java.nio.file.attribute.BasicFileAttributes;
import java.time.Instant;
import java.time.format.DateTimeParseException;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import tools.jackson.core.JacksonException;
import tools.jackson.core.StreamReadConstraints;
import tools.jackson.core.StreamReadFeature;
import tools.jackson.core.json.JsonFactory;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.json.JsonMapper;

/** Strict catalog metadata and atomic file publication under the Session store's existing lock. */
final class ProductSessionCatalogMetadata {
    private ProductSessionCatalogMetadata() {}

    // catalog-v10 belongs to the distinct ProductResourceStore publication.
    static final int FORMAT_VERSION = 11;

    static final int MAX_METADATA_BYTES = 8_192;

    static final int MAX_FORK_ENTRIES = SessionStore.MAX_PAGE_ENTRIES;

    static final String METADATA_FILE = "metadata.json";

    static final String TITLE_FILE = "title.json";

    static final String ARCHIVE_FILE = "archive.json";

    static final int TITLE_FORMAT_VERSION = 2;

    static final int MAX_TITLE_METADATA_BYTES = 1_024;

    private static final JsonFactory JSON = JsonFactory
        .builder()
        .enable(StreamReadFeature.STRICT_DUPLICATE_DETECTION)
        .streamReadConstraints(StreamReadConstraints
            .builder()
            .maxNestingDepth(8)
            .maxDocumentLength(MAX_METADATA_BYTES)
            .maxTokenCount(96)
            .maxNumberLength(20)
            .maxStringLength(4_096)
            .maxNameLength(64)
            .build())
        .build();
    private static final ObjectMapper MAPPER = JsonMapper.builder(JSON).build();
    private static final Set<String> METADATA_FIELDS = Set.of("formatVersion", "sessionId", "workspace", "createdAt",
            "provider", "model", "reasoningEffort", "maxOutputTokens", "outputBudgetMode", "executionKind", "executionWorkspace",
            "executionOwnerSessionId", "sessionPurpose", "modelProfileOrigin", "forkVersionSelection",
            "forkedFromSessionId", "forkedFromVersion", "creationModelProfile");
    private static final Set<String> MODEL_PROFILE_FIELDS = Set.of("provider", "model", "reasoningEffort",
            "maxOutputTokens", "outputBudgetMode");
    private static final Set<String> TITLE_FIELDS = Set.of("formatVersion", "title", "source", "updatedAt");
    private static final Set<String> ARCHIVE_FIELDS = Set.of("formatVersion", "archivedAt");

    static CatalogMetadata readMetadata(Path packagePath) {
        Path path = packagePath.resolve(METADATA_FILE);
        try {
            BasicFileAttributes before = regularAttributes(path, "Session package metadata");
            if (before.size() > MAX_METADATA_BYTES) {
                throw failure("session.catalog-metadata-too-large", "Session package metadata exceeds its byte limit");
            }
            byte[] bytes;
            try (InputStream input = Files.newInputStream(path, StandardOpenOption.READ, LinkOption.NOFOLLOW_LINKS)) {
                bytes = input.readNBytes(MAX_METADATA_BYTES + 1);
            }
            if (bytes.length > MAX_METADATA_BYTES) {
                throw failure("session.catalog-metadata-too-large", "Session package metadata exceeds its byte limit");
            }
            BasicFileAttributes after = regularAttributes(path, "Session package metadata");
            if (!sameFile(before, after) || bytes.length != before.size()) {
                throw failure("session.catalog-metadata-changed", "Session package metadata changed while being read");
            }
            JsonNode root = MAPPER.readTree(bytes);
            if (root == null || !root.isObject() || root.size() != METADATA_FIELDS.size()
                    || !propertyNames(root).equals(METADATA_FIELDS)) {
                throw failure("session.catalog-metadata-invalid", "Session package metadata has an invalid shape");
            }
            JsonNode format = root.get("formatVersion");
            JsonNode sessionId = root.get("sessionId");
            JsonNode workspaceNode = root.get("workspace");
            JsonNode createdAt = root.get("createdAt");
            JsonNode executionKind = root.get("executionKind");
            JsonNode executionWorkspace = root.get("executionWorkspace");
            JsonNode executionOwnerSessionId = root.get("executionOwnerSessionId");
            JsonNode sessionPurpose = root.get("sessionPurpose");
            JsonNode modelProfileOriginNode = root.get("modelProfileOrigin");
            JsonNode forkVersionSelection = root.get("forkVersionSelection");
            JsonNode forkedFromSessionId = root.get("forkedFromSessionId");
            JsonNode forkedFromVersion = root.get("forkedFromVersion");
            if (!format.isIntegralNumber() || !format.canConvertToInt() || format.intValue() != FORMAT_VERSION
                    || !sessionId.isString() || sessionId.stringValue().isBlank()
                    || sessionId.stringValue().length() > 160 || !workspaceNode.isString()
                    || workspaceNode.stringValue().isBlank() || workspaceNode.stringValue().length() > 4_096
                    || !createdAt.isString()
                    || !executionKind.isString() || !executionWorkspace.isString()
                    || executionWorkspace.stringValue().isBlank() || executionWorkspace.stringValue().length() > 4_096
                    || !executionOwnerSessionId.isString() || executionOwnerSessionId.stringValue().length() > 160
                    || !sessionPurpose.isString() || !modelProfileOriginNode.isString()
                    || !forkVersionSelection.isString() || !forkedFromSessionId.isString()
                    || forkedFromSessionId.stringValue().length() > 160 || !forkedFromVersion.isIntegralNumber()
                    || !forkedFromVersion.canConvertToLong()) {
                throw failure("session.catalog-metadata-invalid", "Session package metadata contains invalid values");
            }
            long sourceVersion = forkedFromVersion.longValue();
            String sourceId = forkedFromSessionId.stringValue();
            SessionPurpose purpose = SessionPurpose.valueOf(sessionPurpose.stringValue());
            ModelProfileOrigin modelProfileOrigin = ModelProfileOrigin.valueOf(modelProfileOriginNode.stringValue());
            VersionOrigin versionOrigin = VersionOrigin.valueOf(forkVersionSelection.stringValue());
            if ((sourceId.isEmpty()
                    && (sourceVersion != 0 || purpose != SessionPurpose.ROOT
                    || modelProfileOrigin != ModelProfileOrigin.ROOT || versionOrigin != VersionOrigin.ROOT))
                    || (!sourceId.isEmpty()
                    && (sourceVersion < 1 || sourceVersion > MAX_FORK_ENTRIES || purpose == SessionPurpose.ROOT
                    || modelProfileOrigin == ModelProfileOrigin.ROOT || versionOrigin == VersionOrigin.ROOT))
                    || (purpose == SessionPurpose.RECOVERY && versionOrigin != VersionOrigin.LATEST)
                    || sourceId.equals(sessionId.stringValue())) {
                throw failure("session.catalog-metadata-invalid", "Session package lineage is inconsistent");
            }
            SessionId.of(sessionId.stringValue());
            if (!sourceId.isEmpty()) {
                SessionId.of(sourceId);
            }
            Instant.parse(createdAt.stringValue());
            JsonNode creationProfileNode = root.get("creationModelProfile");
            if (!creationProfileNode.isObject() || !propertyNames(creationProfileNode).equals(MODEL_PROFILE_FIELDS)) {
                throw failure("session.catalog-metadata-invalid", "Session creation model profile has an invalid shape");
            }
            ProductModelProfile modelProfile = readModelProfile(root);
            ProductModelProfile creationModelProfile = readModelProfile(creationProfileNode);
            ProductExecutionEnvironment.Kind kind =
                    ProductExecutionEnvironment.Kind.valueOf(executionKind.stringValue());
            ProductExecutionEnvironment environment = new ProductExecutionEnvironment(kind,
                    Path.of(executionWorkspace.stringValue()), executionOwnerSessionId.stringValue());
            if ((kind == ProductExecutionEnvironment.Kind.LOCAL
                    && !environment.workspace().toString().equals(workspaceNode.stringValue()))
                    || (kind == ProductExecutionEnvironment.Kind.WORKTREE
                    && executionOwnerSessionId.stringValue().isEmpty())) {
                throw failure("session.catalog-metadata-invalid", "Session execution binding is inconsistent");
            }
            return new CatalogMetadata(FORMAT_VERSION, sessionId.stringValue(), workspaceNode.stringValue(),
                    createdAt.stringValue(), modelProfile, creationModelProfile, environment, purpose,
                    modelProfileOrigin, versionOrigin,
                    sourceId, sourceVersion);
        } catch (JacksonException | DateTimeParseException | IllegalArgumentException invalid) {
            throw failure("session.catalog-metadata-invalid", "Session package metadata is not valid strict JSON",
                    invalid);
        } catch (IOException failure) {
            throw failure("session.catalog-read-failed", "Could not read session package metadata", failure);
        }
    }

    private static ProductModelProfile readModelProfile(JsonNode value) {
        JsonNode provider = value.get("provider");
        JsonNode model = value.get("model");
        JsonNode reasoningEffort = value.get("reasoningEffort");
        JsonNode maxOutputTokens = value.get("maxOutputTokens");
        JsonNode outputBudgetMode = value.get("outputBudgetMode");
        if (!provider.isString() || !model.isString() || !reasoningEffort.isString()
                || !maxOutputTokens.isIntegralNumber() || !maxOutputTokens.canConvertToInt()
                || !outputBudgetMode.isString()) {
            throw failure("session.catalog-metadata-invalid", "Session model profile contains invalid values");
        }
        return ProductModelProfile.parse(provider.stringValue(), model.stringValue(),
                reasoningEffort.stringValue(), maxOutputTokens.intValue(), outputBudgetMode.stringValue());
    }

    static void writeMetadata(Path packagePath, CatalogMetadata metadata) {
        Path temporary = null;
        try {
            Map<String, Object> value = new LinkedHashMap<>();
            value.put("formatVersion", metadata.formatVersion());
            value.put("sessionId", metadata.sessionId());
            value.put("workspace", metadata.workspace());
            value.put("createdAt", metadata.createdAt());
            value.put("provider", metadata.modelProfile().providerId());
            value.put("model", metadata.modelProfile().model());
            value.put("reasoningEffort", metadata.modelProfile().reasoningEffort());
            value.put("maxOutputTokens", metadata.modelProfile().maxOutputTokens());
            value.put("outputBudgetMode", metadata.modelProfile().outputBudgetMode().name());
            ProductModelProfile creation = metadata.creationModelProfile();
            value.put("creationModelProfile", Map.of("provider", creation.providerId(), "model", creation.model(),
                    "reasoningEffort", creation.reasoningEffort(), "maxOutputTokens", creation.maxOutputTokens(),
                    "outputBudgetMode", creation.outputBudgetMode().name()));
            value.put("executionKind", metadata.executionEnvironment().kind().name());
            value.put("executionWorkspace", metadata.executionEnvironment().workspace().toString());
            value.put("executionOwnerSessionId", metadata.executionEnvironment().ownerSessionId());
            value.put("sessionPurpose", metadata.sessionPurpose().name());
            value.put("modelProfileOrigin", metadata.modelProfileOrigin().name());
            value.put("forkVersionSelection", metadata.versionOrigin().name());
            value.put("forkedFromSessionId", metadata.forkedFromSessionId());
            value.put("forkedFromVersion", metadata.forkedFromVersion());
            byte[] bytes = MAPPER.writeValueAsBytes(value);
            if (bytes.length > MAX_METADATA_BYTES) {
                throw failure("session.catalog-metadata-too-large", "Session package metadata exceeds its byte limit");
            }
            temporary = Files.createTempFile(packagePath, "metadata-", ".json.tmp");
            ownerOnlyFile(temporary);
            try (FileChannel channel =
                    FileChannel.open(temporary, StandardOpenOption.WRITE, StandardOpenOption.TRUNCATE_EXISTING)) {
                ByteBuffer buffer = ByteBuffer.wrap(bytes);
                while (buffer.hasRemaining()) {
                    channel.write(buffer);
                }
                channel.force(true);
            }
            try {
                Files.move(temporary, packagePath.resolve(METADATA_FILE), StandardCopyOption.ATOMIC_MOVE,
                        StandardCopyOption.REPLACE_EXISTING);
            } catch (AtomicMoveNotSupportedException unsupported) {
                throw failure("session.catalog-atomic-move-unsupported",
                        "Filesystem does not support atomic metadata publication", unsupported);
            }
            temporary = null;
            forcePublishedDirectory(packagePath, "Session metadata publication");
        } catch (JacksonException | IOException failure) {
            throw failure("session.catalog-write-failed", "Could not persist session package metadata", failure);
        } finally {
            if (temporary != null) {
                try {
                    Files.deleteIfExists(temporary);
                } catch (IOException ignored) {
                    // The published metadata remains unchanged.
                }
            }
        }
    }


    static Optional<TitleMetadata> readTitle(Path packagePath) {
        Path path = packagePath.resolve(TITLE_FILE);
        if (!Files.exists(path, LinkOption.NOFOLLOW_LINKS)) {
            return Optional.empty();
        }
        try {
            BasicFileAttributes before = regularAttributes(path, "Session title metadata");
            if (before.size() > MAX_TITLE_METADATA_BYTES) {
                throw failure("session.title-too-large", "Session title metadata exceeds its byte limit");
            }
            byte[] bytes;
            try (InputStream input = Files.newInputStream(path, StandardOpenOption.READ, LinkOption.NOFOLLOW_LINKS)) {
                bytes = input.readNBytes(MAX_TITLE_METADATA_BYTES + 1);
            }
            BasicFileAttributes after = regularAttributes(path, "Session title metadata");
            if (bytes.length > MAX_TITLE_METADATA_BYTES || !sameFile(before, after) || bytes.length != before.size()) {
                throw failure("session.title-changed", "Session title metadata changed while being read");
            }
            JsonNode root = MAPPER.readTree(bytes);
            if (root == null || !root.isObject() || root.size() != TITLE_FIELDS.size()
                    || !propertyNames(root).equals(TITLE_FIELDS)) {
                throw failure("session.title-invalid", "Session title metadata has an invalid shape");
            }
            JsonNode format = root.get("formatVersion");
            JsonNode title = root.get("title");
            JsonNode source = root.get("source");
            JsonNode updatedAt = root.get("updatedAt");
            if (!format.isIntegralNumber() || !format.canConvertToInt() || format.intValue() != TITLE_FORMAT_VERSION
                    || !title.isString() || !source.isString() || !updatedAt.isString()) {
                throw failure("session.title-invalid", "Session title metadata contains invalid values");
            }
            String accepted = ProductSessionTitle.user(title.stringValue());
            if (!accepted.equals(title.stringValue())) {
                throw failure("session.title-invalid", "Session title metadata is not in canonical form");
            }
            String sourceValue = source.stringValue();
            TitleSource acceptedSource = TitleSource.valueOf(sourceValue);
            Instant.parse(updatedAt.stringValue());
            return Optional.of(new TitleMetadata(format.intValue(), accepted, acceptedSource, updatedAt.stringValue()));
        } catch (JacksonException | DateTimeParseException | IllegalArgumentException invalid) {
            throw failure("session.title-invalid", "Session title metadata is not valid strict JSON", invalid);
        } catch (IOException failure) {
            throw failure("session.title-read-failed", "Could not read Session title metadata", failure);
        }
    }

    static void writeTitle(Path packagePath, TitleMetadata metadata) {
        Path temporary = null;
        try {
            Map<String, Object> value = new LinkedHashMap<>();
            value.put("formatVersion", metadata.formatVersion());
            value.put("title", metadata.title());
            value.put("source", metadata.source().name());
            value.put("updatedAt", metadata.updatedAt());
            byte[] bytes = MAPPER.writeValueAsBytes(value);
            if (bytes.length > MAX_TITLE_METADATA_BYTES) {
                throw failure("session.title-too-large", "Session title metadata exceeds its byte limit");
            }
            temporary = Files.createTempFile(packagePath, "title-", ".json.tmp");
            ownerOnlyFile(temporary);
            try (FileChannel channel =
                    FileChannel.open(temporary, StandardOpenOption.WRITE, StandardOpenOption.TRUNCATE_EXISTING)) {
                ByteBuffer buffer = ByteBuffer.wrap(bytes);
                while (buffer.hasRemaining()) {
                    channel.write(buffer);
                }
                channel.force(true);
            }
            try {
                Files.move(temporary, packagePath.resolve(TITLE_FILE), StandardCopyOption.ATOMIC_MOVE,
                        StandardCopyOption.REPLACE_EXISTING);
            } catch (AtomicMoveNotSupportedException unsupported) {
                throw failure("session.catalog-atomic-move-unsupported",
                        "Filesystem does not support atomic title publication", unsupported);
            }
            temporary = null;
            forcePublishedDirectory(packagePath, "Session title publication");
        } catch (JacksonException | IOException failure) {
            throw failure("session.title-write-failed", "Could not persist Session title metadata", failure);
        } finally {
            if (temporary != null) {
                try {
                    Files.deleteIfExists(temporary);
                } catch (IOException ignored) {
                    // The published title remains unchanged.
                }
            }
        }
    }


    static boolean isArchived(Path packagePath) {
        Path path = packagePath.resolve(ARCHIVE_FILE);
        if (!Files.exists(path, LinkOption.NOFOLLOW_LINKS)) {
            return false;
        }
        try {
            BasicFileAttributes before = regularAttributes(path, "Session archive metadata");
            if (before.size() > MAX_TITLE_METADATA_BYTES) {
                throw failure("session.archive-too-large", "Session archive metadata exceeds its byte limit");
            }
            byte[] bytes;
            try (InputStream input = Files.newInputStream(path, StandardOpenOption.READ, LinkOption.NOFOLLOW_LINKS)) {
                bytes = input.readNBytes(MAX_TITLE_METADATA_BYTES + 1);
            }
            BasicFileAttributes after = regularAttributes(path, "Session archive metadata");
            if (bytes.length > MAX_TITLE_METADATA_BYTES || !sameFile(before, after) || bytes.length != before.size()) {
                throw failure("session.archive-changed", "Session archive metadata changed while being read");
            }
            JsonNode root = MAPPER.readTree(bytes);
            if (root == null || !root.isObject() || !propertyNames(root).equals(ARCHIVE_FIELDS)
                    || root.size() != ARCHIVE_FIELDS.size() || !root.get("formatVersion").isIntegralNumber()
                    || !root.get("formatVersion").canConvertToInt()
                    || root.get("formatVersion").intValue() != 1 || !root.get("archivedAt").isString()) {
                throw failure("session.archive-invalid", "Session archive metadata has an invalid shape");
            }
            Instant.parse(root.get("archivedAt").stringValue());
            return true;
        } catch (JacksonException | DateTimeParseException | IllegalArgumentException invalid) {
            throw failure("session.archive-invalid", "Session archive metadata is not valid strict JSON", invalid);
        } catch (IOException failure) {
            throw failure("session.archive-read-failed", "Could not read Session archive metadata", failure);
        }
    }

    static void writeArchive(Path packagePath, Instant archivedAt) {
        Path temporary = null;
        try {
            byte[] bytes = MAPPER.writeValueAsBytes(Map.of("formatVersion", 1, "archivedAt", archivedAt.toString()));
            temporary = Files.createTempFile(packagePath, "archive-", ".json.tmp");
            ownerOnlyFile(temporary);
            try (FileChannel channel =
                    FileChannel.open(temporary, StandardOpenOption.WRITE, StandardOpenOption.TRUNCATE_EXISTING)) {
                ByteBuffer buffer = ByteBuffer.wrap(bytes);
                while (buffer.hasRemaining()) {
                    channel.write(buffer);
                }
                channel.force(true);
            }
            try {
                Files.move(temporary, packagePath.resolve(ARCHIVE_FILE), StandardCopyOption.ATOMIC_MOVE);
            } catch (AtomicMoveNotSupportedException unsupported) {
                throw failure("session.catalog-atomic-move-unsupported",
                        "Filesystem does not support atomic archive publication", unsupported);
            }
            temporary = null;
            forcePublishedDirectory(packagePath, "Session archive publication");
        } catch (JacksonException | IOException failure) {
            throw failure("session.archive-write-failed", "Could not persist Session archive metadata", failure);
        } finally {
            if (temporary != null) {
                try {
                    Files.deleteIfExists(temporary);
                } catch (IOException ignored) {
                    // The previous archive state remains authoritative.
                }
            }
        }
    }

    static void deleteArchive(Path packagePath) {
        try {
            Path path = packagePath.resolve(ARCHIVE_FILE);
            if (Files.exists(path, LinkOption.NOFOLLOW_LINKS)) {
                regularAttributes(path, "Session archive metadata");
                Files.delete(path);
                forcePublishedDirectory(packagePath, "Session archive removal");
            }
        } catch (IOException failure) {
            throw failure("session.unarchive-failed", "Could not restore Session to the active collection", failure);
        }
    }


    /** The creation profile is immutable; the current profile may change at a completed turn boundary. */
    record CatalogMetadata(int formatVersion, String sessionId, String workspace, String createdAt,
            ProductModelProfile modelProfile, ProductModelProfile creationModelProfile,
            ProductExecutionEnvironment executionEnvironment,
            SessionPurpose sessionPurpose, ModelProfileOrigin modelProfileOrigin, VersionOrigin versionOrigin,
            String forkedFromSessionId, long forkedFromVersion) {}


    record TitleMetadata(int formatVersion, String title, TitleSource source, String updatedAt) {}

    enum TitleSource {
        USER,
        GENERATED
    }


    enum SessionPurpose {
        ROOT,
        BRANCH,
        RECOVERY
    }

    enum ModelProfileOrigin {
        ROOT,
        INHERIT,
        CURRENT
    }

    enum VersionOrigin {
        ROOT,
        LATEST,
        HISTORICAL
    }

}
