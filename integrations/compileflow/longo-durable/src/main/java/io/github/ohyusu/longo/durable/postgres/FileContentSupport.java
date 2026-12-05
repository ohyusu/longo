package io.github.ohyusu.longo.durable.postgres;

import java.util.Objects;
import io.github.ohyusu.longo.api.wire.WireScalars;
import io.github.ohyusu.longo.durable.evidence.EvidenceDigests;
import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.channels.FileChannel;
import java.nio.file.*;
import java.nio.file.attribute.BasicFileAttributes;
import java.util.Arrays;
import static java.nio.file.StandardOpenOption.*;

final class FileContentSupport {
    static final int MATERIAL_LIMIT = 16 * 1024 * 1024;
    private FileContentSupport() {}
    static Path directory(Path path) throws IOException {
        Path actual = path.toAbsolutePath().normalize();
        if (!Files.isDirectory(actual, LinkOption.NOFOLLOW_LINKS) || Files.isSymbolicLink(actual))
            throw new IOException("Trusted content directory is unavailable");
        return actual.toRealPath();
    }
    static Path file(Path directory, String digest) {
        return directory.resolve(WireScalars.digest(digest, "contentRef").substring(7));
    }
    static byte[] read(Path file, int limit) throws IOException {
        BasicFileAttributes before = Files.readAttributes(file, BasicFileAttributes.class, LinkOption.NOFOLLOW_LINKS);
        if (!before.isRegularFile() || before.size() > limit)
            throw new IOException("Retained content is absent or exceeds its bound");
        byte[] bytes;
        try (var input = Files.newInputStream(file, READ, LinkOption.NOFOLLOW_LINKS)) {
            bytes = input.readNBytes(limit + 1);
        }
        BasicFileAttributes after = Files.readAttributes(file, BasicFileAttributes.class, LinkOption.NOFOLLOW_LINKS);
        if (bytes.length != before.size() || !after.isRegularFile() || before.size() != after.size()
                || !before.lastModifiedTime().equals(after.lastModifiedTime())
                || !Objects.equals(before.fileKey(), after.fileKey()))
            throw new IOException("Retained content changed while reading");
        return bytes;
    }
    static String digest(byte[] bytes) { return "sha256:" + EvidenceDigests.sha256(bytes); }
    static void persist(Path directory, String name, byte[] bytes) throws IOException {
        Path destination = directory.resolve(name);
        if (Files.exists(destination, LinkOption.NOFOLLOW_LINKS)) {
            if (!Arrays.equals(read(destination, Math.max(bytes.length, 1)), bytes))
                throw new IOException("Immutable retained content differs");
        } else {
            Path temporary = Files.createTempFile(directory, ".longo-content-", ".tmp");
            try {
                try (FileChannel channel = FileChannel.open(temporary, WRITE, TRUNCATE_EXISTING)) {
                    ByteBuffer buffer = ByteBuffer.wrap(bytes);
                    while (buffer.hasRemaining()) channel.write(buffer);
                    channel.force(true);
                }
                // Atomic replacement can only replace equal content at a digest/identity-addressed name.
                Files.move(temporary, destination, StandardCopyOption.ATOMIC_MOVE);
            } finally { Files.deleteIfExists(temporary); }
        }
        try (FileChannel channel = FileChannel.open(directory, READ)) { channel.force(true); }
    }
}
