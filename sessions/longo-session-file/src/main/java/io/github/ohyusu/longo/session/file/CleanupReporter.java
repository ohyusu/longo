package io.github.ohyusu.longo.session.file;

/**
 * Fixed owner diagnostics, not a durable audit or an application extension.
 */
@FunctionalInterface
interface CleanupReporter {
    void report(String stage, String operation, boolean committed, long version, Throwable failure);
}
