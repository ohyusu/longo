package io.github.ohyusu.longo.durable.postgres;

import java.util.Optional;
import io.github.ohyusu.longo.durable.context.DurableContextControllerAuthority;
import io.github.ohyusu.longo.durable.effect.DurableEffectContext;
import io.github.ohyusu.longo.durable.effect.DurableWaitObservation;
import java.util.Objects;
import java.util.function.Supplier;

/** Bound once during original application assembly, before any worker starts. */
final class DeferredContextController implements DurableContextControllerAuthority {
    private final Supplier<? extends DurableContextControllerAuthority> delegate;
    DeferredContextController(Supplier<? extends DurableContextControllerAuthority> delegate) {
        this.delegate = Objects.requireNonNull(delegate);
    }
    private DurableContextControllerAuthority current() { return Objects.requireNonNull(delegate.get()); }
    @Override public Selection load(Origin origin, String frame, DurableEffectContext effect) {
        return current().load(origin, frame, effect);
    }
    @Override public Observation dispatch(Origin origin, Work work, DurableEffectContext effect) {
        return current().dispatch(origin, work, effect);
    }
    @Override public Optional<Observation> recover(Origin origin, Work work, DurableEffectContext effect) {
        return current().recover(origin, work, effect);
    }
    @Override public void record(Origin origin, Work work, String readEffect, String observed, DurableEffectContext effect) {
        current().record(origin, work, readEffect, observed, effect);
    }
    @Override public void wakeAccepted(Origin origin, DurableWaitObservation metadata, Wake wake, DurableEffectContext effect) {
        current().wakeAccepted(origin, metadata, wake, effect);
    }
}
