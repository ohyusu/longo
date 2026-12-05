package io.github.ohyusu.longo.durable;

import com.alibaba.compileflow.durable.spi.outbox.DurableOutboxSink.OutboundEvent;

/**
 * Application-owned durable Agent event destination, borrowed by one Host.
 * This domain port is not an engine extension and is never closed by the engine.
 */
@FunctionalInterface
public interface DurableAgentEventDestination {
    /**
     * Durably accepts an original event, preserving its stable identity for replay deduplication.
     * Must be thread-safe and preserve interruption; a normal return confirms durable acceptance.
     *
     * @param event immutable native event, including any protected Wait capability
     * @throws Exception if durable acceptance was not confirmed
     */
    void deliver(OutboundEvent event) throws Exception;
}
