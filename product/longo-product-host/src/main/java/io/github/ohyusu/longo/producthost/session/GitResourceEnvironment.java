package io.github.ohyusu.longo.producthost.session;

import java.io.File;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.nio.file.Path;
import java.util.Set;
import java.util.concurrent.TimeUnit;
import org.eclipse.jgit.dircache.DirCacheCheckout;
import org.eclipse.jgit.lib.Config;
import org.eclipse.jgit.lib.Repository;
import org.eclipse.jgit.lib.StoredConfig;
import org.eclipse.jgit.storage.file.FileBasedConfig;
import org.eclipse.jgit.util.FS;
import org.eclipse.jgit.util.FS_POSIX;
import org.eclipse.jgit.util.ProcessResult;
import org.eclipse.jgit.util.SystemReader;

/** Installed only in the dedicated worker JVM, before any repository is opened. */
final class GitResourceEnvironment {
    private static SafeFs fs;

    static synchronized SafeFs install() {
        if (fs != null) return fs;
        String os = System.getProperty("os.name");
        if (!os.equals("Mac OS X") && !os.equals("Linux")) throw new IllegalStateException("session.git-platform-unsupported");
        Path controlledHome = Path.of(System.getProperty("java.home")).toAbsolutePath().normalize();
        SystemReader.setInstance(new SafeSystemReader(controlledHome));
        // FS.DETECTED also participates in static FileStoreAttributes calls.
        FS.DETECTED.setGitSystemConfig(null).setUserHome(controlledHome.toFile());
        if (FS.DETECTED instanceof FS_POSIX posix) posix.setUmask(0077);
        else throw new IllegalStateException("session.git-filesystem-unsupported");
        fs = new SafeFs(controlledHome);
        return fs;
    }

    static final class WorkerConfig extends StoredConfig {
        @Override public void load() {}
        @Override public void save() {}
        @Override public long getTimeUnit(String section, String subsection, String name, long fallback, TimeUnit unit) {
            return fixed(section, name) ? unit.convert(2, TimeUnit.SECONDS) : super.getTimeUnit(section, subsection, name, fallback, unit);
        }
        @Override public Long getTimeUnit(String section, String subsection, String name, TimeUnit unit) {
            return fixed(section, name) ? unit.convert(2, TimeUnit.SECONDS) : super.getTimeUnit(section, subsection, name, unit);
        }
        private static boolean fixed(String section, String name) {
            return section.equalsIgnoreCase("filesystem") && Set.of("timestampresolution", "minracythreshold").contains(name.toLowerCase(java.util.Locale.ROOT));
        }
    }

    static final class SafeSystemReader extends SystemReader {
        private final Path home;
        private final WorkerConfig config = new WorkerConfig();
        SafeSystemReader(Path home) { this.home = home; }
        @Override public String getHostname() { return "compileflow-fixed-worker"; }
        @Override public String getenv(String name) { return null; }
        @Override public String getProperty(String name) {
            if (name.equals("user.home")) return home.toString();
            return Set.of("os.name", "os.arch", "os.version", "java.version", "file.separator", "path.separator", "line.separator").contains(name)
                    ? System.getProperty(name) : null;
        }
        @Override public StoredConfig getUserConfig() { return config; }
        @Override public StoredConfig getSystemConfig() { return config; }
        @Override public StoredConfig getJGitConfig() { return config; }
        @Override public FileBasedConfig openUserConfig(Config parent, FS fileSystem) { return memory(parent, fileSystem); }
        @Override public FileBasedConfig openSystemConfig(Config parent, FS fileSystem) { return memory(parent, fileSystem); }
        @Override public FileBasedConfig openJGitConfig(Config parent, FS fileSystem) { return memory(parent, fileSystem); }
        private FileBasedConfig memory(Config parent, FS fileSystem) {
            return new FileBasedConfig(parent, home.resolve(".compileflow-never-open-config").toFile(), fileSystem) {
                @Override public void load() {}
                @Override public void save() {}
                @Override public boolean isOutdated() { return false; }
            };
        }
        @Override public long getCurrentTime() { return System.currentTimeMillis(); }
        @Override public int getTimezone(long when) { return 0; }
    }

    static final class SafeFs extends FS_POSIX {
        SafeFs(Path home) { setUmask(0077); setGitSystemConfig(null); setUserHome(home.toFile()); }
        private final ThreadLocal<GitCheckoutPermissions> activeCheckout = new ThreadLocal<>();

        boolean checkout(DirCacheCheckout checkout, GitCheckoutPermissions permissions) throws IOException {
            activeCheckout.set(permissions);
            try { return checkout.checkout(); }
            finally { activeCheckout.remove(); }
        }
        @Override public boolean setExecute(File file, boolean executable) {
            var permissions = activeCheckout.get();
            if (permissions == null) return super.setExecute(file, executable);
            try {
                permissions.setTemporaryExecutable(file.toPath(), executable);
                return true;
            } catch (IOException failure) {
                // JGit's callback precedes its rename/cleanup try block and cannot throw checked exceptions.
                try { java.nio.file.Files.deleteIfExists(file.toPath()); } catch (IOException cleanup) { failure.addSuppressed(cleanup); }
                throw new UncheckedIOException(failure.getMessage(), failure);
            }
        }
        @Override public FS newInstance() { return this; }
        @Override protected File discoverGitExe() { throw denied(); }
        @Override protected File discoverGitSystemConfig() { throw denied(); }
        @Override public ProcessBuilder runInShell(String command, String[] arguments) { throw denied(); }
        @Override public int runProcess(ProcessBuilder command, OutputStream out, OutputStream err, String input) { throw denied(); }
        @Override public int runProcess(ProcessBuilder command, OutputStream out, OutputStream err, InputStream input) { throw denied(); }
        @Override public ExecutionResult execute(ProcessBuilder command, InputStream input) { throw denied(); }
        @Override public File findHook(Repository repository, String name) { throw denied(); }
        @Override public ProcessResult runHookIfPresent(Repository repository, String name, String[] arguments) { throw denied(); }
        @Override public ProcessResult runHookIfPresent(Repository repository, String name, String[] arguments, OutputStream out, OutputStream err, String input) { throw denied(); }
        @Override protected ProcessResult internalRunHookIfPresent(Repository repository, String name, String[] arguments, OutputStream out, OutputStream err, String input) { throw denied(); }
        private static IllegalStateException denied() { return new IllegalStateException("session.git-external-execution-denied"); }
    }
}
