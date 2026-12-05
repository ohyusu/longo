package io.github.ohyusu.longo.protocol.decode;

import java.io.IOException;
import java.security.NoSuchAlgorithmException;
import io.github.ohyusu.longo.api.profile.EffectiveProfile;
import io.github.ohyusu.longo.api.profile.ProfileOffer;
import io.github.ohyusu.longo.api.wire.ProfileCodec;
import io.github.ohyusu.longo.protocol.json.RawJsonValue;
import io.github.ohyusu.longo.protocol.json.StrictJsonReader;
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

class ProfileReaderContractTest {
    private static final int CAP = 1024 * 1024;

    @ParameterizedTest(name = "{0}")
    @MethodSource("fixtures")
    void independentProfilesAndOffersExerciseTheActualByteAndObjectEntrypoints(Fixture fixture) {
        byte[] raw = resource(fixture.file());
        assertEquals(fixture.length(), raw.length);
        assertEquals(fixture.digest(), sha(raw));
        RawJsonValue.ObjectValue object = StrictJsonReader.read(raw, CAP).root();
        if (!fixture.reason().equals("PASS")) {
            var reason = ProfileReadException.Reason.valueOf(fixture.reason());
            rejected(reason, () -> read(fixture.kind(), raw));
            rejected(reason, () -> read(fixture.kind(), object));
            return;
        }
        if (fixture.kind().equals("EFFECTIVE")) {
            EffectiveProfile fromBytes = ProfileReaderV1.readEffective(raw, CAP);
            EffectiveProfile fromObject = ProfileReaderV1.readEffective(object);
            byte[] canonicalValue = resource(fixture.id() + ".value.json");
            for (EffectiveProfile profile : List.of(fromBytes, fromObject)) {
                assertArrayEquals(canonicalValue, ProfileCodec.encode(profile.value()).bytes());
                assertEquals(sha(canonicalValue), profile.digest());
                assertNotEquals(sha(raw), profile.digest(), "Wrapper bytes are not the value digest");
                assertEquals(profile.digest(), string(object.members().get("digest")));
                var limits = profile.value().limits().session();
                assertEquals(2 * limits.maxAcceptedTurns() + limits.maxExtraCancelCommands()
                        + limits.maxAcceptedTurns() * limits.maxInteractionsPerTurn() + 2, limits.maxAcceptedCommands());
                assertEquals(1, limits.maxActiveTurns());
                if (profile.value().execution() instanceof EffectiveProfile.PgExecution pg) {
                    assertTrue(pg.qualificationRef().matches("sha256:[0-9a-f]{64}"));
                    // Structure preserves the unverified reference; this test does not assert LIVE qualification.
                    if (fixture.id().startsWith("alternate-authority")) {
                        assertEquals("sha256:" + "0".repeat(64), pg.qualificationRef());
                    }
                }
            }
            Arrays.fill(raw, (byte) 0);
            assertArrayEquals(canonicalValue, ProfileCodec.encode(fromBytes.value()).bytes());
        } else {
            for (ProfileOffer offer : List.of(ProfileReaderV1.readOffer(raw, CAP), ProfileReaderV1.readOffer(object))) {
                assertEquals(string(object.members().get("id")), offer.id());
                var expectedCapabilities = ((RawJsonValue.ArrayValue) object.members().get("capabilities")).elements()
                        .stream().map(ProfileReaderContractTest::string).map(EffectiveProfile.Capability::valueOf).toList();
                assertEquals(expectedCapabilities, offer.capabilities());
                assertThrows(UnsupportedOperationException.class, () -> offer.capabilities().clear());
                var expected = ((RawJsonValue.ArrayValue) object.members().get("guarantees")).elements();
                assertEquals(expected.size(), offer.guarantees().size());
                for (int i = 0; i < expected.size(); i++) {
                    var item = (RawJsonValue.ObjectValue) expected.get(i);
                    assertEquals(string(item.members().get("id")), offer.guarantees().get(i).id());
                    assertEquals(Long.parseLong(string(item.members().get("version"))),
                            offer.guarantees().get(i).version());
                }
                assertThrows(UnsupportedOperationException.class, () -> offer.guarantees().clear());
            }
        }
    }

