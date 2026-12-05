package io.github.ohyusu.longo.harness.context;

import io.github.ohyusu.longo.harness.step.ContributionIdentity;
import java.util.Objects;

/**
 * Context item retained with the exact contributor revision that produced it.
 *
 * @param contributor exact frozen contributor identity
 * @param item materialized Context fact
 */
public record ResolvedContextItem(ContributionIdentity contributor, ContextItem item) {
    /**
     * Validates one resolved context fact.
     *
     * @param contributor exact frozen contributor identity
     * @param item materialized Context fact
     */
    public ResolvedContextItem {
        contributor = Objects.requireNonNull(contributor, "contributor");
        item = Objects.requireNonNull(item, "item");
    }
}
