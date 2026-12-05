package io.github.ohyusu.longo.protocol.decode;
import java.nio.charset.StandardCharsets;
import java.util.stream.IntStream;
import static org.junit.jupiter.api.Assertions.*;
import io.github.ohyusu.longo.api.profile.*;
import io.github.ohyusu.longo.api.session.*;
import java.util.*;
import org.junit.jupiter.api.Test;
class ManagedSummaryProfileContractTest {
 static EffectiveProfile base(String name)throws Exception{try(var in=ManagedSummaryProfileContractTest.class.getResourceAsStream("/managed-retrieval-profile/"+name+"-v6.json")){assertNotNull(in);return ProfileReaderV1.readEffective(in.readAllBytes(),1_048_576);}}
 @Test void summaryPoliciesPreserveCapabilitiesAndDoNotReserveAnotherCommandBudget()throws Exception{
  for(String id:List.of("pg-session","pg-session-reviewed","pg-trusted-write","pg-trusted-write-reviewed")){
   var base=base(id);byte[] before=ContextOperationContractTest.wrapper(base);var next=EffectiveProfile.withManagedSummaries(base,List.of("z","a"));
   try(var expected=getClass().getResourceAsStream("/managed-summary-profile/"+id+"-v7.json")){assertNotNull(expected);assertArrayEquals(expected.readAllBytes(),ContextOperationContractTest.wrapper(next));}
   assertEquals(base.value().capabilities(),next.value().capabilities());assertEquals(base.value().limits(),next.value().limits());assertEquals(base.value().execution(),next.value().execution());assertEquals(base.value().retention(),next.value().retention());assertEquals(base.value().controlRecovery(),next.value().controlRecovery());assertEquals(next,ProfileReaderV1.readEffective(ContextOperationContractTest.wrapper(next),1_048_576));assertArrayEquals(before,ContextOperationContractTest.wrapper(base));assertTrue(next.value().contextCapabilities().orElseThrow().supports(ContextPreparationRequest.Kind.SUMMARY,"a"));assertTrue(next.value().contextCapabilities().orElseThrow().supports(ContextPreparationRequest.Kind.RETRIEVAL,"a-policy"));
  }
 }
 @Test void policiesAreExplicitDistinctAndCombinedBounded()throws Exception{
  var base=base("pg-session");assertThrows(IllegalArgumentException.class,()->EffectiveProfile.withManagedSummaries(base,List.of()));assertThrows(IllegalArgumentException.class,()->EffectiveProfile.withManagedSummaries(base,List.of("same","same")));assertThrows(IllegalArgumentException.class,()->EffectiveProfile.withManagedSummaries(base,IntStream.range(0,15).mapToObj(i->"p"+i).toList()));
  var accepted=EffectiveProfile.withManagedSummaries(base,List.of("a-policy"));assertEquals(3,accepted.value().contextCapabilities().orElseThrow().policies().size());assertTrue(accepted.value().contextCapabilities().orElseThrow().supports(ContextPreparationRequest.Kind.SUMMARY,"a-policy"));
 }
 @Test void summaryGuaranteesRequireExplicitManagedSummaryPolicies()throws Exception{
  var next=EffectiveProfile.withManagedSummaries(base("pg-session"),List.of("summary"));var value=next.value();
  assertThrows(IllegalArgumentException.class,()->EffectiveProfile.Value.of(value.id(),value.capabilities(),value.execution(),value.guarantees(),value.limits(),value.retention(),value.controlRecovery(),value.formats(),base("pg-session").value().contextCapabilities()));
  assertThrows(IllegalArgumentException.class,()->EffectiveProfile.withManagedSummaries(ContextOperationContractTest.profile(),List.of("summary")));
 }
 @Test void summaryPoliciesRequireExplicitSharedBudgetAndSummaryFormat()throws Exception{
  var p=EffectiveProfile.withManagedSummaries(base("pg-session"),List.of("summary"));String good=new String(ContextOperationContractTest.wrapper(p),StandardCharsets.UTF_8);
  for(String bad:List.of(good.replace("cfa.context.shared-model-budget","vendor.unproved-budget"),good.replace("cfa.context-summary-request/1","vendor.summary/1"),good.replace("\"kind\":\"SUMMARY\"","\"kind\":\"RETRIEVAL\""))){assertNotEquals(good,bad);assertThrows(ProfileReadException.class,()->ProfileReaderV1.readEffective(bad.getBytes(StandardCharsets.UTF_8),1_048_576));}
 }
}
