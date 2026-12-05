package io.github.ohyusu.longo.protocol.decode;

import java.io.IOException;
import java.security.NoSuchAlgorithmException;
import io.github.ohyusu.longo.api.session.ArtifactDescriptor;
import io.github.ohyusu.longo.api.session.PreparedCallView;
import io.github.ohyusu.longo.api.wire.CanonicalMaterial;
import java.io.BufferedReader;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.Arrays;
import java.util.HexFormat;
import java.util.List;
import java.util.stream.Stream;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.function.Executable;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.MethodSource;
import static org.junit.jupiter.api.Assertions.*;

class ApprovalMaterialReaderContractTest {
    private static final int CAP = 16 * 1024 * 1024;

    @ParameterizedTest(name = "{0}")
    @MethodSource("fixtures")
    void fixedNormativeBytesExerciseClosedFieldsJoinsAndBothMaterialEntrypoints(Fixture fixture) {
        byte[] bytes = resource(fixture.file());
        assertEquals(fixture.length(), bytes.length, "Frozen fixture length");
        assertEquals(fixture.digest(), digest(bytes), "Frozen fixture identity");
        if (!fixture.reason().equals("PASS")) {
            rejected(MaterialReadException.Reason.valueOf(fixture.reason()), () -> read(fixture.kind(), bytes,
                    fixture.digest(), fixture.length()));
            return;
        }
        if (fixture.kind().equals("ARTIFACT")) {
            var material = ContentMaterials.readArtifactDescriptor(bytes, fixture.digest(), fixture.length());
            assertCanonical(fixture, material.canonicalMaterial(), bytes);
            ArtifactDescriptor value = material.descriptor();
            assertEquals("report-1", value.artifactId());
            assertEquals("application/pdf", value.mediaType());
            assertEquals(value.mediaType(), value.locator().mediaType());
            assertEquals("https://example.test/resources/report-1", value.locator().uri().toString());
            assertEquals("sha256:" + "1".repeat(64), value.contentDigest());
            assertEquals(fixture.id().equals("artifact-zero")
                    ? 0L
                    : fixture.id().equals("artifact-max-full") ? Long.MAX_VALUE : 1200L, value.byteLength());
            assertNotEquals(value.byteLength(), material.canonicalMaterial().byteLength());
            assertNotEquals(value.contentDigest(), material.canonicalMaterial().digest());
            assertCanonical(fixture, ContentMaterials.adoptArtifactDescriptor(value).canonicalMaterial(), bytes);
            assertFalse(material.toString().contains("report-1"));
            assertFalse(material.toString().contains("example.test"));
        } else {
            var material = ContentMaterials.readPreparedCallView(bytes, fixture.digest(), fixture.length());
            assertCanonical(fixture, material.canonicalMaterial(), bytes);
            PreparedCallView value = assertInstanceOf(PreparedCallView.class, material.view());
            assertEquals("session-scope", value.interactionRef().turnRef().sessionRef().scope());
            assertEquals("session-1", value.interactionRef().turnRef().sessionRef().sessionId());
            assertEquals("turn-1", value.interactionRef().turnRef().turnId());
            assertEquals("approval-1", value.interactionRef().interactionId());
            assertEquals("order-1", value.resource().resourceId());
            assertEquals(value.resource().resourceId(), value.finalParameters().orderId());
            assertEquals("orders", value.resource().namespace());
            assertEquals("refund", value.operation().identity().namespace());
            assertEquals(value.resource().targetAuthorityId(), value.operation().identity().targetAuthorityId());
            assertEquals(value.resource().tenantId(), value.operation().identity().tenantId());
            assertEquals(value.resource().applicationId(), value.operation().identity().applicationId());
            assertFalse(value.approvalDeadline().isAfter(value.callExpiresAt()));
            if (fixture.id().equals("prepared-distinct-bindings")) {
                assertEquals("sha256:" + "1".repeat(64), value.preparedCallRef());
                assertEquals("sha256:" + "2".repeat(64), value.implementation().releaseRef());
                assertEquals("sha256:" + "3".repeat(64), value.implementation().implementationArtifactRef());
                assertEquals("sha256:" + "4".repeat(64), value.implementation().sqlTemplateRef());
                assertEquals("sha256:" + "5".repeat(64), value.operation().intentRef());
            }
            if (fixture.id().equals("prepared-max")) {
                assertEquals(Long.MAX_VALUE, value.interactionRevision());
                assertEquals(Long.MAX_VALUE, value.finalParameters().amountMinor());
                assertEquals(Long.MAX_VALUE, value.finalParameters().expectedOrderVersion());
            }
            assertCanonical(fixture, ContentMaterials.adoptPreparedCallView(value).canonicalMaterial(), bytes);
            assertFalse(material.toString().contains("order-1"));
            assertFalse(material.toString().contains("merchant"));
            assertFalse(material.toString().contains("refund-1"));
        }
    }

