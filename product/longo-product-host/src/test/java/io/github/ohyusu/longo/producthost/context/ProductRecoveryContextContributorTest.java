package io.github.ohyusu.longo.producthost.context;

import io.github.ohyusu.longo.api.identity.AgentId;
import io.github.ohyusu.longo.api.identity.RunId;
import io.github.ohyusu.longo.api.identity.TurnId;
import io.github.ohyusu.longo.appserver.task.CodeRunIntent;
import io.github.ohyusu.longo.harness.step.HarnessStepContext;
import org.junit.jupiter.api.Test;
import java.time.Instant;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class ProductRecoveryContextContributorTest {
    @Test
    void publishesOneBoundedRecoveryFactWithoutGrantingAuthority() {
        Instant observedAt = Instant.parse("2026-08-17T00:00:00Z");
        ProductRecoveryContextContributor source =
                ProductRecoveryContextContributor.capture(CodeRunIntent.RECOVERY, observedAt);

        assertThat(source.identity().id()).isEqualTo(ProductRecoveryContextContributor.CONTRIBUTOR_ID);
        assertThat(source.contribute(step()).toCompletableFuture().join())
            .singleElement()
            .satisfies(item -> {
                assertThat(item.observedAt()).isEqualTo(observedAt);
                assertThat(item.metadata())
                    .containsEntry("recovery.intent", "RECOVERY")
                    .containsEntry("context.kind", ProductRecoveryContextContributor.CONTRIBUTOR_ID);
                assertThat(item.content())
                    .contains("absent from committed evidence as UNKNOWN")
                    .contains("does not change the user's language preference")
                    .contains("Never mention the recovery boundary")
                    .contains("not authorization")
                    .contains("intent=RECOVERY");
            });

        assertThat(source.contribute(step(2)).toCompletableFuture().join()).isEmpty();
    }

    @Test
    void refusesToInventARecoveryBoundaryForANormalRun() {
        assertThatThrownBy(() -> ProductRecoveryContextContributor.capture(CodeRunIntent.NORMAL, Instant.EPOCH))
            .isInstanceOf(IllegalArgumentException.class);
    }

    @Test
    void carriesTheConfirmedTaskObjectiveAcrossARecoveryBoundary() {
        ProductRecoveryContextContributor source = ProductRecoveryContextContributor.capture(CodeRunIntent.RECOVERY,
                Instant.parse("2026-08-29T00:00:00Z"), "Explain the confirmed workspace state without changing files.");

        assertThat(source.contribute(step()).toCompletableFuture().join())
            .singleElement()
            .extracting(item -> item.content())
            .asString()
            .contains("Confirmed task objective:")
            .contains("Explain the confirmed workspace state without changing files.");
    }

    @Test
    void deliveryRecoveryStartsWithValidationInsteadOfReReadingTheWorkspace() {
        ProductRecoveryContextContributor source = ProductRecoveryContextContributor.capture(CodeRunIntent.DELIVERY_RECOVERY,
                Instant.parse("2026-08-29T00:00:00Z"), "Verify the delivery.");

        assertThat(source.identity().revision()).isEqualTo("4-delivery_recovery");
        assertThat(source.contribute(step()).toCompletableFuture().join())
            .singleElement()
            .extracting(item -> item.content())
            .asString()
            .contains("current workspace matches the retained delivery checkpoint")
            .contains("Do not rediscover or re-read unchanged files")
            .contains("Run the narrowest existing Host-recognized validation")
            .contains("one concise user-facing sentence")
            .doesNotContain("Inspect the current workspace and retained evidence");
    }

    private static HarnessStepContext step() {
        return step(1);
    }

    private static HarnessStepContext step(int providerTurnNumber) {
        return HarnessStepContext
            .builder(AgentId.of("longo-code"), RunId.of("run-recovery"), TurnId.of("turn-recovery"),
                    Instant.parse("2026-08-17T00:01:00Z"))
            .providerTurnNumber(providerTurnNumber)
            .build();
    }
}
