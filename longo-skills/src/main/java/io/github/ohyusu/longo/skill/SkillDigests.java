package io.github.ohyusu.longo.skill;

import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.channels.SeekableByteChannel;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.nio.file.attribute.BasicFileAttributes;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.Comparator;
import java.util.HexFormat;
import java.util.List;
import java.util.Objects;

/**
 * Deterministic digest of paths and bytes in a symlink-free skill package.
 */
final class SkillDigests {
    private SkillDigests() {
    }

    static String packageDigest(Path root, SkillLoaderOptions options) {
        try {
            List<Path> paths;
            try (var stream = Files.walk(root)) {
                paths = stream
                    .filter(path -> !path.equals(root))
                    .limit((long) options.maxPackageFiles() + 1L)
                    .sorted(Comparator.comparing(path -> relativePath(root, path)))
                    .toList();
            }
            if (paths.size() > options.maxPackageFiles()) {
                throw new SkillLoadException("skill.package-too-many-files",
                        "Skill package exceeds filesystem entry limit");
            }
            MessageDigest digest = MessageDigest.getInstance("SHA-256");
            long total = 0;
            for (Path path : paths) {
                if (Files.isSymbolicLink(path)) {
                    throw new SkillLoadException("skill.symlink-rejected",
                            "Symbolic links are not allowed in skill packages: " + root.relativize(path));
                }
                if (Files.isDirectory(path, LinkOption.NOFOLLOW_LINKS)) {
                    continue;
                }
                if (!Files.isRegularFile(path, LinkOption.NOFOLLOW_LINKS)) {
                    throw new SkillLoadException("skill.special-file-rejected",
                            "Only regular files are allowed in skill packages: " + root.relativize(path));
                }
                String relative = relativePath(root, path);
                byte[] relativeBytes = relative.getBytes(StandardCharsets.UTF_8);
                updateLength(digest, relativeBytes.length);
                digest.update(relativeBytes);
                BasicFileAttributes before =
                        Files.readAttributes(path, BasicFileAttributes.class, LinkOption.NOFOLLOW_LINKS);
                try (SeekableByteChannel input =
                        Files.newByteChannel(path, StandardOpenOption.READ, LinkOption.NOFOLLOW_LINKS)) {
                    long size = input.size();
                    if (size > options.maxPackageBytes() - total) {
                        throw new SkillLoadException("skill.package-too-large", "Skill package exceeds byte limit");
                    }
                    updateLength(digest, size);
                    ByteBuffer buffer = ByteBuffer.allocate(16_384);
                    long readBytes = 0;
                    int read;
                    while ((read = input.read(buffer)) >= 0) {
                        if (read == 0) {
                            continue;
                        }
                        readBytes += read;
                        if (readBytes > size || readBytes > options.maxPackageBytes() - total) {
                            throw new SkillLoadException("skill.package-changed",
                                    "Skill file changed while being hashed: " + relative);
                        }
                        buffer.flip();
                        digest.update(buffer);
                        buffer.clear();
                    }
                    BasicFileAttributes after =
                            Files.readAttributes(path, BasicFileAttributes.class, LinkOption.NOFOLLOW_LINKS);
                    if (readBytes != size || input.size() != size || !sameFile(before, after)) {
                        throw new SkillLoadException("skill.package-changed",
                                "Skill file changed while being hashed: " + relative);
                    }
                    total += size;
                }
            }
            return HexFormat.of().formatHex(digest.digest());
        } catch (IOException io) {
            throw new SkillLoadException("skill.package-read-failed", "Could not read skill package: " + root, io);
        } catch (NoSuchAlgorithmException impossible) {
            throw new IllegalStateException("SHA-256 is required by Java", impossible);
        }
    }

    static String strings(List<String> values) {
        try {
            MessageDigest digest = MessageDigest.getInstance("SHA-256");
            for (String value : values) {
                byte[] bytes = value.getBytes(StandardCharsets.UTF_8);
                updateLength(digest, bytes.length);
                digest.update(bytes);
            }
            return HexFormat.of().formatHex(digest.digest());
        } catch (NoSuchAlgorithmException impossible) {
            throw new IllegalStateException("SHA-256 is required by Java", impossible);
        }
    }

    private static String relativePath(Path root, Path path) {
        return root.relativize(path).toString().replace(path.getFileSystem().getSeparator(), "/");
    }

    private static void updateLength(MessageDigest digest, long length) {
        digest.update(ByteBuffer.allocate(Long.BYTES).putLong(length).array());
    }

    private static boolean sameFile(BasicFileAttributes before, BasicFileAttributes after) {
        return before.isRegularFile() && after.isRegularFile() && before.size() == after.size()
                && before.lastModifiedTime().equals(after.lastModifiedTime())
                && Objects.equals(before.fileKey(), after.fileKey());
    }
}
