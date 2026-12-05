package io.github.ohyusu.longo.durable.postgres;

import static org.junit.jupiter.api.Assertions.*;
import io.github.ohyusu.longo.api.identity.MessageId;
import io.github.ohyusu.longo.api.identity.ToolCallId;
import io.github.ohyusu.longo.api.tool.ToolResult;
import io.github.ohyusu.longo.api.tool.ToolResultFact;
import io.github.ohyusu.longo.api.message.AgentMessage;
import io.github.ohyusu.longo.api.session.ChildWorkResponse;
import io.github.ohyusu.longo.api.wire.ChildWorkCodec;
import io.github.ohyusu.longo.durable.evidence.*;
import java.time.Instant;
import java.util.*;
import org.junit.jupiter.api.Test;

final class PostgresChildSelectionEvidenceTest {
    static final String RUN="00000000-0000-0000-0000-000000000001",REF="a".repeat(64);
    static final Instant AT=Instant.parse("2026-10-29T00:00:00Z");
    private static PostgresChildSelections.AdoptionProof proof(long index) {
        return new PostgresChildSelections.AdoptionProof(1,"cfa.pg-child-adoption/1",RUN,"turn","scope","work","link",2,
                REF,"collect-effect","call","accept-effect",REF,REF,REF,REF,REF,REF,REF,REF,"message",REF,index,AT);
    }
    @Test void originalAdoptionEvidenceRoundTripsWithoutReflectiveCommandOrPositionConstruction() {
        var docs=new EvidenceDocuments(new Store());var original=proof(4);String ref=docs.save(original);
        assertEquals(original,docs.read(ref,PostgresChildSelections.AdoptionProof.class));
        assertEquals(ref,docs.save(docs.read(ref,PostgresChildSelections.AdoptionProof.class)));
    }
    @Test void publicRunPositionIsExplicitAndOneBasedWhilePrivateVectorIndexRemainsZeroBased() {
        var actual=PostgresChildSelections.publicAdoption(proof(0));
        assertEquals(new ChildWorkResponse.RunTranscript(1),actual.historyPosition());
        var wire=ChildWorkCodec.adoption(actual);
        assertEquals("cfa.child-adoption/1",wire.get("schema"));
        assertEquals(Map.of("kind","RUN_TRANSCRIPT","messageIndex","1"),wire.get("historyPosition"));
    }
    @Test void sameIdentityWithChangedPayloadOrDuplicateCannotCountAsSelectedOriginalMessage() {
        var original=AgentMessage.user(new MessageId("message"),"original");
        var changed=AgentMessage.user(new MessageId("message"),"changed");
        assertThrows(RuntimeException.class,()->PostgresChildSelections.exactPosition(List.of(changed),original));
        assertThrows(RuntimeException.class,()->PostgresChildSelections.exactPosition(List.of(original,original),original));
    }
    @Test void onlyExactSelectedMessageHasAnIndexAndOmissionHasNoAdoption() {
        var source=AgentMessage.user(new MessageId("message"),"source");var other=AgentMessage.user(new MessageId("other"),"other");
        assertEquals(-1,PostgresChildSelections.exactPosition(List.of(other),source));
        assertEquals(1,PostgresChildSelections.exactPosition(List.of(other,source),source));
    }
    @Test void invalidOriginalVectorPositionAndChangedEvidenceBytesAreRejected() {
        assertThrows(RuntimeException.class,()->proof(-1));
        var store=new Store();var docs=new EvidenceDocuments(store);String ref=docs.save(proof(1));
        store.values.put(ref,"{}".getBytes(java.nio.charset.StandardCharsets.UTF_8));
        assertThrows(RuntimeException.class,()->docs.read(ref,PostgresChildSelections.AdoptionProof.class));
    }
    @Test void originalCollectedMessageNeedsNoLaterProviderStepAndMayStillBeStaged() {
        var result=ToolResult.successStructured("child output","{\"value\":\"original\"}");
        var message=childMessage("message","collect",result);
        assertEquals(result.payload(),message.toolResultPayload().orElseThrow());
        assertSame(message,PostgresChildSelections.originalToolMessage("collect",result,List.of(message),List.of()));
        assertSame(message,PostgresChildSelections.originalToolMessage("collect",result,List.of(),List.of(message)));
        assertEquals(1,PostgresChildSelections.exactPosition(List.of(AgentMessage.user(MessageId.of("input"),"next"),message),message));
    }
    @Test void originalCollectedMessageCannotBeGuessedFromTextOrAnotherCall() {
        var result=ToolResult.successStructured("child output","{\"value\":\"original\"}");
        var changed=childMessage("message","collect",ToolResult.successStructured("child output","{\"value\":\"changed\"}"));
        var otherCall=childMessage("message","other",result);
        var plainText=AgentMessage.user(MessageId.of("message"),"child output");
        assertThrows(RuntimeException.class,()->PostgresChildSelections.originalToolMessage("collect",result,List.of(changed),List.of()));
        assertThrows(RuntimeException.class,()->PostgresChildSelections.originalToolMessage("collect",result,List.of(otherCall),List.of()));
        assertThrows(RuntimeException.class,()->PostgresChildSelections.originalToolMessage("collect",result,List.of(plainText),List.of()));
        assertThrows(RuntimeException.class,()->PostgresChildSelections.originalToolMessage("collect",result,List.of(),List.of()));
    }
    @Test void ambiguousOriginalCollectedMessageAcrossCommittedAndStagedVectorsRejects() {
        var result=ToolResult.successStructured("child output","{\"value\":\"original\"}");
        var message=childMessage("message","collect",result);
        var duplicate=childMessage("different-message","collect",result);
        assertThrows(RuntimeException.class,()->PostgresChildSelections.originalToolMessage("collect",result,List.of(message),List.of(message)));
        assertThrows(RuntimeException.class,()->PostgresChildSelections.originalToolMessage("collect",result,List.of(message,duplicate),List.of()));
    }
    @Test void unsuccessfulCollectionCannotInventAChildDeliverySource() {
        var unknown=ToolResult.unknown("child.status-unknown","child output");
        assertNull(PostgresChildSelections.originalToolMessage("collect",unknown,List.of(childMessage("message","collect",unknown)),List.of()));
    }
    private static AgentMessage childMessage(String message,String call,ToolResult result) {
        return AgentMessage.tool(MessageId.of(message),ToolCallId.of(call),result.payload(),ToolResultFact.from("child_collect",result),Map.of());
    }
    private static final class Store implements DurableEvidenceStore {
        final Map<String,byte[]> values=new HashMap<>();
        public void put(String ref,byte[] value){EvidenceDigests.verify(ref,value);var old=values.putIfAbsent(ref,value.clone());if(old!=null&&!Arrays.equals(old,value))throw new IllegalStateException();}
        public byte[] get(String ref){return Objects.requireNonNull(values.get(ref)).clone();}
        public Optional<String> receipt(String run,String effect,String operation,String request){throw new UnsupportedOperationException();}
        public void confirm(String run,String effect,String operation,String request,String result){throw new UnsupportedOperationException();}
    }
}
