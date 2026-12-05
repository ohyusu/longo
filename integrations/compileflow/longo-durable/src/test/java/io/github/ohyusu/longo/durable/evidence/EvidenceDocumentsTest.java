package io.github.ohyusu.longo.durable.evidence;

import java.math.BigDecimal;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import io.github.ohyusu.longo.api.Agent;
import io.github.ohyusu.longo.api.identity.MessageId;
import io.github.ohyusu.longo.api.identity.RunId;
import io.github.ohyusu.longo.api.message.AgentMessage;
import io.github.ohyusu.longo.api.message.MessageRole;
import io.github.ohyusu.longo.api.runtime.AgentRequest;
import io.github.ohyusu.longo.durable.DurableAgentDeployment;
import io.github.ohyusu.longo.durable.DurableAgentHostPolicy;
import io.github.ohyusu.longo.durable.binding.DurableModelBinding;
import io.github.ohyusu.longo.durable.protocol.DurableAgentProcess;
import io.github.ohyusu.longo.durable.protocol.DurableAgentStateCodec;
import io.github.ohyusu.longo.durable.runtime.DurableAgentProcessActions;
import io.github.ohyusu.longo.harness.AgentHarness;
import io.github.ohyusu.longo.testkit.ScriptedModel;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.json.JsonMapper;

class EvidenceDocumentsTest {
    @Test
    void largeUnicodeDocumentsRoundTripWithBoundedReusableBlocks() {
        var store = new TestEvidenceStore();
        var documents = new EvidenceDocuments(store);
        List<Object> messages = new ArrayList<>();
        for (int index = 0; index < 160; index++) {
            messages.add(Map.of("id", index, "text", "\u4e2d\u6587".repeat(5_000), "nested",
                    List.of(List.of("one", "two"), List.of("three"))));
        }
        String original = documents.save(messages);
        assertThat(documents.read(original, List.class)).isEqualTo(messages);
        int before = store.content.size();
        messages.add(Map.of("id", 160, "text", "next"));
        String appended = documents.save(messages);
        assertThat(appended).isNotEqualTo(original);
        assertThat(store.content.size() - before).isLessThan(10);
        assertThat(store.content.values()).allSatisfy(bytes -> assertThat(bytes.length).isLessThan(256 * 1024));
        assertThat(documents.read(original, List.class)).hasSize(160);
        assertThat(documents.read(appended, List.class)).isEqualTo(messages);
    }

    @Test
    void corruptedOrMissingContentFailsClosed() {
        var store = new TestEvidenceStore();
        var documents = new EvidenceDocuments(store);
        String digest = documents.save(Map.of("value", "secret"));
        store.content.get(digest)[0] ^= 1;
        assertThatThrownBy(() -> documents.read(digest, Map.class)).isInstanceOf(IllegalStateException.class);
        store.content.clear();
        assertThatThrownBy(() -> documents.read(digest, Map.class)).isInstanceOf(IllegalStateException.class);
    }

    @Test
    void objectOrderingDoesNotChangeEvidenceIdentity() {
        var documents = new EvidenceDocuments(new TestEvidenceStore());
        var reversed = new LinkedHashMap<String, Object>();
        reversed.put("b", 2);
        reversed.put("a", 1);
        assertThat(documents.save(reversed)).isEqualTo(documents.save(Map.of("a", 1, "b", 2)));
    }

    @Test
    void decimalEvidenceDoesNotRoundThroughDouble() {
        var documents = new EvidenceDocuments(new TestEvidenceStore());
        var value = Map.of("amount", new BigDecimal("1234567890.123456789012345678900"));
        String reference = documents.save(value);
        assertThat(documents.read(reference, Map.class)).isEqualTo(value);
        assertThat(documents.save(documents.read(reference, Map.class))).isEqualTo(reference);
    }

    @Test
    void repeatedArraysRoundTripWithoutAStoreReadForEveryScalar() {
        var store = new CountingStore();
        var documents = new EvidenceDocuments(store);
        var value =
                List.of(Collections.nCopies(70_000, 0), Collections.nCopies(70_000, 0), Collections.nCopies(70_000, 0));

        String reference = documents.save(value);

        assertThat(documents.read(reference, List.class)).isEqualTo(value);
        assertThat(store.reads).isLessThanOrEqualTo(store.delegate.content.size());
        assertThat(store.delegate.content.size()).isLessThan(30);
    }

