package io.github.ohyusu.longo.appserver.task;

import io.github.ohyusu.longo.code.CodeAgentService;
import io.github.ohyusu.longo.code.CodeAgentRun;
import io.github.ohyusu.longo.api.runtime.AgentRequest;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionStage;

/**
 * Host-owned resources for one app-server coding task.
 *
 * <p>The task normally owns a Runner and CodeWorkspace in addition to its
 * service. The app server closes it during shutdown or immediately before the
 * retained Run context is evicted, after its artifact/diff query window
 * ends.</p>
 */
public interface CodeTask extends AutoCloseable {
    /**
     * A durable task detaches on transport loss; only explicit run/cancel cancels it.
     */
    default boolean survivesTransportClose() {
        return false;
    }

    /**
     * Invalidates callbacks from the old transport before its brokers are closed.
     */
    default void detached() {}

    /**
     * @return the single-run coding-product service
     */
    CodeAgentService service();

    /**
     * Starts the task, allowing a product host to finalize its outcome atomically.
     */
    default CodeAgentRun start(AgentRequest request) {
        return service().start(request);
    }

    /**
     * Returns content-free Provider usage facts for the terminal projection.
     *
     * <p>The default keeps generic hosts Provider-neutral. Product hosts may
     * expose their settled telemetry after {@link #start(AgentRequest)}
     * completes; these facts supplement but cannot replace Runtime totals.</p>
     *
     * @return immutable terminal Provider usage details
     */
    default Map<String, Object> providerUsageDetails() {
        return Map.of();
    }

    /**
     * Returns immutable, display-safe identity facts frozen for this task.
     *
     * <p>The app protocol projects these facts at {@code run/started} so a
     * client never substitutes a mutable host default for the model profile
     * that was actually admitted.</p>
     */
    default Map<String, Object> runPresentationDetails() {
        return Map.of();
    }

    /**
     * Requests closure of host-owned resources. Implementations with in-flight
     * operations may finish asynchronously; use {@link #closeAsync()} when the
     * caller must wait until ownership has actually been released.
     */
    @Override
    void close();

    /**
     * Requests closure and reports completion only after resources are safely
     * released. Exceptional completion does not authorize reusing an unresolved
     * workspace. Synchronous fixture hosts inherit their existing close behavior.
     */
    default CompletionStage<Void> closeAsync() {
        try {
            close();
            return CompletableFuture.completedFuture(null);
        } catch (RuntimeException failure) {
            return CompletableFuture.failedFuture(failure);
        }
    }
}
