package io.github.ohyusu.longo.core.model;

import io.github.ohyusu.longo.api.model.ModelStreamEvent;
import java.util.function.Consumer;

/**
 * First-party observation boundary between accounting and progress delivery.
 * Only the reservation owner selects a sink. Provider events are data within it.
 *
 * @hidden
 */
public interface ModelAttemptProgress extends Consumer<ModelStreamEvent> {
    /**
     * Selects a sink after a successful reservation, before any Provider output.
     *
     * @param number original one-based physical attempt number
     * @return sink bound to this attempt, including for late callbacks
     */
    Consumer<ModelStreamEvent> forAttempt(int number);
}
