package io.github.ohyusu.longo.api.session;
import java.util.*;
import io.github.ohyusu.longo.api.wire.WireScalars;
/** Exact non-success disposition of every unresolved work item at one parent work cut. */
public record ChildSettlementRequest(long expectedWorkRevision,List<Item> items) {
 /**
  * Copies a nonempty bounded set of distinct original work commands for explicit non-adoption.
  * The authority separately checks that the items cover the unresolved work at this revision.
  *
  * @param expectedWorkRevision positive parent work revision being settled
  * @param items one through 1024 items with distinct work-command identities
  * @throws NullPointerException if the list or an item is null
  * @throws IllegalArgumentException if the revision, size or command uniqueness is invalid
  */
 public ChildSettlementRequest {
  WireScalars.positiveCount(expectedWorkRevision,"expectedWorkRevision");Objects.requireNonNull(items);
  if(items.size()>1024)throw new IllegalArgumentException("Invalid child settlement membership");
  items=List.copyOf(items);
  if(items.isEmpty()||items.size()>1024||items.stream().map(Item::workCommand).distinct().count()!=items.size())throw new IllegalArgumentException("Invalid child settlement membership");
 }
 /**
  * Identifies one original child work item and its explicit non-adoption disposition.
  *
  * @param workCommand original child work command
  * @param deliveryRef optional digest of the original delivery being disposed of
  * @param disposition explicit non-success disposition
  * @param reasonCode bounded opaque reason identity
  */
 public record Item(CommandRef workCommand,Optional<String> deliveryRef,Disposition disposition,String reasonCode) {
  /**
   * Validates the command, optional delivery digest and explicit disposition without adopting a result.
   *
   * @param workCommand non-null original work command
   * @param deliveryRef non-null optional delivery digest
   * @param disposition non-null explicit non-adoption disposition
   * @param reasonCode valid opaque reason code
   * @throws NullPointerException if a required value is null
   * @throws IllegalArgumentException if the digest or reason code is malformed
   */
  public Item {Objects.requireNonNull(workCommand,"workCommand");deliveryRef=Objects.requireNonNull(deliveryRef).map(v->WireScalars.digest(v,"deliveryRef"));Objects.requireNonNull(disposition,"disposition");reasonCode=WireScalars.opaqueRef(reasonCode,"reasonCode");}
  @Override public String toString(){return "ChildSettlementItem[redacted]";}
 }
 /** Non-success decisions available when settling unresolved child work. */
 public enum Disposition {
  /** Records that the parent did not adopt this child delivery; external facts remain unchanged. */
  NOT_ADOPTED
 }
 @Override public String toString(){return "ChildSettlementRequest[redacted]";}
}
