package io.github.ohyusu.longo.durable.postgres;
import static org.junit.jupiter.api.Assertions.*;
import io.github.ohyusu.longo.api.identity.MessageId;
import io.github.ohyusu.longo.api.message.AgentMessage;
import io.github.ohyusu.longo.durable.evidence.*;
import io.github.ohyusu.longo.durable.runtime.DurableAgentManagedRuntime;
import io.github.ohyusu.longo.harness.step.*;
import java.lang.reflect.InvocationTargetException;
import java.util.*;
import org.junit.jupiter.api.Test;

/** Reusing a selected projection preserves the exact prefix and never reinstates omitted input. */
class PostgresMemoryProjectionProofTest {
    private static AgentMessage message(String id, String text) { return AgentMessage.assistant(MessageId.of(id), text, List.of()); }
    private static OmittedSourceMessage omitted(AgentMessage value) { return new OmittedSourceMessage(value.id(),
            SourceMessageDigests.messageDigest(value), "sha256:" + "a".repeat(64), "memory.source-invalidated"); }
    @SuppressWarnings("unchecked") private static List<AgentMessage> prefix(List<AgentMessage> messages, List<OmittedSourceMessage> omitted) throws Exception {
        var method = PostgresContextAdoptions.class.getDeclaredMethod("retainedPrefix", List.class, StepSourceEvidence.class);
        method.setAccessible(true);
        try { return (List<AgentMessage>) method.invoke(null, messages, new StepSourceEvidence(List.of(),List.of(),List.of(),omitted)); }
        catch (InvocationTargetException failed) { if (failed.getCause() instanceof RuntimeException original) throw original; throw failed; }
    }
    @Test void selectedOmissionIsReusedWithoutReinsertingOldDerivedText() throws Exception {
        var system = AgentMessage.system(MessageId.of("system"), "original system");
        var user = AgentMessage.user(MessageId.of("user"), "unmodified user");
        var stale = message("old", "revoked content"); var independent = message("independent", "kept content");
        var original = List.of(system,user,stale,independent);
        assertEquals(List.of(system,user,independent),prefix(original,List.of(omitted(stale))));
        assertEquals(4,original.size());
    }
    @Test void originalUserAndSystemCannotBeOmittedEvenWithMatchingDigest() {
        for (var value : List.of(AgentMessage.system(MessageId.of("s"),"s"),AgentMessage.user(MessageId.of("u"),"u")))
            assertThrows(IllegalStateException.class,()->prefix(List.of(value),List.of(omitted(value))));
    }
    @Test void reusedMessageIdWithChangedBytesCannotMatchOldOmission() {
        var original=message("a","before");var rewritten=message("a","after");
        assertThrows(IllegalStateException.class,()->prefix(List.of(rewritten),List.of(omitted(original))));
    }
    @Test void foreignOmissionCannotSilentlyDisappearFromSourceCut() {
        assertThrows(IllegalStateException.class,()->prefix(List.of(message("a","kept")),List.of(omitted(message("b","outside")))));
    }
    @Test void memoryStopRetainsOriginalExecutionProofAndRoundTripsWithoutCurrentAuthority() {
        var documents=new EvidenceDocuments(new TestEvidenceStore());
        for (String reason : DurableAgentManagedRuntime.ExecutionRefused.reasonCodes()) if (reason.startsWith("memory.")) {
            var proof = new PostgresContextAdoptions.ResultProof(1,PostgresContextAdoptions.SCHEMA,"session","turn",
                    UUID.randomUUID().toString(),"effect","materialize","1".repeat(64),"2".repeat(64),"3".repeat(64),
                    "4".repeat(64),"5".repeat(64),false,reason);
            assertEquals(proof,documents.read(documents.save(proof),PostgresContextAdoptions.ResultProof.class));
        }
        assertThrows(IllegalArgumentException.class,()->new DurableAgentManagedRuntime.ExecutionRefused("sql.connection-lost"));
    }
}
