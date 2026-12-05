package io.github.ohyusu.longo.appserver.store;

import io.github.ohyusu.longo.appserver.protocol.AppProtocol;

/**
 * Host-owned persistence seam for product preferences and Composer drafts.
 */
public interface ProductStateStore {
    /**
     * Reads global preferences and one exact workspace/session draft slot.
     */
    AppProtocol.ProductStateReadResult read(String sessionId);

    /**
     * Applies one optimistic update or returns the newer current state.
     */
    AppProtocol.ProductStateUpdateResult update(AppProtocol.ProductStateUpdateParams update);
}
