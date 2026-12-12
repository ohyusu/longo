package io.github.ohyusu.longo.governance.attestation;

import java.util.Map;
import io.github.ohyusu.longo.api.identity.RunId;
import io.github.ohyusu.longo.api.identity.TurnId;
import io.github.ohyusu.longo.governance.attestation.StepAttestation;
import io.github.ohyusu.longo.governance.attestation.StepAttestor;
import io.github.ohyusu.longo.governance.attestation.StepAttestationContext;
import io.github.ohyusu.longo.governance.manifest.ApplicationManifest;
import io.github.ohyusu.longo.governance.manifest.CanonicalDigests;
import java.io.BufferedReader;
import java.io.IOException;
import java.io.Reader;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.channels.FileChannel;
import java.nio.channels.FileLock;
import java.nio.channels.OverlappingFileLockException;
import java.nio.charset.StandardCharsets;
import java.nio.file.FileAlreadyExistsException;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.nio.file.attribute.BasicFileAttributes;
import java.nio.file.attribute.FileAttribute;
import java.nio.file.attribute.PosixFilePermissions;
import java.time.Instant;
import java.time.format.DateTimeParseException;
import java.util.Base64;
import java.util.Objects;
import java.util.HashSet;
import java.util.Set;
import java.util.TreeMap;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionStage;

/**
 * Append-only, hash-chained audit persistence for governed snapshots.
 *
 * <p>The file contains identifiers, semantic digests and bounded attestation
 * metadata. Prompts, messages, tool arguments and tool results are never
 * written. Every append is forced to stable storage before the attestation
 * completes; the synchronous write is the backpressure policy rather than an
 * unbounded in-process queue.
 *
 * <p>The Host must supply an existing, durably established parent directory on
 * local storage that supports forcing both files and directories. Opening this
 * writer forces the verified file and its parent directory so both contents and
 * the directory entry are committed before any attestation can complete. Failure to confirm that
 * boundary rejects opening; forcing this directory does not establish the
 * durability of newly created ancestor directories.</p>
 *
 * <p>Schema 3 stores text fields as base64url of exact big-endian Java UTF-16
 * code units. Isolated surrogate code units remain distinct identities; charset
 * replacement and Unicode normalization are never applied.</p>
 */
public final class FileStepAttestor implements StepAttestor, AutoCloseable {
    // Persisted format identity is independent of the public product name.
    private static final String HEADER = "compileflow-agent-audit\t3\n";
    private static final byte[] HEADER_BYTES = HEADER.getBytes(StandardCharsets.UTF_8);
    private static final String GENESIS_DIGEST = "0".repeat(64);
    private static final long DEFAULT_MAX_BYTES = 1_073_741_824L;
    private static final long MAX_CONFIGURED_BYTES = 1_099_511_627_776L;
    private static final int MAX_RECORD_CHARACTERS = 131_072;
    private static final Base64.Encoder BASE64 = Base64.getUrlEncoder().withoutPadding();
    private static final Base64.Decoder BASE64_DECODER = Base64.getUrlDecoder();
    private final Path path;
    private final GovernanceSnapshotRecorder snapshots;
    // A shared semantic recorder is not proof that this medium committed a step.
    private final Set<String> committedSteps = new HashSet<>();
    private final long maxBytes;
    private final FileChannel channel;
    private final FileLock lock;
    private final Object fileKey;
    private long committedSize;
    private long sequence;
    private String previousRecordDigest = GENESIS_DIGEST;
    private boolean closed;
    private boolean poisoned;

    /**
     * Opens or verifies an audit file using the conservative 1 GiB limit.
     *
     * @param path regular non-symlink audit file path
     * @param manifest admitted application contracts
     * @throws IOException when the file cannot be exclusively opened or verified
     */
    public FileStepAttestor(Path path, ApplicationManifest manifest) throws IOException {
        this(path, new GovernanceSnapshotRecorder(manifest), DEFAULT_MAX_BYTES);
    }

    /**
     * Opens or verifies an audit file and obtains its exclusive process lock.
     *
     * @param path regular non-symlink audit file path
     * @param manifest admitted application contracts
     * @param maxBytes hard audit-file capacity including header and records
     * @throws IOException when the file cannot be exclusively opened or verified
     */
    public FileStepAttestor(Path path, ApplicationManifest manifest, long maxBytes) throws IOException {
        this(path, new GovernanceSnapshotRecorder(manifest), maxBytes);
    }

