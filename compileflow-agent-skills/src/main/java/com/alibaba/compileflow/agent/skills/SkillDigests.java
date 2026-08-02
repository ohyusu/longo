package com.alibaba.compileflow.agent.skills;

import java.io.IOException;
import java.io.InputStream;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.Comparator;
import java.util.HexFormat;
import java.util.List;
import java.util.concurrent.atomic.AtomicLong;

/** Deterministic digest of paths and bytes in a symlink-free skill package. */
final class SkillDigests {

    private SkillDigests() {
    }

    static String packageDigest(
            Path root, SkillLoaderOptions options) {
        try {
            List<Path> paths;
            try (var stream = Files.walk(root)) {
                paths = stream
                        .filter(path -> !path.equals(root))
                        .sorted(Comparator.comparing(path ->
                                root.relativize(path).toString()))
                        .toList();
            }
            if (paths.size() > options.maxPackageFiles()) {
                throw new SkillLoadException(
                        "skill.package-too-many-files",
                        "Skill package exceeds file limit");
            }
            MessageDigest digest = MessageDigest.getInstance("SHA-256");
            AtomicLong total = new AtomicLong();
            for (Path path : paths) {
                if (Files.isSymbolicLink(path)) {
                    throw new SkillLoadException(
                            "skill.symlink-rejected",
                            "Symbolic links are not allowed in skill packages: "
                                    + root.relativize(path));
                }
                if (Files.isDirectory(path)) {
                    continue;
                }
                if (!Files.isRegularFile(path)) {
                    throw new SkillLoadException(
                            "skill.special-file-rejected",
                            "Only regular files are allowed in skill packages: "
                                    + root.relativize(path));
                }
                String relative = root.relativize(path).toString()
                        .replace(path.getFileSystem().getSeparator(), "/");
                byte[] relativeBytes = relative.getBytes(StandardCharsets.UTF_8);
                updateLength(digest, relativeBytes.length);
                digest.update(relativeBytes);
                long size = Files.size(path);
                long packageBytes = total.addAndGet(size);
                if (packageBytes > options.maxPackageBytes()) {
                    throw new SkillLoadException(
                            "skill.package-too-large",
                            "Skill package exceeds byte limit");
                }
                updateLength(digest, size);
                try (InputStream input = Files.newInputStream(path)) {
                    byte[] buffer = new byte[16_384];
                    int read;
                    while ((read = input.read(buffer)) >= 0) {
                        digest.update(buffer, 0, read);
                    }
                }
            }
            return HexFormat.of().formatHex(digest.digest());
        } catch (SkillLoadException known) {
            throw known;
        } catch (IOException io) {
            throw new SkillLoadException(
                    "skill.package-read-failed",
                    "Could not read skill package: " + root,
                    io);
        } catch (NoSuchAlgorithmException impossible) {
            throw new IllegalStateException(
                    "SHA-256 is required by Java", impossible);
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
            throw new IllegalStateException(
                    "SHA-256 is required by Java", impossible);
        }
    }

    private static void updateLength(MessageDigest digest, long length) {
        digest.update(ByteBuffer.allocate(Long.BYTES).putLong(length).array());
    }
}
