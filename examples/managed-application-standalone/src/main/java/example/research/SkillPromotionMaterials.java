package example.research;

import java.nio.charset.StandardCharsets;
import io.github.ohyusu.longo.api.wire.CommandIntentInput.ActorKind;
import io.github.ohyusu.longo.api.wire.CommandIntentInput.IntentActor;
import io.github.ohyusu.longo.api.wire.InternalMaterialCodec;
import io.github.ohyusu.longo.skill.SkillSnapshot;
import io.github.ohyusu.longo.skill.SkillSnapshotCodec;
import java.nio.file.*;
import java.util.*;

/** Bounded public snapshot capture/read used by the existing Managed preparation fixture. */
public final class SkillPromotionMaterials {
    private static final IntentActor AUTHOR = new IntentActor("research-auth", "publisher", ActorKind.HUMAN);
    private SkillPromotionMaterials() { }
    /** capture original-root new-directory; source-check missing-root derived-origin */
    public static void main(String[] args) throws Exception {
        if (args.length == 3 && args[0].equals("capture")) {
            var snapshot = SkillSnapshot.capture(List.of(Path.of(args[1])), Set.of("retention-style"),
                    new SkillSnapshot.Origin(SkillSnapshot.Origin.Kind.INDEPENDENT_AUTHORED, AUTHOR, "controlled-authored-fixture"));
            Path output = Path.of(args[2]); Files.createDirectory(output); Files.createDirectory(output.resolve("chunks"));
            Files.write(output.resolve("snapshot.json"), snapshot.manifest().bytes(), StandardOpenOption.CREATE_NEW);
            for (var item : snapshot.content().entrySet()) Files.write(output.resolve("chunks").resolve(item.getKey().substring(7)),
                    item.getValue(), StandardOpenOption.CREATE_NEW);
            var restored = read(output);
            require(Arrays.equals(snapshot.manifest().bytes(), restored.manifest().bytes()), "ORIGINAL_SNAPSHOT_BYTES");
            System.out.println(new String(InternalMaterialCodec.encode(Map.of("snapshotRef", snapshot.manifest().digest(),
                    "packageDigest", snapshot.revisions().get(0).packageDigest(), "chunks", Integer.toString(snapshot.content().size()),
                    "qualification", "NOT_EVALUATED"), 4096).bytes(), StandardCharsets.UTF_8));
        } else if (args.length == 3 && args[0].equals("source-check")) {
            var kind = SkillSnapshot.Origin.Kind.valueOf(args[2]);
            require(kind != SkillSnapshot.Origin.Kind.INDEPENDENT_AUTHORED && !Files.exists(Path.of(args[1])), "NEGATIVE_INPUT_REQUIRED");
            try {
                SkillSnapshot.capture(List.of(Path.of(args[1])), Set.of("retention-style"), new SkillSnapshot.Origin(kind, AUTHOR, "derived-fixture"));
                throw new IllegalStateException("KNOWN_DERIVED_SOURCE_WAS_ACCEPTED");
            } catch (IllegalArgumentException expected) {
                // The missing path must never be read: a filesystem exception is not accepted as a provenance refusal.
                require(!Files.exists(Path.of(args[1])), "DERIVED_CAPTURE_CREATED_PATH");
                System.out.println("KNOWN_DERIVED_SOURCE_REFUSED");
            }
        } else throw new IllegalArgumentException("Invalid Skill material command");
    }
    static SkillSnapshot read(Path directory) throws Exception {
        require(Files.isDirectory(directory, LinkOption.NOFOLLOW_LINKS), "ORIGINAL_SNAPSHOT_DIRECTORY");
        byte[] manifest = bounded(directory.resolve("snapshot.json"), 262_144);
        var content = new TreeMap<String, byte[]>(); long total = 0;
        try (var entries = Files.newDirectoryStream(directory.resolve("chunks"))) {
            for (Path path : entries) {
                String name = path.getFileName().toString(); require(name.matches("[0-9a-f]{64}") && content.size() < 515, "ORIGINAL_CHUNK_IDENTITY");
                byte[] value = bounded(path, SkillSnapshot.MAX_CHUNK_BYTES); total = Math.addExact(total, value.length);
                require(total <= SkillSnapshot.MAX_FILE_BYTES, "ORIGINAL_SNAPSHOT_BYTE_BOUND"); content.put("sha256:" + name, value);
            }
        }
        return SkillSnapshotCodec.read(manifest, content);
    }
    static byte[] bounded(Path file, int maximum) throws Exception {
        require(Files.isRegularFile(file, LinkOption.NOFOLLOW_LINKS) && Files.size(file) <= maximum, "ORIGINAL_MATERIAL_BOUND");
        try (var stream = Files.newInputStream(file, LinkOption.NOFOLLOW_LINKS)) {
            byte[] value = stream.readNBytes(maximum + 1); require(value.length <= maximum, "ORIGINAL_MATERIAL_BOUND"); return value;
        }
    }
    private static void require(boolean condition, String code) { if (!condition) throw new IllegalStateException(code); }
}
