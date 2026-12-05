/**
 * Schema-aware reading for explicitly selected first-party wire contracts.
 *
 * <p>This is an unstable first-party implementation package, not a supported
 * extension contract. The readers consume immutable syntax values, preserve
 * explicit presence and exact text, and reuse the sole API canonical writer.
 * They perform no network or resource access, authenticate no identities, and
 * establish no command admission or execution facts. A valid wire value may
 * remain unavailable in a historical carrier; this capability gap is distinct
 * from an invalid request.</p>
 */
package io.github.ohyusu.longo.protocol.decode;
