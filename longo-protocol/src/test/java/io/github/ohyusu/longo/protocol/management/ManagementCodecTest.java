package io.github.ohyusu.longo.protocol.management;

import static org.junit.jupiter.api.Assertions.*;
import io.github.ohyusu.longo.api.management.ManagementCommandReceipt;
import io.github.ohyusu.longo.api.management.ManagementError;
import io.github.ohyusu.longo.api.management.ManagementValues;
import io.github.ohyusu.longo.api.management.ReleaseAdmissionPolicy;
import io.github.ohyusu.longo.api.management.ReleaseAdmissionPolicyUpdate;
import io.github.ohyusu.longo.api.wire.CommandIntentInput.ActorKind;
import io.github.ohyusu.longo.api.wire.CommandIntentInput.IntentActor;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.time.Instant;
import java.util.ArrayList;
import java.util.HexFormat;
import java.util.List;
import java.util.Optional;
import java.util.stream.IntStream;
import org.junit.jupiter.api.Test;

class ManagementCodecTest {
    private static final String R1 = "sha256:" + "1".repeat(64);
    private static final String R2 = "sha256:" + "2".repeat(64);
    private static final Instant TIME = Instant.parse("2026-10-25T11:22:33.123456Z");
    private static final IntentActor ACTOR = new IntentActor("issuer", "operator", ActorKind.HUMAN);

    @Test
    void bootstrapHasIndependentGoldenBytesAndDigestWithoutInventedActor() throws Exception {
        byte[] golden = utf8(
                "{\"admittedReleaseRefs\":[\"" + R1 + "\",\"" + R2 + "\"],\"defaultReleaseRef\":\"" + R1
                + "\",\"domainRef\":\"domain\",\"origin\":\"BOOTSTRAP\","
                + "\"recordedAt\":\"2026-10-25T11:22:33.123456Z\",\"revision\":\"1\","
                + "\"schema\":\"compileflow-agent.release-admission-policy/v1\"}");
        ReleaseAdmissionPolicy policy = bootstrap();
        assertArrayEquals(golden, ManagementCodec.policy(policy).bytes());
        assertEquals(digest(golden), ManagementCodec.policy(policy).digest());
        assertEquals(policy, ManagementCodec.readPolicy(golden, digest(golden)));
        assertTrue(ManagementCodec.readPolicy(golden).actor().isEmpty());
    }

    @Test
    void policyOriginRevisionActorAndMicrosecondTimeCannotContradict() {
        assertThrows(IllegalArgumentException.class, () -> policy(1, ReleaseAdmissionPolicy.Origin.COMMAND,
                Optional.of(ACTOR), TIME));
        assertThrows(IllegalArgumentException.class, () -> policy(2, ReleaseAdmissionPolicy.Origin.BOOTSTRAP,
                Optional.empty(), TIME));
        assertThrows(IllegalArgumentException.class, () -> policy(1, ReleaseAdmissionPolicy.Origin.BOOTSTRAP,
                Optional.of(ACTOR), TIME));
        assertThrows(IllegalArgumentException.class, () -> policy(2, ReleaseAdmissionPolicy.Origin.COMMAND,
                Optional.empty(), TIME));
        assertThrows(IllegalArgumentException.class, () -> policy(2, ReleaseAdmissionPolicy.Origin.COMMAND,
                Optional.of(ACTOR), TIME.plusNanos(1)));
        assertThrows(IllegalArgumentException.class, () -> new ReleaseAdmissionPolicyUpdate(0, R1, List.of(R1)));
        assertThrows(IllegalArgumentException.class, () -> new ReleaseAdmissionPolicyUpdate(1, R1, List.of(R2)));
    }

    @Test
    void ordinaryRequestSpellingHasOneIntentButOriginalRevisionDomainAndActorRemainDistinct() {
        String request = " { \"defaultReleaseRef\" : \"" + R1 + "\", \"admittedReleaseRefs\" : [\"" + R2 + "\",\"" + R1
                + "\"], \"expectedRevision\" : \"1\" } ";
        ReleaseAdmissionPolicyUpdate update = ManagementCodec.readUpdate(utf8(request));
        assertEquals(List.of(R1, R2), update.admittedReleaseRefs());
        var first = ManagementCodec.intent("domain", ACTOR, update);
        var second = ManagementCodec.intent("domain", ACTOR, new ReleaseAdmissionPolicyUpdate(1, R1, List.of(R1, R2)));
        assertArrayEquals(first.bytes(), second.bytes());
        assertEquals(update, ManagementCodec.readIntent(first.bytes(), first.digest()).update());
        assertFalse(new String(first.bytes(), StandardCharsets.UTF_8).contains("commandKey"));
        assertNotEquals(first.digest(), ManagementCodec.intent("other-domain", ACTOR, update).digest());
        assertNotEquals(first.digest(),
                ManagementCodec.intent("domain", new IntentActor("issuer", "other", ActorKind.HUMAN), update).digest());
        assertNotEquals(first.digest(),
                ManagementCodec.intent("domain", ACTOR, new ReleaseAdmissionPolicyUpdate(2, R1, List.of(R1, R2))).digest());
        var mutable = new ArrayList<>(List.of(R2, R1));
        var frozen = new ReleaseAdmissionPolicyUpdate(1, R1, mutable);
        mutable.clear();
        assertEquals(List.of(R1, R2), frozen.admittedReleaseRefs());
        assertThrows(UnsupportedOperationException.class, () -> frozen.admittedReleaseRefs().clear());
    }

