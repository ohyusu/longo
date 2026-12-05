package org.example.longo.extension.beta;

import io.github.ohyusu.longo.api.Tool;
import io.github.ohyusu.longo.api.tool.EffectKind;
import io.github.ohyusu.longo.api.tool.ToolResult;
import io.github.ohyusu.longo.extension.ExtensionDescriptor;
import io.github.ohyusu.longo.extension.HarnessExtension;
import io.github.ohyusu.longo.harness.step.HarnessStepContext;
import io.github.ohyusu.longo.harness.step.ContributionIdentity;
import io.github.ohyusu.longo.harness.tool.ToolProvider;

import java.util.List;
import java.util.Optional;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionStage;

/** Independent third-party Tool contribution used by release conformance. */
public final class BetaExtension {

    private static final ExtensionDescriptor DESCRIPTOR =
            new ExtensionDescriptor("org.example.beta", "1.0.0");

    private BetaExtension() {
    }

    public static ExtensionDescriptor descriptor() {
        return DESCRIPTOR;
    }

    public static HarnessExtension create() {
        return HarnessExtension.builder(DESCRIPTOR)
                .toolProvider(new BetaToolProvider())
                .build();
    }

    private static final class BetaToolProvider implements ToolProvider {

        private static final Tool TOOL = Tool.builder("external_beta")
                .description("Return deterministic external beta evidence")
                .effect(EffectKind.READ_ONLY)
                .synchronous((invocation, context) ->
                        ToolResult.success("external-beta-ok"))
                .build();

        @Override
        public ContributionIdentity identity() {
            return new ContributionIdentity(
                    "org.example.beta.tools",
                    "1",
                    Optional.of("1111111111111111111111111111111111111111111111111111111111111111"));
        }

        @Override
        public CompletionStage<List<Tool>> tools(HarnessStepContext context) {
            return CompletableFuture.completedFuture(List.of(TOOL));
        }
    }
}
