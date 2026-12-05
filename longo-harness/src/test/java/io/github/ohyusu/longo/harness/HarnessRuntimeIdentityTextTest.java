package io.github.ohyusu.longo.harness;

import java.nio.ByteBuffer;
import static org.junit.jupiter.api.Assertions.assertEquals;
import io.github.ohyusu.longo.harness.context.ContextContributor;
import io.github.ohyusu.longo.harness.context.ContextItem;
import io.github.ohyusu.longo.harness.step.ContributionIdentity;
import io.github.ohyusu.longo.harness.step.HarnessStepContext;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.HashSet;
import java.util.HexFormat;
import java.util.List;
import java.util.concurrent.CompletionStage;
import org.junit.jupiter.api.Test;

class HarnessRuntimeIdentityTextTest {
    @Test
    void compositionSeparatesExactProviderIdsAndRevisions() {
        var values = List.of("provider-\ud800", "provider-\ud801", "provider-\udc00", "provider-?", "provider-\ufffd",
                "provider-\\ud800", "provider-\ud83d\ude00\ud800");
        var ids = new HashSet<String>();
        var revisions = new HashSet<String>();
        for (String value : values) {
            ids.add(identity(value, "v1"));
            revisions.add(identity("provider", value));
        }
        assertEquals(values.size(), ids.size());
        assertEquals(values.size(), revisions.size());
    }

    @Test
    void ordinaryUnicodeRetainsHistoricalCompositionDigest() throws Exception {
        for (String value : List.of("provider", "上下文", "provider-\ud83d\ude00")) {
            var digest = MessageDigest.getInstance("SHA-256");
            for (String component : List.of("compileflow-harness-runtime-v1", "context", value, value, "", "REQUIRED")) {
                byte[] bytes = component.getBytes(StandardCharsets.UTF_8);
                digest.update(ByteBuffer.allocate(4).putInt(bytes.length).array());
                digest.update(bytes);
            }
            assertEquals(HexFormat.of().formatHex(digest.digest()), identity(value, value));
        }
    }

    private static String identity(String id, String revision) {
        var contributor = new ContextContributor() {
            public ContributionIdentity identity() {
                return ContributionIdentity.of(id, revision);
            }

            public CompletionStage<List<ContextItem>> contribute(HarnessStepContext context) {
                throw new AssertionError("Identity must not invoke a contributor");
            }
        };
        return AgentHarness
            .builder()
            .runtimeGeneration(1)
            .contextContributor(contributor)
            .build()
            .runtimeIdentity()
            .capabilityDigest();
    }
}
