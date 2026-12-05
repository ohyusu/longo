package io.github.ohyusu.longo.durable.postgres;

import io.github.ohyusu.longo.api.session.TurnRef;
import io.github.ohyusu.longo.api.wire.InternalMaterialCodec;
import io.github.ohyusu.longo.api.wire.WireScalars;
import io.github.ohyusu.longo.protocol.json.RawJsonValue;
import io.github.ohyusu.longo.protocol.json.StrictJsonReader;
import java.io.*;
import java.nio.file.*;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.HexFormat;
import java.util.Map;
import java.util.Objects;

/**
 * Deployment-owned content files named by bare SHA-256 and durable artifact ownership records.
 * The directories and writer are trusted. This is not a boundary against a malicious same-OS process.
 * @hidden
 */
public final class FileRetainedContent implements RetainedContent {
    private final Path contentDirectory, pinDirectory;
    private FileRetainedContent(Path contentDirectory, Path pinDirectory) throws IOException {
        this.contentDirectory = FileContentSupport.directory(contentDirectory);
        this.pinDirectory = FileContentSupport.directory(pinDirectory);
        if (this.contentDirectory.equals(this.pinDirectory)) throw new IllegalArgumentException("Separate pin directory required");
    }
    /**
     * Opens existing trusted content and ownership-pin directories.
     * @param contentDirectory directory containing immutable files named by their bare SHA-256 digest
     * @param pinDirectory separate directory retaining release and Turn ownership records
     * @return the file-backed retained-content owner
     * @throws IllegalStateException if the existing directories cannot be opened
     */
    public static FileRetainedContent open(Path contentDirectory, Path pinDirectory) {
        try { return new FileRetainedContent(contentDirectory, pinDirectory); }
        catch (IOException failure) { throw unavailable(failure); }
    }
    /** Imports exact original bytes, including empty artifacts; success means the content file has been durably installed. */
    @Override public String put(byte[] bytes) {
        Objects.requireNonNull(bytes);
        if (bytes.length > 1_073_741_824) throw new IllegalArgumentException("Retained import size bound");
        byte[] original = bytes.clone(); String digest = FileContentSupport.digest(original);
        try { FileContentSupport.persist(contentDirectory, digest.substring(7), original); return digest; }
        catch (IOException failure) { throw unavailable(failure); }
    }
    @Override public void retainReleaseArtifact(String digest, long verifiedLength, String releaseRef) {
        WireScalars.digest(releaseRef, "releaseRef");
        pin(digest, verifiedLength, Map.of("kind", "RELEASE", "releaseRef", releaseRef));
    }
    @Override public byte[] content(String digest, String expectedSchema) {
        Objects.requireNonNull(expectedSchema);
        try {
            byte[] bytes = FileContentSupport.read(FileContentSupport.file(contentDirectory, digest), FileContentSupport.MATERIAL_LIMIT);
            if (!FileContentSupport.digest(bytes).equals(digest)) throw new IOException("Retained content digest differs");
            if (!expectedSchema.equals("opaque-bytes/v1")) {
                RawJsonValue schema = StrictJsonReader.read(bytes, FileContentSupport.MATERIAL_LIMIT).root().members().get("schema");
                if (!(schema instanceof RawJsonValue.StringValue value) || !value.value().equals(expectedSchema))
                    throw new IOException("Retained content schema differs");
            }
            return bytes;
        } catch (IOException failure) { throw unavailable(failure); }
    }
    @Override public InputStream openArtifact(String digest) {
        Path file = FileContentSupport.file(contentDirectory, digest);
        try {
            if (!Files.isRegularFile(file, LinkOption.NOFOLLOW_LINKS)) throw new IOException("Retained artifact unavailable");
            // The consuming runtime streams and verifies the expected digest and bounded length before use.
            return Files.newInputStream(file, StandardOpenOption.READ, LinkOption.NOFOLLOW_LINKS);
        } catch (IOException failure) { throw unavailable(failure); }
    }
    @Override public void retainArtifact(String digest, long verifiedLength, TurnRef owner) {
        Objects.requireNonNull(owner);
        pin(digest, verifiedLength, Map.of("kind", "TURN", "turnRef", Map.of("scope", owner.sessionRef().scope(),
                "sessionId", owner.sessionRef().sessionId(), "turnId", owner.turnId())));
    }
    private void pin(String digest, long verifiedLength, Map<String, Object> owner) {
        WireScalars.digest(digest, "artifactRef");
        if (verifiedLength < 0) throw new IllegalArgumentException("Artifact length must be nonnegative");
        try (InputStream input = openArtifact(digest)) {
            MessageDigest hash = sha(); long length = 0; byte[] block = new byte[65536]; int count;
            while ((count = input.read(block)) != -1) {
                length = Math.addExact(length, count);
                if (length > verifiedLength) throw new IOException("Retained artifact length differs");
                hash.update(block, 0, count);
            }
            if (length != verifiedLength || !digest.equals("sha256:" + HexFormat.of().formatHex(hash.digest())))
                throw new IOException("Retained artifact content differs");
            byte[] pin = InternalMaterialCodec.encode(Map.of("schema", "cfa.artifact-pin/1", "artifactRef", digest,
                    "byteLength", Long.toString(length), "owner", owner), 16384).bytes();
            FileContentSupport.persist(pinDirectory, FileContentSupport.digest(pin).substring(7), pin);
        } catch (IOException failure) { throw unavailable(failure); }
    }
    static MessageDigest sha() {
        try { return MessageDigest.getInstance("SHA-256"); }
        catch (NoSuchAlgorithmException impossible) { throw new IllegalStateException(impossible); }
    }
    private static IllegalStateException unavailable(IOException failure) {
        return new IllegalStateException("Retained Host content is unavailable", failure);
    }
    @Override public String toString() { return "FileRetainedContent[redacted]"; }
}
