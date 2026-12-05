package io.github.ohyusu.longo.api.session;
import java.util.Objects;
import io.github.ohyusu.longo.api.wire.WireScalars;
/** Exact new relationship or continuation of one original relationship. */
public sealed interface ChildDestination permits ChildDestination.NewSession, ChildDestination.FollowUp {
 /**
  * Requests a new child relationship at the exact Host-approved target descriptor.
  *
  * @param target non-null target identity and immutable binding digest
  */
 record NewSession(ChildTargetRef target) implements ChildDestination {
  /**
   * Checks that the requested target is present; target possession does not authorize creation.
   *
   * @param target exact non-null target descriptor
   * @throws NullPointerException if target is null
   */
  public NewSession {Objects.requireNonNull(target,"target");}
  @Override public String toString(){return "NewSession[redacted]";}
 }
 /**
  * Continues the relationship established by one original link command at a known goal revision.
  *
  * @param linkCommand original relationship command, never the latest child by position
  * @param expectedGoalRevision positive goal revision expected by the caller
  */
 record FollowUp(CommandRef linkCommand,long expectedGoalRevision) implements ChildDestination {
  /**
   * Validates the original relationship identity and positive revision fence.
   *
   * @param linkCommand non-null command identifying the original relationship
   * @param expectedGoalRevision positive expected goal revision
   * @throws NullPointerException if linkCommand is null
   * @throws IllegalArgumentException if the revision is not positive
   */
  public FollowUp {Objects.requireNonNull(linkCommand,"linkCommand");WireScalars.positiveCount(expectedGoalRevision,"expectedGoalRevision");}
  @Override public String toString(){return "FollowUp[redacted]";}
 }
}
