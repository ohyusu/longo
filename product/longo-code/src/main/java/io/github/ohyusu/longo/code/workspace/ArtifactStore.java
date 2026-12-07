package io.github.ohyusu.longo.code.workspace;

import io.github.ohyusu.longo.code.evidence.CodeJson;
import io.github.ohyusu.longo.code.execution.FaultInjector;
import io.github.ohyusu.longo.code.execution.FaultInjector.FaultPoint;
import tools.jackson.databind.JsonNode;
import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.channels.FileChannel;
import java.nio.charset.CharacterCodingException;
import java.nio.charset.CodingErrorAction;
import java.nio.charset.StandardCharsets;
import java.nio.file.AtomicMoveNotSupportedException;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.NoSuchFileException;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.nio.file.StandardOpenOption;
import java.nio.file.attribute.BasicFileAttributes;
import java.nio.file.attribute.PosixFilePermission;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;

/**
 * Product-owned content-addressed evidence boundary; no host path crosses it.
 */
public interface ArtifactStore {
    /** Opens output storage only after the trusted Host retains the original approved W. @hidden */
    static ArtifactStore openPreparedWriter(Path directory, Clock clock, Duration retention, FaultInjector faults)
            throws IOException {
        return new FileArtifactStore(directory, clock, retention, faults);
    }

    public ArtifactRef put(ArtifactKind kind, ArtifactProvenance provenance, byte[] content) throws IOException;

    public ArtifactWriter create(ArtifactKind kind, ArtifactProvenance provenance) throws IOException;

    public ArtifactContent read(ArtifactRef ref, ArtifactRange range) throws IOException;

    public ArtifactMetadata metadata(ArtifactRef ref) throws IOException;

    enum ArtifactKind {
        COMMAND_OUTPUT,
        PATCH_BACKUP,
        DIFF_PATCH,
        DIAGNOSTIC_LOG,
        TEST_REPORT,
        BUILD_REPORT
    }

    public record ArtifactRef(String id, ArtifactKind kind, long sizeBytes, String digest, Instant createdAt) {
        public ArtifactRef {
            if (id == null || !id.matches("[a-f0-9]{32}")) {
                throw new IllegalArgumentException("Invalid artifact identity");
            }
            Objects.requireNonNull(kind, "kind");
            if (sizeBytes < 0) {
                throw new IllegalArgumentException("Artifact size must be non-negative");
            }
            if (digest == null || !digest.matches("[a-f0-9]{64}")) {
                throw new IllegalArgumentException("Invalid artifact digest");
            }
            Objects.requireNonNull(createdAt, "createdAt");
        }

        public String uri() {
            return "artifact://" + id;
        }
    }

    public record ArtifactRange(long offset, int length) {
        public ArtifactRange {
            if (offset < 0 || length < 0) {
                throw new IllegalArgumentException("Artifact range offset and length must be non-negative");
            }
        }
    }

    public record ArtifactContent(byte[] bytes, long offset, boolean endOfArtifact) {
        public ArtifactContent {
            bytes = bytes.clone();
        }

        @Override
        public byte[] bytes() {
            return bytes.clone();
        }

        String utf8() {
            return new String(bytes, StandardCharsets.UTF_8);
        }
    }

    public record ArtifactProvenance(String producer, String runId, String turnId, String toolCallId, String operationId,
            String sourceDigest) {
        public ArtifactProvenance {
            producer = requireText(producer, "producer", 128);
            runId = requireText(runId, "runId", 160);
            turnId = requireText(turnId, "turnId", 160);
            toolCallId = requireText(toolCallId, "toolCallId", 160);
            operationId = requireText(operationId, "operationId", 160);
            if (sourceDigest == null || !sourceDigest.matches("[a-f0-9]{64}")) {
                throw new IllegalArgumentException("Invalid artifact source digest");
            }
        }

        public ArtifactProvenance withProducer(String value) {
            return new ArtifactProvenance(value, runId, turnId, toolCallId, operationId, sourceDigest);
        }

        Map<String, Object> toMap() {
            Map<String, Object> result = new LinkedHashMap<>();
            result.put("producer", producer);
            result.put("runId", runId);
            result.put("turnId", turnId);
            result.put("toolCallId", toolCallId);
            result.put("operationId", operationId);
            result.put("sourceDigest", sourceDigest);
            return result;
        }

        private static String requireText(String value, String field, int maximum) {
            Objects.requireNonNull(value, field);
            String normalized = value.trim();
            if (normalized.isEmpty() || normalized.length() > maximum) {
                throw new IllegalArgumentException(field + " must contain 1-" + maximum + " characters");
            }
            return normalized;
        }
    }

