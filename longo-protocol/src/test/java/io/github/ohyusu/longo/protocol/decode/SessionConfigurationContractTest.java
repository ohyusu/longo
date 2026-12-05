package io.github.ohyusu.longo.protocol.decode;

import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import io.github.ohyusu.longo.api.RunLimits;
import io.github.ohyusu.longo.api.profile.EffectiveProfile;
import io.github.ohyusu.longo.api.session.*;
import io.github.ohyusu.longo.api.wire.*;
import io.github.ohyusu.longo.protocol.json.StrictJsonReader;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.Optional;
import java.util.OptionalLong;
import java.util.Set;
import org.junit.jupiter.api.Test;
import static org.assertj.core.api.Assertions.*;

class SessionConfigurationContractTest {
    private static final SessionRef SESSION = SessionRef.of("session-scope", "session-id");
    private static final CommandIntentInput.IntentActor ACTOR = new CommandIntentInput.IntentActor("issuer", "subject", CommandIntentInput.ActorKind.SERVICE);

    @Test
    void configurationAndAcceptedReceiptRoundTripWithExplicitSessionUpdates() throws Exception {
        for (String id : new String[] {"local-owner-session", "pg-session", "pg-trusted-write"}) {
            var old = ProfileReaderV1.readEffective(resource("effective-" + id + ".json"), 1_048_576);
            assertThat(ProfileCodec.encode(old.value()).bytes()).isEqualTo(resource("effective-" + id + ".value.json"));
            var upgraded = EffectiveProfile.withSessionUpdates(old, 3);
            byte[] wrapper = ("{\"digest\":\"" + upgraded.digest() + "\",\"value\":"
                    + new String(ProfileCodec.encode(upgraded.value()).bytes(), StandardCharsets.UTF_8) + "}")
                    .getBytes(StandardCharsets.UTF_8);
            assertThat(ProfileReaderV1.readEffective(wrapper, 1_048_576)).isEqualTo(upgraded);
        }
        EffectiveProfile original = originalProfile();
        byte[] oldBytes = ProfileCodec.encode(original.value()).bytes();
        EffectiveProfile updatedProfile = EffectiveProfile.withSessionUpdates(original, 3);
        assertThat(ProfileCodec.encode(original.value()).bytes()).isEqualTo(oldBytes);
        assertThat(updatedProfile.value().capabilities()).containsExactly(EffectiveProfile.Capability.SESSION_UPDATES);
        assertThat(updatedProfile.value().limits().session().maxAcceptedCommands())
                .isEqualTo(original.value().limits().session().maxAcceptedCommands() + 3);
        assertThat(updatedProfile.value().limits().session().maxExtraCancelCommands())
                .isEqualTo(original.value().limits().session().maxExtraCancelCommands());
        var update = new UpdateSessionRequest(0, OptionalLong.of(2), OptionalLong.of(0), OptionalLong.of(128), OptionalLong.of(4), Set.of());
        var intent = new CommandIntentInput.UpdateSession(SESSION, ACTOR, update, Optional.empty());
        var read = SelectedCommandReader.forVersion(CommandIntentCodec.INTENT_VERSION).read(
                StrictJsonReader.read(CommandIntentCodec.encodeRequest(intent).bytes(), 16_384),
                new CommandReadContext.UpdateSession(SESSION, ACTOR, Optional.empty()));
        assertThat(read.input()).isEqualTo(intent);
        var initial = SessionConfiguration.initial(SESSION, RunLimits.defaults());
        var command = CommandRef.of(SESSION.scope(), "update-command");
        var changed = initial.updated(update, command, 12);
        assertThat(SessionConfigurationReader.read(changed.bytes(), changed.digest())).isEqualTo(changed);
        var receipt = CommandReceipt.of(command, CommandReceipt.Kind.UPDATE_SESSION,
                IntentFingerprint.of(CommandIntentCodec.INTENT_VERSION, CommandIntentCodec.encode(intent).digest()),
                12, Instant.parse("2026-10-26T00:00:00.000001Z"), updatedProfile, CommandReceipt.SessionUpdated.of(changed));
        byte[] bytes = CommandReceiptCodec.encodeAccepted(receipt).bytes();
        assertThat(CommandReceiptReader.readAccepted(bytes)).isEqualTo(receipt);
        assertThat(CommandReceiptCodec.encodeAccepted(CommandReceiptReader.readAccepted(bytes)).bytes()).isEqualTo(bytes);
        assertThatThrownBy(() -> CommandReceipt.of(command, CommandReceipt.Kind.UPDATE_SESSION, receipt.intentFingerprint(),
                12, receipt.acceptedAt(), original, receipt.result())).isInstanceOf(IllegalArgumentException.class);
    }