    @Test
    void publicRequestWithManyMetadataFieldsRemainsRestorableUnderDefaultRunLimits() {
        Map<String, String> metadata = new LinkedHashMap<>();
        for (int index = 0; index < 128; index++) {
            metadata.put("key-" + index, "v".repeat(64));
        }
        List<AgentMessage> messages = new ArrayList<>();
        for (int index = 0; index < 1600; index++) {
            messages.add(AgentMessage
                .builder(MessageId.of("user-" + index), MessageRole.USER)
                .text("Question")
                .metadata(metadata)
                .build());
        }
        var request = new AgentRequest(messages, Map.of());
        Instant now = Instant.parse("2026-10-20T00:00:00Z");
        Clock clock = Clock.fixed(now, ZoneOffset.UTC);
        var model = new ScriptedModel("model");
        var agent = Agent.builder().id("metadata").version("1").instructions("Answer").model(model).build();
        var deployment = new DurableAgentDeployment(agent, AgentHarness.builder().clock(clock).build(), "a".repeat(64),
                List.of(DurableModelBinding.agentDefault(agent, "b".repeat(64))), List.of(),
                new DurableAgentHostPolicy(Optional.empty(), Optional.empty(), "c".repeat(64)));
        var store = new TestEvidenceStore();
        var first = new DurableAgentProcessActions(digest -> Optional.of(deployment), store, clock);
        var frame = DurableAgentProcess.initialFrame(deployment, request, RunId.of(UUID.randomUUID().toString()), now);

        var continuation = first.initial(frame);
        var restarted = new DurableAgentProcessActions(digest -> Optional.of(deployment), store, clock);
        var restored = restarted.frame(continuation);
        assertThat(DurableAgentStateCodec.decode(restored.agentState(), request.limits()).messages().subList(1, 1601))
            .isEqualTo(messages);
        assertThat(restarted.materialize(continuation, "metadata-materialize").route()).isEqualTo("PROVIDER");
        assertThat(model.requests()).isEmpty();
    }

    @Test
    void boundedScalarArrayBlocksRemainReadableAndCacheDoesNotSurviveARead() {
        var store = new CountingStore();
        String scalar = block(store, Map.of("kind", "value", "value", 0));
        String leaf = block(store, Map.of("kind", "array", "items", Collections.nCopies(32, scalar)));
        String root = branches(store, leaf, 1);
        var documents = new EvidenceDocuments(store);

        assertThat(documents.read(root, List.class)).isEqualTo(Collections.nCopies(1024, 0));
        assertThat(store.reads).isEqualTo(3);

        store.delegate.content.get(scalar)[0] ^= 1;
        assertThatThrownBy(() -> documents.read(root, List.class)).isInstanceOf(IllegalStateException.class);
    }

    @Test
    void cacheHitsStillPayTheFullBlockVisitBudget() {
        var store = new CountingStore();
        String scalar = block(store, Map.of("kind", "value", "value", 0));
        String root = branches(store, scalar, 4);
        var documents = new EvidenceDocuments(store);

        assertThatThrownBy(() -> documents.read(root, List.class))
            .isInstanceOf(IllegalStateException.class)
            .hasMessageContaining("budget");
        assertThat(store.reads).isLessThan(100);
    }

    @Test
    void cacheHitsStillPayTheFullExpandedNodeBudget() {
        var store = new CountingStore();
        // Reused inline arrays expand to 1,048,576 scalar nodes while requiring
        // only 16,913 block visits and four physical block reads.
        String value = block(store, Map.of("kind", "value", "value", Collections.nCopies(64, 0)));
        String leaf = block(store, Map.of("kind", "array", "items", Collections.nCopies(32, value)));
        String middle = branches(store, leaf, 1);
        String root = block(store, Map.of("kind", "branch", "children", Collections.nCopies(16, middle)));

        assertThatThrownBy(() -> new EvidenceDocuments(store).read(root, List.class))
            .isInstanceOf(IllegalStateException.class)
            .hasMessageContaining("budget");
        assertThat(store.reads).isLessThanOrEqualTo(4);
    }