    public record ArtifactMetadata(ArtifactRef ref, Instant expiresAt, Optional<ArtifactProvenance> provenance) {
        public ArtifactMetadata {
            Objects.requireNonNull(ref, "ref");
            Objects.requireNonNull(expiresAt, "expiresAt");
            provenance = Objects.requireNonNull(provenance, "provenance");
            if (!expiresAt.isAfter(ref.createdAt())) {
                throw new IllegalArgumentException("Artifact expiry must follow creation time");
            }
        }

        String digest() {
            return ref.digest();
        }
    }

    /**
     * A bounded streaming artifact whose retained bytes have one SHA-256 fact.
     */
    final class ArtifactWriter implements AutoCloseable {
        static final long MAX_RETAINED_BYTES = 16L * 1_024 * 1_024;
        private final FileArtifactStore store;
        private final ArtifactKind kind;
        private final ArtifactProvenance provenance;
        private final String id;
        private final Path partial;
        private final FileChannel channel;
        private final MessageDigest digest;
        private long totalBytes;
        private long retainedBytes;
        private int writeIndex;
        private boolean finished;

        ArtifactWriter(FileArtifactStore store, ArtifactKind kind, ArtifactProvenance provenance, String id,
                Path partial, FileChannel channel) {
            this.store = store;
            this.kind = kind;
            this.provenance = provenance;
            this.id = id;
            this.partial = partial;
            this.channel = channel;
            try {
                this.digest = MessageDigest.getInstance("SHA-256");
            } catch (NoSuchAlgorithmException impossible) {
                throw new IllegalStateException("SHA-256 is unavailable", impossible);
            }
        }

        public synchronized void write(byte[] value, int offset, int length) throws IOException {
            if (finished) {
                throw new IllegalStateException("Artifact writer is finished");
            }
            Objects.checkFromIndexSize(offset, length, value.length);
            store.faults().hit(FaultPoint.ARTIFACT_WRITE, writeIndex++);
            totalBytes = Math.addExact(totalBytes, length);
            int writable = (int) Math.min(length, MAX_RETAINED_BYTES - retainedBytes);
            if (writable == 0) {
                return;
            }
            ByteBuffer buffer = ByteBuffer.wrap(value, offset, writable);
            while (buffer.hasRemaining()) {
                channel.write(buffer);
            }
            digest.update(value, offset, writable);
            retainedBytes += writable;
        }

        public synchronized ArtifactRef finish() throws IOException {
            if (finished) {
                throw new IllegalStateException("Artifact writer is finished");
            }
            finished = true;
            try {
                store.faults().hit(FaultPoint.ARTIFACT_BEFORE_FORCE, 0);
                channel.force(true);
                channel.close();
                return store.commit(id, kind, partial, retainedBytes, HexFormat.of().formatHex(digest.digest()),
                        provenance);
            } catch (IOException failure) {
                try {
                    channel.close();
                } catch (IOException closeFailure) {
                    failure.addSuppressed(closeFailure);
                }
                try {
                    Files.deleteIfExists(partial);
                } catch (IOException cleanupFailure) {
                    failure.addSuppressed(cleanupFailure);
                }
                throw failure;
            }
        }

        public synchronized long totalBytes() {
            return totalBytes;
        }

        public synchronized boolean truncated() {
            return totalBytes > retainedBytes;
        }

        @Override
        public synchronized void close() throws IOException {
            if (finished) {
                return;
            }
            finished = true;
            try {
                channel.close();
            } finally {
                Files.deleteIfExists(partial);
            }
        }
    }

