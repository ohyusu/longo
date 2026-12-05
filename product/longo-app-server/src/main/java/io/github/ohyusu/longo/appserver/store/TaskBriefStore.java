package io.github.ohyusu.longo.appserver.store;

import io.github.ohyusu.longo.appserver.protocol.AppProtocol;

/**
 * Java-authoritative persistence seam for one Session task contract.
 */
public interface TaskBriefStore {
    AppProtocol.TaskBriefReadResult read(String sessionId);

    AppProtocol.TaskBriefUpdateResult update(AppProtocol.TaskBriefUpdateParams update);

    /**
     * Creates the initial brief exactly once; later user edits always win.
     */
    AppProtocol.TaskBriefReadResult ensure(String sessionId, String objective);
}
