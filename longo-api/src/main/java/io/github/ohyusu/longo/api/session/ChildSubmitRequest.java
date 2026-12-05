package io.github.ohyusu.longo.api.session;
import java.util.Objects;
/** Original required-child work intent, separate from remote admission knowledge. */
public record ChildSubmitRequest(ChildDestination destination,SubmitRequest submission) {
 /**
  * Retains both the exact destination and original submission intent; admission remains a separate fact.
  *
  * @param destination non-null new relationship or original relationship continuation
  * @param submission non-null original child submission intent
  * @throws NullPointerException if either value is null
  */
 public ChildSubmitRequest {Objects.requireNonNull(destination,"destination");Objects.requireNonNull(submission,"submission");}
 @Override public String toString(){return "ChildSubmitRequest[redacted]";}
}
