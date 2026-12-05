package org.example.longo.extension.alpha;

import io.github.ohyusu.longo.extension.ExtensionDescriptor;
import io.github.ohyusu.longo.extension.HarnessExtension;
import io.github.ohyusu.longo.harness.context.ContextContributor;
import io.github.ohyusu.longo.harness.context.ContextItem;
import io.github.ohyusu.longo.harness.step.HarnessStepContext;
import io.github.ohyusu.longo.harness.step.ContributionIdentity;

import java.time.Instant;
import java.util.List;
import java.util.Optional;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionStage;

/** Independent third-party Context contribution used by release conformance. */
public final class AlphaExtension {

    private static final ExtensionDescriptor DESCRIPTOR =
            new ExtensionDescriptor("org.example.alpha", "1.0.0");

    private AlphaExtension() {
    }

    public static ExtensionDescriptor descriptor() {
        return DESCRIPTOR;
    }

    public static HarnessExtension create() {
        return HarnessExtension.builder(DESCRIPTOR)
                .contextContributor(new AlphaContextContributor())
                .build();
    }

    private static final class AlphaContextContributor
            implements ContextContributor {

        @Override
        public ContributionIdentity identity() {
            return new ContributionIdentity(
                    "org.example.alpha.context",
                    "1",
                    Optional.of("0000000000000000000000000000000000000000000000000000000000000000"));
        }

        @Override
        public CompletionStage<List<ContextItem>> contribute(
                HarnessStepContext context) {
            if ("true".equals(context.requestMetadata().get("alpha.fail"))) {
                return CompletableFuture.failedFuture(
                        new IllegalStateException("requested alpha failure"));
            }
            return CompletableFuture.completedFuture(List.of(
                    ContextItem.builder(
                                    "external-alpha-context",
                                    "context supplied by external alpha",
                                    Instant.EPOCH)
                            .metadata("external.artifact", "alpha")
                            .build()));
        }
    }
}