    /**
     * File-backed implementation with sidecar metadata and fail-closed reads.
     */
    final class FileArtifactStore implements ArtifactStore {
        private static final int MAX_METADATA_BYTES = 16 * 1_024;
        private static final Set<String> METADATA_FIELDS = Set.of("schemaVersion", "id", "kind", "sizeBytes",
                "digest", "createdAt", "expiresAt", "provenance");
        private static final Set<String> PROVENANCE_FIELDS = Set.of("producer", "runId", "turnId",
                "toolCallId", "operationId", "sourceDigest");
        private static final int MAX_DIRECTORY_ENTRIES = 100_000;
        private static final Set<PosixFilePermission> OWNER_ONLY =
                Set.of(PosixFilePermission.OWNER_READ, PosixFilePermission.OWNER_WRITE);
        private final Path directory;
        private final Clock clock;
        private final Duration retention;
        private final FaultInjector faults;

        FileArtifactStore(Path directory, Clock clock, Duration retention) throws IOException {
            this(directory, clock, retention, FaultInjector.NONE);
        }

        FileArtifactStore(Path directory, Clock clock, Duration retention, FaultInjector faults) throws IOException {
            this.directory = Objects.requireNonNull(directory, "directory").toAbsolutePath().normalize();
            this.clock = Objects.requireNonNull(clock, "clock");
            this.retention = Objects.requireNonNull(retention, "retention");
            this.faults = Objects.requireNonNull(faults, "faults");
            if (retention.isNegative() || retention.isZero()) {
                throw new IllegalArgumentException("Artifact retention must be positive");
            }
            Files.createDirectories(this.directory);
            deleteExpired();
        }

        @Override
        public ArtifactRef put(ArtifactKind kind, ArtifactProvenance provenance, byte[] content) throws IOException {
            Objects.requireNonNull(content, "content");
            try (ArtifactWriter writer = create(kind, provenance)) {
                writer.write(content, 0, content.length);
                return writer.finish();
            }
        }

        @Override
        public ArtifactWriter create(ArtifactKind kind, ArtifactProvenance provenance) throws IOException {
            Objects.requireNonNull(kind, "kind");
            Objects.requireNonNull(provenance, "provenance");
            String id = UUID.randomUUID().toString().replace("-", "");
            Path partial = directory.resolve("." + id + ".partial");
            FileChannel channel = FileChannel.open(partial, StandardOpenOption.CREATE_NEW, StandardOpenOption.WRITE);
            try {
                restrict(partial);
                return new ArtifactWriter(this, kind, provenance, id, partial, channel);
            } catch (IOException | RuntimeException failure) {
                try {
                    channel.close();
                } catch (IOException closeFailure) {
                    failure.addSuppressed(closeFailure);
                }
                try {
                    Files.deleteIfExists(partial);
                } catch (IOException cleanupFailure) {
                    failure.addSuppressed(cleanupFailure);
                }
                throw failure;
            }
        }

        @Override
        public ArtifactContent read(ArtifactRef ref, ArtifactRange range) throws IOException {
            ArtifactMetadata metadata = metadata(ref);
            if (range.offset() > metadata.ref().sizeBytes()
                    || range.length() > metadata.ref().sizeBytes() - range.offset()) {
                throw new ArtifactStoreException("Artifact range is out of bounds");
            }
            Path data = dataPath(ref);
            byte[] result = verifiedRange(metadata.ref(), data, range);
            return new ArtifactContent(result, range.offset(),
                    range.offset() + range.length() == metadata.ref().sizeBytes());
        }

        @Override
        public ArtifactMetadata metadata(ArtifactRef expected) throws IOException {
            ArtifactMetadata metadata = metadataById(expected.id());
            if (!metadata.ref().equals(expected)) {
                throw new ArtifactStoreException("Artifact reference does not match stored metadata");
            }
            return metadata;
        }

        ArtifactMetadata resolve(String uri) throws IOException {
            if (uri == null || !uri.matches("artifact://[a-f0-9]{32}")) {
                throw new ArtifactStoreException("Invalid artifact identity");
            }
            return metadataById(uri.substring("artifact://".length()));
        }

