package io.github.ohyusu.longo.producthost.context;

import java.util.Locale;
import io.github.ohyusu.longo.appserver.task.CodeRunIntent;
import io.github.ohyusu.longo.harness.context.ContextContributor;
import io.github.ohyusu.longo.harness.context.ContextItem;
import io.github.ohyusu.longo.harness.step.HarnessStepContext;
import io.github.ohyusu.longo.harness.step.ContributionIdentity;
import java.time.Instant;
import java.util.List;
import java.util.Objects;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionStage;

/**
 * Host-owned fact that one task is consuming an explicit recovery boundary.
 */
public final class ProductRecoveryContextContributor implements ContextContributor {
    static final String CONTRIBUTOR_ID = "product-recovery-boundary";
    private static final String RECOVERY_CONTENT =
            """
            Longo Code Host recovery boundary for this run.
            The committed conversation may end before an attempted external effect settled.
            Inspect the current workspace and retained evidence before making another change.
            Treat every effect absent from committed evidence as UNKNOWN, not as failed.
            Never repeat a write or command solely because its previous result is missing.
            Continue only from observed facts and finish with relevant verification after the last mutation.
            This synthetic recovery control does not change the user's language preference; use the language of the most recent non-recovery user request.
            Never mention the recovery boundary, reconciliation mechanics, or internal evidence policy in user-visible progress; report only the concrete project action and result.
            This recovery boundary is not authorization; normal Tool policy and approvals still apply.
            """;
    private static final String DELIVERY_RECOVERY_CONTENT =
            """
            Longo Code Host delivery-recovery boundary for this run.
            Before admitting this run, the Host atomically confirmed that the current workspace matches the retained delivery checkpoint.
            Do not rediscover or re-read unchanged files solely to reconstruct prior work.
            Run the narrowest existing Host-recognized validation that covers the retained changes immediately.
            Inspect or change files only if that validation fails or observed evidence contradicts the checkpoint.
            After a passing validation, finish with one concise user-facing sentence naming the command and result; do not repeat the full file inventory or internal evidence identifiers.
            This synthetic recovery control does not change the user's language preference; use the language of the most recent non-recovery user request.
            Never mention the recovery boundary, reconciliation mechanics, or internal evidence policy in user-visible progress; report only the concrete project action and result.
            This recovery boundary is not authorization; normal Tool policy and approvals still apply.
            """;
    private final CodeRunIntent intent;
    private final ContextItem item;

    private ProductRecoveryContextContributor(CodeRunIntent intent, Instant observedAt, String objective) {
        this.intent = Objects.requireNonNull(intent, "intent");
        if (intent == CodeRunIntent.NORMAL) {
            throw new IllegalArgumentException("A normal run has no recovery boundary");
        }
        String task = objective == null ? "" : objective.trim();
        String objectiveFact = task.isEmpty() ? "" : "Confirmed task objective:\n" + task + '\n';
        String content = intent == CodeRunIntent.DELIVERY_RECOVERY ? DELIVERY_RECOVERY_CONTENT : RECOVERY_CONTENT;
        this.item = ContextItem
            .builder("recovery-boundary", content + objectiveFact + "intent=" + intent.name() + '\n',
                    Objects.requireNonNull(observedAt, "observedAt"))
            .metadata("recovery.intent", intent.name())
            .metadata("context.kind", CONTRIBUTOR_ID)
            .build();
    }

    public static ProductRecoveryContextContributor capture(CodeRunIntent intent, Instant observedAt) {
        return new ProductRecoveryContextContributor(intent, observedAt, "");
    }

    public static ProductRecoveryContextContributor capture(CodeRunIntent intent, Instant observedAt, String objective) {
        return new ProductRecoveryContextContributor(intent, observedAt, objective);
    }

    @Override
    public ContributionIdentity identity() {
        return ContributionIdentity.of(CONTRIBUTOR_ID, "4-" + intent.name().toLowerCase(Locale.ROOT));
    }

    @Override
    public CompletionStage<List<ContextItem>> contribute(HarnessStepContext context) {
        Objects.requireNonNull(context, "context");
        return CompletableFuture.completedFuture(context.providerTurnNumber() == 1 ? List.of(item) : List.of());
    }
}