    /**
     * Opens an audit file backed by an existing in-memory snapshot recorder.
     *
     * @param path regular non-symlink audit file path
     * @param snapshots recorder receiving recovered and newly committed snapshots
     * @throws IOException when the file cannot be exclusively opened or verified
     */
    public FileStepAttestor(Path path, GovernanceSnapshotRecorder snapshots) throws IOException {
        this(path, snapshots, DEFAULT_MAX_BYTES);
    }

    /**
     * Opens an audit file with an existing recorder and explicit capacity.
     *
     * @param path regular non-symlink audit file path
     * @param snapshots recorder receiving recovered and newly committed snapshots
     * @param maxBytes hard audit-file capacity including header and records
     * @throws IOException when the file cannot be exclusively opened or verified
     */
    public FileStepAttestor(Path path, GovernanceSnapshotRecorder snapshots, long maxBytes) throws IOException {
        this.path = Objects.requireNonNull(path, "path").toAbsolutePath().normalize();
        this.snapshots = Objects.requireNonNull(snapshots, "snapshots");
        if (maxBytes < HEADER_BYTES.length || maxBytes > MAX_CONFIGURED_BYTES) {
            throw new IllegalArgumentException("maxBytes must fit the audit header and not exceed 1 TiB");
        }
        this.maxBytes = maxBytes;
        Path parent = this.path.getParent();
        if (parent == null || !Files.isDirectory(parent)) {
            throw new IOException("Audit parent directory does not exist: " + parent);
        }
        if (Files.isSymbolicLink(this.path)) {
            throw new IOException("Audit path must not be a symbolic link");
        }
        createFileIfMissing(this.path);
        if (!Files.isRegularFile(this.path, LinkOption.NOFOLLOW_LINKS)) {
            throw new IOException("Audit path is not a regular file: " + this.path);
        }
        FileChannel opened =
                FileChannel.open(this.path, StandardOpenOption.READ, StandardOpenOption.WRITE, LinkOption.NOFOLLOW_LINKS);
        FileLock acquired = null;
        try {
            try {
                acquired = opened.tryLock();
            } catch (OverlappingFileLockException locked) {
                throw new IOException("Audit file is already locked: " + this.path, locked);
            }
            if (acquired == null) {
                throw new IOException("Audit file is already locked: " + this.path);
            }
            this.channel = opened;
            this.lock = acquired;
            this.fileKey = readFileAttributes().fileKey();
            var restored = snapshots.recoveryBuffer();
            initializeAndVerify(restored);
            // Readable contents and an existing name do not prove a previous force succeeded.
            // Confirm both boundaries on every open before recovered records can be acknowledged.
            channel.force(true);
            try (FileChannel directory = FileChannel.open(parent, StandardOpenOption.READ)) {
                directory.force(true);
            }
            verifyCommittedFile();
            try {
                snapshots.mergeVerified(restored);
            } catch (IllegalStateException conflict) {
                throw new IOException("Audit identity authority is inconsistent", conflict);
            }
        } catch (IOException | RuntimeException | Error failure) {
            if (acquired != null) {
                try {
                    acquired.close();
                } catch (IOException closeFailure) {
                    failure.addSuppressed(closeFailure);
                }
            }
            try {
                opened.close();
            } catch (IOException closeFailure) {
                failure.addSuppressed(closeFailure);
            }
            throw failure;
        }
    }

    @Override
    public synchronized CompletionStage<StepAttestation> attestStep(StepAttestationContext context) {
        Objects.requireNonNull(context, "context");
        CompletionStage<StepAttestation> unavailable = unavailable();
        if (unavailable != null) {
            return unavailable;
        }
        synchronized (snapshots) {
            try {
                GovernanceSnapshotRecorder.PreparedStep prepared = snapshots.prepareStep(context);
                if (committedSteps.contains(stepEntityId(prepared))) {
                    // Replaying a semantic identity still requires this medium's committed record.
                    verifyCommittedFile();
                    return CompletableFuture.completedFuture(prepared.attestation());
                }
                return persist("step", stepEntityId(prepared), context.createdAt(), prepared.attestation(), () -> {
                    committedSteps.add(stepEntityId(prepared));
                    snapshots.commitStep(prepared);
                });
            } catch (IOException failure) {
                poisoned = true;
                return CompletableFuture.failedFuture(failure);
            } catch (RuntimeException failure) {
                return CompletableFuture.failedFuture(failure);
            }
        }
    }

    /**
     * @return normalized audit file path
     */
    public Path path() {
        return path;
    }

    /**
     * @return number of forced and hash-verified records
     */
    public synchronized long recordCount() {
        return sequence;
    }

