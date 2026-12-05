package io.github.ohyusu.longo.harness.session;
import java.util.*;
/**
 * Explicit bounded child capability for one parent owner. Targets are borrowed; allowances are
 * lifetime per parent Session.
 *
 * <p>Local collection checks current Child authority and reads the original target source. Once
 * its Tool result is committed, withdrawing {@code SUBMIT_CHILD} does not automatically retract
 * that material from subsequent local model requests. Exact-source adoption records selection
 * of the original result; this capability does not promise current-use authorization checks
 * for every later use of that material.
 */
public record ChildSessionOptions(List<ChildSessionTarget> targets,int maxChildSessions,int maxChildGoals) {
 /**
  * Copies the borrowed target set and validates lifetime allowances for one parent Session.
  *
  * @param targets one through 64 targets with distinct target identities
  * @param maxChildSessions lifetime child-Session allowance from one through 64
  * @param maxChildGoals lifetime goal allowance, at least the Session allowance and at most 1024
  * @throws IllegalArgumentException if target identities or allowance bounds are invalid
  */
 public ChildSessionOptions {targets=List.copyOf(targets);if(targets.isEmpty()||targets.size()>64||targets.stream().map(t->t.ref().targetId()).distinct().count()!=targets.size()||maxChildSessions<1||maxChildSessions>64||maxChildGoals<maxChildSessions||maxChildGoals>1024)throw new IllegalArgumentException("Child capability bound");}
 @Override public String toString(){return "ChildSessionOptions[redacted]";}
}
