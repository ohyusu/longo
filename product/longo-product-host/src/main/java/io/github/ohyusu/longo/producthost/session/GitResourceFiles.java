package io.github.ohyusu.longo.producthost.session;

import java.io.IOException;
import java.io.InputStream;
import java.nio.ByteBuffer;
import java.nio.channels.FileChannel;
import java.nio.charset.CharacterCodingException;
import java.nio.charset.CodingErrorAction;
import java.nio.charset.StandardCharsets;
import java.nio.file.*;
import java.nio.file.attribute.BasicFileAttributes;
import java.nio.file.attribute.PosixFilePermissions;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.HexFormat;

final class GitResourceFiles {
    static final LinkOption NOFOLLOW = LinkOption.NOFOLLOW_LINKS;
    static MessageDigest sha256() { try { return MessageDigest.getInstance("SHA-256"); } catch (NoSuchAlgorithmException e) { throw new AssertionError(e); } }
    static String digest(byte[] bytes) { return HexFormat.of().formatHex(sha256().digest(bytes)); }
    static String utf8(byte[] bytes) throws IOException {
        try { return StandardCharsets.UTF_8.newDecoder().onMalformedInput(CodingErrorAction.REPORT).onUnmappableCharacter(CodingErrorAction.REPORT).decode(ByteBuffer.wrap(bytes)).toString(); }
        catch (CharacterCodingException failure) { throw new IOException("session.git-text-encoding-unsupported", failure); }
    }
    static void canonicalDirectory(Path path) throws IOException {
        WorkspaceResourcePlan.absolute(path);
        if (!Files.isDirectory(path, NOFOLLOW) || !path.toRealPath().equals(path)) throw failure("path-not-canonical-directory");
    }
    static byte[] read(Path path, int limit) throws IOException {
        if (!Files.isRegularFile(path, NOFOLLOW) || !path.toRealPath().equals(path)) throw failure("path-not-regular-file");
        try (InputStream input = Files.newInputStream(path, NOFOLLOW)) {
            byte[] bytes = input.readNBytes(Math.addExact(limit, 1));
            if (bytes.length > limit) throw failure("document-budget");
            return bytes;
        }
    }
    static boolean present(Path path) throws IOException {
        try { Files.readAttributes(path, BasicFileAttributes.class, NOFOLLOW); return true; }
        catch (NoSuchFileException absent) { return false; }
    }
    static void mkdir(Path path) throws IOException {
        canonicalDirectory(path.getParent());
        Files.createDirectory(path, PosixFilePermissions.asFileAttribute(PosixFilePermissions.fromString("rwx------")));
        forceDirectory(path.getParent());
    }
    static void writeNew(Path path, byte[] bytes) throws IOException {
        canonicalDirectory(path.getParent());
        try (FileChannel out = FileChannel.open(path, java.util.Set.of(StandardOpenOption.CREATE_NEW, StandardOpenOption.WRITE, NOFOLLOW),
                PosixFilePermissions.asFileAttribute(PosixFilePermissions.fromString("rw-------")))) {
            ByteBuffer data = ByteBuffer.wrap(bytes); while (data.hasRemaining()) out.write(data); out.force(true);
        }
        forceDirectory(path.getParent());
    }
    static void forceDirectory(Path directory) throws IOException {
        try (FileChannel channel = FileChannel.open(directory, StandardOpenOption.READ, NOFOLLOW)) { channel.force(true); }
    }
    static void forceTree(Path root) throws IOException {
        Files.walkFileTree(root, new SimpleFileVisitor<>() {
            @Override public FileVisitResult visitFile(Path file, BasicFileAttributes attrs) throws IOException {
                if (attrs.isSymbolicLink()) return FileVisitResult.CONTINUE;
                if (!attrs.isRegularFile() || ((Number) Files.getAttribute(file, "unix:nlink", NOFOLLOW)).longValue() != 1) throw failure("object-inode-shared");
                try (FileChannel channel = FileChannel.open(file, StandardOpenOption.READ, NOFOLLOW)) { channel.force(true); }
                return FileVisitResult.CONTINUE;
            }
            @Override public FileVisitResult postVisitDirectory(Path directory, IOException error) throws IOException {
                if (error != null) throw error; forceDirectory(directory); return FileVisitResult.CONTINUE;
            }
        });
    }
    static long bytes(Path root) throws IOException {
        if (!present(root)) return 0;
        final long[] size = {0};
        Files.walkFileTree(root, new SimpleFileVisitor<>() {
            @Override public FileVisitResult visitFile(Path file, BasicFileAttributes attrs) throws IOException {
                if (!attrs.isRegularFile() && !attrs.isSymbolicLink()) throw failure("unexpected-file-kind");
                size[0] = Math.addExact(size[0], attrs.size()); return FileVisitResult.CONTINUE;
            }
        });
        return size[0];
    }
    static IOException failure(String reason) { return new IOException("session.git-" + reason); }

    static final class Budget {
        final WorkspaceResourcePlan.MaterializationBudget limits;
        final long started = System.nanoTime();
        private long reserved;
        Budget(WorkspaceResourcePlan.MaterializationBudget limits) { this.limits = limits; }
        void tick() throws IOException {
            if ((System.nanoTime() - started) / 1_000_000 >= limits.attemptDeadlineMillis()) throw failure("deadline-budget");
        }
        void object(long count, long size, int type) throws IOException {
            tick();
            if (count > limits.maxObjects()) throw failure("objects-budget");
            if (size < 0 || size > limits.maxInflatedObjectBytes()) throw failure("object-bytes-budget");
            // Bound the visited/frontier metadata as well as materialized commit/tree byte arrays.
            if (count > limits.maxWorkerHeapBytes() / 1024 || (type != 3 && size > limits.maxWorkerHeapBytes() / 8)) throw failure("memory-budget");
        }
        void paths(long count, int depth) throws IOException {
            tick();
            if (count > limits.maxPaths()) throw failure("paths-budget");
            if (depth > limits.maxTreeDepth()) throw failure("tree-depth-budget");
            if (count > limits.maxWorkerHeapBytes() / 2048) throw failure("memory-budget");
        }
        void reserve(long bytes, Path volume) throws IOException {
            tick();
            reserved = Math.addExact(reserved, bytes);
            if (reserved > limits.maxPeakBytesPerResource()) throw failure("peak-bytes-budget");
            var store = Files.getFileStore(volume);
            long floor = Math.max(limits.minFreeBytes(), limits.minFreeRatio().multiply(java.math.BigDecimal.valueOf(store.getTotalSpace())).setScale(0, java.math.RoundingMode.CEILING).longValueExact());
            if (store.getUsableSpace() - bytes < floor) throw failure("volume-space-budget");
        }
        void actual(Path root) throws IOException {
            tick(); if (bytes(root) > limits.maxPeakBytesPerResource()) throw failure("peak-bytes-budget");
        }
    }
}
