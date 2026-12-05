package io.github.ohyusu.longo.protocol.decode;

import io.github.ohyusu.longo.api.session.InteractionRef;
import io.github.ohyusu.longo.api.session.PreparedBusinessView;
import io.github.ohyusu.longo.api.session.SessionRef;
import io.github.ohyusu.longo.api.session.TurnRef;
import io.github.ohyusu.longo.api.wire.PublicContentCodec;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.Instant;
import java.util.HexFormat;
import java.util.List;
import org.junit.jupiter.api.Test;
import static org.junit.jupiter.api.Assertions.*;

class BusinessPreparedViewContractTest {
    private static final InteractionRef INTERACTION = InteractionRef.of(
            TurnRef.of(SessionRef.of("business-scope", "session-1"), "turn-1"), "approval-1");
    private static final Instant EXPIRES = Instant.parse("2026-11-18T12:00:00.123456Z");
    private static final Instant DEADLINE = Instant.parse("2026-11-18T11:00:00.123456Z");

    @Test
    void writerReaderRetainsOriginalKeyInputTargetAndPrivateApprovalReference() {
        String input = " { \"amount\" : \"10.00\", \"note\" : \"原输入 e\u0301 <img src=x>\" }\n";
        var expected = view(" scope ", " order-42 😀 ", input);
        var written = PublicContentCodec.preparedCallView(expected);
        var decoded = ContentMaterials.readPreparedCallView(written.bytes(), written.digest(), written.bytes().length);
        var actual = assertInstanceOf(PreparedBusinessView.class, decoded.view());
        assertEquals(expected, actual);
        assertEquals(" scope ", actual.businessScope());
        assertEquals(" order-42 😀 ", actual.businessKey());
        assertEquals(input, actual.finalInput());
        assertEquals(9_007_199_254_740_993L, actual.interactionRevision());
        assertEquals(d(1), actual.preparedCallRef());
        assertNotEquals(actual.preparedCallRef(), decoded.canonicalMaterial().digest());
        assertArrayEquals(written.bytes(), decoded.canonicalMaterial().bytes());
        assertEquals(expected.target(), actual.target());
        for (Object value : List.of(actual, actual.target(), actual.implementation(), decoded)) {
            assertEquals(value.getClass().getSimpleName() + "[redacted]", value.toString());
        }
    }

    @Test
    void schemaKindEffectAndRecoveryDispatchRemainClosed() {
        String json = json(view("scope", "key", "{}"));
        reject(MaterialReadException.Reason.UNSUPPORTED_SCHEMA, json.replace(PreparedBusinessView.SCHEMA,
                "cfa.prepared-business-view/2"));
        for (String invalid : List.of(
                json.replace(PreparedBusinessView.KIND, "WORKSPACE_COMMAND"),
                json.replace("\"effectKind\":\"WRITE\"", "\"effectKind\":\"READ\""),
                json.replace(PreparedBusinessView.RECOVERY_KIND, "OBSERVE_ORIGINAL_ATTEMPT"),
                json.replace("\"interactionRevision\":\"9007199254740993\"", "\"interactionRevision\":9007199254740993"),
                json.replace("\"interactionRevision\":\"9007199254740993\"", "\"interactionRevision\":\"0\""))) {
            reject(MaterialReadException.Reason.INVALID_MATERIAL, invalid);
        }
    }

    @Test
    void unknownMissingAndDuplicateFieldsAreRejectedAtEveryOwnerAndTargetBoundary() {
        String json = json(view("scope", "key", "{}"));
        reject(MaterialReadException.Reason.INVALID_MATERIAL,
                "{\"privateValue\":\"secret-not-on-wire\"," + json.substring(1));
        for (String nested : List.of("interactionRef", "turnRef", "sessionRef", "target")) {
            reject(MaterialReadException.Reason.INVALID_MATERIAL, json.replace("\"" + nested + "\":{",
                    "\"" + nested + "\":{\"privateValue\":\"secret-not-on-wire\","));
        }
        reject(MaterialReadException.Reason.INVALID_MATERIAL,
                json.replace("\"businessKey\":\"key\",", ""));
        reject(MaterialReadException.Reason.INVALID_MATERIAL,
                json.replace("\"businessKey\":\"key\"", "\"businessKey\":\"key\",\"businessKey\":\"another\""));
    }

