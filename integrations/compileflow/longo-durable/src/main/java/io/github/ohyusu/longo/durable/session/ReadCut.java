package io.github.ohyusu.longo.durable.session;

import java.time.Instant;

/**
 * One authority-locked cut with an exact disclosure projection identity.
 * @hidden
 */
public record ReadCut(String scope, long revision, String viewRef, Instant observedAt) {}