        private ArtifactMetadata metadataById(String id) throws IOException {
            requireId(id);
            Path metadataPath = metadataPath(id);
            if (!Files.isRegularFile(metadataPath, LinkOption.NOFOLLOW_LINKS)) {
                throw new ArtifactStoreException("Artifact metadata is missing");
            }
            ArtifactMetadata metadata = decodeMetadata(metadataPath, id);
            if (!clock.instant().isBefore(metadata.expiresAt())) {
                throw new ArtifactStoreException("Artifact has expired");
            }
            return metadata;
        }

        private static ArtifactMetadata decodeMetadata(Path metadataPath, String id) throws IOException {
            try {
                JsonNode json = CodeJson.object(readMetadata(metadataPath));
                requireFields(json, METADATA_FIELDS);
                if (requiredLong(json, "schemaVersion") != 2) {
                    throw new ArtifactStoreException("Unsupported artifact metadata schema version");
                }
                ArtifactRef actual = new ArtifactRef(CodeJson.requiredText(json, "id", 64),
                        ArtifactKind.valueOf(CodeJson.requiredText(json, "kind", 64)), requiredLong(json, "sizeBytes"),
                        CodeJson.requiredText(json, "digest", 64),
                        Instant.parse(CodeJson.requiredText(json, "createdAt", 128)));
                if (!actual.id().equals(id)) {
                    throw new ArtifactStoreException("Artifact identity does not match stored metadata");
                }
                Instant expiresAt = Instant.parse(CodeJson.requiredText(json, "expiresAt", 128));
                return new ArtifactMetadata(actual, expiresAt, Optional.of(provenance(json.get("provenance"))));
            } catch (RuntimeException invalid) {
                if (invalid instanceof ArtifactStoreException storeFailure) {
                    throw storeFailure;
                }
                throw new ArtifactStoreException("Artifact metadata is invalid", invalid);
            }
        }

        private static void requireFields(JsonNode node, Set<String> fields) {
            if (node == null || !node.isObject() || !Set.copyOf(node.propertyNames()).equals(fields)) {
                throw new ArtifactStoreException("Artifact metadata contains unknown or missing fields");
            }
        }

        Path dataPath(ArtifactRef ref) {
            requireId(ref.id());
            return directory.resolve(ref.id() + ".data");
        }

        FaultInjector faults() {
            return faults;
        }

        ArtifactRef commit(String id, ArtifactKind kind, Path partial, long size, String digest,
                ArtifactProvenance provenance) throws IOException {
            Instant createdAt = clock.instant();
            ArtifactRef ref = new ArtifactRef(id, kind, size, digest, createdAt);
            Path data = dataPath(ref);
            move(partial, data);
            restrict(data);
            Map<String, Object> metadata = new LinkedHashMap<>();
            metadata.put("schemaVersion", 2);
            metadata.put("id", id);
            metadata.put("kind", kind.name());
            metadata.put("sizeBytes", size);
            metadata.put("digest", digest);
            metadata.put("createdAt", createdAt.toString());
            metadata.put("expiresAt", createdAt.plus(retention).toString());
            metadata.put("provenance", provenance.toMap());
            Path pendingMetadata = directory.resolve("." + id + ".json.partial");
            boolean committed = false;
            try {
                Files.writeString(pendingMetadata, CodeJson.write(metadata), StandardOpenOption.CREATE_NEW,
                        StandardOpenOption.WRITE);
                restrict(pendingMetadata);
                try (FileChannel metadataChannel = FileChannel.open(pendingMetadata, StandardOpenOption.WRITE)) {
                    metadataChannel.force(true);
                }
                move(pendingMetadata, metadataPath(id));
                committed = true;
                return ref;
            } finally {
                Files.deleteIfExists(pendingMetadata);
                if (!committed) {
                    Files.deleteIfExists(data);
                }
            }
        }

