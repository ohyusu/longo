package example;

import com.alibaba.compileflow.common.extension.ExtensionRealization;
import com.alibaba.compileflow.common.extension.ExtensionResources;
import com.alibaba.compileflow.durable.spi.outbox.DurableOutboxSink;
import com.alibaba.compileflow.durable.spi.wait.DurableWaitDescriptionContext;
import com.alibaba.compileflow.durable.spi.wait.DurableWaitDescriptionProvider;
import java.util.Map;
import example.OperationProtocol.Prepared;

public final class OperationExtensions {
    public static final String PROCESS_CODE = "async-business-operation-v1";
    private OperationExtensions() {}

    @ExtensionRealization
    public static final class Description implements DurableWaitDescriptionProvider {
        @Override public boolean support(DurableWaitDescriptionContext context) {
            return PROCESS_CODE.equals(context.processCode()) && "businessResult".equals(context.nodeId());
        }
        @Override public Map<String, Object> describeWait(DurableWaitDescriptionContext context) {
            if (!(context.state().get("prepared") instanceof Prepared prepared))
                throw new IllegalArgumentException("Original prepared operation is absent");
            return Map.of("operationId", prepared.operationId(), "requestDigest", prepared.request().requestDigest(),
                    "runId", prepared.request().runId(), "deadline", prepared.request().deadline().toString());
        }
    }

    @ExtensionRealization
    public static final class Delivery implements DurableOutboxSink {
        private OperationStore store;
        @Override public void initialize(ExtensionResources resources) { store = resources.require(OperationStore.class); }
        @Override public boolean support(OutboundEvent event) { return PROCESS_CODE.equals(event.processCode()); }
        @Override public void deliver(OutboundEvent event) throws Exception {
            // Bounded fault injection used only by the standalone acceptance scenario.
            // It delays the real committed notification, never fabricates a Wait or rewrites a deadline.
            if ("WAIT_COMMITTED".equals(event.eventType())
                    && Boolean.getBoolean("async.example.delayDeliveryUntilDeadline")) {
                Map<?, ?> attributes = (Map<?, ?>) event.payload().get("attributes");
                java.time.Instant due = java.time.Instant.parse(attributes.get("deadline").toString());
                long bound = System.nanoTime() + java.time.Duration.ofSeconds(45).toNanos();
                while (store.now().isBefore(due)) {
                    if (System.nanoTime() >= bound) throw new IllegalStateException("Bounded delivery-delay scenario expired");
                    try { Thread.sleep(20); }
                    catch (InterruptedException interrupted) { Thread.currentThread().interrupt(); throw interrupted; }
                }
            }
            boolean firstAcceptance = store.accept(event);
            // The executable acceptance scenario injects response loss AFTER durable business acceptance.
            // Retrying the native Outbox event must preserve the same operation and its single dispatch.
            if (firstAcceptance && "WAIT_COMMITTED".equals(event.eventType())
                    && Boolean.getBoolean("async.example.loseFirstDeliveryAck")) {
                throw new IllegalStateException("Injected response loss after durable destination acceptance");
            }
        }
    }
}
