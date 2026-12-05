package io.github.ohyusu.longo.product.provider.anthropic;

/**
 * Exact two-resource close semantics for optional SDK Provider packs.
 */
final class ProviderCloseActions {
    private ProviderCloseActions() {
    }

    static void close(Runnable first, Runnable second) {
        Throwable failure = null;
        try {
            first.run();
        } catch (RuntimeException | Error closeFailure) {
            failure = closeFailure;
        }
        try {
            second.run();
        } catch (RuntimeException | Error closeFailure) {
            if (failure == null) {
                failure = closeFailure;
            } else {
                failure.addSuppressed(closeFailure);
            }
        }
        if (failure instanceof RuntimeException runtime) {
            throw runtime;
        }
        if (failure instanceof Error error) {
            throw error;
        }
    }
}
