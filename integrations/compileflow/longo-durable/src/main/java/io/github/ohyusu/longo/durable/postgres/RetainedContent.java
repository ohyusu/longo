package io.github.ohyusu.longo.durable.postgres;

import io.github.ohyusu.longo.api.session.TurnRef;
import java.io.InputStream;

/**
 * Exact durable bytes and artifact roots; no executable loading or qualification authority.
 * @hidden
 */
public interface RetainedContent {
    String put(byte[] bytes);
    void retainReleaseArtifact(String digest, long verifiedLength, String releaseRef);
    byte[] content(String digest, String expectedSchema);
    InputStream openArtifact(String digest);
    void retainArtifact(String digest, long verifiedLength, TurnRef owner);
}
