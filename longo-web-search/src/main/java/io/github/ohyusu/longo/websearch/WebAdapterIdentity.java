package io.github.ohyusu.longo.websearch;

import io.github.ohyusu.longo.api.validation.ApiValues;

/**
 * Stable identity of one web-search or page-fetch adapter implementation.
 *
 * @param id stable adapter identity without credentials or endpoint secrets
 * @param revision immutable executable-semantics revision
 */
public record WebAdapterIdentity(String id, String revision) {
    /**
     * Validates a bounded identity suitable for evidence and Harness identity.
     *
     * @param id stable adapter identity without credentials or endpoint secrets
     * @param revision immutable executable-semantics revision
     */
    public WebAdapterIdentity {
        id = ApiValues.requireText(id, "id", 128);
        revision = ApiValues.requireText(revision, "revision", 256);
    }
}
