package io.github.ohyusu.longo.protocol.decode;

import io.github.ohyusu.longo.api.profile.EffectiveProfile;
import io.github.ohyusu.longo.api.profile.GuaranteeRef;
import io.github.ohyusu.longo.api.profile.ProfileOffer;
import io.github.ohyusu.longo.api.session.ParentScopeView;
import io.github.ohyusu.longo.api.session.ReadCut;
import io.github.ohyusu.longo.api.session.ReceiptCoverage;
import io.github.ohyusu.longo.api.wire.SessionObservationCodec;
import io.github.ohyusu.longo.protocol.json.StrictJsonReader;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Comparator;
import java.util.List;
import org.junit.jupiter.api.Test;
import static org.junit.jupiter.api.Assertions.*;

class ObservationProfileOfferContractTest {
    @Test void creationScopeRoundTripsClosedCapabilitiesWithoutQualifyingTheOffer() {
        var declarations = new ArrayList<List<EffectiveProfile.Capability>>();
        declarations.add(List.of());
        declarations.add(Arrays.stream(EffectiveProfile.Capability.values())
                .sorted(Comparator.comparing(Enum::name)).toList());
        for (var capability : EffectiveProfile.Capability.values()) declarations.add(List.of(capability));
        for (var capabilities : declarations) {
            ParentScopeView original = parent(capabilities);
            byte[] body = SessionObservationCodec.encode(original).bytes();
            assertEquals(original, ObservationReader.parentScope(body));
            assertEquals(original, ObservationReader.parentScope(StrictJsonReader.read(body, ObservationReader.MAX_BYTES)));
        }
    }

    @Test void unknownCapabilityRemainsUnsupportedInsteadOfAnEmptyOffer() {
        String good = text(SessionObservationCodec.encode(parent(List.of(EffectiveProfile.Capability.TURN_PAUSE))).bytes());
        String unknown = good.replace("\"TURN_PAUSE\"", "\"UNRECOGNIZED_CAPABILITY\"");
        assertNotEquals(good, unknown);
        assertEquals(ObservationReadException.Reason.UNSUPPORTED_REQUIRED_SEMANTICS,
                assertThrows(ObservationReadException.class, () -> ObservationReader.parentScope(bytes(unknown))).reason());
    }

    @Test void malformedOrMissingCapabilitiesRemainInvalidAndUnknownFieldsRemainUnsupported() {
        String good = text(SessionObservationCodec.encode(parent(List.of(EffectiveProfile.Capability.TURN_PAUSE))).bytes());
        for (String bad : List.of(
                good.replace("\"capabilities\":[\"TURN_PAUSE\"]", "\"capabilities\":4"),
                good.replace("\"capabilities\":[\"TURN_PAUSE\"],", ""),
                good.replace("\"TURN_PAUSE\"", "\"TURN_PAUSE\",\"TURN_PAUSE\""))) {
            assertNotEquals(good, bad);
            assertEquals(ObservationReadException.Reason.INVALID_OBSERVATION,
                    assertThrows(ObservationReadException.class, () -> ObservationReader.parentScope(bytes(bad))).reason());
        }
        for (String bad : List.of(
                good.replace("\"capabilities\":", "\"extra\":true,\"capabilities\":"),
                good.replace("\"id\":\"vendor.unverified\"", "\"id\":\"vendor.unverified\",\"extra\":true"))) {
            assertNotEquals(good, bad);
            assertEquals(ObservationReadException.Reason.UNSUPPORTED_REQUIRED_SEMANTICS,
                    assertThrows(ObservationReadException.class, () -> ObservationReader.parentScope(bytes(bad))).reason());
        }
    }

    @Test void managedContextOfferRetainsExactSummaryGuarantees() throws Exception {
        try (var input = getClass().getResourceAsStream("/managed-summary-profile/pg-session-v7.json")) {
            assertNotNull(input);
            var profile = ProfileReaderV1.readEffective(input.readAllBytes(), 1_048_576);
            var value = profile.value();
            var offer = ProfileOffer.of(value.id(), value.capabilities(), value.guarantees());
            assertTrue(offer.capabilities().contains(EffectiveProfile.Capability.CONTEXT));
            assertTrue(offer.guarantees().contains(GuaranteeRef.of("cfa.context.shared-model-budget", 1)));
            var original = ParentScopeView.of("parent-scope", ReadCut.of("parent-scope", 0, "view-1",
                    Instant.parse("2026-10-27T00:00:00Z")), ReceiptCoverage.of(0), List.of(offer));
            var encoded = SessionObservationCodec.encode(original).bytes();
            assertEquals(original, ObservationReader.parentScope(encoded));
            assertEquals(original, ObservationReader.parentScope(StrictJsonReader.read(encoded, ObservationReader.MAX_BYTES)));
        }
    }

    private static ParentScopeView parent(List<EffectiveProfile.Capability> capabilities) {
        // Offers preserve valid unknown owners and guarantees; they do not prove executable capabilities.
        var offer = ProfileOffer.of("vendor-owner", capabilities, List.of(GuaranteeRef.of("vendor.unverified", 1)));
        return ParentScopeView.of("parent-scope", ReadCut.of("parent-scope", 0, "view-1",
                Instant.parse("2026-10-27T00:00:00Z")), ReceiptCoverage.of(0), List.of(offer));
    }
    private static byte[] bytes(String value) { return value.getBytes(StandardCharsets.UTF_8); }
    private static String text(byte[] value) { return new String(value, StandardCharsets.UTF_8); }
}