    @Test
    void updateRejectsDuplicateUnknownMissingNullAndNonStringCounterOrReleaseValues() {
        String valid = new String(ManagementCodec.update(new ReleaseAdmissionPolicyUpdate(1, R1, List.of(R1))).bytes(),
                StandardCharsets.UTF_8);
        for (String bad :
                List.of(valid.replace("\"expectedRevision\":\"1\"", "\"expectedRevision\":1"),
                        valid.replace("\"expectedRevision\":\"1\"", "\"expectedRevision\":\"01\""),
                        valid.replace("\"expectedRevision\":\"1\"", "\"expectedRevision\":null"),
                        valid.replace("\"expectedRevision\":\"1\"",
                                "\"expectedRevision\":\"1\",\"expectedRevision\":\"1\""),
                        valid.replace(",\"expectedRevision\":\"1\"", ""),
                        valid.replace("{", "{\"domainRef\":\"untrusted\","),
                        valid.replace("[\"" + R1 + "\"]", "[\"" + R1 + "\",\"" + R1 + "\"]"),
                        valid.replace("[\"" + R1 + "\"]", "[]"), valid.replace("[\"" + R1 + "\"]", "[null]"),
                        valid.replace("sha256:", "SHA256:"))) {
            assertThrows(IllegalArgumentException.class, () -> ManagementCodec.readUpdate(utf8(bad)));
        }
    }

    @Test
    void receiptPreservesOriginalKeyAndBindsExactPolicyFactAndActor() {
        ReleaseAdmissionPolicy policy = commandPolicy();
        var intent = ManagementCodec.intent("domain", ACTOR, new ReleaseAdmissionPolicyUpdate(1, R1, List.of(R1, R2)));
        var receipt = new ManagementCommandReceipt("domain", "command-id", "original-key", ACTOR, intent.digest(), TIME,
                ManagementCodec.policy(policy).digest(), policy);
        var encoded = ManagementCodec.receipt(receipt);
        for (String dot : List.of(".", "..")) {
            assertThrows(IllegalArgumentException.class, () -> new ManagementCommandReceipt("domain", "command-id", dot,
                    ACTOR, intent.digest(), TIME, receipt.policyRef(), policy));
            assertThrows(IllegalArgumentException.class, () -> new ManagementError(ManagementError.Code.OUTCOME_UNKNOWN,
                    ManagementError.AdmissionKnowledge.UNKNOWN, Optional.of(dot)));
        }
        assertEquals("original..key", ManagementValues.commandKey("original..key"));
        assertEquals(".leading", ManagementValues.commandKey(".leading"));
        assertEquals(receipt, ManagementCodec.readReceipt(encoded.bytes(), encoded.digest()));
        assertEquals("original-key", ManagementCodec.readReceipt(encoded.bytes()).commandKey());
        assertThrows(IllegalArgumentException.class, () -> ManagementCodec.receipt(
                new ManagementCommandReceipt("domain", "command-id", "original-key", ACTOR, R2, TIME,
                        receipt.policyRef(), policy)));
        assertThrows(IllegalArgumentException.class, () -> ManagementCodec.readReceipt(
                utf8(new String(encoded.bytes(), StandardCharsets.UTF_8).replace(intent.digest(), R2))));
        assertThrows(IllegalArgumentException.class, () -> ManagementCodec.receipt(
                new ManagementCommandReceipt("domain", "command-id", "original-key", ACTOR, intent.digest(), TIME, R1,
                        policy)));
        assertThrows(IllegalArgumentException.class, () -> new ManagementCommandReceipt("other-domain", "c", "k", ACTOR,
                intent.digest(), TIME, R1, policy));
        assertThrows(IllegalArgumentException.class, () -> new ManagementCommandReceipt("domain", "c", "k",
                new IntentActor("issuer", "stranger", ActorKind.HUMAN), intent.digest(), TIME, R1, policy));
        assertThrows(IllegalArgumentException.class, () -> new ManagementCommandReceipt("domain", "c", "k", ACTOR,
                intent.digest(), TIME.plusNanos(1000), R1, policy));
        assertThrows(IllegalArgumentException.class, () -> new ManagementCommandReceipt("domain", "c", "k", ACTOR,
                intent.digest(), TIME, R1, bootstrap()));
        String wire = new String(encoded.bytes(), StandardCharsets.UTF_8);
        assertThrows(IllegalArgumentException.class, () -> ManagementCodec.readReceipt(
                utf8(wire.replace(receipt.policyRef(), R1))));
        assertThrows(IllegalArgumentException.class, () -> ManagementCodec.readReceipt(
                utf8(wire.replace("\"revision\":\"2\"", "\"revision\":\"3\""))));
    }

