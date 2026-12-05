package io.github.ohyusu.longo.durable.postgres;

import io.github.ohyusu.longo.api.profile.EffectiveProfile.ContextLimits;
import io.github.ohyusu.longo.api.session.*;
import io.github.ohyusu.longo.api.wire.CommandIntentInput.IntentActor;
import io.github.ohyusu.longo.durable.context.DurableContextControllerAuthority.Origin;
import java.time.Instant;

/** Closed internal request alternatives; each retains its own original evidence schema. @hidden */
public sealed interface PostgresContextWorkRequest permits PostgresContextRequest, PostgresContextSummaryRequest {
    Origin origin(); String commandScope(); String sessionId(); String turnId(); String commandId();
    String ownerBindingRef(); IntentActor actor(); String policyId(); String policyGeneration();
    long expectedContextRevision(); long expectedHistoryHead(); Instant requestedDeadline();
    Instant deadline(); Instant candidateExpiresAt(); ContextLimits limits();
    SessionRef session(); TurnRef turn(); CommandRef command(); ContextPreparationRequest request();
    default ContextPreparationRequest.Kind kind() { return request().kind(); }
}
