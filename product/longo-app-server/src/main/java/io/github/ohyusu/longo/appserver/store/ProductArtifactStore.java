package io.github.ohyusu.longo.appserver.store;

import io.github.ohyusu.longo.appserver.protocol.AppProtocol;
import java.util.Optional;

/**
 * Product-owned ingress lifecycle for user-supplied, pre-run artifacts.
 */
public interface ProductArtifactStore {
    /**
     * Accepts one exact sequential chunk and atomically publishes the object
     * only after its declared size and SHA-256 are complete.
     *
     * @param params bounded upload chunk and immutable artifact metadata
     * @return durable upload progress or committed artifact identity
     */
    AppProtocol.ProductArtifactStageResult stage(AppProtocol.ProductArtifactStageParams params);

    /**
     * Reads one integrity-verified range when the artifact exists and is live.
     *
     * @param params opaque identity and range intent
     * @return page, or empty for an absent/expired identity
     */
    Optional<AppProtocol.ProductArtifactPageResult> read(AppProtocol.ProductArtifactReadParams params);

    /**
     * Idempotently deletes one committed Product artifact.
     *
     * @param params opaque artifact identity
     * @return receipt whose deleted flag is false when already absent
     */
    AppProtocol.ProductArtifactDeleteResult delete(AppProtocol.ProductArtifactDeleteParams params);
}