    @Test
    void retainedReadersRequireCanonicalBytesExactDigestAndClosedShapes() {
        var encoded = ManagementCodec.policy(commandPolicy());
        String text = new String(encoded.bytes(), StandardCharsets.UTF_8);
        assertThrows(IllegalArgumentException.class, () -> ManagementCodec.readPolicy(encoded.bytes(), R1));
        for (String bad :
                List.of(text + "\n", text.replace("{\"actor\"", "{ \"actor\""), text.replace("/v1", "/v2"),
                        text.replace(".123456Z", ".1234567Z"),
                        text.replace("\"origin\":\"COMMAND\"", "\"origin\":\"FUTURE\""),
                        text.replace("\"kind\":\"HUMAN\"", "\"kind\":\"HUMAN\",\"extra\":true"),
                        text.replace("\"domainRef\":\"domain\"", "\"domainRef\":\"domain\",\"extra\":true"))) {
            assertThrows(IllegalArgumentException.class, () -> ManagementCodec.readPolicy(utf8(bad)));
        }
        var intent = ManagementCodec.intent("domain", ACTOR, new ReleaseAdmissionPolicyUpdate(1, R1, List.of(R1)));
        assertThrows(IllegalArgumentException.class, () -> ManagementCodec.readIntent(intent.bytes(), R2));
        assertThrows(IllegalArgumentException.class, () -> ManagementCodec.readIntent(utf8(
                        new String(intent.bytes(), StandardCharsets.UTF_8) + " "), intent.digest()));
    }

    @Test
    void releaseSetAndByteLimitsApplyBeforeAdoption() {
        List<String> maximum = IntStream
            .range(0, 1024)
            .mapToObj(i -> "sha256:" + String.format("%064x", i))
            .toList();
        var valid = new ReleaseAdmissionPolicyUpdate(1, maximum.get(0), maximum);
        assertEquals(valid, ManagementCodec.readUpdate(ManagementCodec.update(valid).bytes()));
        var extra = new ArrayList<>(maximum);
        extra.add(R1);
        assertThrows(IllegalArgumentException.class, () -> new ReleaseAdmissionPolicyUpdate(1, maximum.get(0), extra));
        assertThrows(IllegalArgumentException.class, () -> ManagementCodec.readUpdate(
                new byte[ManagementCodec.MAX_BYTES + 1]));
        assertThrows(IllegalArgumentException.class, () -> ManagementCodec.readPolicy(new byte[0]));
    }

    @Test
    void errorKnowledgeDistinguishesUnobservedFromUnknownAndNeverClaimsAcceptance() {
        var missing = new ManagementError(ManagementError.Code.NOT_OBSERVED,
                ManagementError.AdmissionKnowledge.NOT_OBSERVED, Optional.of("key"));
        var unknown = new ManagementError(ManagementError.Code.OUTCOME_UNKNOWN,
                ManagementError.AdmissionKnowledge.UNKNOWN, Optional.of("key"));
        assertEquals(missing, ManagementCodec.readError(ManagementCodec.error(missing).bytes()));
        assertEquals(unknown, ManagementCodec.readError(ManagementCodec.error(unknown).bytes()));
        assertThrows(IllegalArgumentException.class, () -> new ManagementError(ManagementError.Code.NOT_OBSERVED,
                ManagementError.AdmissionKnowledge.NOT_ACCEPTED_THIS_ATTEMPT, Optional.empty()));
        assertThrows(IllegalArgumentException.class, () -> new ManagementError(ManagementError.Code.OUTCOME_UNKNOWN,
                ManagementError.AdmissionKnowledge.NOT_ACCEPTED_THIS_ATTEMPT, Optional.empty()));
        assertThrows(IllegalArgumentException.class, () -> ManagementCodec.readError(
                utf8(new String(ManagementCodec.error(unknown).bytes(), StandardCharsets.UTF_8)
                    .replace("OUTCOME_UNKNOWN", "FUTURE_ERROR"))));
        assertEquals("ReleaseAdmissionPolicy[redacted]", commandPolicy().toString());
        assertEquals("ManagementError[redacted]", unknown.toString());
    }

    private static ReleaseAdmissionPolicy bootstrap() {
        return policy(1, ReleaseAdmissionPolicy.Origin.BOOTSTRAP, Optional.empty(), TIME);
    }

    private static ReleaseAdmissionPolicy commandPolicy() {
        return policy(2, ReleaseAdmissionPolicy.Origin.COMMAND, Optional.of(ACTOR), TIME);
    }

    private static ReleaseAdmissionPolicy policy(long revision, ReleaseAdmissionPolicy.Origin origin,
            Optional<IntentActor> actor, Instant time) {
        return new ReleaseAdmissionPolicy("domain", revision, R1, List.of(R2, R1), time, origin, actor);
    }

    private static byte[] utf8(String value) {
        return value.getBytes(StandardCharsets.UTF_8);
    }

    private static String digest(byte[] bytes) throws Exception {
        return "sha256:" + HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(bytes));
    }
}
