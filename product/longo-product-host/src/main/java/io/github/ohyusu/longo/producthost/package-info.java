/**
 * First-party Product Host composition and its owner-private application state.
 *
 * <p>{@link io.github.ohyusu.longo.producthost.LongoCodeProductHost} is the composition
 * root. Run-level orchestration remains here; independently owned Session, prompt/context,
 * workspace, delivery, evidence, state, terminal, configuration, and Provider lifecycles live in
 * semantic subpackages with the smallest collaboration contracts they require.</p>
 */
package io.github.ohyusu.longo.producthost;