    @Test
    void presenceUnknownFieldsAndSetResetAmbiguityCannotBeNormalizedIntoAnAcceptedUpdate() {
        for (String body : new String[] {
                "{\"expectedRevision\":\"0\"}",
                "{\"expectedRevision\":\"0\",\"maxToolCalls\":null}",
                "{\"expectedRevision\":\"0\",\"maxToolCalls\":0}",
                "{\"expectedRevision\":\"0\",\"maxToolCalls\":\"0\",\"resetFields\":[\"maxToolCalls\"]}",
                "{\"expectedRevision\":\"0\",\"resetFields\":[\"maxToolCalls\",\"maxToolCalls\"]}",
                "{\"expectedRevision\":\"0\",\"resetFields\":[\"maxDuration\"]}",
                "{\"expectedRevision\":\"0\",\"maxDurationMillis\":\"1\"}",
                "{\"expectedRevision\":\"0\",\"releaseRef\":\"sha256:0000\"}"}) {
            assertThatThrownBy(() -> SelectedCommandReader.forVersion(CommandIntentCodec.INTENT_VERSION).read(
                    StrictJsonReader.read(body.getBytes(StandardCharsets.UTF_8), 16_384),
                    new CommandReadContext.UpdateSession(SESSION, ACTOR, Optional.empty())))
                    .isInstanceOf(IllegalArgumentException.class);
        }
    }

    @Test
    void creationCeilingAndOriginalCutCannotBeReplacedByNewDefaultsOrUnrelatedReceipt() throws Exception {
        var initial = SessionConfiguration.initial(SESSION, RunLimits.defaults().toBuilder().maxToolCalls(4).build());
        var lowered = initial.updated(toolCalls(0, 0), CommandRef.of(SESSION.scope(), "lower"), 2);
        assertThatThrownBy(() -> lowered.updated(toolCalls(1, 5), CommandRef.of(SESSION.scope(), "raise"), 3))
                .isInstanceOf(IllegalArgumentException.class);
        var reset = lowered.updated(new UpdateSessionRequest(1, OptionalLong.empty(), OptionalLong.empty(), OptionalLong.empty(),
                OptionalLong.empty(), Set.of(UpdateSessionRequest.Field.MAX_TOOL_CALLS)), CommandRef.of(SESSION.scope(), "reset"), 3);
        assertThat(reset.runLimits().maxToolCalls()).isEqualTo(4);
        assertThat(reset.previousRef()).contains(lowered.digest());
        assertThatThrownBy(() -> SessionConfigurationReader.read(reset.bytes(), initial.digest())).isInstanceOf(IllegalArgumentException.class);
        byte[] changed = new String(reset.bytes(), StandardCharsets.UTF_8).replace("\"effectiveAfterCommandRevision\":\"3\"", "\"effectiveAfterCommandRevision\":\"4\"").getBytes(StandardCharsets.UTF_8);
        assertThatThrownBy(() -> SessionConfigurationReader.read(changed, reset.digest())).isInstanceOf(IllegalArgumentException.class);
        var profile = EffectiveProfile.withSessionUpdates(originalProfile(), 3);
        assertThatThrownBy(() -> CommandReceipt.of(CommandRef.of(SESSION.scope(), "different-command"), CommandReceipt.Kind.UPDATE_SESSION,
                IntentFingerprint.of(CommandIntentCodec.INTENT_VERSION, initial.digest()), 3,
                Instant.parse("2026-10-26T00:00:00Z"), profile, CommandReceipt.SessionUpdated.of(reset)))
                .isInstanceOf(IllegalArgumentException.class);
    }