    @Override
    public synchronized void close() {
        if (closed) {
            return;
        }
        closed = true;
        IOException failure = null;
        try {
            lock.close();
        } catch (IOException closeFailure) {
            failure = closeFailure;
        }
        try {
            channel.close();
        } catch (IOException closeFailure) {
            if (failure == null) {
                failure = closeFailure;
            } else {
                failure.addSuppressed(closeFailure);
            }
        }
        if (failure != null) {
            throw new IllegalStateException("Failed to close audit file " + path, failure);
        }
    }

    private CompletionStage<StepAttestation> persist(String entityKind, String entityId, Instant createdAt,
            StepAttestation attestation, Runnable commit) {
        try {
            append(entityKind, entityId, createdAt, attestation);
            commit.run();
            return CompletableFuture.completedFuture(attestation);
        } catch (IOException failure) {
            poisoned = true;
            return CompletableFuture.failedFuture(failure);
        } catch (RuntimeException failure) {
            return CompletableFuture.failedFuture(failure);
        }
    }

    private CompletionStage<StepAttestation> unavailable() {
        if (closed) {
            return CompletableFuture.failedFuture(new IllegalStateException("Audit attestor is closed"));
        }
        if (poisoned) {
            return CompletableFuture.failedFuture(
                    new IllegalStateException("Audit attestor is unavailable after a write failure"));
        }
        return null;
    }

    private void append(String entityKind, String entityId, Instant createdAt, StepAttestation attestation)
            throws IOException {
        verifyCommittedFile();
        long nextSequence = Math.addExact(sequence, 1L);
        String payload = String.join("\t", Long.toString(nextSequence), entityKind, encode(entityId),
                encode(attestation.kind()), attestation.digest(), encode(createdAt.toString()),
                encode(CanonicalDigests.encode(new TreeMap<>(attestation.metadata()))), previousRecordDigest);
        String recordDigest = CanonicalDigests.sha256(payload);
        String line = payload + "\t" + recordDigest + "\n";
        if (line.length() > MAX_RECORD_CHARACTERS) {
            throw new IllegalStateException("Audit record exceeds the 128 KiB character limit");
        }
        byte[] bytes = line.getBytes(StandardCharsets.UTF_8);
        long resultingSize;
        try {
            resultingSize = Math.addExact(committedSize, bytes.length);
        } catch (ArithmeticException overflow) {
            throw new IllegalStateException("Audit file size overflow", overflow);
        }
        if (resultingSize > maxBytes) {
            throw new IllegalStateException("Audit file capacity was exhausted before append");
        }
        channel.position(committedSize);
        ByteBuffer buffer = ByteBuffer.wrap(bytes);
        while (buffer.hasRemaining()) {
            channel.write(buffer);
        }
        channel.force(true);
        verifyPathIdentity();
        long actualSize = channel.size();
        if (actualSize != resultingSize) {
            throw new IOException(
                    "Audit file size changed during append: expected " + resultingSize + " bytes but found " + actualSize);
        }
        committedSize = resultingSize;
        sequence = nextSequence;
        previousRecordDigest = recordDigest;
    }

    private void initializeAndVerify(GovernanceSnapshotRecorder restored) throws IOException {
        verifyPathIdentity();
        long size = channel.size();
        if (size > maxBytes) {
            throw new IOException("Audit file already exceeds configured capacity");
        }
        if (size == 0) {
            ByteBuffer header = ByteBuffer.wrap(HEADER_BYTES);
            while (header.hasRemaining()) {
                channel.write(header);
            }
            committedSize = HEADER_BYTES.length;
            verifyCommittedFile();
            return;
        }
        try (BufferedReader reader = Files.newBufferedReader(path, StandardCharsets.UTF_8)) {
            String header = readBoundedLine(reader);
            if (!HEADER.substring(0, HEADER.length() - 1).equals(header)) {
                throw new IOException("Unsupported or corrupt audit header");
            }
            String line;
            while ((line = readBoundedLine(reader)) != null) {
                verifyRecord(line, restored);
            }
        }
        verifyPathIdentity();
        long verifiedSize = channel.size();
        if (verifiedSize != size) {
            throw new IOException("Audit file size changed while history was verified");
        }
        committedSize = verifiedSize;
        channel.position(committedSize);
    }

    private void verifyCommittedFile() throws IOException {
        verifyPathIdentity();
        long actualSize = channel.size();
        if (actualSize != committedSize) {
            throw new IOException(
                    "Audit file size changed outside the active writer: expected " + committedSize + " bytes but found " + actualSize);
        }
    }

