package io.github.ohyusu.longo.code.execution;

import io.github.ohyusu.longo.code.workspace.ProjectBaseline;
import io.github.ohyusu.longo.code.workspace.WorkspacePaths;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.FileTime;
import java.util.List;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import static org.assertj.core.api.Assertions.assertThat;

class MavenFailsafeEvidenceTest {
    @TempDir Path root;
    private static final String REPORT = "target/failsafe-reports/failsafe-summary.xml";
    private static final String LOG = "[ERROR] Tests run: 2, Failures: 1, Errors: 0, Skipped: 0";
    private static final String XML = "<failsafe-summary result=\"255\"><completed>2</completed>"
            + "<failures>1</failures><errors>0</errors><skipped>0</skipped></failsafe-summary>";

    @Test void requiresFreshRegularSummaryWithAllFourMatchingCountsAndFullMavenAggregate() throws Exception {
        Path report = root.resolve(REPORT);
        Files.createDirectories(report.getParent());
        Files.writeString(report, XML);
        Files.setLastModifiedTime(report, FileTime.fromMillis(1));
        var evidence = observe("test");
        var aggregate = output("x".repeat(132000) + "\n\033[31m" + LOG + "\033[0m\r\n" + "y".repeat(132000));
        assertThat(evidence.failure(aggregate, output(""))).isEmpty(); // byte-identical old failure
        Files.writeString(report, XML);
        assertThat(evidence.failure(output(""), aggregate)).contains(REPORT);
        assertThat(evidence.failure(output(LOG + ", Time elapsed: 0.001 s <<< FAILURE! -- in Case"), output(""))).isEmpty();
        assertThat(evidence.failure(output(LOG.replace("Errors: 0", "Errors: 1")), output(""))).isEmpty();
        for (String unusable : List.of(XML.replace("255", "254"), XML.replace("255", "green"), "<broken", "x".repeat(16500))) {
            Files.writeString(report, unusable);
            assertThat(evidence.failure(aggregate, output(""))).isEmpty();
        }
        Files.delete(report);
        assertThat(evidence.failure(aggregate, output(""))).isEmpty();
    }

    @Test void onlyTheSelectedProjectAndItsDeclaredReactorModulesCanCorroborateCurrentOutput() throws Exception {
        Files.writeString(root.resolve("pom.xml"), "<project><modules><module>good</module></modules></project>");
        Files.createDirectories(root.resolve("good")); Files.writeString(root.resolve("good/pom.xml"), "<project/>");
        var reactor = observe("test");
        var selected = observe("-pl", "good", "test");
        var stream = output(LOG);
        Path unrelated = root.resolve("testdata/bad/").resolve(REPORT);
        Files.createDirectories(unrelated.getParent()); Files.writeString(unrelated, XML);
        assertThat(reactor.failure(stream, stream)).isEmpty();
        Path rootReport = root.resolve(REPORT);
        Files.createDirectories(rootReport.getParent()); Files.writeString(rootReport, XML);
        assertThat(selected.failure(stream, stream)).isEmpty();
        Files.delete(rootReport);
        Path included = root.resolve("good/").resolve(REPORT);
        Files.createDirectories(included.getParent()); Files.writeString(included, XML);
        assertThat(reactor.failure(stream, stream)).contains("good/" + REPORT);
        assertThat(selected.failure(stream, stream)).contains("good/" + REPORT);
    }

    @Test void explicitSelectionNeverTraversesAnUnselectedChildOfTheSelectedAggregator() throws Exception {
        Files.writeString(root.resolve("pom.xml"), "<project><modules><module>child</module></modules></project>");
        var paths = WorkspacePaths.open(root);
        var selected = new ProjectBaseline.VerificationCandidate(true, true, "MAVEN", "RECOGNIZED_VALIDATION_COMMAND",
                "selected aggregator", List.of("."));
        var forms = List.of(List.of("-pl", "."), List.of("--projects", "."), List.of("-pl."), List.of("-pl=."),
                List.of("--projects=."));
        List<MavenFailsafeEvidence> observers = new java.util.ArrayList<>();
        for (var form : forms) {
            var argv = new java.util.ArrayList<>(List.of("mvn"));
            argv.addAll(form); argv.add("test");
            observers.add(MavenFailsafeEvidence.observe(paths, selected, argv));
        }
        var ordinary = observe("-Dmessage=--projects=.", "test");
        Path child = root.resolve("child").resolve(REPORT);
        Files.createDirectories(child.getParent()); Files.writeString(child, XML);
        var aggregate = output(LOG);
        assertThat(observers).allSatisfy(observer -> assertThat(observer.failure(aggregate, aggregate)).isEmpty());
        assertThat(ordinary.failure(aggregate, aggregate)).contains("child/" + REPORT);
    }

    private MavenFailsafeEvidence observe(String... args) throws Exception {
        var argv = new java.util.ArrayList<>(List.of("mvn"));
        argv.addAll(List.of(args));
        return MavenFailsafeEvidence.observe(WorkspacePaths.open(root),
                ProjectBaseline.classifyVerification("maven", root, root, argv, "argv"), argv);
    }

    private static MavenFailsafeEvidence.Output output(String text) {
        var result = new MavenFailsafeEvidence.Output();
        // Split the Maven summary and the ANSI escapes across capture boundaries.
        byte[] bytes = text.getBytes(StandardCharsets.UTF_8);
        for (int i = 0; i < bytes.length; i += 7) {
            byte[] chunk = java.util.Arrays.copyOfRange(bytes, i, Math.min(i + 7, bytes.length));
            result.append(chunk, chunk.length);
        }
        result.finishLine();
        return result;
    }
}
