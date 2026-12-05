package io.github.ohyusu.longo.protocol.decode;

import org.junit.jupiter.api.function.Executable;
import static org.junit.jupiter.api.Assertions.*;
import io.github.ohyusu.longo.api.session.EffectEvidence;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.*;
import org.junit.jupiter.api.Test;

class EffectEvidenceReaderContractTest {
    @Test
    void strictReaderPreservesIndependentGoldenBytesAndSourceOrder() throws Exception {
        for (String name : List.of("read", "not-dispatched", "write", "unknown")) {
            byte[] bytes = golden(name);
            var result = ContentMaterials.readEffectEvidence(bytes, digest(bytes), bytes.length);
            assertEquals(EffectEvidence.SCHEMA, result.evidence().schema());
            assertArrayEquals(bytes, result.canonicalMaterial().bytes());
            assertEquals(List.of("sha256:" + "a".repeat(64), "sha256:" + "b".repeat(64)), result
                        .evidence()
                        .sourceRefs());
            assertArrayEquals(bytes, ContentMaterials
                        .adoptEffectEvidence(result.evidence())
                        .canonicalMaterial()
                        .bytes());
        }
    }

    @Test
    void exactDigestLengthCanonicalityAndSixteenKiBBoundAreEnforced() throws Exception {
        byte[] value = golden("read");
        fail(MaterialReadException.Reason.DIGEST_MISMATCH, () -> ContentMaterials.readEffectEvidence(value,
                "sha256:" + "0".repeat(64), value.length));
        fail(MaterialReadException.Reason.LENGTH_MISMATCH, () -> ContentMaterials.readEffectEvidence(value,
                digest(value), value.length - 1));
        fail(MaterialReadException.Reason.BYTE_LIMIT, () -> ContentMaterials.readEffectEvidence(value, digest(value),
                16385));
        byte[] huge = new byte[16385];
        Arrays.fill(huge, (byte) ' ');
        fail(MaterialReadException.Reason.BYTE_LIMIT, () -> ContentMaterials.readEffectEvidence(huge, digest(huge),
                huge.length));
        fail(MaterialReadException.Reason.NON_CANONICAL, () -> read(new String(value, StandardCharsets.UTF_8) + "\n"));
        fail(MaterialReadException.Reason.UNSUPPORTED_SCHEMA, () -> read(text("read").replace("/v1", "/v2")));
    }

    @Test
    void rejectsUnknownMissingDuplicateNullFieldsAndMalformedSourceOrTime() throws Exception {
        String original = text("read");
        List<String> invalid = new ArrayList<>();
        invalid.add(original.replace("{\"basis\"", "{\"extra\":true,\"basis\""));
        invalid.add(original.replace("\"basis\":\"READ_RESULT\",", ""));
        invalid.add(original.replace("\"basis\":\"READ_RESULT\"", "\"basis\":null"));
        invalid.add(original.replace("\"basis\":\"READ_RESULT\"",
                "\"basis\":\"READ_RESULT\",\"basis\":" + "\"READ_RESULT\""));
        invalid.add(original.replace("READ_RESULT", "FUTURE_BASIS"));
        invalid.add(original.replace("\"scope\":\"scope-1\"", "\"scope\":\"scope-1\",\"extra\":true"));
        invalid.add(original.replace(".123456Z", ".1234567Z"));
        invalid.add(original.replace("sha256:" + "b".repeat(64), "sha256:" + "a".repeat(64)));
        invalid.add(original.replace("sha256:" + "a".repeat(64), "sha256:A" + "a".repeat(63)));
        invalid.add(original.replace("[\"sha256:" + "a".repeat(64) + "\",\"sha256:" + "b".repeat(64) + "\"]", "[]"));
        for (String bad : invalid) {
            fail(MaterialReadException.Reason.INVALID_MATERIAL, () -> read(bad));
        }
    }

    @Test
    void decoderRejectsBasisKindAndKnowledgeContradictionsBeforeAdoption() throws Exception {
        for (String bad :
                List.of(text("read").replace("\"effectKind\":\"READ\"", "\"effectKind\":\"WRITE\""),
                        text("write").replace("\"effectKind\":\"WRITE\"", "\"effectKind\":\"READ\""),
                        text("not-dispatched").replace("NOT_DISPATCHED", "ACKNOWLEDGED"),
                        text("unknown").replace("\"effectKnowledge\":\"UNKNOWN\"",
                                "\"effectKnowledge\":" + "\"APPLIED\""))) {
            fail(MaterialReadException.Reason.INVALID_MATERIAL, () -> read(bad));
        }
    }

    @Test
    void targetReceiptPreservesAllIndependentEffectKnowledgeValues() throws Exception {
        for (String knowledge : List.of("APPLIED", "NOT_APPLIED", "UNKNOWN")) {
            var decoded = read(text("write").replace("\"effectKnowledge\":\"APPLIED\"",
                    "\"effectKnowledge\":\"" + knowledge + "\""));
            assertEquals(EffectEvidence.Basis.TARGET_RECEIPT, decoded.evidence().basis());
            assertEquals(knowledge, decoded.evidence().effectKnowledge().name());
            assertEquals("WRITE", decoded.evidence().effectKind().name());
            assertEquals("ACKNOWLEDGED", decoded.evidence().dispatchKnowledge().name());
            assertArrayEquals(decoded.canonicalMaterial().bytes(), ContentMaterials
                    .adoptEffectEvidence(decoded.evidence()).canonicalMaterial().bytes());
        }
    }

    private static ContentMaterials.EffectEvidenceMaterial read(String text) throws Exception {
        byte[] bytes = text.getBytes(StandardCharsets.UTF_8);
        return ContentMaterials.readEffectEvidence(bytes, digest(bytes), bytes.length);
    }

    private static String text(String name) throws Exception {
        return new String(golden(name), StandardCharsets.UTF_8);
    }

    private static byte[] golden(String name) throws Exception {
        Properties properties = new Properties();
        try (var in = EffectEvidenceReaderContractTest.class.getResourceAsStream("/effect-evidence-golden.properties")) {
            properties.load(in);
        }
        return Base64.getDecoder().decode(properties.getProperty(name + ".bytes"));
    }

    private static String digest(byte[] bytes) throws Exception {
        return "sha256:" + HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(bytes));
    }

    private static void fail(MaterialReadException.Reason reason, Executable action) {
        assertEquals(reason, assertThrows(MaterialReadException.class, action).reason());
    }
}