    @Test
    void inlineLogicalNestingUsesTheSameLimitOnReadAndWrite() {
        var store = new CountingStore();
        Object value = 0;
        for (int index = 0; index < 129; index++) {
            value = Map.of("child", value);
        }
        String root = block(store, Map.of("kind", "value", "value", value));
        assertThatThrownBy(() -> new EvidenceDocuments(store).read(root, Object.class))
            .isInstanceOf(IllegalStateException.class)
            .hasMessageContaining("nesting");
        assertThat(store.reads).isEqualTo(1);
    }

    @Test
    void combinedReferenceAndInlineNestingCannotBypassTheLogicalDepthLimit() {
        var store = new CountingStore();
        Object value = 0;
        for (int index = 0; index < 100; index++) {
            value = Map.of("child", value);
        }
        String root = block(store, Map.of("kind", "value", "value", value));
        for (int index = 0; index < 30; index++) {
            root = block(store, Map.of("kind", "object", "fields", Map.of("child", root)));
        }
        String reference = root;

        assertThatThrownBy(() -> new EvidenceDocuments(store).read(reference, Object.class))
            .isInstanceOf(IllegalStateException.class)
            .hasMessageContaining("nesting");
    }

    @Test
    void logicalDepthAndEncodedBranchDepthAreIndependentLimits() {
        var store = new TestEvidenceStore();
        var documents = new EvidenceDocuments(store);
        Object value = Collections.nCopies(1025, "x".repeat(32));
        for (int index = 0; index < 126; index++) {
            value = Map.of("child", value);
        }
        String reference = documents.save(value);

        // Two branch levels reach reference depth 128; the leaf's inline array
        // nesting is part of logical depth, not an extra reference edge.
        assertThat(new EvidenceDocuments(store).read(reference, Object.class)).isEqualTo(value);
    }

    @Test
    void cacheHitsStillPayTheFullEncodedByteBudget() {
        var store = new CountingStore();
        String leaf = block(store, Map.of("kind", "value", "value", "x".repeat(8192)));
        String root = branches(store, leaf, 3);

        assertThatThrownBy(() -> new EvidenceDocuments(store).read(root, List.class))
            .isInstanceOf(IllegalStateException.class)
            .hasMessageContaining("budget");
        assertThat(store.reads).isLessThan(100);
    }

    @Test
    void documentByteLimitAppliesToLogicalExpansionOnBothWriteAndRead() {
        var store = new CountingStore();
        var documents = new EvidenceDocuments(store);
        String text = "x".repeat(4096);
        // The strings alone fill 128 MiB; JSON quotes and separators exceed it.
        assertThatThrownBy(() -> documents.save(Collections.nCopies(32 * 32 * 32, text)))
            .isInstanceOf(IllegalArgumentException.class)
            .hasMessageContaining("byte budget");
        assertThat(store.delegate.content).isEmpty();

        String leaf = block(store, Map.of("kind", "value", "value", text));
        String root = branches(store, leaf, 3);
        assertThatThrownBy(() -> documents.read(root, List.class))
            .isInstanceOf(IllegalStateException.class)
            .hasMessageContaining("byte budget");
    }

    @Test
    void excessiveLogicalExpansionIsRejectedBeforePublishingContent() {
        var store = new TestEvidenceStore();
        var documents = new EvidenceDocuments(store);

        assertThatThrownBy(() -> documents.save(Collections.nCopies(1_000_001, 0)))
            .isInstanceOf(IllegalArgumentException.class)
            .hasMessageContaining("node budget");
        assertThat(store.content).isEmpty();
    }

