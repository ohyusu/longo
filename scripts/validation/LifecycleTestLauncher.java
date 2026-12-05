package io.github.ohyusu.longo.service;

import java.io.PrintWriter;
import java.nio.file.Files;
import java.nio.file.Path;
import org.junit.platform.engine.discovery.DiscoverySelectors;
import org.junit.platform.launcher.core.LauncherDiscoveryRequestBuilder;
import org.junit.platform.launcher.core.LauncherFactory;
import org.junit.platform.launcher.listeners.SummaryGeneratingListener;

/** Exact JUnit execution carrier for the opt-in PostgreSQL shutdown-window fixture. */
public final class LifecycleTestLauncher {
    private LifecycleTestLauncher() {}

    public static void main(String[] args) throws Exception {
        var request = LauncherDiscoveryRequestBuilder.request();
        for (int i = 1; i < args.length; i++) {
            request.selectors(args[i].contains("#") ? DiscoverySelectors.selectMethod(args[i])
                    : DiscoverySelectors.selectClass(args[i]));
        }
        var listener = new SummaryGeneratingListener();
        var launcher = LauncherFactory.create();
        launcher.registerTestExecutionListeners(listener);
        launcher.execute(request.build());
        var summary = listener.getSummary();
        summary.printTo(new PrintWriter(System.out, true));
        summary.printFailuresTo(new PrintWriter(System.out, true));
        String json = "{\n  \"found\": " + summary.getTestsFoundCount()
                + ",\n  \"started\": " + summary.getTestsStartedCount()
                + ",\n  \"succeeded\": " + summary.getTestsSucceededCount()
                + ",\n  \"failed\": " + summary.getTestsFailedCount()
                + ",\n  \"aborted\": " + summary.getTestsAbortedCount()
                + ",\n  \"skipped\": " + summary.getTestsSkippedCount()
                + ",\n  \"containersFound\": " + summary.getContainersFoundCount()
                + ",\n  \"containersStarted\": " + summary.getContainersStartedCount()
                + ",\n  \"containersSucceeded\": " + summary.getContainersSucceededCount()
                + ",\n  \"containersFailed\": " + summary.getContainersFailedCount()
                + ",\n  \"containersAborted\": " + summary.getContainersAbortedCount()
                + ",\n  \"containersSkipped\": " + summary.getContainersSkippedCount() + "\n}\n";
        Files.writeString(Path.of(args[0]), json);
        System.out.println(json);
        // Class lifecycle callbacks have independent container outcomes.
        if (summary.getTestsFoundCount() == 0
                || summary.getTestsStartedCount() != summary.getTestsFoundCount()
                || summary.getTestsSucceededCount() != summary.getTestsFoundCount()
                || summary.getContainersStartedCount() != summary.getContainersFoundCount()
                || summary.getContainersSucceededCount() != summary.getContainersFoundCount())
            System.exit(1);
    }
}