    @ParameterizedTest
    @ValueSource(strings = {"maxDuration", "maxProviderTurns"})
    void invalidConfigurationObservationLimitsHaveInputFreeTypedFailure(String field) {
        var configuration = SessionConfiguration.initial(SESSION, RunLimits.defaults());
        var response = new SessionConfigurationResponse(
                ReadCut.of(SESSION.scope(), 0, "configuration-view", Instant.parse("2026-10-26T00:00:00Z")),
                configuration);
        byte[] bytes = SessionObservationCodec.encode(response).bytes();
        assertThat(ObservationReader.configuration(bytes)).isEqualTo(response);
        byte[] invalid = invalidLimit(bytes, field);
        assertThatThrownBy(() -> ObservationReader.configuration(invalid))
                .isInstanceOfSatisfying(ObservationReadException.class, failure -> {
                    assertThat(failure.reason()).isEqualTo(ObservationReadException.Reason.INVALID_OBSERVATION);
                    assertThat(failure.getMessage()).isEqualTo("Observation could not be interpreted: INVALID_OBSERVATION");
                    assertThat(failure.getCause()).isNull();
                    assertThat(failure.getSuppressed()).isEmpty();
                });
    }

    @ParameterizedTest
    @ValueSource(strings = {"maxDuration", "maxProviderTurns"})
    void invalidConfigurationReceiptLimitsHaveInputFreeTypedFailure(String field) throws Exception {
        var configuration = SessionConfiguration.initial(SESSION, RunLimits.defaults());
        var command = CommandRef.of(SESSION.scope(), "update-command");
        var update = toolCalls(0, 0);
        var changed = configuration.updated(update, command, 12);
        var intent = new CommandIntentInput.UpdateSession(SESSION, ACTOR, update, Optional.empty());
        var receipt = CommandReceipt.of(command, CommandReceipt.Kind.UPDATE_SESSION,
                IntentFingerprint.of(CommandIntentCodec.INTENT_VERSION, CommandIntentCodec.encode(intent).digest()),
                12, Instant.parse("2026-10-26T00:00:00Z"),
                EffectiveProfile.withSessionUpdates(originalProfile(), 3), CommandReceipt.SessionUpdated.of(changed));
        byte[] bytes = CommandReceiptCodec.encodeAccepted(receipt).bytes();
        assertThat(CommandReceiptReader.readAccepted(bytes)).isEqualTo(receipt);
        byte[] invalid = invalidLimit(bytes, field);
        assertThatThrownBy(() -> CommandReceiptReader.readAccepted(invalid))
                .isInstanceOfSatisfying(ReceiptReadException.class, failure -> {
                    assertThat(failure.reason()).isEqualTo(ReceiptReadException.Reason.INVALID_RECEIPT);
                    assertThat(failure.getMessage()).isEqualTo("Receipt reading failed: INVALID_RECEIPT");
                    assertThat(failure.getCause()).isNull();
                    assertThat(failure.getSuppressed()).isEmpty();
                });
    }

    private static byte[] invalidLimit(byte[] bytes, String field) {
        String original = field.equals("maxDuration")
                ? RunLimits.defaults().maxDuration().toString()
                : Integer.toString(RunLimits.defaults().maxProviderTurns());
        String invalid = field.equals("maxDuration") ? "private-duration-sentinel" : "2147483648";
        String target = "\"" + field + "\":\"" + original + "\"";
        String body = new String(bytes, StandardCharsets.UTF_8);
        assertThat(body).contains(target);
        return body.replace(target, "\"" + field + "\":\"" + invalid + "\"").getBytes(StandardCharsets.UTF_8);
    }

    private static UpdateSessionRequest toolCalls(long revision, long calls) {
        return new UpdateSessionRequest(revision, OptionalLong.empty(), OptionalLong.of(calls), OptionalLong.empty(), OptionalLong.empty(), Set.of());
    }
    private static EffectiveProfile originalProfile() throws Exception {
        return ProfileReaderV1.readEffective(resource("effective-local-owner-session.json"), 1_048_576);
    }
    private static byte[] resource(String name) throws Exception {
        try (var input = SessionConfigurationContractTest.class.getResourceAsStream("/profile-contract/" + name)) {
            if (input == null) throw new AssertionError("Original v1 profile fixture missing");
            return input.readAllBytes();
        }
    }
}
