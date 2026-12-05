package io.github.ohyusu.longo.durable.postgres;

import io.github.ohyusu.longo.durable.runtime.DurableManagedProcess;
import io.github.ohyusu.longo.api.session.CommandRef;
import io.github.ohyusu.longo.durable.child.*;
import io.github.ohyusu.longo.durable.child.DurableChildControllerAuthority.*;
import io.github.ohyusu.longo.durable.evidence.*;
import com.alibaba.compileflow.durable.api.run.ProcessRunId;
import com.alibaba.compileflow.durable.spi.outbox.DurableOutboxSink.OutboundEvent;
import com.alibaba.compileflow.engine.ProcessRef;
import java.time.Instant;
import java.util.*;
import org.junit.jupiter.api.Test;
import static org.assertj.core.api.Assertions.*;

class PostgresChildWakeSourceTest {
    static final String RUN="00000000-0000-0000-0000-000000000001",TOOL="00000000-0000-0000-0000-000000000003";
    static final String REQUEST="00000000-0000-0000-0000-000000000004";
    static final Instant DEADLINE=Instant.parse("2026-10-29T01:00:00Z");
    final Origin origin=new Origin(1,RUN,"a".repeat(64),DEADLINE);
    final EvidenceDocuments documents=new EvidenceDocuments(new TestEvidenceStore());
    final String frame=documents.save(new DurableChildFrame(1,origin,DurableChildFrame.Route.WAIT,null,null,null,null,REQUEST));
    final UUID wait=UUID.fromString("00000000-0000-0000-0000-000000000002");
    Map<String,Object> attributes(){return new LinkedHashMap<>(Map.of("schema","cfa.child-controller-wait/1","runId",RUN,"controllerFrameRef",frame,"deadline",DEADLINE.toString(),"waitRequestId",REQUEST));}
    Map<String,Object> payload(){return new LinkedHashMap<>(Map.of("runId",RUN,"elementId",DurableManagedProcess.CHILD_WAIT_NODE,"waitId",wait.toString(),"waitToken","original-token","occurrenceSequence",3L,"attributes",attributes()));}
    OutboundEvent event(Map<String,Object> payload){return new OutboundEvent(UUID.randomUUID(),new ProcessRunId(RUN),ProcessRef.DEFAULT_NAMESPACE,DurableManagedProcess.DEFINITION.code(),null,"WAIT_COMMITTED",wait,payload);}
    @Test void exactOriginalControllerWaitSurvivesStoredNumericCarrier(){var payload=payload();payload.put("occurrenceSequence",3);var actual=PostgresSessionChildWakes.source(event(payload),origin,documents);assertThat(actual.kind()).isEqualTo("CONTROLLER");assertThat(actual.sequence()).isEqualTo(3);assertThat(actual.frameRef()).isEqualTo(frame);}
    @Test void anotherNativeWaitRunOrNamespaceCannotWakeThisController(){var payload=payload();payload.put("waitId",UUID.randomUUID().toString());assertThatThrownBy(()->PostgresSessionChildWakes.source(event(payload),origin,documents)).isInstanceOf(RuntimeException.class);payload.put("waitId",wait.toString());payload.put("runId",UUID.randomUUID().toString());assertThatThrownBy(()->PostgresSessionChildWakes.source(event(payload),origin,documents)).isInstanceOf(RuntimeException.class);var original=event(payload());assertThat(PostgresSessionChildWakes.accepts(new OutboundEvent(original.eventId(),original.runId(),"foreign",original.processCode(),null,original.eventType(),original.occurrenceId(),original.payload()))).isFalse();}
    @Test void loadingFrameAndExtendedDeadlineAreNotOriginalWaitAuthority(){var attrs=attributes();attrs.put("controllerFrameRef",documents.save(DurableChildFrame.loading(origin)));var payload=payload();payload.put("attributes",attrs);assertThatThrownBy(()->PostgresSessionChildWakes.source(event(payload),origin,documents)).isInstanceOf(RuntimeException.class);attrs.put("controllerFrameRef",frame);attrs.put("deadline",DEADLINE.plusSeconds(1).toString());assertThatThrownBy(()->PostgresSessionChildWakes.source(event(payload),origin,documents)).isInstanceOf(RuntimeException.class);}
    @Test void collectWaitBindsExactOriginalToolEffectWorkGoalAndRequest(){var work=new Work(CommandRef.of("scope","work"),CommandRef.of("scope","link"),2,"b".repeat(64),DEADLINE,WorkAction.OBSERVE);var request=new PostgresChildController.CollectRequest(1,origin,work,"c".repeat(64),TOOL,"call","d".repeat(64),"e".repeat(64),"f".repeat(64));String ref=documents.save(request);assertThat(documents.read(ref,PostgresChildController.CollectRequest.class)).isEqualTo(request);
        var attrs=new LinkedHashMap<String,Object>(Map.of("schema","cfa.child-collect-wait/1","runId",RUN,"inputFrameRef",request.inputFrameRef(),"toolEffectId",TOOL,"requestRef",ref,"deadline",DEADLINE.toString()));var payload=payload();payload.put("elementId",DurableManagedProcess.COLLECT_WAIT_NODE);payload.put("attributes",attrs);assertThat(PostgresSessionChildWakes.source(event(payload),origin,documents).requestRef()).isEqualTo(ref);attrs.put("toolEffectId",UUID.randomUUID().toString());assertThatThrownBy(()->PostgresSessionChildWakes.source(event(payload),origin,documents)).isInstanceOf(RuntimeException.class);
    }
    @Test void repeatedOriginCannotReuseAnotherControllerRequest() {
        String next=UUID.randomUUID().toString();
        String nextFrame=documents.save(new DurableChildFrame(1,origin,DurableChildFrame.Route.WAIT,null,null,null,null,next));
        assertThat(nextFrame).isNotEqualTo(frame);
        var attributes=attributes();attributes.put("waitRequestId",next);
        var payload=payload();payload.put("attributes",attributes);
        assertThatThrownBy(()->PostgresSessionChildWakes.source(event(payload),origin,documents)).isInstanceOf(RuntimeException.class);
        attributes.put("controllerFrameRef",nextFrame);
        assertThat(PostgresSessionChildWakes.source(event(payload),origin,documents).requestId()).isEqualTo(next);
    }

}
