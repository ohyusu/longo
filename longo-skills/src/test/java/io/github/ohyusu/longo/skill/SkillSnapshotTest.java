package io.github.ohyusu.longo.skill;

import java.io.ByteArrayOutputStream;
import java.io.RandomAccessFile;
import java.nio.ByteBuffer;
import java.security.MessageDigest;
import io.github.ohyusu.longo.api.wire.CommandIntentInput;
import java.nio.file.*;
import java.nio.charset.StandardCharsets;
import java.util.*;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import static org.junit.jupiter.api.Assertions.*;

class SkillSnapshotTest {
    @TempDir Path temporary;
    static final CommandIntentInput.IntentActor ACTOR = new CommandIntentInput.IntentActor("host", "publisher", CommandIntentInput.ActorKind.SERVICE);
    static final SkillSnapshot.Origin ORIGIN = new SkillSnapshot.Origin(SkillSnapshot.Origin.Kind.INDEPENDENT_AUTHORED, ACTOR, "host-declaration-1");

    @Test void completeOriginalBytesRoundTripAfterAuthorDirectoryChanges() throws Exception {
        Path root = skill("research");
        byte[] large = new byte[SkillSnapshot.MAX_CHUNK_BYTES + 33];
        new Random(7).nextBytes(large);
        Files.createDirectory(root.resolve("references"));
        Files.write(root.resolve("references/manual.bin"), large);
        Files.write(root.resolve("empty.txt"), new byte[0]);
        Path second = skill("writing");
        var snapshot = SkillSnapshot.capture(List.of(second, root), Set.of("research"), ORIGIN);
        String originalPackage = new SkillLoader().load(root).packageDigest();
        var file = snapshot.files("research").stream().filter(f -> f.path().endsWith("manual.bin")).findFirst().orElseThrow();
        assertEquals(List.of((long)SkillSnapshot.MAX_CHUNK_BYTES, 33L), file.chunks().stream().map(SkillSnapshot.ChunkRef::byteLength).toList());
        byte[] manifest = snapshot.manifest().bytes();
        Map<String, byte[]> chunks = snapshot.content();
        Files.writeString(root.resolve("SKILL.md"), "changed while review is pending");
        Files.delete(root.resolve("references/manual.bin"));
        var restored = SkillSnapshotCodec.read(manifest, chunks);
        assertEquals(originalPackage, restored.revisions().get(0).packageDigest());
        assertArrayEquals(large, fileBytes(restored, "research", file));
        assertArrayEquals(manifest, restored.manifest().bytes());
        chunks.values().iterator().next()[0] ^= 1;
        assertArrayEquals(large, fileBytes(restored, "research", file));
        byte[] detached = restored.manifest().bytes(); detached[0] ^= 1;
        assertArrayEquals(manifest, restored.manifest().bytes());
    }

    @Test void packageDigestUsesCanonicalRelativePathsBeforeOrdering() throws Exception {
        Path root = skill("path-order");
        Files.createDirectory(root.resolve("a"));
        Files.writeString(root.resolve("a/x"), "nested resource");
        Files.writeString(root.resolve("a0"), "sibling resource");

        // This is the portable order even when the native separator sorts after '0'.
        List<String> canonicalPaths = List.of("SKILL.md", "a/x", "a0");
        var hash = MessageDigest.getInstance("SHA-256");
        for (String relative : canonicalPaths) {
            byte[] path = relative.getBytes(StandardCharsets.UTF_8);
            byte[] bytes = Files.readAllBytes(root.resolve(relative));
            hash.update(ByteBuffer.allocate(Long.BYTES).putLong(path.length).array());
            hash.update(path);
            hash.update(ByteBuffer.allocate(Long.BYTES).putLong(bytes.length).array());
            hash.update(bytes);
        }
        String expected = HexFormat.of().formatHex(hash.digest());

        AgentSkill loaded = new SkillLoader().load(root);
        assertEquals(expected, loaded.packageDigest());
        var snapshot = SkillSnapshot.capture(List.of(root), Set.of("path-order"), ORIGIN);
        assertEquals(expected, snapshot.revisions().get(0).packageDigest());
        assertEquals(canonicalPaths, snapshot.files("path-order").stream().map(SkillSnapshot.File::path).toList());
        var restored = SkillSnapshotCodec.read(snapshot.manifest().bytes(), snapshot.content());
        assertEquals(expected, restored.revisions().get(0).packageDigest());
    }