    @Test
    void successfulWritesRemainColdReadableAtTheEncodedExpansionBoundary() {
        Map<String, Object> entry = new LinkedHashMap<>();
        for (int index = 0; index < 100; index++) {
            entry.put("metadata-key-" + index + "-" + "x".repeat(80), 0);
        }
        entry.put("nested", List.of(0));
        var store = new TestEvidenceStore();
        var documents = new EvidenceDocuments(store);
        var accepted = Collections.nCopies(1800, entry);

        String reference = documents.save(accepted);

        assertThat(new EvidenceDocuments(store).read(reference, List.class)).isEqualTo(accepted);
        // Both documents fit the logical byte and node limits. The larger one's
        // repeated references exceed the recovery budget despite block deduplication.
        assertThatThrownBy(() -> documents.save(Collections.nCopies(2000, entry)))
            .isInstanceOf(IllegalArgumentException.class)
            .hasMessageContaining("recovery budget");
        assertThat(new EvidenceDocuments(store).read(reference, List.class)).isEqualTo(accepted);
    }

    @Test
    void depthBudgetIncludesInlineValuesAndEncodedBranchLevels() {
        var documents = new EvidenceDocuments(new TestEvidenceStore());
        Object inline = 0;
        for (int index = 0; index < 129; index++) {
            inline = Map.of("child", inline);
        }
        Object excessiveInline = inline;
        assertThatThrownBy(() -> documents.save(excessiveInline))
            .isInstanceOf(IllegalArgumentException.class)
            .hasMessageContaining("nesting");

        Object branched = Collections.nCopies(33, "x".repeat(300));
        for (int index = 0; index < 126; index++) {
            branched = Map.of("child", branched);
        }
        String reference = documents.save(branched);
        assertThat(documents.read(reference, Object.class)).isEqualTo(branched);
        Object excessiveEncodedDepth = Map.of("child", branched);
        assertThatThrownBy(() -> documents.save(excessiveEncodedDepth))
            .isInstanceOf(IllegalArgumentException.class)
            .hasMessageContaining("recovery budget");
    }

    @Test
    void cacheHitsCannotHideExcessiveReferenceDepth() {
        var store = new CountingStore();
        String shared = block(store, Map.of("kind", "value", "value", 0));
        for (int index = 0; index < 10; index++) {
            shared = block(store, Map.of("kind", "object", "fields", Map.of("child", shared)));
        }
        String deep = shared;
        for (int index = 0; index < 120; index++) {
            deep = block(store, Map.of("kind", "object", "fields", Map.of("child", deep)));
        }
        var fields = new LinkedHashMap<String, String>();
        fields.put("first", shared);
        fields.put("second", deep);
        String reference = block(store, Map.of("kind", "object", "fields", fields));
        assertThatThrownBy(() -> new EvidenceDocuments(store).read(reference, Map.class))
            .isInstanceOf(IllegalStateException.class)
            .hasMessageContaining("budget");
    }

    @Test
    void malformedReferencesAreRejected() {
        var store = new CountingStore();
        String invalid = block(store, Map.of("kind", "object", "fields", Map.of("child", 7)));
        assertThatThrownBy(() -> new EvidenceDocuments(store).read(invalid, Map.class))
            .isInstanceOf(IllegalStateException.class)
            .hasMessageContaining("string");
    }

    private static String branches(CountingStore store, String child, int levels) {
        String root = child;
        for (int index = 0; index < levels; index++) {
            root = block(store, Map.of("kind", "branch", "children", Collections.nCopies(32, root)));
        }
        return root;
    }

    private static String block(CountingStore store, Object value) {
        byte[] bytes = JsonMapper.builder().build().writeValueAsBytes(value);
        String digest = EvidenceDigests.sha256(bytes);
        store.put(digest, bytes);
        return digest;
    }

    private static final class CountingStore implements DurableEvidenceStore {
        private final TestEvidenceStore delegate = new TestEvidenceStore();
        private int reads;

        @Override
        public void put(String digest, byte[] content) {
            delegate.put(digest, content);
        }

        @Override
        public byte[] get(String digest) {
            reads++;
            return delegate.get(digest);
        }

        @Override
        public Optional<String> receipt(String runId, String effectId, String operation, String requestDigest) {
            return delegate.receipt(runId, effectId, operation, requestDigest);
        }

        @Override
        public void confirm(String runId, String effectId, String operation, String requestDigest, String resultDigest) {
            delegate.confirm(runId, effectId, operation, requestDigest, resultDigest);
        }
    }
}
