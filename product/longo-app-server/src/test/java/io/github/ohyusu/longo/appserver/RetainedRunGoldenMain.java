package io.github.ohyusu.longo.appserver;

import java.nio.file.Path;

/**
 * Real protocol producer for a Host containing an already admitted execution.
 */
public final class RetainedRunGoldenMain {
    private RetainedRunGoldenMain() {
    }

    public static void main(String[] args) throws Exception {
        try (var fixture =
                new RetainedRunProtocolTest.Fixture(Path.of(System.getProperty("longo.golden.workspace")))) {
            new LongoAppServer("retained-golden", fixture.host).serve(System.in, System.out);
        }
    }
}
