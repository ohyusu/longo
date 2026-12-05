package io.github.ohyusu.longo.example.managed;

import io.github.ohyusu.longo.service.application.storage.ManagedFiles;
import io.github.ohyusu.longo.service.application.release.OrderedRuntimeArtifacts;
import io.github.ohyusu.longo.service.application.release.PreparedRelease;
import io.github.ohyusu.longo.api.wire.InternalMaterialCodec;
import io.github.ohyusu.longo.durable.material.MaterialClosure;
import io.github.ohyusu.longo.durable.material.Blob;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.util.Map;

/**
 * Two fixed application authors. Preparing local bytes never publishes or grants production qualification.
 */
public final class ManagedReleaseCli {
    private ManagedReleaseCli() {
    }

    public static void main(String[] arguments) {
        try {
            PreparedRelease release;
            if (arguments.length == 2 && arguments[0].equals("inspect")) {
                release = PreparedRelease.load(Path.of(arguments[1]));
            } else if (arguments.length == 4 && arguments[0].equals("prepare")) {
                Path spec = Path.of(arguments[2]);
                release = switch (arguments[1]) {
                    case "read" -> {
                        ReadReleaseSpec original =
                                ReadReleaseSpec.read(ManagedFiles.read(spec, ReadReleaseSpec.MAX_BYTES));
                        yield ReadReleaseAuthor.prepare(original, OrderedRuntimeArtifacts.capture());
                    }
                    case "orders" -> {
                        OrdersReleaseSpec original =
                                OrdersReleaseSpec.read(ManagedFiles.read(spec, OrdersReleaseSpec.MAX_BYTES));
                        yield OrdersReleaseAuthor.prepare(original, OrderedRuntimeArtifacts.capture());
                    }
                    default -> throw new IllegalArgumentException();
                };
                release.write(Path.of(arguments[3]));
            } else {
                throw new IllegalArgumentException();
            }
            byte[] summary = InternalMaterialCodec
                .encode(Map.of("releaseRef", release.manifest().digest(), "definitionSchema",
                                release.manifest().definition().schemaId(), "classpathEntries",
                                Integer.toString(release.manifest().executionArtifacts().classpath().size()),
                                "contentObjects",
                                Long.toString(MaterialClosure
                                    .blobs(release.manifest())
                                    .stream()
                                    .map(Blob::digest)
                                    .distinct()
                                    .count()), "qualification", "NOT_EVALUATED"), 4096)
                .bytes();
            System.out.println(new String(summary, StandardCharsets.UTF_8));
        } catch (Exception failure) {
            // Input/endpoint/credential paths and parser/provider exception details are not public diagnostics.
            System.err.println("Release command failed");
            System.exit(1);
        }
    }
}
