package io.github.ohyusu.longo.harness.session;
/** Explicit process-owner Memory opt-in. No selection or authority is implied by enabling it. */
public final class MemoryOptions {
 private static final MemoryOptions ENABLED=new MemoryOptions();private MemoryOptions(){}
 /**
  * Declares process-owner Memory opt-in without selecting claims or granting use authority.
  *
  * @return the shared immutable opt-in declaration
  */
 public static MemoryOptions enabled(){return ENABLED;}
 @Override public String toString(){return "MemoryOptions[bounded]";}
}
