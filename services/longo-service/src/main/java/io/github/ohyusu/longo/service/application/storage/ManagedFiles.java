package io.github.ohyusu.longo.service.application.storage;

import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.channels.FileChannel;
import java.nio.file.*;
import java.nio.file.attribute.BasicFileAttributes;
import java.util.Objects;

/**
 * Bounded I/O for deployment-owned local files; no same-OS attacker isolation is claimed.
 * @hidden
 */
public final class ManagedFiles {
    private ManagedFiles() {
    }

    public static Path directory(Path input) throws IOException {
        Path value = input.toAbsolutePath().normalize();
        if (!Files.isDirectory(value, LinkOption.NOFOLLOW_LINKS) || Files.isSymbolicLink(value)) {
            throw new IOException("Expected an existing deployment directory");
        }
        return value.toRealPath();
    }

    public static byte[] read(Path path, long maximum) throws IOException {
        if (maximum < 0 || maximum > Integer.MAX_VALUE - 1L) {
            throw new IllegalArgumentException("File bound");
        }
        var before = Files.readAttributes(path, BasicFileAttributes.class, LinkOption.NOFOLLOW_LINKS);
        if (!before.isRegularFile() || before.size() > maximum) {
            throw new IOException("Required file is absent or exceeds its bound");
        }
        byte[] bytes;
        try (var input = Files.newInputStream(path, StandardOpenOption.READ, LinkOption.NOFOLLOW_LINKS)) {
            bytes = input.readNBytes(Math.toIntExact(maximum + 1));
        }
        var after = Files.readAttributes(path, BasicFileAttributes.class, LinkOption.NOFOLLOW_LINKS);
        if (!after.isRegularFile() || bytes.length != before.size() || after.size() != before.size()
                || !before.lastModifiedTime().equals(after.lastModifiedTime())
                || !Objects.equals(before.fileKey(), after.fileKey())) {
            throw new IOException("Required file changed while reading");
        }
        return bytes;
    }

    public static void writeNew(Path path, byte[] bytes) throws IOException {
        try (var channel =
                FileChannel.open(path, StandardOpenOption.CREATE_NEW, StandardOpenOption.WRITE,
                        LinkOption.NOFOLLOW_LINKS)) {
            var buffer = ByteBuffer.wrap(bytes);
            while (buffer.hasRemaining()) {
                channel.write(buffer);
            }
            channel.force(true);
        }
    }

    public static void forceDirectory(Path directory) throws IOException {
        try (var channel = FileChannel.open(directory, StandardOpenOption.READ)) {
            channel.force(true);
        }
    }
}
