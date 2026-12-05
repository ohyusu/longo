package io.github.ohyusu.longo.durable.postgres;

import io.github.ohyusu.longo.api.session.*;
import io.github.ohyusu.longo.durable.evidence.*;
import java.time.Instant;
import org.junit.jupiter.api.Test;
import static org.assertj.core.api.Assertions.*;

class PostgresChildCancellationTest {
    static final Instant DEADLINE=Instant.parse("2026-10-29T10:00:00Z");
    static final String REQUEST="a".repeat(64),BASIS="b".repeat(64);
    static final TurnRef PARENT=TurnRef.of(SessionRef.of("parent-scope","parent-session"),"parent-turn");
    final EvidenceDocuments docs=new EvidenceDocuments(new TestEvidenceStore());
    PostgresChildCancellation.Closure closure(String cause,PostgresChildCancellation.ClosureReason reason,Instant at){return new PostgresChildCancellation.Closure(1,PARENT.sessionRef().scope(),PARENT.sessionRef().sessionId(),PARENT.turnId(),"work",REQUEST,cause,reason,DEADLINE,at);}
    PostgresChildCancellation.Cancellation cancellation(PostgresChildCancellation.CancellationKind kind,String command){return new PostgresChildCancellation.Cancellation(1,PARENT.sessionRef().scope(),PARENT.sessionRef().sessionId(),PARENT.turnId(),"work",REQUEST,"original-parent-cancel","original-child-submit","child-scope","child-session","child-turn",kind,command,BASIS,DEADLINE);}
    @Test void deadlineClosureNeedsItsOriginalDeadlineAndNeverInventsACancelCommand(){
        var value=closure(null,PostgresChildCancellation.ClosureReason.DEADLINE_BEFORE_DISPATCH,DEADLINE);
        assertThat(docs.read(docs.save(value),PostgresChildCancellation.Closure.class)).isEqualTo(value);
        value.require(PARENT,"work",REQUEST,"later-parent-cancel");
        assertThatThrownBy(()->closure(null,PostgresChildCancellation.ClosureReason.DEADLINE_BEFORE_DISPATCH,DEADLINE.minusMillis(1))).isInstanceOf(RuntimeException.class);
        assertThatThrownBy(()->closure("invented-cancel",PostgresChildCancellation.ClosureReason.DEADLINE_BEFORE_DISPATCH,DEADLINE)).isInstanceOf(RuntimeException.class);
    }
    @Test void parentCancellationClosureRetainsTheExactOriginalCauseAndWork(){
        var value=closure("original-parent-cancel",PostgresChildCancellation.ClosureReason.PARENT_CANCELLED_BEFORE_DISPATCH,DEADLINE.minusSeconds(5));
        assertThat(docs.read(docs.save(value),PostgresChildCancellation.Closure.class)).isEqualTo(value);
        value.require(PARENT,"work",REQUEST,"original-parent-cancel");
        assertThatThrownBy(()->value.require(PARENT,"another-work",REQUEST,"original-parent-cancel")).isInstanceOf(RuntimeException.class);
        assertThatThrownBy(()->value.require(PARENT,"work",REQUEST,"another-cancel")).isInstanceOf(RuntimeException.class);
        assertThatThrownBy(()->closure(null,PostgresChildCancellation.ClosureReason.PARENT_CANCELLED_BEFORE_DISPATCH,DEADLINE)).isInstanceOf(RuntimeException.class);
    }
    @Test void requestedCancellationAndAlreadyTerminalEvidenceCannotImpersonateEachOther(){
        var requested=cancellation(PostgresChildCancellation.CancellationKind.CANCEL_REQUESTED,"exact-child-cancel");
        var terminal=cancellation(PostgresChildCancellation.CancellationKind.CHILD_ALREADY_TERMINAL,null);
        assertThat(docs.read(docs.save(requested),PostgresChildCancellation.Cancellation.class)).isEqualTo(requested);
        assertThat(docs.read(docs.save(terminal),PostgresChildCancellation.Cancellation.class)).isEqualTo(terminal);
        assertThat(terminal.child()).isEqualTo(TurnRef.of(SessionRef.of("child-scope","child-session"),"child-turn"));
        assertThatThrownBy(()->cancellation(PostgresChildCancellation.CancellationKind.CANCEL_REQUESTED,null)).isInstanceOf(RuntimeException.class);
        assertThatThrownBy(()->cancellation(PostgresChildCancellation.CancellationKind.CHILD_ALREADY_TERMINAL,"invented-cancel")).isInstanceOf(RuntimeException.class);
    }
    @Test void siblingParentOrWorkCannotReuseAnOriginalCancellationProof(){
        var value=cancellation(PostgresChildCancellation.CancellationKind.CANCEL_REQUESTED,"exact-child-cancel");
        value.require(PARENT,"work",REQUEST,"original-parent-cancel");
        assertThatThrownBy(()->value.require(TurnRef.of(PARENT.sessionRef(),"sibling-turn"),"work",REQUEST,"original-parent-cancel")).isInstanceOf(RuntimeException.class);
        assertThatThrownBy(()->value.require(PARENT,"work","c".repeat(64),"original-parent-cancel")).isInstanceOf(RuntimeException.class);
        assertThat(PostgresChildCancellation.key("00000000-0000-0000-0000-000000000001")).isEqualTo("child-cancel-00000000-0000-0000-0000-000000000001");
    }
}