    private void verifyPathIdentity() throws IOException {
        BasicFileAttributes attributes = readFileAttributes();
        if (!attributes.isRegularFile()) {
            throw new IOException("Audit path is no longer a regular file: " + path);
        }
        Object currentFileKey = attributes.fileKey();
        if (fileKey != null && !fileKey.equals(currentFileKey)) {
            throw new IOException("Audit path was replaced while the writer was open: " + path);
        }
    }

    private BasicFileAttributes readFileAttributes() throws IOException {
        try {
            return Files.readAttributes(path, BasicFileAttributes.class, LinkOption.NOFOLLOW_LINKS);
        } catch (IOException failure) {
            throw new IOException("Audit path is unavailable while the writer is open: " + path, failure);
        }
    }

    // Version 1 canonical metadata is a fixed string map of digests and generation.
    // Check the canonical encoding again, including lengths, order and uniqueness.
    private static Map<String, String> decodeMetadata(String encoded) {
        var result = new TreeMap<String, String>();
        var field = java.util.regex.Pattern.compile("[0-9]+:([a-zA-Z]+)=[0-9]+:s:[0-9]+:([a-f0-9]+)\n")
                .matcher(encoded);
        while (field.find()) {
            result.put(field.group(1), field.group(2));
        }
        if (!result.keySet().equals(Set.of("manifestDigest", "agentContractDigest", "harnessStepDigest",
                "runtimeGeneration")) || !CanonicalDigests.encode(result).equals(encoded)
                || Long.parseLong(result.get("runtimeGeneration")) < 1) {
            throw new IllegalArgumentException("Invalid Step attestation metadata");
        }
        for (String key : Set.of("manifestDigest", "agentContractDigest", "harnessStepDigest")) {
            CanonicalDigests.requireSha256(result.get(key), key);
        }
        return Map.copyOf(result);
    }

    private void verifyRecord(String line, GovernanceSnapshotRecorder restored) throws IOException {
        String[] fields = line.split("\t", -1);
        if (fields.length != 9) {
            throw new IOException("Audit record has an invalid field count");
        }
        long foundSequence;
        try {
            foundSequence = Long.parseLong(fields[0]);
        } catch (NumberFormatException invalid) {
            throw new IOException("Audit sequence is invalid", invalid);
        }
        if (foundSequence != sequence + 1L) {
            throw new IOException("Audit sequence is not contiguous");
        }
        if (!fields[1].equals("step")) {
            throw new IOException("Audit entity kind is invalid");
        }
        String entityId = requireDecodedText(fields[2], "entity ID");
        String attestationKind = requireDecodedText(fields[3], "attestation kind");
        requireDigest(fields[4], "attestation digest");
        String timestamp = requireDecodedText(fields[5], "createdAt");
        try {
            Instant.parse(timestamp);
        } catch (DateTimeParseException invalid) {
            throw new IOException("Audit createdAt is invalid", invalid);
        }
        String metadata = requireDecodedText(fields[6], "metadata");
        if (!previousRecordDigest.equals(fields[7])) {
            throw new IOException("Audit hash chain is broken");
        }
        requireDigest(fields[8], "record digest");
        String payload =
                String.join("\t", fields[0], fields[1], fields[2], fields[3], fields[4], fields[5], fields[6], fields[7]);
        String expected = CanonicalDigests.sha256(payload);
        if (!expected.equals(fields[8])) {
            throw new IOException("Audit record digest does not match content");
        }
        StepAuditIdentity identity = parseStepEntityId(entityId);
        try {
            restored.restoreStep(identity.runId(), identity.turnId(), identity.runIdentity(),
                    new StepAttestation(attestationKind, fields[4], decodeMetadata(metadata)));
        } catch (RuntimeException conflict) {
            throw new IOException("Audit identity authority is inconsistent", conflict);
        }
        committedSteps.add(entityId);
        sequence = foundSequence;
        previousRecordDigest = fields[8];
    }

    private static String stepEntityId(GovernanceSnapshotRecorder.PreparedStep prepared) {
        return lengthPrefixed(prepared.runId().value()) + lengthPrefixed(prepared.turnId().value())
                + prepared.runIdentity();
    }

    private static String lengthPrefixed(String value) {
        return value.length() + ":" + value;
    }

