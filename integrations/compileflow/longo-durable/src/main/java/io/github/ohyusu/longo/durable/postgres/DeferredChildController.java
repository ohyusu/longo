package io.github.ohyusu.longo.durable.postgres;
import io.github.ohyusu.longo.durable.child.DurableChildControllerAuthority;
import io.github.ohyusu.longo.durable.effect.DurableEffectContext;
import io.github.ohyusu.longo.durable.protocol.DurableAgentContinuation;
import io.github.ohyusu.longo.durable.protocol.DurableAgentFrame;
import io.github.ohyusu.longo.durable.effect.DurableWaitObservation;
import java.util.*;
import java.util.function.Supplier;
/** Original Host declaration resolves once to the same bound Session participant. @hidden */
final class DeferredChildController implements DurableChildControllerAuthority {
 private final Supplier<? extends DurableChildControllerAuthority> delegate;
 DeferredChildController(Supplier<? extends DurableChildControllerAuthority> delegate){this.delegate=Objects.requireNonNull(delegate);}
 private DurableChildControllerAuthority current(){return Objects.requireNonNull(delegate.get());}
 public Selection load(Origin o,String f,DurableEffectContext e){return current().load(o,f,e);}
 public Observation dispatch(Origin o,Work w,DurableEffectContext e){return current().dispatch(o,w,e);}
 public Optional<Observation> recover(Origin o,Work w,DurableEffectContext e){return current().recover(o,w,e);}
 public void record(Origin o,Work w,String original,String observed,DurableEffectContext e){current().record(o,w,original,observed,e);}
 public void wakeAccepted(Origin o,DurableWaitObservation m,Wake w,DurableEffectContext e){current().wakeAccepted(o,m,w,e);}
 public CollectChoice prepareCollect(DurableAgentContinuation input,DurableAgentFrame frame,DurableEffectContext e){return current().prepareCollect(input,frame,e);}
 public Collected acceptCollect(PreparedCollect p,DurableWaitObservation m,CollectWake w,DurableEffectContext e){return current().acceptCollect(p,m,w,e);}
}