        private byte[] verifiedRange(ArtifactRef ref, Path data, ArtifactRange range) throws IOException {
            if (ref.sizeBytes() > ArtifactWriter.MAX_RETAINED_BYTES) {
                throw new ArtifactStoreException("Artifact content exceeds the retained-byte limit");
            }
            BasicFileAttributes before;
            try {
                before = Files.readAttributes(data, BasicFileAttributes.class, LinkOption.NOFOLLOW_LINKS);
            } catch (NoSuchFileException missing) {
                throw new ArtifactStoreException("Artifact content is missing", missing);
            }
            if (!before.isRegularFile()) {
                throw new ArtifactStoreException("Artifact content is missing");
            }
            if (before.size() > ArtifactWriter.MAX_RETAINED_BYTES) {
                throw new ArtifactStoreException("Artifact content exceeds the retained-byte limit");
            }
            MessageDigest actual;
            try {
                actual = MessageDigest.getInstance("SHA-256");
            } catch (NoSuchAlgorithmException impossible) {
                throw new IllegalStateException("SHA-256 is unavailable", impossible);
            }
            byte[] result = new byte[range.length()];
            long size = 0;
            byte[] bytes = new byte[8_192];
            try (FileChannel channel = FileChannel.open(data, StandardOpenOption.READ, LinkOption.NOFOLLOW_LINKS)) {
                ByteBuffer buffer = ByteBuffer.wrap(bytes);
                int read;
                while ((read = channel.read(buffer)) >= 0) {
                    if (read == 0) {
                        throw new ArtifactStoreException("Artifact content made no progress while being read");
                    }
                    long end = size + read;
                    if (end > ArtifactWriter.MAX_RETAINED_BYTES) {
                        throw new ArtifactStoreException("Artifact content exceeds the retained-byte limit");
                    }
                    long overlapStart = Math.max(size, range.offset());
                    long overlapEnd = Math.min(end, range.offset() + range.length());
                    if (overlapStart < overlapEnd) {
                        System.arraycopy(bytes, (int) (overlapStart - size), result,
                                (int) (overlapStart - range.offset()), (int) (overlapEnd - overlapStart));
                    }
                    actual.update(bytes, 0, read);
                    size = end;
                    buffer.clear();
                }
            }
            BasicFileAttributes after;
            try {
                after = Files.readAttributes(data, BasicFileAttributes.class, LinkOption.NOFOLLOW_LINKS);
            } catch (NoSuchFileException missing) {
                throw new ArtifactStoreException("Artifact file changed while being read", missing);
            }
            if (!after.isRegularFile() || before.size() != after.size()
                    || !before.lastModifiedTime().equals(after.lastModifiedTime())
                    || !Objects.equals(before.fileKey(), after.fileKey())) {
                throw new ArtifactStoreException("Artifact file changed while being read");
            }
            if (size != ref.sizeBytes() || !HexFormat.of().formatHex(actual.digest()).equals(ref.digest())) {
                throw new ArtifactStoreException("Artifact digest or size does not match metadata");
            }
            return result;
        }

        private Path metadataPath(String id) {
            requireId(id);
            return directory.resolve(id + ".json");
        }

        private void deleteExpired() throws IOException {
            try (var files = Files.list(directory)) {
                var entries = files.iterator();
                int count = 0;
                while (entries.hasNext()) {
                    if (++count > MAX_DIRECTORY_ENTRIES) {
                        throw new IOException(
                                "Artifact directory exceeds the " + MAX_DIRECTORY_ENTRIES + " entry limit");
                    }
                    Path metadataFile = entries.next();
                    if (!metadataFile.getFileName().toString().matches("[a-f0-9]{32}\\.json")
                            || !Files.isRegularFile(metadataFile, LinkOption.NOFOLLOW_LINKS)) {
                        continue;
                    }
                    try {
                        String id = metadataFile.getFileName().toString().substring(0, 32);
                        ArtifactMetadata metadata = decodeMetadata(metadataFile, id);
                        if (clock.instant().isBefore(metadata.expiresAt())) {
                            continue;
                        }
                        Files.deleteIfExists(dataPath(metadata.ref()));
                        Files.deleteIfExists(metadataFile);
                    } catch (IllegalArgumentException invalidMetadata) {
                        // Unknown or corrupt sidecars remain available for host diagnosis.
                    }
                }
            }
        }