    private static StepAuditIdentity parseStepEntityId(String value) throws IOException {
        ParsedText run = parseLengthPrefixed(value, 0, "Run ID");
        ParsedText turn = parseLengthPrefixed(value, run.nextOffset(), "Turn ID");
        String runIdentity = value.substring(turn.nextOffset());
        try {
            CanonicalDigests.requireSha256(runIdentity, "runIdentity");
            return new StepAuditIdentity(RunId.of(run.value()), TurnId.of(turn.value()), runIdentity);
        } catch (RuntimeException invalid) {
            throw new IOException("Audit Step identity is invalid", invalid);
        }
    }

    private static ParsedText parseLengthPrefixed(String source, int offset, String name) throws IOException {
        int delimiter = source.indexOf(':', offset);
        if (delimiter <= offset || delimiter - offset > 3) {
            throw new IOException("Audit " + name + " length is invalid");
        }
        int length;
        try {
            length = Integer.parseInt(source.substring(offset, delimiter));
        } catch (NumberFormatException invalid) {
            throw new IOException("Audit " + name + " length is invalid", invalid);
        }
        if (length < 1 || length > 160) {
            throw new IOException("Audit " + name + " length is out of bounds");
        }
        int start = delimiter + 1;
        int end;
        try {
            end = Math.addExact(start, length);
        } catch (ArithmeticException overflow) {
            throw new IOException("Audit " + name + " length overflow", overflow);
        }
        if (end > source.length()) {
            throw new IOException("Audit " + name + " is truncated");
        }
        return new ParsedText(source.substring(start, end), end);
    }

    private static String readBoundedLine(Reader reader) throws IOException {
        StringBuilder line = new StringBuilder();
        while (true) {
            int next = reader.read();
            if (next == -1) {
                if (line.isEmpty()) {
                    return null;
                }
                throw new IOException("Audit file ends with a partial record");
            }
            if (next == '\n') {
                return line.toString();
            }
            if (next == '\r') {
                throw new IOException("Audit file contains a non-canonical line ending");
            }
            if (line.length() >= MAX_RECORD_CHARACTERS) {
                throw new IOException("Audit record exceeds the read limit");
            }
            line.append((char) next);
        }
    }

    private static String encode(String value) {
        ByteBuffer bytes = ByteBuffer.allocate(Math.multiplyExact(value.length(), Character.BYTES))
                .order(ByteOrder.BIG_ENDIAN);
        for (int index = 0; index < value.length(); index++) {
            bytes.putChar(value.charAt(index));
        }
        return BASE64.encodeToString(bytes.array());
    }

    private static String requireDecodedText(String encoded, String name) throws IOException {
        byte[] bytes;
        try {
            bytes = BASE64_DECODER.decode(encoded);
        } catch (IllegalArgumentException invalid) {
            throw new IOException("Audit " + name + " is not valid base64url", invalid);
        }
        if (!BASE64.encodeToString(bytes).equals(encoded)) {
            throw new IOException("Audit " + name + " is not canonical base64url");
        }
        if (bytes.length % Character.BYTES != 0) {
            throw new IOException("Audit " + name + " has an incomplete UTF-16 code unit");
        }
        String value = ByteBuffer.wrap(bytes).order(ByteOrder.BIG_ENDIAN).asCharBuffer().toString();
        if (value.isBlank()) {
            throw new IOException("Audit " + name + " must not be blank");
        }
        return value;
    }

    private record ParsedText(String value, int nextOffset) {}

    private record StepAuditIdentity(RunId runId, TurnId turnId, String runIdentity) {}

    private static void requireDigest(String digest, String name) throws IOException {
        if (!digest.matches("[0-9a-f]{64}")) {
            throw new IOException("Audit " + name + " is not SHA-256");
        }
    }

    private static void createFileIfMissing(Path path) throws IOException {
        if (Files.exists(path, LinkOption.NOFOLLOW_LINKS)) {
            return;
        }
        FileAttribute<?> permissions =
                PosixFilePermissions.asFileAttribute(PosixFilePermissions.fromString("rw-------"));
        try {
            Files.createFile(path, permissions);
        } catch (UnsupportedOperationException unsupported) {
            try {
                Files.createFile(path);
            } catch (FileAlreadyExistsException raced) {
                rejectRacedSymbolicLink(path, raced);
            }
        } catch (FileAlreadyExistsException raced) {
            rejectRacedSymbolicLink(path, raced);
        }
    }

    private static void rejectRacedSymbolicLink(Path path, FileAlreadyExistsException raced) throws IOException {
        if (Files.isSymbolicLink(path)) {
            throw new IOException("Audit path became a symbolic link", raced);
        }
    }
}
