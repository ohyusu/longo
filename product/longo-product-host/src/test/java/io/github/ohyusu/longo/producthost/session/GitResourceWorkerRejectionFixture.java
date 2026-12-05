package io.github.ohyusu.longo.producthost.session;

import java.nio.file.*;
import java.util.List;

/** Failure fixtures assert refusal and retained evidence, not implementation call order. */
public final class GitResourceWorkerRejectionFixture {
    public static void main(String[] arguments) throws Exception {
        Path source = Path.of(arguments[0]), target = Path.of(arguments[1]); String scenario = arguments[2];
        var limits = GitResourceWorkerFixture.budget(scenario.equals("objects-budget") ? 10 : 10000, scenario.equals("peak-bytes-budget") ? 32768 : 64L << 20);
        var inspector = new GitResourceSourceInspector(new GitResourceSourceInspector.ConfigurationSources(List.of(), List.of()));
        try {
            var snapshot = inspector.inspect(source, source, limits);
            var plan = GitResourceWorkerFixture.plan(snapshot, target, limits);
            GitResourceObjects.importSnapshot(plan, inspector);
            throw new AssertionError("Unsupported/over-budget fixture was accepted: " + scenario);
        } catch (java.io.IOException | IllegalStateException expected) {
            if (scenario.equals("target-conflict")) {
                if (!Files.readString(target.resolve("foreign.txt")).equals("foreign owner evidence")) throw new AssertionError("Foreign target changed");
            } else if (Files.exists(target, LinkOption.NOFOLLOW_LINKS)) throw new AssertionError("Target mutated before refusal: " + scenario, expected);
            System.out.println(scenario + " REJECTED_BEFORE_TARGET_MUTATION " + expected.getMessage());
        }
    }
}