    @Test
    void wrapperFieldsAndRawCounterTypesCannotBeRepairedFromDefaults() {
        for (String body : List.of("{}", "{\"value\":{}}", "{\"digest\":\"sha256:" + "0".repeat(64) + "\"}")) {
            rejected(ProfileReadException.Reason.INVALID_PROFILE, () -> ProfileReaderV1.readEffective(utf8(body), CAP));
        }
        String original = new String(resource("effective-pg-session.json"), StandardCharsets.UTF_8);
        for (String bad :
                List.of(original.replace("\"capabilities\":[]", "\"capabilities\":1"),
                        original.replace("\"retryBackoffSeconds\":[\"1\"", "\"retryBackoffSeconds\":[1"),
                        original.replace("\"version\":\"1\"", "\"version\":1"))) {
            rejected(ProfileReadException.Reason.INVALID_PROFILE, () -> ProfileReaderV1.readEffective(utf8(bad), CAP));
        }
    }

    @Test
    void explicitTransportByteLimitDoesNotActAsAProfileDefaultOrAcceptATrailingRoot() {
        for (Fixture fixture : fixtures()
            .filter(f -> f.reason().equals("PASS"))
            .limit(3)
            .toList()) {
            byte[] raw = resource(fixture.file());
            assertDoesNotThrow(() -> ProfileReaderV1.readEffective(raw, raw.length));
            rejected(ProfileReadException.Reason.BYTE_LIMIT, () -> ProfileReaderV1.readEffective(raw, raw.length - 1));
            byte[] trailing = utf8(new String(raw, StandardCharsets.UTF_8) + " {}");
            rejected(ProfileReadException.Reason.INVALID_PROFILE, () -> ProfileReaderV1.readEffective(trailing, CAP));
        }
        byte[] offer = resource("offer-empty.json");
        assertDoesNotThrow(() -> ProfileReaderV1.readOffer(offer, offer.length));
        rejected(ProfileReadException.Reason.BYTE_LIMIT, () -> ProfileReaderV1.readOffer(offer, offer.length - 1));
    }

    private static Object read(String kind, byte[] raw) {
        return kind.equals("EFFECTIVE") ? ProfileReaderV1.readEffective(raw, CAP) : ProfileReaderV1.readOffer(raw, CAP);
    }

    private static Object read(String kind, RawJsonValue.ObjectValue object) {
        return kind.equals("EFFECTIVE") ? ProfileReaderV1.readEffective(object) : ProfileReaderV1.readOffer(object);
    }

    private static String string(RawJsonValue value) {
        return ((RawJsonValue.StringValue) value).value();
    }

    private static byte[] utf8(String text) {
        return text.getBytes(StandardCharsets.UTF_8);
    }

    private static void rejected(ProfileReadException.Reason reason, Executable action) {
        var failure = assertThrows(ProfileReadException.class, action);
        assertEquals(reason, failure.reason());
        assertNull(failure.getCause());
        assertEquals(0, failure.getSuppressed().length);
        assertFalse(failure.toString().contains("secret"));
    }

    private static String sha(byte[] bytes) {
        try {
            return "sha256:" + HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(bytes));
        } catch (NoSuchAlgorithmException impossible) {
            throw new AssertionError(impossible);
        }
    }

    private static byte[] resource(String name) {
        try (InputStream input = ProfileReaderContractTest.class.getResourceAsStream("/profile-contract/" + name)) {
            assertNotNull(input, name);
            return input.readAllBytes();
        } catch (IOException failure) {
            throw new AssertionError(failure);
        }
    }

    static Stream<Fixture> fixtures() {
        try (InputStream input = ProfileReaderContractTest.class.getResourceAsStream("/profile-contract/index.tsv")) {
            assertNotNull(input);
            var reader = new BufferedReader(new InputStreamReader(input, StandardCharsets.UTF_8));
            List<Fixture> values = reader.lines().map(line -> {
                String[] columns = line.split("\t", -1);
                assertEquals(6, columns.length);
                return new Fixture(columns[0], columns[1], columns[2], columns[3], columns[4],
                        Integer.parseInt(columns[5]));
            }).toList();
            assertEquals(304, values.size());
            return values.stream();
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
