package io.github.ohyusu.longo.appserver;

import io.github.ohyusu.longo.appserver.runtime.AppServerRuntime;
import io.github.ohyusu.longo.appserver.task.CodeProductHost;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.util.Objects;

/**
 * Public composition boundary for the first-party application server.
 *
 * <p>Protocol mechanics and per-run coordination live in their owning packages;
 * this root type deliberately exposes only construction and serving.</p>
 */
public final class LongoAppServer {
    private final AppServerRuntime runtime;

    public LongoAppServer(String runtimeVersion, CodeProductHost host) {
        this.runtime = new AppServerRuntime(runtimeVersion, Objects.requireNonNull(host, "host"));
    }

    public void serve(InputStream source, OutputStream sink) throws IOException {
        runtime.serve(source, sink);
    }

    /**
     * Stops request admission only if no Run or interactive process is active.
     */
    public boolean shutdownIfIdle() throws IOException {
        return runtime.shutdownIfIdle();
    }
}
