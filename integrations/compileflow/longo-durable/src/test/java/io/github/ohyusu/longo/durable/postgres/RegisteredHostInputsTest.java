package io.github.ohyusu.longo.durable.postgres;

import java.util.zip.ZipEntry;
import static org.assertj.core.api.Assertions.*;
import io.github.ohyusu.longo.api.session.SessionRef;
import io.github.ohyusu.longo.api.session.TurnRef;
import io.github.ohyusu.longo.api.wire.InternalMaterialCodec;
import io.github.ohyusu.longo.durable.material.*;
import io.github.ohyusu.longo.protocol.json.RawJsonValue;
import io.github.ohyusu.longo.protocol.json.StrictJsonReader;
import io.github.ohyusu.longo.protocol.json.WireDecodeException;
import java.io.*;
import java.nio.charset.StandardCharsets;
import java.nio.file.*;
import java.time.Instant;
import java.util.*;
import java.util.zip.ZipInputStream;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/** Bounded file/provenance component tests; not LIVE qualification of a deployment. */
class RegisteredHostInputsTest {
    @TempDir Path temporary;
    private static final String RELEASE = "sha256:" + "1".repeat(64), DESCRIPTOR = "sha256:" + "2".repeat(64);
    private static final String EMPTY_SHA256 = "sha256:e3b0c44298fc1c149afbf4c8996fb92427ae41e4649b934ca495991b7852b855";
    private static final ActorRef REVIEWER = new ActorRef("test-authority", "reviewer", ActorRef.Kind.SERVICE);
    private record Fixture(Path content, Path pins, Path registry, FileRetainedContent store,
            RuntimeCompatibility approval, byte[] evidence) {}
    private Fixture fixture(String scope) throws Exception {
        Path content = Files.createDirectory(temporary.resolve("content"));
        Path pins = Files.createDirectory(temporary.resolve("pins"));
        Path registry = temporary.resolve("registry.json");
        byte[] evidence = "independent test qualification record".getBytes(StandardCharsets.UTF_8);
        String evidenceRef = FileContentSupport.digest(evidence);
        // The test simulates an earlier trusted registrar. Production Host/reader never constructs approval.
        RuntimeCompatibility approval = new RuntimeCompatibility(RELEASE, DESCRIPTOR, REVIEWER, "test-record",
                Instant.EPOCH, List.of(new Blob(evidenceRef, evidence.length, "text/plain")));
        Files.write(content.resolve(evidenceRef.substring(7)), evidence);
        Files.write(content.resolve(approval.digest().substring(7)), approval.bytes());
        registry(registry, approval.digest(), 1, "ACTIVE", scope);
        return new Fixture(content, pins, registry, FileRetainedContent.open(content, pins), approval, evidence);
    }
    private static void registry(Path path, String ref, long revision, String status, String scope) throws Exception {
        byte[] bytes = InternalMaterialCodec.encode(Map.of("schema", FileRuntimeQualificationReader.SCHEMA,
                "revision", Long.toString(revision), "records", List.of(Map.of("compatibilityRef", ref,
                "status", status, "scope", scope))), 16384).bytes();
        Path next = Files.createTempFile(path.getParent(), "registry-", ".tmp"); Files.write(next, bytes);
        Files.move(next, path, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING);
    }
    private static FileRuntimeQualificationReader reader(Fixture f, FileRuntimeQualificationReader.Use use) {
        return FileRuntimeQualificationReader.open(f.registry, f.store, Set.of(REVIEWER), use);
    }
    @Test void loadsExistingApprovalAndEvidenceWithoutIssuingOrMutatingThem() throws Exception {
        Fixture f = fixture("LIVE"); byte[] prior = Files.readAllBytes(f.registry);
        var actual = reader(f, FileRuntimeQualificationReader.Use.PRODUCTION).requireActive(RELEASE, DESCRIPTOR, f.approval.digest());
        assertThat(actual.compatibility().bytes()).containsExactly(f.approval.bytes());
        String ref = f.approval.evidence().get(0).digest();
        assertThat(actual.evidence().get(ref)).containsExactly(f.evidence);
        actual.evidence().get(ref)[0] ^= 1;
        assertThat(actual.evidence().get(ref)).containsExactly(f.evidence);
        assertThat(Files.readAllBytes(f.registry)).containsExactly(prior);
        assertThat(reader(f, FileRuntimeQualificationReader.Use.PRODUCTION).requireActive(RELEASE, DESCRIPTOR,
                f.approval.digest()).compatibility()).isEqualTo(f.approval);
        try (var files = Files.list(f.content)) { assertThat(files.count()).isEqualTo(2); }
    }
    @Test void authorityTupleAndExplicitUseAreIndependentAdmissionGates() throws Exception {
        Fixture f = fixture("INTEGRATION_TEST_ONLY");
        assertThatThrownBy(() -> reader(f, FileRuntimeQualificationReader.Use.PRODUCTION)
                .requireActive(RELEASE, DESCRIPTOR, f.approval.digest())).isInstanceOf(IllegalStateException.class);
        var test = reader(f, FileRuntimeQualificationReader.Use.INTEGRATION_TEST);
        assertThat(test.requireActive(RELEASE, DESCRIPTOR, f.approval.digest()).registryRevision()).isOne();
        assertThatThrownBy(() -> test.requireActive(DESCRIPTOR, DESCRIPTOR, f.approval.digest())).isInstanceOf(IllegalStateException.class);
        assertThatThrownBy(() -> test.requireActive(RELEASE, RELEASE, f.approval.digest())).isInstanceOf(IllegalStateException.class);
        assertThatThrownBy(() -> test.requireActive(RELEASE, DESCRIPTOR, RELEASE)).isInstanceOf(IllegalStateException.class);
        var untrusted = FileRuntimeQualificationReader.open(f.registry, f.store,
                Set.of(new ActorRef("other", "reviewer", ActorRef.Kind.SERVICE)), FileRuntimeQualificationReader.Use.INTEGRATION_TEST);
        assertThatThrownBy(() -> untrusted.requireActive(RELEASE, DESCRIPTOR, f.approval.digest())).isInstanceOf(IllegalStateException.class);
    }
    @Test void observesRevocationAndRefusesSameRevisionRewriteOrObservedRollback() throws Exception {
        Fixture f = fixture("LIVE"); var reader = reader(f, FileRuntimeQualificationReader.Use.PRODUCTION);
        reader.requireActive(RELEASE, DESCRIPTOR, f.approval.digest());
        registry(f.registry, f.approval.digest(), 2, "REVOKED", "LIVE");
        assertThatThrownBy(() -> reader.requireActive(RELEASE, DESCRIPTOR, f.approval.digest())).isInstanceOf(IllegalStateException.class);
        registry(f.registry, f.approval.digest(), 2, "ACTIVE", "LIVE");
        assertThatThrownBy(() -> reader.requireActive(RELEASE, DESCRIPTOR, f.approval.digest())).isInstanceOf(IllegalStateException.class);
        registry(f.registry, f.approval.digest(), 1, "ACTIVE", "LIVE");
        assertThatThrownBy(() -> reader.requireActive(RELEASE, DESCRIPTOR, f.approval.digest())).isInstanceOf(IllegalStateException.class);
    }
    @Test void missingOrForgedRetainedEvidenceCannotBeApprovedByItsDigestLabel() throws Exception {
        Fixture f = fixture("LIVE"); var reader = reader(f, FileRuntimeQualificationReader.Use.PRODUCTION);
        Path evidence = f.content.resolve(f.approval.evidence().get(0).digest().substring(7));
        Files.writeString(evidence, "forged");
        assertThatThrownBy(() -> reader.requireActive(RELEASE, DESCRIPTOR, f.approval.digest())).isInstanceOf(IllegalStateException.class);
        Files.delete(evidence);
        assertThatThrownBy(() -> reader.requireActive(RELEASE, DESCRIPTOR, f.approval.digest())).isInstanceOf(IllegalStateException.class);
        Files.write(evidence, f.evidence);
        Files.writeString(f.content.resolve(f.approval.digest().substring(7)), "{}");
        assertThatThrownBy(() -> reader.requireActive(RELEASE, DESCRIPTOR, f.approval.digest())).isInstanceOf(IllegalStateException.class);
    }
    @Test void registryRejectsDuplicateSelectionAndMalformedSnapshotInsteadOfChoosingOne() throws Exception {
        Fixture f = fixture("LIVE");
        Map<String, String> row = Map.of("compatibilityRef", f.approval.digest(), "status", "ACTIVE", "scope", "LIVE");
        Files.write(f.registry, InternalMaterialCodec.encode(Map.of("schema", FileRuntimeQualificationReader.SCHEMA,
                "revision", "1", "records", List.of(row, row)), 16384).bytes());
        assertThatThrownBy(() -> reader(f, FileRuntimeQualificationReader.Use.PRODUCTION)
                .requireActive(RELEASE, DESCRIPTOR, f.approval.digest())).isInstanceOf(IllegalStateException.class);
        Files.writeString(f.registry, "{\"schema\":\"a\",\"schema\":\"b\"}");
        assertThatThrownBy(() -> reader(f, FileRuntimeQualificationReader.Use.PRODUCTION)
                .requireActive(RELEASE, DESCRIPTOR, f.approval.digest())).isInstanceOf(RuntimeException.class);
    }
    @Test void durablePinRequiresOriginalFullArtifactBytesAndSurvivesNewStoreObject() throws Exception {
        Fixture f = fixture("LIVE"); byte[] artifact = new byte[]{1, 3, 5, 7}; String ref = FileContentSupport.digest(artifact);
        Files.write(f.content.resolve(ref.substring(7)), artifact);
        TurnRef owner = TurnRef.of(SessionRef.of("scope", "session"), "turn");
        assertThatThrownBy(() -> f.store.retainArtifact(ref, artifact.length - 1, owner)).isInstanceOf(IllegalStateException.class);
        try (var pins = Files.list(f.pins)) { assertThat(pins.count()).isZero(); }
        f.store.retainArtifact(ref, artifact.length, owner);
        byte[] originalPin;
        try (var pins = Files.list(f.pins)) { originalPin = Files.readAllBytes(pins.findFirst().orElseThrow()); }
        FileRetainedContent.open(f.content, f.pins).retainArtifact(ref, artifact.length, owner);
        try (var pins = Files.list(f.pins)) {
            var all = pins.toList(); assertThat(all).hasSize(1); assertThat(Files.readAllBytes(all.get(0))).containsExactly(originalPin);
        }
        Files.write(f.content.resolve(ref.substring(7)), new byte[]{7, 5, 3, 1});
        assertThatThrownBy(() -> f.store.retainArtifact(ref, artifact.length, owner)).isInstanceOf(IllegalStateException.class);
    }
    @Test void emptyStdinHasStandardDigestAndSurvivesDuplicateImportAndReopen() throws Exception {
        Fixture f = fixture("INTEGRATION_TEST_ONLY");
        assertThat(f.store.put(new byte[0])).isEqualTo(EMPTY_SHA256);
        assertThat(f.store.put(new byte[0])).isEqualTo(EMPTY_SHA256);
        FileRetainedContent reopened = FileRetainedContent.open(f.content, f.pins);
        assertThat(reopened.put(new byte[0])).isEqualTo(EMPTY_SHA256);
        assertThat(reopened.content(EMPTY_SHA256, "opaque-bytes/v1")).isEmpty();
        try (InputStream input = reopened.openArtifact(EMPTY_SHA256)) {
            assertThat(input.read()).isEqualTo(-1);
            assertThat(input.readAllBytes()).isEmpty();
        }
        assertThat(Files.size(f.content.resolve(EMPTY_SHA256.substring(7)))).isZero();
        // Two pre-existing qualification blobs plus the one immutable empty payload.
        try (var files = Files.list(f.content)) { assertThat(files.count()).isEqualTo(3); }
    }
    @Test void zeroBytePinsKeepExactTurnAndReleaseOwnershipAcrossReopen() throws Exception {
        Fixture f = fixture("INTEGRATION_TEST_ONLY");
        f.store.put(new byte[0]);
        TurnRef first = TurnRef.of(SessionRef.of("scope-a", "session"), "turn");
        TurnRef otherScope = TurnRef.of(SessionRef.of("scope-b", "session"), "turn");
        f.store.retainArtifact(EMPTY_SHA256, 0, first);
        f.store.retainReleaseArtifact(EMPTY_SHA256, 0, RELEASE);
        FileRetainedContent reopened = FileRetainedContent.open(f.content, f.pins);
        reopened.retainArtifact(EMPTY_SHA256, 0, first);
        reopened.retainArtifact(EMPTY_SHA256, 0, otherScope);
        reopened.retainReleaseArtifact(EMPTY_SHA256, 0, RELEASE);
        reopened.retainReleaseArtifact(EMPTY_SHA256, 0, DESCRIPTOR);
        List<RawJsonValue.ObjectValue> actual = new ArrayList<>();
        try (var files = Files.list(f.pins)) {
            for (Path path : files.toList()) {
                actual.add(StrictJsonReader.read(Files.readAllBytes(path), 16384).root());
            }
        }
        assertThat(actual).usingRecursiveFieldByFieldElementComparator().containsExactlyInAnyOrder(
                emptyPin("{\"kind\":\"TURN\",\"turnRef\":{\"scope\":\"scope-a\",\"sessionId\":\"session\",\"turnId\":\"turn\"}}"),
                emptyPin("{\"kind\":\"TURN\",\"turnRef\":{\"scope\":\"scope-b\",\"sessionId\":\"session\",\"turnId\":\"turn\"}}"),
                emptyPin("{\"kind\":\"RELEASE\",\"releaseRef\":\"" + RELEASE + "\"}"),
                emptyPin("{\"kind\":\"RELEASE\",\"releaseRef\":\"" + DESCRIPTOR + "\"}"));
    }
    @Test void emptyArtifactDoesNotRelaxLengthDigestOrPresenceChecks() throws Exception {
        Fixture f = fixture("INTEGRATION_TEST_ONLY");
        f.store.put(new byte[0]);
        TurnRef owner = TurnRef.of(SessionRef.of("scope", "session"), "turn");
        assertThatThrownBy(() -> f.store.retainArtifact(EMPTY_SHA256, -1, owner)).isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> f.store.retainReleaseArtifact(EMPTY_SHA256, -1, RELEASE)).isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> f.store.retainArtifact(EMPTY_SHA256, 1, owner)).isInstanceOf(IllegalStateException.class);
        assertThatThrownBy(() -> f.store.retainReleaseArtifact(EMPTY_SHA256, 1, RELEASE)).isInstanceOf(IllegalStateException.class);
        String nonempty = f.store.put(new byte[]{1});
        assertThatThrownBy(() -> f.store.retainArtifact(nonempty, 0, owner)).isInstanceOf(IllegalStateException.class);
        Files.write(f.content.resolve(DESCRIPTOR.substring(7)), new byte[0]);
        assertThatThrownBy(() -> f.store.content(DESCRIPTOR, "opaque-bytes/v1")).isInstanceOf(IllegalStateException.class);
        assertThatThrownBy(() -> f.store.retainArtifact(DESCRIPTOR, 0, owner)).isInstanceOf(IllegalStateException.class);
        Files.delete(f.content.resolve(EMPTY_SHA256.substring(7)));
        assertThatThrownBy(() -> f.store.content(EMPTY_SHA256, "opaque-bytes/v1")).isInstanceOf(IllegalStateException.class);
        assertThatThrownBy(() -> f.store.openArtifact(EMPTY_SHA256)).isInstanceOf(IllegalStateException.class);
        assertThatThrownBy(() -> f.store.retainReleaseArtifact(EMPTY_SHA256, 0, RELEASE)).isInstanceOf(IllegalStateException.class);
        try (var files = Files.list(f.pins)) { assertThat(files.count()).isZero(); }
    }
    @Test void emptyOpaqueBytesDoNotBecomeValidStructuredMaterial() throws Exception {
        Fixture f = fixture("INTEGRATION_TEST_ONLY");
        f.store.put(new byte[0]);
        assertThat(f.store.content(EMPTY_SHA256, "opaque-bytes/v1")).isEmpty();
        assertThatThrownBy(() -> f.store.content(EMPTY_SHA256, "cfa.artifact-pin/1"))
                .isInstanceOfSatisfying(WireDecodeException.class,
                        failure -> assertThat(failure.reason()).isEqualTo(WireDecodeException.Reason.INVALID_JSON));
    }
    private static RawJsonValue.ObjectValue emptyPin(String owner) {
        String expected = "{\"schema\":\"cfa.artifact-pin/1\",\"artifactRef\":\"" + EMPTY_SHA256
                + "\",\"byteLength\":\"0\",\"owner\":" + owner + "}";
        return StrictJsonReader.read(expected.getBytes(StandardCharsets.UTF_8), 16384).root();
    }
    @Test void capturesWholeLogicalTreeIncludingLegalLinksAndProducesStableContentAddress() throws Exception {
        Path home = Files.createDirectory(temporary.resolve("home")), content = Files.createDirectory(temporary.resolve("content"));
        Files.createDirectories(home.resolve("lib/nested")); Files.createDirectory(home.resolve("empty"));
        Files.writeString(home.resolve("release"), "actual release"); Files.write(home.resolve("lib/nested/module"), new byte[]{2, 4, 6});
        Files.createSymbolicLink(home.resolve("alias"), Path.of("lib/nested/module"));
        var first = MeasuredRuntime.captureDistribution(home, content);
        var second = MeasuredRuntime.captureDistribution(home, content);
        assertThat(first).isEqualTo(second);
        byte[] bytes = Files.readAllBytes(content.resolve(first.digest().substring(7)));
        assertThat(FileContentSupport.digest(bytes)).isEqualTo(first.digest()); assertThat(bytes.length).isEqualTo(first.byteLength());
        Map<String, byte[]> entries = new TreeMap<>();
        try (var zip = new ZipInputStream(new ByteArrayInputStream(bytes))) {
            ZipEntry entry; while ((entry = zip.getNextEntry()) != null) entries.put(entry.getName(), zip.readAllBytes());
        }
        assertThat(entries.keySet()).containsExactlyInAnyOrder("release", "lib/", "lib/nested/", "lib/nested/module", "empty/", "alias", "META-INF/compileflow-runtime-tree.json");
        assertThat(entries.get("alias")).containsExactly(new byte[]{2, 4, 6});
        assertThat(new String(entries.get("META-INF/compileflow-runtime-tree.json"), StandardCharsets.UTF_8))
                .contains("\"linkTarget\":\"lib/nested/module\"");
        Files.write(home.resolve("lib/nested/module"), new byte[]{2, 4, 8});
        assertThat(MeasuredRuntime.captureDistribution(home, content).digest()).isNotEqualTo(first.digest());
    }
    @Test void releaseImportAndRootNeverInventATurnAndCanBeReopened() throws Exception {
        Fixture f = fixture("LIVE"); byte[] original = new byte[]{11, 12, 13};
        String digest = f.store.put(original); original[0] = 0;
        assertThat(f.store.content(digest, "opaque-bytes/v1")).containsExactly(new byte[]{11, 12, 13});
        f.store.retainReleaseArtifact(digest, 3, RELEASE);
        FileRetainedContent.open(f.content, f.pins).retainReleaseArtifact(digest, 3, RELEASE);
        try (var files = Files.list(f.pins)) {
            var all = files.toList(); assertThat(all).hasSize(1);
            String retained = Files.readString(all.get(0));
            assertThat(retained).contains("\"kind\":\"RELEASE\"", RELEASE).doesNotContain("turnRef", "sessionId");
        }
    }
    @Test void runtimeTreeRejectsEscapingLinksAndCycles() throws Exception {
        Path home = Files.createDirectory(temporary.resolve("home")), content = Files.createDirectory(temporary.resolve("content"));
        Files.writeString(temporary.resolve("outside"), "not part of java.home");
        Files.createSymbolicLink(home.resolve("escape"), Path.of("../outside"));
        assertThatThrownBy(() -> MeasuredRuntime.captureDistribution(home, content)).isInstanceOf(IOException.class);
        Files.delete(home.resolve("escape")); Files.createSymbolicLink(home.resolve("cycle"), Path.of("."));
        assertThatThrownBy(() -> MeasuredRuntime.captureDistribution(home, content)).isInstanceOf(IOException.class);
        try (var files = Files.list(content)) { assertThat(files.count()).isZero(); }
    }
}
