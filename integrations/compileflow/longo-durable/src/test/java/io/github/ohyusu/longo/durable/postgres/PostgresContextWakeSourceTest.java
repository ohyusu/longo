package io.github.ohyusu.longo.durable.postgres;

import com.alibaba.compileflow.engine.ProcessRef;
import io.github.ohyusu.longo.durable.runtime.DurableManagedProcess;
import io.github.ohyusu.longo.durable.context.*;
import io.github.ohyusu.longo.durable.context.DurableContextControllerAuthority.*;
import io.github.ohyusu.longo.durable.evidence.*;
import com.alibaba.compileflow.durable.api.run.ProcessRunId;
import com.alibaba.compileflow.durable.spi.outbox.DurableOutboxSink.OutboundEvent;
import java.time.Instant;
import java.util.*;
import org.junit.jupiter.api.Test;
import static org.assertj.core.api.Assertions.*;

class PostgresContextWakeSourceTest {
    static final String RUN="00000000-0000-0000-0000-000000000001";
    static final String REQUEST="00000000-0000-0000-0000-000000000004";
    static final Instant DEADLINE=Instant.parse("2026-10-28T10:00:00Z");
    final Origin origin=new Origin(1,RUN,"a".repeat(64),DEADLINE);
    final EvidenceDocuments documents=new EvidenceDocuments(new TestEvidenceStore());
    final String frame=documents.save(new DurableContextFrame(1,origin,DurableContextFrame.Route.WAIT,null,null,null,null,REQUEST));
    final UUID wait=UUID.fromString("00000000-0000-0000-0000-000000000002");

    Map<String,Object> attributes(){return new LinkedHashMap<>(Map.of("schema","cfa.context-controller-wait/1",
            "runId",RUN,"controllerFrameRef",frame,"deadline",DEADLINE.toString(),"waitRequestId",REQUEST));}
    Map<String,Object> payload(){return new LinkedHashMap<>(Map.of("runId",RUN,"elementId",DurableManagedProcess.CONTEXT_WAIT_NODE,
            "waitId",wait.toString(),"waitToken","test-only-token","occurrenceSequence",3L,"attributes",attributes()));}
    OutboundEvent event(Map<String,Object> payload){return new OutboundEvent(UUID.randomUUID(),new ProcessRunId(RUN),
            ProcessRef.DEFAULT_NAMESPACE,DurableManagedProcess.DEFINITION.code(),null,"WAIT_COMMITTED",wait,payload);}

