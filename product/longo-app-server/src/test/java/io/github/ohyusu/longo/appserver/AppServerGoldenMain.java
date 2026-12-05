package io.github.ohyusu.longo.appserver;

import java.io.IOException;

/**
 * Executable Java fixture used only by the TypeScript cross-language gate.
 */
public final class AppServerGoldenMain {
    private AppServerGoldenMain() {
    }

    /**
     * Serves one deterministic no-change task over the real stdio boundary.
     *
     * @param args no positional arguments; workspace is a required property
     * @throws IOException when stdio or fixture workspace setup fails
     */
    public static void main(String[] args) throws IOException {
        if (args.length != 0) {
            throw new IllegalArgumentException("Golden fixture accepts no arguments");
        }
        LongoAppServer server =
                new LongoAppServer("golden-java-runtime", new AppServerGoldenProductHost());
        server.serve(System.in, System.out);
    }
}
