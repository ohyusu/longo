/**
 * Pure, bounded JSON syntax readers shared by first-party protocol consumers.
 *
 * <p>These public types are unstable implementation interfaces, not a supported
 * extension contract. They preserve raw values until an original command
 * version can be selected. They provide no authentication, authorization,
 * network lifecycle, canonical encoding or Session authority. API canonical
 * writers remain the single owner of their versioned byte formats.</p>
 */
package io.github.ohyusu.longo.protocol.json;