    @Test
    void outerDigestAndLengthBindOriginalMaterialBytesNotEmbeddedArtifactOrPreparedIdentity() {
        for (Fixture fixture : fixtures().filter(f -> f.reason().equals("PASS")).toList()) {
            byte[] bytes = resource(fixture.file());
            rejected(MaterialReadException.Reason.LENGTH_MISMATCH, () -> read(fixture.kind(), bytes, fixture.digest(),
                    bytes.length - 1));
            rejected(MaterialReadException.Reason.LENGTH_MISMATCH, () -> read(fixture.kind(), bytes, fixture.digest(),
                    -1));
            rejected(MaterialReadException.Reason.DIGEST_MISMATCH, () -> read(fixture.kind(), bytes,
                    "sha256:" + "1".repeat(64), bytes.length));
            rejected(MaterialReadException.Reason.DIGEST_MISMATCH, () -> read(fixture.kind(), bytes,
                    fixture.digest().toUpperCase(), bytes.length));
            byte[] changed = bytes.clone();
            changed[changed.length - 2] ^= 1;
            rejected(MaterialReadException.Reason.DIGEST_MISMATCH, () -> read(fixture.kind(), changed, fixture.digest(),
                    changed.length));
        }
    }

    @Test
    void wrongMaterialKindAndOuterLimitsNeverSelectAReaderFromUntrustedContent() {
        byte[] artifact = resource("artifact-descriptor-exact-byte-identity.json");
        byte[] prepared = resource("prepared-view-final-public-parameters.json");
        rejected(MaterialReadException.Reason.UNSUPPORTED_SCHEMA, () -> ContentMaterials.readPreparedCallView(artifact,
                digest(artifact), artifact.length));
        rejected(MaterialReadException.Reason.UNSUPPORTED_SCHEMA, () -> ContentMaterials.readArtifactDescriptor(prepared,
                digest(prepared), prepared.length));
        byte[] oversized = new byte[CAP + 1];
        for (String kind : List.of("ARTIFACT", "PREPARED")) {
            rejected(MaterialReadException.Reason.BYTE_LIMIT, () -> read(kind, oversized, digest(oversized),
                    oversized.length));
            rejected(MaterialReadException.Reason.BYTE_LIMIT, () -> read(kind, artifact, digest(artifact),
                    Long.MAX_VALUE));
        }
    }

    @Test
    void adoptedAndDecodedMaterialsOwnBytesAndExposeOnlyRedactedDefaultRendering() {
        for (Fixture fixture : fixtures().filter(f -> f.reason().equals("PASS")).toList()) {
            byte[] bytes = resource(fixture.file());
            CanonicalMaterial material;
            if (fixture.kind().equals("ARTIFACT")) {
                var decoded = ContentMaterials.readArtifactDescriptor(bytes, fixture.digest(), bytes.length);
                assertFalse(decoded.descriptor().toString().contains("report-1"));
                material = decoded.canonicalMaterial();
            } else {
                var decoded = ContentMaterials.readPreparedCallView(bytes, fixture.digest(), bytes.length);
                assertFalse(decoded.view().toString().contains("order-1"));
                assertFalse(decoded.view().toString().contains("example.RefundTool"));
                material = decoded.canonicalMaterial();
            }
            Arrays.fill(bytes, (byte) 0);
            byte[] exposed = material.bytes();
            Arrays.fill(exposed, (byte) 0);
            assertArrayEquals(resource(fixture.file()), material.bytes());
            assertEquals(fixture.digest(), material.digest());
        }
    }

    private static Object read(String kind, byte[] bytes, String digest, long length) {
        return kind.equals("ARTIFACT")
                ? ContentMaterials.readArtifactDescriptor(bytes, digest, length)
                : ContentMaterials.readPreparedCallView(bytes, digest, length);
    }

    private static void assertCanonical(Fixture fixture, CanonicalMaterial material, byte[] bytes) {
        assertArrayEquals(bytes, material.bytes());
        assertEquals(fixture.digest(), material.digest());
        assertEquals(fixture.length(), material.byteLength());
    }

    private static void rejected(MaterialReadException.Reason expected, Executable action) {
        MaterialReadException failure = assertThrows(MaterialReadException.class, action);
        assertEquals(expected, failure.reason());
        assertNull(failure.getCause());
        assertEquals(0, failure.getSuppressed().length);
        assertFalse(failure.toString().contains("secret-not-on-wire"));
    }

    private static byte[] resource(String name) {
        try (InputStream input =
                ApprovalMaterialReaderContractTest.class.getResourceAsStream("/approval-material/" + name)) {
            assertNotNull(input, name);
            return input.readAllBytes();
        } catch (IOException failure) {
            throw new AssertionError(failure);
        }
    }

    private static String digest(byte[] bytes) {
        try {
            return "sha256:" + HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(bytes));
        } catch (NoSuchAlgorithmException impossible) {
            throw new AssertionError(impossible);
        }
    }

    static Stream<Fixture> fixtures() {
        try (InputStream input =
                ApprovalMaterialReaderContractTest.class.getResourceAsStream("/approval-material/index.tsv")) {
            assertNotNull(input);
            var reader = new BufferedReader(new InputStreamReader(input, StandardCharsets.UTF_8));
            List<Fixture> rows = reader.lines().map(line -> {
                String[] fields = line.split("\t", -1);
                assertEquals(6, fields.length);
                return new Fixture(fields[0], fields[1], fields[2], fields[3], fields[4], Integer.parseInt(fields[5]));
            }).toList();
            assertEquals(204, rows.size());
            return rows.stream();
        } catch (IOException failure) {
            throw new AssertionError(failure);
        }
    }

    record Fixture(String id, String kind, String reason, String file, String digest, int length) {
        @Override
        public String toString() {
            return id;
        }
    }
}
