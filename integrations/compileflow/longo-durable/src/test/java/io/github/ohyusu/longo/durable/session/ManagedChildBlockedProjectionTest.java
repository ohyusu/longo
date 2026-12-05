package io.github.ohyusu.longo.durable.session;
import static org.junit.jupiter.api.Assertions.*;
import io.github.ohyusu.longo.api.session.TurnView.Publication;
import io.github.ohyusu.longo.protocol.decode.ObservationReader;
import java.util.Optional;
import org.junit.jupiter.api.Test;
final class ManagedChildBlockedProjectionTest {
    @Test void requiredChildBlockPreservesOriginalBindingOpenPublicationAndUnknownEffects()throws Exception{
        var original=ManagedTurnPublicationProjectionTest.fixture(TurnView.State.BLOCKED_CHILD_WORK,Optional.of(Publication.open()));
        var actual=ObservationReader.turn(ManagedTurnPublicationProjectionTest.response(original));
        assertEquals(io.github.ohyusu.longo.api.session.TurnView.Progress.State.BLOCKED,actual.turn().progress().state());
        assertEquals("CHILD_WORK_UNSETTLED",actual.turn().progress().reasonCode().orElseThrow());
        assertEquals(Publication.open(),actual.turn().publication().orElseThrow());assertEquals(1,actual.turn().effects().unknown());assertEquals("run",actual.turn().binding().executionRef().orElseThrow().id());
        assertTrue(actual.turn().progress().termination().isEmpty());assertTrue(actual.turn().progress().interactionRefs().isEmpty());
    }
    @Test void legacyAbsentPublicationStillUsesSameExistingBlockedWireShape()throws Exception{
        var original=ManagedTurnPublicationProjectionTest.fixture(TurnView.State.BLOCKED_CHILD_WORK,Optional.empty());
        var actual=ObservationReader.turn(ManagedTurnPublicationProjectionTest.response(original));
        assertEquals("CHILD_WORK_UNSETTLED",actual.turn().progress().reasonCode().orElseThrow());assertTrue(actual.turn().publication().isEmpty());
    }
}
