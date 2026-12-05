/**
 * First-party typed wire implementation. Most types are outside the supported
 * public API and extension contracts. The portable values
 * {@link io.github.ohyusu.longo.api.wire.CanonicalMaterial},
 * {@link io.github.ohyusu.longo.api.wire.CommandIntentInput.IntentActor} and
 * {@link io.github.ohyusu.longo.api.wire.CommandIntentInput.ActorKind} are
 * separately supported; this does not extend support to their surrounding
 * encoding implementation. Pure byte encoding does
 * not authenticate a principal, authorize a resource, validate inner business
 * JSON, or admit execution. This package does not provide a raw JSON parser.
 */
package io.github.ohyusu.longo.api.wire;
