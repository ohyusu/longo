/**
 * Process-native Durable adapter for Agent and Harness semantics.
 *
 * <p>One bundled Process materializes exact Harness evidence for every
 * Provider Step. Provider and Tool calls are ordinary CompileFlow Effects; the
 * Kernel freezes each occurrence's resolved recovery plan. This package owns
 * no second Effect registry or Run scheduler. Its Host assembles the borrowed
 * stores and deployment resolver with a real Durable Engine and protected Inbox.
 * Start atomically admits the bundled definition and
 * creates the Run. Open-ended Tool approval is lowered to the existing
 * CompileFlow Wait/one-shot-token protocol and never holds an Effect lease.
 * The Host retains the semantic deployments needed by live runs; recovery
 * fails closed when a persisted binding is unavailable.</p>
 */
package io.github.ohyusu.longo.durable;
