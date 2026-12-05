package io.github.ohyusu.longo.harness.session;

import io.github.ohyusu.longo.api.session.CommandReceipt;
import io.github.ohyusu.longo.protocol.json.StrictJsonReader;
import java.nio.charset.StandardCharsets;
import io.github.ohyusu.longo.api.session.*;
import io.github.ohyusu.longo.api.wire.*;
import io.github.ohyusu.longo.protocol.decode.ChildWorkReader;
import java.time.Clock;
import java.util.*;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.Test;
import static org.junit.jupiter.api.Assertions.*;

class ChildWorkContractTest {
 @Test void exactRealChildSourceRoundTripsButCrossJoinedReceiptsAndDeliveryAreRejected()throws Exception{
  try(var f=new LocalChildWorkBoundaryTest.Fixture(false,Clock.systemUTC(),null,null)){
   var turn=f.start();assertTrue(f.entered.await(5,TimeUnit.SECONDS));var first=f.admit(turn,"first");var second=f.admit(turn,"second");f.delivery(first.commandRef());f.delivery(second.commandRef());var a=f.view(first.commandRef());var b=f.view(second.commandRef());
   assertEquals(a,ChildWorkReader.read(ChildWorkCodec.encode(a).bytes()));
   assertThrows(IllegalArgumentException.class,()->copy(a,CommandLookupRef.of("wrong-create",a.createLookup().key()),a.submitLookup(),a.submission(),a.delivery(),a.settlement()));
   assertThrows(IllegalArgumentException.class,()->copy(a,a.createLookup(),Optional.of(CommandLookupRef.of("wrong-child",a.submitLookup().orElseThrow().key())),a.submission(),a.delivery(),a.settlement()));
   assertThrows(IllegalArgumentException.class,()->copy(a,a.createLookup(),a.submitLookup(),b.submission(),a.delivery(),a.settlement()));
   assertThrows(IllegalArgumentException.class,()->copy(a,a.createLookup(),a.submitLookup(),a.submission(),b.delivery(),a.settlement()));
   var foreign=new ChildWorkResponse.Settlement(CommandRef.of("other-parent","settle"),ChildSettlementRequest.Disposition.NOT_ADOPTED,"FAILED",a.readCut().observedAt());
   assertThrows(IllegalArgumentException.class,()->copy(a,a.createLookup(),a.submitLookup(),a.submission(),a.delivery(),Optional.of(foreign)));
   // Even a separately self-consistent, re-digested delivery from another child cannot be spliced into this work.
   String encoded=new String(ChildWorkCodec.encode(a).bytes(),StandardCharsets.UTF_8);
   String original=LocalChildWorkBoundaryTest.json(ChildWorkCodec.delivery(a.delivery().orElseThrow()));
   String replacement=LocalChildWorkBoundaryTest.json(ChildWorkCodec.delivery(b.delivery().orElseThrow()));
   assertTrue(encoded.contains(original));String swapped=encoded.replace(original,replacement);
   assertThrows(RuntimeException.class,()->ChildWorkReader.read(swapped.getBytes(StandardCharsets.UTF_8)));
   f.held.complete(LocalChildWorkBoundaryTest.answer());f.blocked(turn);
   var request=new ChildSettlementRequest(a.workRevision(),List.of(item(a),item(b)));f.parent.childWork.settle(turn,request,"settle",f.parent.actor,()->{});LocalChildWorkBoundaryTest.await(f.parent.completion(turn.turnId()));
  }
 }
 @Test void settlementHasOnlyExplicitFailureDispositionAndStrictUnknownFieldsReject(){
  var command=Map.of("scope","parent","commandId","work");
  String obsolete=LocalChildWorkBoundaryTest.json(Map.of("expectedWorkRevision","1","items",List.of(Map.of("workCommand",command,"disposition","CANCEL_REQUESTED","reasonCode","STOP"))));
  var raw=StrictJsonReader.read(obsolete.getBytes(StandardCharsets.UTF_8),10000).root();
  assertThrows(IllegalArgumentException.class,()->ChildWorkReader.settlement(raw));
  assertThrows(RuntimeException.class,()->ChildWorkReader.toolCollect(LocalChildWorkBoundaryTest.json(Map.of("workCommand",command,"goalRevision","1","adopted",true))));
 }
 private static ChildSettlementRequest.Item item(ChildWorkResponse a){return new ChildSettlementRequest.Item(a.workCommand(),a.delivery().map(ChildWorkResponse.Delivery::deliveryRef),ChildSettlementRequest.Disposition.NOT_ADOPTED,"EXPLICIT_FAILURE");}
 private static ChildWorkResponse copy(ChildWorkResponse a,CommandLookupRef create,Optional<CommandLookupRef> lookup,Optional<CommandReceipt> submission,Optional<ChildWorkResponse.Delivery> delivery,Optional<ChildWorkResponse.Settlement> settlement){return new ChildWorkResponse(a.readCut(),a.parentTurn(),a.workCommand(),a.linkCommand(),a.goalRevision(),a.workRevision(),a.target(),a.deadline(),create,a.creation(),lookup,submission,a.configuration(),delivery,settlement,a.adoption(),a.failureCode(),a.admissionClosed());}
}
