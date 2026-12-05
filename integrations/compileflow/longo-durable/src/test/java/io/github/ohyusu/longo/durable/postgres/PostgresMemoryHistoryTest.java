package io.github.ohyusu.longo.durable.postgres;

import io.github.ohyusu.longo.api.identity.*;
import io.github.ohyusu.longo.api.message.*;
import io.github.ohyusu.longo.api.session.*;
import io.github.ohyusu.longo.api.tool.*;
import io.github.ohyusu.longo.harness.step.*;
import java.util.*;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.Test;
import static org.junit.jupiter.api.Assertions.*;

class PostgresMemoryHistoryTest {
    private static final String PROOF = "sha256:" + "a".repeat(64);
    private static final MemoryClaimVersion P = claim("p", 1, 'b');
    private static final MemoryClaimVersion Q = claim("q", 1, 'c');
    private static AgentMessage system() { return AgentMessage.system(MessageId.of("system"), "Original system"); }
    private static AgentMessage user() { return AgentMessage.user(MessageId.of("user"), "Independent USER constraint"); }
    private static AgentMessage assistant(String id) { return AgentMessage.assistant(MessageId.of(id), "Derived " + id, List.of()); }
    private static MemoryClaimVersion claim(String command, long revision, char digest) {
        return new MemoryClaimVersion(new MemoryClaimRef(new MemoryScopeRef("memory"), CommandRef.of("source", command)), revision, "sha256:" + String.valueOf(digest).repeat(64));
    }
    private static MessageSourceLineage fact(AgentMessage message, List<MemoryClaimVersion> claims, boolean current, boolean safe) {
        return new MessageSourceLineage(message.id(), SourceMessageDigests.messageDigest(message), PROOF, claims, current, safe);
    }
    @Test void transitiveRevocationDeletesHistoryOnlyDerivativesAndRetainsIndependentMessagesExactly() {
        var a = assistant("a"); var b = assistant("history-only-b"); var independent = assistant("independent");
        var original = List.of(system(), user(), a, b, independent);
        var proof = List.of(fact(a, List.of(P), true, false), fact(b, List.of(P, Q), true, false), fact(independent, List.of(), true, true));
        var result = PostgresMemoryHistory.project(original, proof, claim -> !claim.equals(P), message -> true);
        assertEquals(List.of(system(), user(), independent), result.conversation());
        assertEquals(List.of(a.id(), b.id()), result.omitted().stream().map(OmittedSourceMessage::messageId).toList());
        assertTrue(result.omitted().stream().allMatch(value -> value.materialRef().equals(PROOF)));
        assertEquals(List.of(fact(independent, List.of(), true, false)), result.history());
        assertEquals(List.of(system(), user(), a, b, independent), original);
    }
    @Test void currentClaimsKeepExactIdentityAndNormalizeProcessLocalSafetyBit() {
        var a = assistant("a"); var exact = claim("p", 2, 'd'); var checks = new AtomicInteger();
        var result = PostgresMemoryHistory.project(List.of(system(), user(), a),
                List.of(fact(a, List.of(P, exact), false, true)), claim -> { checks.incrementAndGet(); return true; }, message -> true);
        assertEquals(List.of(fact(a, List.of(P, exact), true, false)), result.history());
        assertEquals(2, checks.get()); assertTrue(result.omitted().isEmpty());
    }
    @Test void repeatedOriginalClaimVersionIsCheckedOnceAcrossMessages() {
        var a = assistant("a"); var b = assistant("b"); var count = new AtomicInteger();
        var result = PostgresMemoryHistory.project(List.of(system(), user(), a, b), List.of(fact(a, List.of(P), true, false), fact(b, List.of(P), true, false)),
                claim -> { count.incrementAndGet(); return true; }, message -> false);
        assertEquals(1, count.get()); assertEquals(2, result.history().size());
    }
    @Test void entireSettledReadGroupIsDeletedWhenOneMemberDependsOnRevokedClaim() {
        var call = new ToolCall(ToolCallId.of("read-call"), "published_read", "{}");
        var intent = AgentMessage.assistant(MessageId.of("intent"), "", List.of(call));
        var output = AgentMessage.tool(MessageId.of("read-output"), call.id(), "value", ToolResultFact.from("published_read", ToolResult.success("value")), Map.of());
        var result = PostgresMemoryHistory.project(List.of(system(), user(), intent, output),
                List.of(fact(intent, List.of(P), true, false), fact(output, List.of(), true, false)), claim -> false, message -> true);
        assertEquals(List.of(system(), user()), result.conversation()); assertEquals(2, result.omitted().size());
        assertTrue(result.history().isEmpty());
    }
    @Test void apparentReadNameAndRetainedSafetyBitCannotHideWriteOrUnboundEffects() {
        var call = new ToolCall(ToolCallId.of("looks-read"), "read_account", "{}");
        var intent = AgentMessage.assistant(MessageId.of("intent"), "", List.of(call));
        var output = AgentMessage.tool(MessageId.of("write-output"), call.id(), "written", ToolResultFact.from("read_account", ToolResult.success("written")), Map.of());
        rejected(() -> PostgresMemoryHistory.project(List.of(user(), intent, output),
                List.of(fact(intent, List.of(P), true, true), fact(output, List.of(P), true, true)), claim -> false, message -> false));
    }
    @Test void unknownResultCannotBeOmittedEvenWhenOwnerSafetyCallbackSaysYes() {
        var call = new ToolCall(ToolCallId.of("unknown-call"), "read", "{}");
        var intent = AgentMessage.assistant(MessageId.of("intent"), "", List.of(call));
        var unknown = AgentMessage.tool(MessageId.of("unknown-output"), call.id(), "uncertain",
                new ToolResultFact("read", ToolResult.Outcome.UNKNOWN, ToolResult.Disposition.STOP, "UNKNOWN"), Map.of());
        rejected(() -> PostgresMemoryHistory.project(List.of(user(), intent, unknown),
                List.of(fact(intent, List.of(P), true, false), fact(unknown, List.of(P), true, false)), claim -> false, message -> true));
    }
    @Test void unsettledGroupCannotBeDeleted() {
        var call = new ToolCall(ToolCallId.of("pending-call"), "read", "{}");
        var intent = AgentMessage.assistant(MessageId.of("intent"), "", List.of(call));
        rejected(() -> PostgresMemoryHistory.project(List.of(user(), intent), List.of(fact(intent, List.of(P), true, false)), claim -> false, message -> true));
    }
    @Test void missingOrChangedOriginalProofFailsBeforeCurrentPolicyRead() {
        var a = assistant("a"); var changed = AgentMessage.assistant(a.id(), "Different bytes", List.of()); var calls = new AtomicInteger();
        rejected(() -> PostgresMemoryHistory.project(List.of(user(), a), List.of(), claim -> { calls.incrementAndGet(); return true; }, message -> true));
        rejected(() -> PostgresMemoryHistory.project(List.of(user(), changed), List.of(fact(a, List.of(P), true, true)), claim -> { calls.incrementAndGet(); return true; }, message -> true));
        assertEquals(0, calls.get());
    }
    @Test void userAndSystemCannotBeOmittedOrAssignedDerivedClaimAuthority() {
        var u = user(); var s = system(); var safe = new AtomicInteger();
        var result = PostgresMemoryHistory.project(List.of(s, u), List.of(fact(s, List.of(), true, true), fact(u, List.of(), true, true)),
                claim -> false, message -> { safe.incrementAndGet(); return true; });
        assertEquals(List.of(s, u), result.conversation()); assertEquals(0, safe.get());
        assertTrue(result.history().stream().noneMatch(MessageSourceLineage::safeToOmit));
        rejected(() -> PostgresMemoryHistory.project(List.of(u), List.of(fact(u, List.of(P), true, true)), claim -> false, message -> true));
    }
    @Test void duplicateOrUnrelatedProofIdentityCannotAuthorizeDeletion() {
        var a = assistant("a"); var fact = fact(a, List.of(P), true, true);
        rejected(() -> PostgresMemoryHistory.project(List.of(user(), a), List.of(fact, fact), claim -> false, message -> true));
        rejected(() -> PostgresMemoryHistory.project(List.of(user()), List.of(fact), claim -> false, message -> true));
    }
    private static void rejected(Runnable work) {
        assertEquals("memory.source-invalidated", assertThrows(StepMaterializationException.class, work::run).code());
    }
}
