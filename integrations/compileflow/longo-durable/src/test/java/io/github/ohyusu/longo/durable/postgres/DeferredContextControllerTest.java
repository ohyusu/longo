package io.github.ohyusu.longo.durable.postgres;

import java.util.Optional;
import io.github.ohyusu.longo.durable.context.DurableContextControllerAuthority;
import io.github.ohyusu.longo.durable.effect.DurableEffectContext;
import io.github.ohyusu.longo.durable.effect.DurableWaitObservation;
import java.time.Instant;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.jupiter.api.Test;
import static org.assertj.core.api.Assertions.*;

class DeferredContextControllerTest {
    @Test void unavailableAssemblyCannotAcquireWork() {
        var controller=new DeferredContextController(()->{throw new IllegalStateException("not assembled");});
        assertThatThrownBy(()->controller.load(null,null,null)).hasMessage("not assembled");
        assertThatThrownBy(()->controller.dispatch(null,null,null)).hasMessage("not assembled");
        assertThatThrownBy(()->controller.recover(null,null,null)).hasMessage("not assembled");
    }
    @Test void hostCreatedBeforeAssemblyCallsOnlyTheBoundOriginalAuthority() {
        AtomicReference<DurableContextControllerAuthority> ref=new AtomicReference<>();
        var controller=new DeferredContextController(ref::get);
        var origin=new DurableContextControllerAuthority.Origin(1,"00000000-0000-0000-0000-000000000001","a".repeat(64),Instant.parse("2026-10-28T00:00:00Z"));
        var recovered=new DurableContextControllerAuthority.Observation(DurableContextControllerAuthority.Disposition.REJECTED,"b".repeat(64),null,Instant.parse("2026-10-28T00:00:00Z"));
        var selection=new DurableContextControllerAuthority.Selection(DurableContextControllerAuthority.SelectionKind.WAIT,null,null);
        ref.set(new DurableContextControllerAuthority(){
            public Selection load(Origin actual,String frame,DurableEffectContext effect){assertThat(actual).isSameAs(origin);assertThat(frame).isEqualTo("original");return selection;}
            public Observation dispatch(Origin o,Work w,DurableEffectContext e){throw new AssertionError();}
            public Optional<Observation> recover(Origin o,Work w,DurableEffectContext e){assertThat(o).isSameAs(origin);return Optional.of(recovered);}
            public void record(Origin o,Work w,String id,String observed,DurableEffectContext e){throw new AssertionError();}
            public void wakeAccepted(Origin o,DurableWaitObservation metadata,Wake w,DurableEffectContext e){throw new AssertionError();}
        });
        assertThat(controller.load(origin,"original",null)).isSameAs(selection);
        assertThat(controller.recover(origin,null,null)).containsSame(recovered);
    }
}
