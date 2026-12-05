package io.github.ohyusu.longo.durable.postgres;

import io.github.ohyusu.longo.service.application.ManagedReadApplications;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import tools.jackson.databind.json.JsonMapper;

/**
 * Actual public bundle/classpath gate before any database or worker is opened.
 * The Host supplies original JAR bytes; this fixture never repairs a release.
 */
public final class RetainedArtifactRecoveryProbe {
    public static void main(String[] args) throws Exception {
        ChildCollectDeadlineProbe.require(args.length == 4, "Usage: scenario mode checkpoint original-bundle");
        String scenario = args[0];
        Path checkpoint = Path.of(args[2]);
        Path bundle = Path.of(args[3]);
        switch (scenario) {
            case "prepare" -> {
                writeOriginalBundles(bundle);
                MultiChildRecoveryProbe.main(new String[]{"adoption-crash-prepare", args[1],
                        checkpoint.toString(), bundle.toString()});
                throw new AssertionError("The original process must stop abruptly at its committed checkpoint");
            }
            case "reject-missing" -> {
                try {
                    ManagedReadApplications.load(factory(), bundle.resolve("parent"));
                    throw new AssertionError("A missing original runtime JAR was accepted");
                } catch (IOException refused) {
                    ChildCollectDeadlineProbe.require(
                            "Runtime classpath requires complete regular JARs".equals(refused.getMessage()),
                            "Missing artifact did not fail at the production runtime-artifact guard: " + refused);
                }
                System.out.println("PASS artifact-missing " + args[1] + " originalRun=" + originalRun(checkpoint));
            }
            case "reject-changed" -> {
                try {
                    ManagedReadApplications.load(factory(), bundle.resolve("parent"));
                    throw new AssertionError("Different complete application JAR bytes were accepted");
                } catch (IllegalArgumentException refused) {
                    ChildCollectDeadlineProbe.require(
                            "Release classpath order or complete bytes differ".equals(refused.getMessage()),
                            "Changed artifact did not fail at the production manifest guard: " + refused);
                }
                System.out.println("PASS artifact-changed " + args[1] + " originalRun=" + originalRun(checkpoint));
            }
            case "resume" -> {
                verifyOriginalBundles(bundle, checkpoint);
                MultiChildRecoveryProbe.main(new String[]{"adoption-crash-resume", args[1],
                        checkpoint.toString(), bundle.toString()});
            }
            default -> throw new IllegalArgumentException("Unknown retained artifact scenario");
        }
    }

    private static ChildCollectProbeFactory factory() {
        return new ChildCollectProbeFactory(new ChildCollectProbeFactory.Controls());
    }

    private static void writeOriginalBundles(Path bundle) throws Exception {
        Files.createDirectory(bundle);
        var factory = factory();
        ManagedReadApplications.prepareChildren(factory, ChildCollectProbeFactory.definition("parent"))
                .write(bundle.resolve("parent"));
        ManagedReadApplications.prepare(factory, ChildCollectProbeFactory.definition("target"))
                .write(bundle.resolve("target"));
    }

    private static void verifyOriginalBundles(Path bundle, Path checkpoint) throws Exception {
        var original = JsonMapper.builder().build().readTree(Files.readAllBytes(checkpoint));
        var factory = factory();
        var parent = ManagedReadApplications.load(factory, bundle.resolve("parent"));
        var target = ManagedReadApplications.load(factory, bundle.resolve("target"));
        ChildCollectDeadlineProbe.require(parent.releaseRef().equals(original.get("parentRelease").stringValue())
                && target.releaseRef().equals(original.get("targetRelease").stringValue()),
                "Restoration selected a different original Release");
        System.out.println("ARTIFACT_ORIGINAL_BUNDLES_LOADED originalRun=" + original.get("run").stringValue());
    }

    private static String originalRun(Path checkpoint) throws Exception {
        return JsonMapper.builder().build().readTree(Files.readAllBytes(checkpoint)).get("run").stringValue();
    }
}