    @Test void rejectsMissingExtraMutatedChunksAndNoncanonicalManifest() throws Exception {
        var snapshot = SkillSnapshot.capture(List.of(skill("one")), Set.of("one"), ORIGIN);
        byte[] manifest = snapshot.manifest().bytes();
        assertThrows(IllegalArgumentException.class, () -> SkillSnapshotCodec.read(manifest, Map.of()));
        var extra = new HashMap<>(snapshot.content()); byte[] bytes = {1}; extra.put(SkillMaterialValues.digest(bytes), bytes);
        assertThrows(IllegalArgumentException.class, () -> SkillSnapshotCodec.read(manifest, extra));
        var corrupt = new HashMap<>(snapshot.content()); corrupt.values().iterator().next()[0] ^= 1;
        assertThrows(IllegalArgumentException.class, () -> SkillSnapshotCodec.read(manifest, corrupt));
        String text = new String(manifest, StandardCharsets.UTF_8);
        assertThrows(RuntimeException.class, () -> SkillSnapshotCodec.read((" " + text).getBytes(StandardCharsets.UTF_8), snapshot.content()));
        assertThrows(RuntimeException.class, () -> SkillSnapshotCodec.read(text.replace("\"schema\":", "\"unknown\":true,\"schema\":").getBytes(StandardCharsets.UTF_8), snapshot.content()));
        assertThrows(RuntimeException.class, () -> SkillSnapshotCodec.read(text.replace("\"version\":\"v1\"", "\"version\":\"v2\"").getBytes(StandardCharsets.UTF_8), snapshot.content()));
    }

    @Test void rejectsDerivedOriginBeforeAnyFilesystemReadAndPortablePathCollisions() throws Exception {
        var derived = new SkillSnapshot.Origin(SkillSnapshot.Origin.Kind.LOCAL_MEMORY_DERIVED, ACTOR, "known-source");
        var rejected = assertThrows(IllegalArgumentException.class, () -> SkillSnapshot.capture(List.of(temporary.resolve("absent")), Set.of(), derived));
        assertTrue(rejected.getMessage().contains("Derived"));
        Path root = skill("collision"); Files.writeString(root.resolve("A.txt"), "a"); Files.writeString(root.resolve("a.txt"), "b");
        // A case-insensitive filesystem may collapse these paths; a forged descriptor is still rejected.
        var base = SkillSnapshot.capture(List.of(skill("clean")), Set.of(), ORIGIN);
        var files = new ArrayList<>(base.files("clean"));
        files.add(new SkillSnapshot.File("A.txt", 0, SkillMaterialValues.digest(new byte[0]), List.of()));
        files.add(new SkillSnapshot.File("a.txt", 0, SkillMaterialValues.digest(new byte[0]), List.of()));
        assertThrows(IllegalArgumentException.class, () -> new SkillSnapshot(ORIGIN, base.revisions(), Set.of(), Map.of("clean", files), base.content()));
        var prefix = new ArrayList<>(base.files("clean"));
        prefix.add(new SkillSnapshot.File("a", 0, SkillMaterialValues.digest(new byte[0]), List.of()));
        prefix.add(new SkillSnapshot.File("a/b", 0, SkillMaterialValues.digest(new byte[0]), List.of()));
        assertThrows(IllegalArgumentException.class, () -> new SkillSnapshot(ORIGIN, base.revisions(), Set.of(), Map.of("clean", prefix), base.content()));
        assertThrows(IllegalArgumentException.class, () -> new SkillLoader().snapshotRevision(
                "---\nname: 'clean '\ndescription: Declared.\n---\nBody\n".getBytes(StandardCharsets.UTF_8), base.revisions().get(0).packageDigest()));
        for(String path : List.of("../escape", "/absolute", "a//b", "a\\b", "a/./b", "a\u0000b"))
            assertThrows(IllegalArgumentException.class, () -> new SkillSnapshot.File(path, 0, SkillMaterialValues.digest(new byte[0]), List.of()));
    }