    @Test void exactRetainedWaitUsesNativeIdentityAndFrame() {
        var event=event(payload());
        assertThat(PostgresSessionContextWakes.accepts(event)).isTrue();
        assertThat(PostgresSessionContextWakes.source(event,origin,documents))
                .isEqualTo(new PostgresSessionContextWakes.Source(frame,REQUEST,3));
    }
    @Test void numericCarrierRoundTripDoesNotChangeOccurrence() {
        var payload=payload();payload.put("occurrenceSequence",3);
        assertThat(PostgresSessionContextWakes.source(event(payload),origin,documents).sequence()).isEqualTo(3);
    }
    @Test void wrongRunOrNativeWaitCannotReuseAFrame() {
        var payload=payload();payload.put("runId",UUID.randomUUID().toString());
        assertThatThrownBy(()->PostgresSessionContextWakes.source(event(payload),origin,documents)).isInstanceOf(RuntimeException.class);
        payload.put("runId",RUN);payload.put("waitId",UUID.randomUUID().toString());
        assertThatThrownBy(()->PostgresSessionContextWakes.source(event(payload),origin,documents)).isInstanceOf(RuntimeException.class);
    }
    @Test void anotherNamespaceIsNotTheContextProcess() {
        var e=event(payload());var changed=new OutboundEvent(e.eventId(),e.runId(),"another",e.processCode(),null,e.eventType(),e.occurrenceId(),e.payload());
        assertThat(PostgresSessionContextWakes.accepts(changed)).isFalse();
    }
    @Test void deadlinesAndSchemaCannotChangeAcrossWake() {
        var payload=payload();var attrs=attributes();attrs.put("deadline",DEADLINE.plusSeconds(1).toString());payload.put("attributes",attrs);
        assertThatThrownBy(()->PostgresSessionContextWakes.source(event(payload),origin,documents)).isInstanceOf(RuntimeException.class);
        attrs.put("deadline",DEADLINE.toString());attrs.put("schema","cfa.context-controller-wait/2");
        assertThatThrownBy(()->PostgresSessionContextWakes.source(event(payload),origin,documents)).isInstanceOf(RuntimeException.class);
    }
    @Test void loadingFrameIsNotAWaitAndUnknownAttributesAreRejected() {
        var payload=payload();var attrs=attributes();attrs.put("controllerFrameRef",documents.save(DurableContextFrame.loading(origin)));payload.put("attributes",attrs);
        assertThatThrownBy(()->PostgresSessionContextWakes.source(event(payload),origin,documents)).isInstanceOf(RuntimeException.class);
        attrs.put("controllerFrameRef",frame);attrs.put("extra","unexpected");
        assertThatThrownBy(()->PostgresSessionContextWakes.source(event(payload),origin,documents)).isInstanceOf(RuntimeException.class);
    }
    @Test void occurrenceMustBePositiveAndTokenPresent() {
        var payload=payload();payload.put("occurrenceSequence",0L);
        assertThatThrownBy(()->PostgresSessionContextWakes.source(event(payload),origin,documents)).isInstanceOf(RuntimeException.class);
        payload.put("occurrenceSequence",3L);payload.remove("waitToken");
        assertThatThrownBy(()->PostgresSessionContextWakes.source(event(payload),origin,documents)).isInstanceOf(RuntimeException.class);
    }
    @Test void managedGraphUsesTheSameRetainedContextOriginAndWaitContract() {
        var original=event(payload());var managed=new OutboundEvent(original.eventId(),original.runId(),original.namespace(),
                DurableManagedProcess.DEFINITION.code(),null,original.eventType(),original.occurrenceId(),original.payload());
        assertThat(PostgresSessionContextWakes.accepts(managed)).isTrue();
        assertThat(PostgresSessionContextWakes.source(managed,origin,documents)).isEqualTo(new PostgresSessionContextWakes.Source(frame,REQUEST,3));
        var foreign=new Origin(1,RUN,"b".repeat(64),DEADLINE);
        assertThatThrownBy(()->PostgresSessionContextWakes.source(managed,foreign,documents)).isInstanceOf(RuntimeException.class);
    }
    @Test void childOnlyWaitCannotBeMisroutedToContextEvenInTheManagedGraph() {
        for(var node:List.of(DurableManagedProcess.CHILD_WAIT_NODE,DurableManagedProcess.COLLECT_WAIT_NODE)) {
            var payload=payload();payload.put("elementId",node);var original=event(payload);
            var managed=new OutboundEvent(original.eventId(),original.runId(),original.namespace(),DurableManagedProcess.DEFINITION.code(),null,original.eventType(),original.occurrenceId(),original.payload());
            assertThat(PostgresSessionContextWakes.accepts(managed)).isFalse();
            assertThatThrownBy(()->PostgresSessionContextWakes.source(managed,origin,documents)).isInstanceOf(RuntimeException.class);
        }
    }
    @Test void repeatedControllerOriginStillRequiresTheExactPreparedRequest() {
        String next=UUID.randomUUID().toString();
        String nextFrame=documents.save(new DurableContextFrame(1,origin,DurableContextFrame.Route.WAIT,null,null,null,null,next));
        assertThat(nextFrame).isNotEqualTo(frame);
        var attributes=attributes();attributes.put("waitRequestId",next);
        var payload=payload();payload.put("attributes",attributes);
        assertThatThrownBy(()->PostgresSessionContextWakes.source(event(payload),origin,documents)).isInstanceOf(RuntimeException.class);
        attributes.put("controllerFrameRef",nextFrame);
        assertThat(PostgresSessionContextWakes.source(event(payload),origin,documents).requestId()).isEqualTo(next);
    }

}
