/**
 * Bounded workspace aggregate and evidence-backed reference JVM coding agent.
 *
 * <p>The workspace implementation is one deliberate Java visibility boundary. {@link
 * io.github.ohyusu.longo.code.workspace.CodeWorkspace} owns path safety, mutation serialization,
 * command execution, recovery checkpoints, retained artifacts, and the evidence read by {@link
 * io.github.ohyusu.longo.code.CodeAgentService}. Its supporting types remain
 * package-private so those security and evidence seams cannot be called independently or treated
 * as supported extension points. Host-facing immutable results live in the {@code evidence}
 * subpackage because they are separately consumable without widening these seams.</p>
 */
package io.github.ohyusu.longo.code;