    @Test void enforcesLogicalTotalAndCanonicalChunkSizeBeforePublication() throws Exception {
        Path root = skill("bounded");
        try(var file = new RandomAccessFile(root.resolve("large.bin").toFile(), "rw")) { file.setLength(SkillSnapshot.MAX_FILE_BYTES - Files.size(root.resolve("SKILL.md"))); }
        var atLimit = SkillSnapshot.capture(List.of(root), Set.of(), ORIGIN);
        assertEquals(SkillSnapshot.MAX_FILE_BYTES, atLimit.files("bounded").stream().mapToLong(SkillSnapshot.File::byteLength).sum());
        Files.write(root.resolve("one-more"), new byte[]{1});
        assertThrows(SkillLoadException.class, () -> SkillSnapshot.capture(List.of(root), Set.of(), ORIGIN));
        var chunk = new SkillSnapshot.ChunkRef("sha256:" + "0".repeat(64), 1, "application/octet-stream");
        assertThrows(IllegalArgumentException.class, () -> new SkillSnapshot.File("file", 2, chunk.digest(), List.of(chunk, chunk)));
        assertThrows(IllegalArgumentException.class, () -> new SkillSnapshot.ChunkRef(chunk.digest(), SkillSnapshot.MAX_CHUNK_BYTES + 1L, chunk.mediaType()));
        assertThrows(IllegalArgumentException.class, () -> SkillSnapshotCodec.read(new byte[262145], Map.of()));
    }

    @Test void actualCanonicalManifestSizeIsBoundedDespiteSharedSmallChunks() throws Exception {
        var original = SkillSnapshot.capture(List.of(skill("metadata")), Set.of(), ORIGIN);
        var blocks = new HashMap<>(original.content());
        byte[] one = {1}; String digest = SkillMaterialValues.digest(one); blocks.put(digest, one);
        var descriptors = new ArrayList<>(original.files("metadata"));
        var chunk = new SkillSnapshot.ChunkRef(digest, 1, "application/octet-stream");
        for(int i=0;i<511;i++) descriptors.add(new SkillSnapshot.File(String.format("%03d",i)+"x".repeat(252),1,digest,List.of(chunk)));
        descriptors.sort(Comparator.comparing(SkillSnapshot.File::path));
        var hash = SkillMaterialValues.sha();
        for(var f:descriptors) {
            byte[] path = f.path().getBytes(StandardCharsets.UTF_8);
            hash.update(ByteBuffer.allocate(8).putLong(path.length).array()); hash.update(path);
            hash.update(ByteBuffer.allocate(8).putLong(f.byteLength()).array());
            for(var c:f.chunks()) hash.update(blocks.get(c.digest()));
        }
        var revision = new SkillSnapshot.Revision("metadata","v1",HexFormat.of().formatHex(hash.digest()));
        var failure = assertThrows(IllegalArgumentException.class, () -> new SkillSnapshot(ORIGIN,List.of(revision),Set.of(),Map.of("metadata",descriptors),blocks));
        assertEquals("canonical material exceeds its encoded byte limit", failure.getMessage());
    }

    private Path skill(String name) throws Exception {
        Path path = Files.createDirectory(temporary.resolve(name));
        Files.writeString(path.resolve("SKILL.md"), "---\nname: " + name + "\ndescription: A declared skill.\nmetadata:\n  version: v1\n---\nRead the original references.\n");
        return path;
    }
    private static byte[] fileBytes(SkillSnapshot s, String name, SkillSnapshot.File f) {
        var out = new ByteArrayOutputStream(); var blocks = s.content();
        for(var c : f.chunks()) out.writeBytes(blocks.get(c.digest()));
        return out.toByteArray();
    }
}
