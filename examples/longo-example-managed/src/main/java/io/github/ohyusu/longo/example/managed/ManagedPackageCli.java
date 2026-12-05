package io.github.ohyusu.longo.example.managed;

import io.github.ohyusu.longo.service.application.storage.ManagedFiles;
import io.github.ohyusu.longo.service.application.release.OrderedRuntimeArtifacts;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.*;
import java.util.*;

/**
 * Build-time package inspection only. Never prepares a Release or grants runtime qualification.
 */
public final class ManagedPackageCli {
    private ManagedPackageCli() {
    }

    public static void main(String[] arguments) {
        try {
            if (arguments.length != 1) {
                throw new IllegalArgumentException();
            }
            prepare(Path.of(arguments[0]));
            System.out.println("Runtime classpath prepared");
        } catch (Exception failure) {
            System.err.println("Runtime package preparation failed");
            System.exit(1);
        }
    }

    static void prepare(Path packageDirectory) throws IOException {
        Path root = ManagedFiles.directory(packageDirectory);
        Path lib = ManagedFiles.directory(root.resolve("lib"));
        var paths = new ArrayList<Path>();
        try (var entries = Files.newDirectoryStream(lib)) {
            for (Path entry : entries) {
                if (paths.size() >= 512 || !entry
                    .getFileName()
                    .toString()
                    .matches("[A-Za-z0-9][A-Za-z0-9._+-]*\\.jar")) {
                    throw new IOException("Runtime lib requires a bounded set of named JARs");
                }
                paths.add(entry);
            }
        }
        paths.sort(Comparator.comparing(path -> path.getFileName().toString()));
        OrderedRuntimeArtifacts.inspect(paths);
        var list = new StringBuilder();
        for (Path path : paths) {
            list.append("lib/").append(path.getFileName()).append('\n');
        }
        ManagedFiles.writeNew(root.resolve("classpath.list"), list.toString().getBytes(StandardCharsets.UTF_8));
        ManagedFiles.forceDirectory(root);
    }
}
