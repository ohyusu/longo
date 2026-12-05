package io.github.ohyusu.longo.durable.postgres;

import io.github.ohyusu.longo.api.session.*;
import io.github.ohyusu.longo.api.session.TurnView.*;
import io.github.ohyusu.longo.api.wire.*;
import java.time.Instant;
import java.util.*;
import org.junit.jupiter.api.Test;
import static org.assertj.core.api.Assertions.*;

class PostgresChildDeliveryTest {
    static final Instant NOW=Instant.parse("2026-10-29T01:00:00Z");
    static final String DIGEST="sha256:"+"a".repeat(64);
    ChildWorkResponse.Delivery delivery(int count) {
        var session=SessionRef.of("child-scope","child-session");var turn=TurnRef.of(session,"child-turn");
        var outputs=new ArrayList<OutputRef>();for(int i=0;i<count;i++)outputs.add(OutputRef.of("output-"+i,OutputRef.Kind.MESSAGE,DIGEST,12,"application/json"));
        var effects=List.of(EffectObservation.of(OperationRef.of("child-scope","original-op"),2,
                EffectObservation.EffectKind.WRITE,EffectObservation.EffectKnowledge.UNKNOWN,EffectObservation.DispatchKnowledge.MAY_HAVE_DISPATCHED,List.of()));
        var value=TurnView.of(turn,CommandRef.of("child-scope","submit"),3,NOW,
                Binding.bound(NOW,0,ExecutionRef.durable("00000000-0000-0000-0000-000000000001")),
                Progress.terminal(Termination.of(Termination.Reason.COMPLETED,NOW.plusSeconds(1),Optional.empty(),Optional.empty())),
                OutputCollection.of(count,"original-output-cut"),EffectCollection.of(EffectCollection.Coverage.PARTIAL,0,0,1,0,"original-effect-cut"),Verification.notRequested(),Delivery.notRequested());
        var source=TurnResponse.of(ReadCut.of(session.scope(),3,"view-original",NOW.plusSeconds(1)),value);
        String text="original child output";return new ChildWorkResponse.Delivery(source,outputs,effects,text,ChildWorkCodec.deliveryMaterial(source,outputs,effects,text).digest());
    }
    byte[] encode(ChildWorkResponse.Delivery value){return InternalMaterialCodec.encode(ChildWorkCodec.delivery(value),4_194_304).bytes();}
    @Test void replayRetainsAllPagesAndUnknownEffectWithoutInventingAppliedOutcome() {
        var original=delivery(201);var replay=PostgresChildDelivery.decode(encode(original));
        assertThat(replay.outputs()).hasSize(201);assertThat(replay.deliveryRef()).isEqualTo(original.deliveryRef());
        assertThat(replay.effects()).hasSize(1);assertThat(replay.effects().get(0).effectKnowledge()).isEqualTo(EffectObservation.EffectKnowledge.UNKNOWN);
        assertThat(replay.source().turn().turnRef()).isEqualTo(original.source().turn().turnRef());
    }
    @Test void omittedOutputOrChangedTextCannotReuseTheOriginalDeliveryIdentity() {
        var omitted=new LinkedHashMap<>(ChildWorkCodec.delivery(delivery(2)));omitted.put("outputs",List.of());
        assertThatThrownBy(()->PostgresChildDelivery.decode(InternalMaterialCodec.encode(omitted,4_194_304).bytes())).isInstanceOf(RuntimeException.class);
        var body=new LinkedHashMap<>(ChildWorkCodec.delivery(delivery(0)));body.put("outputText","replacement");var changed=body;
        assertThatThrownBy(()->PostgresChildDelivery.decode(InternalMaterialCodec.encode(changed,4_194_304).bytes())).isInstanceOf(RuntimeException.class);
    }
    @Test void recomputedDigestCannotHideAnOriginalUnknownEffect() {
        var original=delivery(0);
        var omitted=new LinkedHashMap<>(ChildWorkCodec.delivery(original));
        omitted.put("effects",List.of());
        omitted.put("deliveryRef",ChildWorkCodec.deliveryMaterial(
                original.source(),original.outputs(),List.of(),original.text()).digest());
        assertThatThrownBy(()->PostgresChildDelivery.decode(
                InternalMaterialCodec.encode(omitted,4_194_304).bytes())).isInstanceOf(RuntimeException.class);
    }
    @Test void unknownFieldOrForeignEffectScopeCannotBecomeACompleteChildCut() {
        var body=new LinkedHashMap<>(ChildWorkCodec.delivery(delivery(0)));body.put("extra",true);
        assertThatThrownBy(()->PostgresChildDelivery.decode(InternalMaterialCodec.encode(body,4_194_304).bytes())).isInstanceOf(RuntimeException.class);
        var changed=new LinkedHashMap<>(ChildWorkCodec.delivery(delivery(0)));changed.put("effects",List.of(Map.of("operationRef",Map.of("scope","foreign","operationId","op"),"revision","2","effectKind","WRITE","effectKnowledge","UNKNOWN","dispatchKnowledge","MAY_HAVE_DISPATCHED","evidenceRefs",List.of())));
        assertThatThrownBy(()->PostgresChildDelivery.decode(InternalMaterialCodec.encode(changed,4_194_304).bytes())).isInstanceOf(RuntimeException.class);
    }
}
