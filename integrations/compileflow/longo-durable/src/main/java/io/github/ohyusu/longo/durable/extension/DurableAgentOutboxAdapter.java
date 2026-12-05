package io.github.ohyusu.longo.durable.extension;

import io.github.ohyusu.longo.durable.DurableAgentEventDestination;
import com.alibaba.compileflow.common.extension.ExtensionRealization;
import com.alibaba.compileflow.common.extension.ExtensionResources;
import com.alibaba.compileflow.durable.spi.outbox.DurableOutboxSink;

/** Engine-owned SPI adapter borrowing only the current Host's event destination. @hidden */
@ExtensionRealization
public final class DurableAgentOutboxAdapter implements DurableOutboxSink {
    private DurableAgentEventDestination destination;

    /** Creates an uninitialized adapter for the engine's extension manager. */
    public DurableAgentOutboxAdapter() {
    }

    @Override
    public void initialize(ExtensionResources resources) {
        destination = resources.require(DurableAgentEventDestination.class);
    }

    @Override
    public void deliver(OutboundEvent event) throws Exception {
        destination.deliver(event);
    }
}
