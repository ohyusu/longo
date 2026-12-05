package io.github.ohyusu.longo.harness.context;

import io.github.ohyusu.longo.api.wire.WireScalars;
import java.util.List;
import java.util.Objects;
import java.util.concurrent.CompletionStage;
import java.util.function.BiPredicate;
import java.util.function.Function;
import java.util.function.Predicate;
import java.util.function.ToDoubleBiFunction;

/**
 * Trusted, borrowed Host binding. Its reader must constrain the data request to the authenticated
 * query scope; document authorization then filters candidates before the ranker sees any body.
 * Predicates are current, nonblocking authority checks and may revoke an earlier decision.
 * This binding owns no executor, retry policy or command authority.
 */
public record ContextRetrievalBinding(String id, String generation, Predicate<ContextRetrievalQuery> queryAllowed,
        Function<ContextRetrievalQuery, CompletionStage<List<ContextRetrievedDocument>>> reader,
        BiPredicate<ContextRetrievalQuery, ContextRetrievedDocument> documentAllowed,
        ToDoubleBiFunction<ContextRetrievalQuery, ContextRetrievedDocument> ranker) {
    /**
     * Validates a borrowed source binding without authenticating a caller or granting access.
     *
     * @param id opaque source identity, unique within a retrieval policy
     * @param generation opaque generation of the trusted source binding
     * @param queryAllowed current nonblocking authorization check performed before source reads
     * @param reader borrowed reader that constrains its request to the authenticated query scope
     * @param documentAllowed current document authorization check applied before ranking
     * @param ranker trusted ranker invoked only for authorized, unexpired documents
     * @throws IllegalArgumentException if an identity is malformed
     */
    public ContextRetrievalBinding {
        id = WireScalars.opaqueRef(id, "sourceId");
        generation = WireScalars.opaqueRef(generation, "sourceGeneration");
        Objects.requireNonNull(queryAllowed, "queryAllowed");
        Objects.requireNonNull(reader, "reader");
        Objects.requireNonNull(documentAllowed, "documentAllowed");
        Objects.requireNonNull(ranker, "ranker");
    }

    @Override public String toString() { return "ContextRetrievalBinding[redacted]"; }
}