        private static String readMetadata(Path path) throws IOException {
            byte[] bytes = readRegularFile(path, MAX_METADATA_BYTES, "Artifact metadata is missing",
                    "Artifact metadata exceeds the byte limit");
            try {
                return StandardCharsets.UTF_8
                    .newDecoder()
                    .onMalformedInput(CodingErrorAction.REPORT)
                    .onUnmappableCharacter(CodingErrorAction.REPORT)
                    .decode(ByteBuffer.wrap(bytes))
                    .toString();
            } catch (CharacterCodingException invalid) {
                throw new ArtifactStoreException("Artifact metadata is not valid UTF-8", invalid);
            }
        }

        private static byte[] readRegularFile(Path path, long maximumBytes, String missingMessage,
                String oversizedMessage) throws IOException {
            BasicFileAttributes before;
            try {
                before = Files.readAttributes(path, BasicFileAttributes.class, LinkOption.NOFOLLOW_LINKS);
            } catch (NoSuchFileException missing) {
                throw new ArtifactStoreException(missingMessage, missing);
            }
            if (!before.isRegularFile()) {
                throw new ArtifactStoreException(missingMessage);
            }
            if (before.size() > maximumBytes) {
                throw new ArtifactStoreException(oversizedMessage);
            }
            byte[] result = new byte[(int) before.size()];
            try (FileChannel channel = FileChannel.open(path, StandardOpenOption.READ, LinkOption.NOFOLLOW_LINKS)) {
                ByteBuffer buffer = ByteBuffer.wrap(result);
                while (buffer.hasRemaining()) {
                    int read = channel.read(buffer);
                    if (read < 0) {
                        throw new ArtifactStoreException("Artifact file changed while being read");
                    }
                    if (read == 0) {
                        throw new ArtifactStoreException("Artifact file made no progress while being read");
                    }
                }
                if (channel.read(ByteBuffer.allocate(1)) >= 0) {
                    throw new ArtifactStoreException("Artifact file changed while being read");
                }
            }
            BasicFileAttributes after = Files.readAttributes(path, BasicFileAttributes.class, LinkOption.NOFOLLOW_LINKS);
            if (!after.isRegularFile() || before.size() != after.size()
                    || !before.lastModifiedTime().equals(after.lastModifiedTime())
                    || !Objects.equals(before.fileKey(), after.fileKey())) {
                throw new ArtifactStoreException("Artifact file changed while being read");
            }
            return result;
        }

        private static ArtifactProvenance provenance(JsonNode node) {
            if (node == null || !node.isObject()) {
                throw new ArtifactStoreException("Artifact provenance is missing");
            }
            requireFields(node, PROVENANCE_FIELDS);
            return new ArtifactProvenance(CodeJson.requiredText(node, "producer", 128),
                    CodeJson.requiredText(node, "runId", 160), CodeJson.requiredText(node, "turnId", 160),
                    CodeJson.requiredText(node, "toolCallId", 160), CodeJson.requiredText(node, "operationId", 160),
                    CodeJson.requiredText(node, "sourceDigest", 64));
        }

        private static long requiredLong(JsonNode object, String field) {
            JsonNode value = object.get(field);
            if (value == null || !value.isIntegralNumber() || !value.canConvertToLong() || value.longValue() < 0) {
                throw new IllegalArgumentException(field + " must be a non-negative integer");
            }
            return value.longValue();
        }

        private static void requireId(String id) {
            if (id == null || !id.matches("[a-f0-9]{32}")) {
                throw new IllegalArgumentException("Invalid artifact identity");
            }
        }

        private static void restrict(Path path) throws IOException {
            try {
                Files.setPosixFilePermissions(path, OWNER_ONLY);
            } catch (UnsupportedOperationException ignored) {
                // The parent directory remains host-owned on non-POSIX filesystems.
            }
        }

        private static void move(Path source, Path target) throws IOException {
            try {
                Files.move(source, target, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING);
            } catch (AtomicMoveNotSupportedException unsupported) {
                Files.move(source, target, StandardCopyOption.REPLACE_EXISTING);
            }
        }
    }

    final class ArtifactStoreException extends IllegalArgumentException {
        ArtifactStoreException(String message) {
            super(message);
        }

        ArtifactStoreException(String message, Throwable cause) {
            super(message, cause);
        }
    }
}
