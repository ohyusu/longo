package com.alibaba.compileflow.agent.governance;

import com.alibaba.compileflow.agent.api.attestation.RunAttestationContext;
import com.alibaba.compileflow.agent.api.attestation.RuntimeAttestation;
import com.alibaba.compileflow.agent.api.attestation.RuntimeAttestor;
import com.alibaba.compileflow.agent.api.attestation.TurnAttestationContext;

import java.io.BufferedReader;
import java.io.IOException;
import java.io.Reader;
import java.nio.ByteBuffer;
import java.nio.channels.FileChannel;
import java.nio.channels.FileLock;
import java.nio.channels.OverlappingFileLockException;
import java.nio.charset.CharacterCodingException;
import java.nio.charset.CodingErrorAction;
import java.nio.charset.StandardCharsets;
import java.nio.file.FileAlreadyExistsException;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.nio.file.attribute.FileAttribute;
import java.nio.file.attribute.PosixFilePermissions;
import java.time.Instant;
import java.time.format.DateTimeParseException;
import java.util.Base64;
import java.util.Objects;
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
 */
public final class FileRuntimeAttestor
        implements RuntimeAttestor, AutoCloseable {

    private static final String HEADER = "compileflow-agent-audit\t1\n";
    private static final String GENESIS_DIGEST = "0".repeat(64);
    private static final long DEFAULT_MAX_BYTES = 1_073_741_824L;
    private static final long MAX_CONFIGURED_BYTES = 1_099_511_627_776L;
    private static final int MAX_RECORD_CHARACTERS = 131_072;
    private static final Base64.Encoder BASE64 =
            Base64.getUrlEncoder().withoutPadding();
    private static final Base64.Decoder BASE64_DECODER =
            Base64.getUrlDecoder();

    private final Path path;
    private final GovernanceSnapshotRecorder snapshots;
    private final long maxBytes;
    private final FileChannel channel;
    private final FileLock lock;
    private long sequence;
    private String previousRecordDigest = GENESIS_DIGEST;
    private boolean closed;
    private boolean poisoned;

    public FileRuntimeAttestor(
            Path path, GovernanceSnapshotRecorder snapshots) throws IOException {
        this(path, snapshots, DEFAULT_MAX_BYTES);
    }

    public FileRuntimeAttestor(
            Path path,
            GovernanceSnapshotRecorder snapshots,
            long maxBytes) throws IOException {
        this.path = Objects.requireNonNull(path, "path")
                .toAbsolutePath().normalize();
        this.snapshots = Objects.requireNonNull(snapshots, "snapshots");
        if (maxBytes < HEADER.length()
                || maxBytes > MAX_CONFIGURED_BYTES) {
            throw new IllegalArgumentException(
                    "maxBytes must fit the audit header and not exceed 1 TiB");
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
        FileChannel opened = FileChannel.open(
                this.path,
                StandardOpenOption.READ,
                StandardOpenOption.WRITE,
                LinkOption.NOFOLLOW_LINKS);
        FileLock acquired = null;
        try {
            try {
                acquired = opened.tryLock();
            } catch (OverlappingFileLockException locked) {
                throw new IOException(
                        "Audit file is already locked: " + this.path, locked);
            }
            if (acquired == null) {
                throw new IOException(
                        "Audit file is already locked: " + this.path);
            }
            this.channel = opened;
            this.lock = acquired;
            initializeAndVerify();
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
    public synchronized CompletionStage<RuntimeAttestation> attestRun(
            RunAttestationContext context) {
        Objects.requireNonNull(context, "context");
        CompletionStage<RuntimeAttestation> unavailable = unavailable();
        if (unavailable != null) {
            return unavailable;
        }
        synchronized (snapshots) {
            try {
                GovernanceSnapshotRecorder.PreparedRun prepared =
                        snapshots.prepareRun(context);
                return persist(
                        "run",
                        context.runId().value(),
                        context.createdAt(),
                        prepared.attestation(),
                        () -> snapshots.commitRun(prepared));
            } catch (RuntimeException failure) {
                return CompletableFuture.failedFuture(failure);
            }
        }
    }

    @Override
    public synchronized CompletionStage<RuntimeAttestation> attestTurn(
            TurnAttestationContext context) {
        Objects.requireNonNull(context, "context");
        CompletionStage<RuntimeAttestation> unavailable = unavailable();
        if (unavailable != null) {
            return unavailable;
        }
        synchronized (snapshots) {
            try {
                GovernanceSnapshotRecorder.PreparedTurn prepared =
                        snapshots.prepareTurn(context);
                return persist(
                        "turn",
                        context.turnId().value(),
                        context.createdAt(),
                        prepared.attestation(),
                        () -> snapshots.commitTurn(prepared));
            } catch (RuntimeException failure) {
                return CompletableFuture.failedFuture(failure);
            }
        }
    }

    public Path path() {
        return path;
    }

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
            throw new IllegalStateException(
                    "Failed to close audit file " + path, failure);
        }
    }

    private CompletionStage<RuntimeAttestation> persist(
            String entityKind,
            String entityId,
            Instant createdAt,
            RuntimeAttestation attestation,
            Runnable commit) {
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

    private CompletionStage<RuntimeAttestation> unavailable() {
        if (closed) {
            return CompletableFuture.failedFuture(
                    new IllegalStateException("Audit attestor is closed"));
        }
        if (poisoned) {
            return CompletableFuture.failedFuture(
                    new IllegalStateException(
                            "Audit attestor is unavailable after a write failure"));
        }
        return null;
    }

    private void append(
            String entityKind,
            String entityId,
            Instant createdAt,
            RuntimeAttestation attestation) throws IOException {
        long nextSequence = Math.addExact(sequence, 1L);
        String payload = String.join("\t",
                Long.toString(nextSequence),
                entityKind,
                encode(entityId),
                encode(attestation.kind()),
                attestation.digest(),
                encode(createdAt.toString()),
                encode(CanonicalDigests.encode(
                        new TreeMap<>(attestation.metadata()))),
                previousRecordDigest);
        String recordDigest = CanonicalDigests.sha256(payload);
        String line = payload + "\t" + recordDigest + "\n";
        if (line.length() > MAX_RECORD_CHARACTERS) {
            throw new IllegalStateException(
                    "Audit record exceeds the 128 KiB character limit");
        }
        byte[] bytes = line.getBytes(StandardCharsets.UTF_8);
        long currentSize = channel.size();
        long resultingSize;
        try {
            resultingSize = Math.addExact(currentSize, bytes.length);
        } catch (ArithmeticException overflow) {
            throw new IllegalStateException("Audit file size overflow", overflow);
        }
        if (resultingSize > maxBytes) {
            throw new IllegalStateException(
                    "Audit file capacity was exhausted before append");
        }
        channel.position(currentSize);
        ByteBuffer buffer = ByteBuffer.wrap(bytes);
        while (buffer.hasRemaining()) {
            channel.write(buffer);
        }
        channel.force(true);
        sequence = nextSequence;
        previousRecordDigest = recordDigest;
    }

    private void initializeAndVerify() throws IOException {
        long size = channel.size();
        if (size > maxBytes) {
            throw new IOException("Audit file already exceeds configured capacity");
        }
        if (size == 0) {
            ByteBuffer header = ByteBuffer.wrap(
                    HEADER.getBytes(StandardCharsets.UTF_8));
            while (header.hasRemaining()) {
                channel.write(header);
            }
            channel.force(true);
            return;
        }
        try (BufferedReader reader = Files.newBufferedReader(
                path, StandardCharsets.UTF_8)) {
            String header = readBoundedLine(reader);
            if (!HEADER.substring(0, HEADER.length() - 1).equals(header)) {
                throw new IOException("Unsupported or corrupt audit header");
            }
            String line;
            while ((line = readBoundedLine(reader)) != null) {
                verifyRecord(line);
            }
        }
        channel.position(channel.size());
    }

    private void verifyRecord(String line) throws IOException {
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
        if (!(fields[1].equals("run") || fields[1].equals("turn"))) {
            throw new IOException("Audit entity kind is invalid");
        }
        requireDecodedText(fields[2], "entity ID");
        requireDecodedText(fields[3], "attestation kind");
        requireDigest(fields[4], "attestation digest");
        String timestamp = requireDecodedText(fields[5], "createdAt");
        try {
            Instant.parse(timestamp);
        } catch (DateTimeParseException invalid) {
            throw new IOException("Audit createdAt is invalid", invalid);
        }
        requireDecodedText(fields[6], "metadata");
        if (!previousRecordDigest.equals(fields[7])) {
            throw new IOException("Audit hash chain is broken");
        }
        requireDigest(fields[8], "record digest");
        String payload = String.join("\t",
                fields[0], fields[1], fields[2], fields[3], fields[4],
                fields[5], fields[6], fields[7]);
        String expected = CanonicalDigests.sha256(payload);
        if (!expected.equals(fields[8])) {
            throw new IOException("Audit record digest does not match content");
        }
        sequence = foundSequence;
        previousRecordDigest = fields[8];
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
        return BASE64.encodeToString(value.getBytes(StandardCharsets.UTF_8));
    }

    private static String requireDecodedText(
            String encoded, String name) throws IOException {
        byte[] bytes;
        try {
            bytes = BASE64_DECODER.decode(encoded);
        } catch (IllegalArgumentException invalid) {
            throw new IOException("Audit " + name + " is not valid base64url", invalid);
        }
        try {
            String value = StandardCharsets.UTF_8.newDecoder()
                    .onMalformedInput(CodingErrorAction.REPORT)
                    .onUnmappableCharacter(CodingErrorAction.REPORT)
                    .decode(ByteBuffer.wrap(bytes))
                    .toString();
            if (value.isBlank()) {
                throw new IOException("Audit " + name + " must not be blank");
            }
            return value;
        } catch (CharacterCodingException invalid) {
            throw new IOException("Audit " + name + " is not UTF-8", invalid);
        }
    }

    private static void requireDigest(
            String digest, String name) throws IOException {
        if (!digest.matches("[0-9a-f]{64}")) {
            throw new IOException("Audit " + name + " is not SHA-256");
        }
    }

    private static void createFileIfMissing(Path path) throws IOException {
        if (Files.exists(path, LinkOption.NOFOLLOW_LINKS)) {
            return;
        }
        FileAttribute<?> permissions = PosixFilePermissions.asFileAttribute(
                PosixFilePermissions.fromString("rw-------"));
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

    private static void rejectRacedSymbolicLink(
            Path path, FileAlreadyExistsException raced) throws IOException {
        if (Files.isSymbolicLink(path)) {
            throw new IOException(
                    "Audit path became a symbolic link", raced);
        }
    }
}
