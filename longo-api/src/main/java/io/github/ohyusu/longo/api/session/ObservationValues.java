package io.github.ohyusu.longo.api.session;

import io.github.ohyusu.longo.api.wire.WireScalars;
import java.time.Instant;
import java.util.*;

final class ObservationValues {
    private ObservationValues() {
    }

    static void require(boolean value) {
        if (!value) {
            throw new IllegalArgumentException("Inconsistent observation declaration");
        }
    }

    static Instant instant(Instant value) {
        WireScalars.microInstant(Objects.requireNonNull(value, "instant"));
        return value;
    }

    static Optional<Instant> time(Optional<Instant> value) {
        return Objects.requireNonNull(value, "optional").map(ObservationValues::instant);
    }

    static Optional<String> ref(Optional<String> value) {
        return Objects
            .requireNonNull(value, "optional")
            .map(v -> WireScalars.opaqueRef(v, "reference"));
    }

    static Optional<String> digest(Optional<String> value) {
        return Objects
            .requireNonNull(value, "optional")
            .map(v -> WireScalars.digest(v, "digest"));
    }

    static Optional<Long> count(Optional<Long> value) {
        return Objects
            .requireNonNull(value, "optional")
            .map(v -> WireScalars.wideUInt(v, "count"));
    }

    static <T> List<T> list(List<T> value, int min, int max) {
        Objects.requireNonNull(value, "list");
        List<T> copy = new ArrayList<>();
        for (T item : value) {
            require(copy.size() < max);
            copy.add(Objects.requireNonNull(item, "item"));
        }
        require(copy.size() >= min);
        return List.copyOf(copy);
    }

    static void unique(List<?> values) {
        require(new HashSet<>(values).size() == values.size());
    }

    static void scope(String scope, ReadCut cut) {
        require(scope.equals(cut.scope()));
    }

    static void coverage(ReceiptCoverage coverage, ReadCut cut) {
        require(coverage.throughRevision() == cut.revision());
    }

    static void revision(long revision, ReadCut cut) {
        require(revision <= cut.revision());
    }

    static void command(CommandView view, ReadCut cut) {
        scope(view.receipt().commandRef().scope(), cut);
        revision(view.receipt().admittedRevision(), cut);

        view.control().ifPresent(c -> revision(c.revision(), cut));
    }

    static void turn(TurnView value, ReadCut cut) {
        scope(value.turnRef().sessionRef().scope(), cut);
        revision(value.revision(), cut);
    }

    static void interaction(InteractionView value, ReadCut cut) {
        scope(value.interactionRef().turnRef().sessionRef().scope(), cut);
        revision(value.revision(), cut);
    }

    static void sameSessions(List<SessionRef> values) {
        require(new HashSet<>(values).size() <= 1);
    }

    static String targetScope(CommandReceipt.Result target) {
        if (target instanceof CommandReceipt.PauseCauseTargeted p) return p.turnRef().sessionRef().scope();
        if (target instanceof CommandReceipt.TurnTargeted t) {
            return t.turnRef().sessionRef().scope();
        }
        if (target instanceof CommandReceipt.InteractionTargeted t) {
            return t.interactionRef().turnRef().sessionRef().scope();
        }
        if (target instanceof CommandReceipt.SessionBoundaryTargeted t) {
            return t.sessionRef().scope();
        }
        throw new IllegalArgumentException("Not a control target");
    }
}
