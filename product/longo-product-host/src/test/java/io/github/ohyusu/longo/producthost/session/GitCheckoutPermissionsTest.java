package io.github.ohyusu.longo.producthost.session;

import io.github.ohyusu.longo.code.execution.GitProcessBoundary;
import java.nio.file.*;
import java.nio.file.attribute.PosixFilePermissions;
import java.time.Duration;
import java.util.*;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import static org.junit.jupiter.api.Assertions.*;

/** Real repository delivery with filesystem defaults sampled in the fixture's own directory. */
class GitCheckoutPermissionsTest {
    @TempDir Path temporary;

    @Test void deliversChangedAndNewFilesWithOrdinaryPermissionsAndPreservesUntouchedFiles() throws Exception {
        Path destination = base();
        int ordinary = mode(destination.resolve("first"));
        int executable = mode(Files.createTempFile(temporary, "executable", null,
                PosixFilePermissions.asFileAttribute(PosixFilePermissions.fromString("rwxrwxrwx"))));
        Path reviewed = reviewed(destination);
        Files.writeString(reviewed.resolve("first"), "new");
        Files.setAttribute(reviewed.resolve("first"), "unix:mode", executable);
        Path nested = Files.createDirectories(reviewed.resolve("nested/deeper")).resolve("script");
        Files.writeString(nested, "new script");
        Files.setAttribute(nested, "unix:mode", executable);
        // An existing tracked file may have permissions that differ from normal checkout defaults.
        int custom = ordinary ^ 0040;
        Files.setAttribute(destination.resolve("untouched"), "unix:mode", custom);
        commit(reviewed);
        deliver(destination, reviewed, "success");
        assertEquals("new", Files.readString(destination.resolve("first")));
        assertEquals(executable, mode(destination.resolve("first")));
        assertEquals(executable, mode(destination.resolve("nested/deeper/script")));
        assertEquals(custom, mode(destination.resolve("untouched")));
    }

    @Test void rejectsReplacementOfCustomTargetAndAdditionOfCustomReviewedFileBeforeImport() throws Exception {
        Path destination = base();
        Path reviewed = reviewed(destination);
        int ordinary = mode(destination.resolve("first"));
        int custom = ordinary ^ 0040;
        Files.writeString(reviewed.resolve("first"), "new");
        commit(reviewed);
        Files.setAttribute(destination.resolve("first"), "unix:mode", custom);
        deliver(destination, reviewed, "permissions-mismatch");
        Files.setAttribute(destination.resolve("first"), "unix:mode", ordinary);
        Path added = Files.writeString(reviewed.resolve("added"), "new");
        Files.setAttribute(added, "unix:mode", custom);
        commit(reviewed);
        deliver(destination, reviewed, "permissions-mismatch");
        assertFalse(Files.exists(destination.resolve("added")));
    }

    @Test void privateRemovalAndPublicAdditionDetectRenamesEvenWhenTheNewBlobDiffers() throws Exception {
        Path destination = base();
        Path reviewed = reviewed(destination);
        Path from = destination.resolve("first");
        int ordinary = mode(from);
        // Under 0022 this makes a 0600 source. Under 0077 restrict its owner write bit instead.
        int restrictive = (ordinary & 0044) == 0 ? ordinary & ~0200 : ordinary & ~0044;
        Files.setAttribute(from, "unix:mode", restrictive);
        Path renamed = Files.move(reviewed.resolve("first"), reviewed.resolve("renamed"));
        commit(reviewed);
        deliver(destination, reviewed, "permissions-mismatch");
        Files.writeString(renamed, "reviewed edit");
        commit(reviewed);
        deliver(destination, reviewed, "permissions-mismatch");
        Files.setAttribute(from, "unix:mode", ordinary);
        deliver(destination, reviewed, "success");
        assertEquals("reviewed edit", Files.readString(destination.resolve("renamed")));
    }

    @Test void deletingRestrictedFileAloneRemainsAnAuthorizedTreeChange() throws Exception {
        Path destination = base();
        Path reviewed = reviewed(destination);
        Path file = destination.resolve("first");
        Files.setAttribute(file, "unix:mode", mode(file) ^ 0040);
        Files.delete(reviewed.resolve("first"));
        commit(reviewed);
        deliver(destination, reviewed, "success");
        assertFalse(Files.exists(file));
    }

    private Path base() throws Exception {
        Path root = Files.createDirectory(temporary.toRealPath().resolve("destination"));
        git(root, "init", "-q", "--initial-branch=main");
        Files.writeString(root.resolve("first"), "old");
        Files.writeString(root.resolve("untouched"), "unchanged");
        commit(root);
        return root;
    }
    private Path reviewed(Path destination) throws Exception {
        Path root = Files.createDirectory(temporary.toRealPath().resolve("reviewed"));
        git(root, "init", "-q");
        git(root, "fetch", "--no-tags", destination.toString(), "refs/heads/main");
        git(root, "checkout", "-qb", "longo/task", "FETCH_HEAD");
        return root;
    }
    private static void commit(Path repository) throws Exception {
        git(repository, "add", "-A");
        git(repository, "commit", "-qm", "fixture");
    }
    private static int mode(Path file) throws Exception {
        return ((Number) Files.getAttribute(file, "unix:mode")).intValue() & 07777;
    }
    private static void git(Path directory, String... arguments) throws Exception {
        var command = new ArrayList<>(List.of("git", "-C", directory.toString(), "-c", "user.name=fixture", "-c", "user.email=fixture@example.invalid"));
        command.addAll(List.of(arguments));
        var builder = new ProcessBuilder(command);
        GitProcessBoundary.isolate(builder);
        run(builder);
    }
    private static void deliver(Path destination, Path reviewed, String scenario) throws Exception {
        String classpath = System.getProperty("surefire.test.class.path", System.getProperty("java.class.path"));
        run(new ProcessBuilder(Path.of(System.getProperty("java.home"), "bin", "java").toString(), "-cp", classpath,
                GitResourceDeliveryFixture.class.getName(), destination.toString(), reviewed.toString(), scenario));
    }
    private static void run(ProcessBuilder builder) throws Exception {
        var result = FixtureProcesses.run(builder, Duration.ofSeconds(20), 1 << 20);
        assertEquals(0, result.exitCode(), result.output());
    }
}