    @Test
    void businessKeysKeepWhitespaceAndApplyExactUtf16BoundsWithoutNormalization() {
        String maximum = "😀".repeat(128);
        var accepted = view(maximum, maximum, "{}");
        assertEquals(accepted, read(PublicContentCodec.preparedCallView(accepted).bytes()).view());
        String json = json(view("scope", "key", "{}"));
        for (String invalidKey : List.of(" ", "\\t\\u2003", "key\\u0000", "😀".repeat(129))) {
            reject(MaterialReadException.Reason.INVALID_MATERIAL,
                    json.replace("\"businessKey\":\"key\"", "\"businessKey\":\"" + invalidKey + "\""));
            reject(MaterialReadException.Reason.INVALID_MATERIAL,
                    json.replace("\"businessScope\":\"scope\"", "\"businessScope\":\"" + invalidKey + "\""));
        }
        reject(MaterialReadException.Reason.INVALID_MATERIAL,
                json.replace("\"businessKey\":\"key\"", "\"businessKey\":\"\\ud800\""));
    }

    @Test
    void finalInputUsesUtf8BytesAndRetainsTheExactMaximumPayload() {
        String maximum = "\"" + "界".repeat(10_922) + "\"";
        assertEquals(32_768, maximum.getBytes(StandardCharsets.UTF_8).length);
        var accepted = view("scope", "key", maximum);
        var actual = (PreparedBusinessView) read(PublicContentCodec.preparedCallView(accepted).bytes()).view();
        assertEquals(maximum, actual.finalInput());
        String json = json(view("scope", "key", "{}"));
        reject(MaterialReadException.Reason.INVALID_MATERIAL, json.replace("\"finalInput\":\"{}\"",
                "\"finalInput\":\"" + "界".repeat(10_923) + "\""));
        reject(MaterialReadException.Reason.INVALID_MATERIAL, json.replace("\"finalInput\":\"{}\"",
                "\"finalInput\":\"\\ud800\""));
    }

    @Test
    void deadlinesContentIdentityAndCanonicalBytesAreCheckedWithoutEchoingInput() {
        var written = PublicContentCodec.preparedCallView(view("scope", "key", "{}"));
        String json = new String(written.bytes(), StandardCharsets.UTF_8);
        reject(MaterialReadException.Reason.INVALID_MATERIAL, json.replace("11:00:00", "13:00:00"));
        reject(MaterialReadException.Reason.INVALID_MATERIAL, json.replace(".123456Z", ".1234567Z"));
        reject(MaterialReadException.Reason.NON_CANONICAL, " " + json);
        reject(MaterialReadException.Reason.NON_CANONICAL,
                json.replace("example.BusinessTool", " example.BusinessTool "));
        var digestFailure = assertThrows(MaterialReadException.class,
                () -> ContentMaterials.readPreparedCallView(written.bytes(), d(1), written.bytes().length));
        assertEquals(MaterialReadException.Reason.DIGEST_MISMATCH, digestFailure.reason());
        var lengthFailure = assertThrows(MaterialReadException.class,
                () -> ContentMaterials.readPreparedCallView(written.bytes(), written.digest(), written.bytes().length + 1));
        assertEquals(MaterialReadException.Reason.LENGTH_MISMATCH, lengthFailure.reason());
    }

    private static PreparedBusinessView view(String scope, String key, String input) {
        return new PreparedBusinessView(INTERACTION, 9_007_199_254_740_993L, d(1),
                new PreparedBusinessView.Implementation(d(2), "business-tool", d(3),
                        "example.BusinessTool", "business-write-v1"),
                new PreparedBusinessView.Target("authority", "tenant", "application", "account",
                        "production", "order", "order-42"),
                scope, key, d(4), input, EXPIRES, DEADLINE);
    }

    private static String json(PreparedBusinessView view) {
        return new String(PublicContentCodec.preparedCallView(view).bytes(), StandardCharsets.UTF_8);
    }

    private static String d(int digit) {
        return "sha256:" + Integer.toString(digit).repeat(64);
    }

    private static ContentMaterials.PreparedCallMaterial read(byte[] bytes) {
        try {
            String digest = "sha256:" + HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(bytes));
            return ContentMaterials.readPreparedCallView(bytes, digest, bytes.length);
        } catch (NoSuchAlgorithmException impossible) {
            throw new AssertionError(impossible);
        }
    }

    private static void reject(MaterialReadException.Reason expected, String json) {
        var failure = assertThrows(MaterialReadException.class, () -> read(json.getBytes(StandardCharsets.UTF_8)));
        assertEquals(expected, failure.reason());
        assertNull(failure.getCause());
        assertEquals(0, failure.getSuppressed().length);
        assertFalse(failure.toString().contains("secret-not-on-wire"));
    }
}
