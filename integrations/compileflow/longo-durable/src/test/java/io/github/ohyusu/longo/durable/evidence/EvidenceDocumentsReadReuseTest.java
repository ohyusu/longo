package io.github.ohyusu.longo.durable.evidence;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import java.util.*;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;
import tools.jackson.databind.node.ObjectNode;

class EvidenceDocumentsReadReuseTest {
    private static final JsonMapper JSON = JsonMapper.builder().build();

    @Test
    void overlappingDocumentsKeepLogicalLoadsAndReuseDetachedParsedBlocks() throws Exception {
        Store store = new Store();
        String leaf = block(store, Map.of("kind", "value", "value", Map.of("nested", Map.of("answer", 42))));
        String first = block(store, Map.of("kind", "array", "items", List.of(leaf, leaf)));
        String second = block(store, Map.of("kind", "object", "fields", Map.of("a", leaf, "b", leaf)));
        EvidenceDocuments plain = new EvidenceDocuments(store);
        List<?> expectedFirst = plain.read(first, List.class);
        Map<?,?> expectedSecond = plain.read(second, Map.class);
        List<String> baseline = List.copyOf(store.fetches); store.fetches.clear();
        ReadEvidenceCache shared = new ReadEvidenceCache();
        EvidenceDocuments reused = new EvidenceDocuments(store, shared);
        assertThat(reused.read(first, List.class)).isEqualTo(expectedFirst);
        Object parsedLeaf = parsedBlock(shared, leaf);
        assertThat(reused.read(second, Map.class)).isEqualTo(expectedSecond);
        assertThat(parsedBlock(shared, leaf)).isSameAs(parsedLeaf);
        assertThat(store.fetches).isEqualTo(baseline); // shared parse never skips the logical store wrapper
        assertThat(shared.retainedEntries()).isEqualTo(3);
    }

    @Test
    void returnedMutableJsonTreeCannotChangeTheSharedBlock() {
        Store store = new Store();
        String ref = block(store, Map.of("kind", "value", "value", Map.of("outer", Map.of("value", "original"))));
        ReadEvidenceCache shared = new ReadEvidenceCache();
        EvidenceDocuments docs = new EvidenceDocuments(store, shared);
        JsonNode first = docs.read(ref, JsonNode.class);
        ((ObjectNode) first.get("outer")).put("value", "changed");
        assertThat(docs.read(ref, JsonNode.class).get("outer").get("value").asString()).isEqualTo("original");
    }

    @Test
    void independentAndDefaultReadsDetectChangedOrMissingOriginalBlock() {
        Store store = new Store(); String ref = block(store, Map.of("kind", "value", "value", "original"));
        EvidenceDocuments defaultReader = new EvidenceDocuments(store);
        assertThat(defaultReader.read(ref, String.class)).isEqualTo("original");
        assertThat(new EvidenceDocuments(store, new ReadEvidenceCache()).read(ref, String.class)).isEqualTo("original");
        store.content.get(ref)[0] ^= 1;
        assertThatThrownBy(() -> defaultReader.read(ref, String.class)).isInstanceOf(IllegalStateException.class);
        assertThatThrownBy(() -> new EvidenceDocuments(store, new ReadEvidenceCache()).read(ref, String.class))
                .isInstanceOf(IllegalStateException.class);
        store.content.remove(ref);
        assertThatThrownBy(() -> new EvidenceDocuments(store, new ReadEvidenceCache()).read(ref, String.class))
                .isInstanceOf(IllegalStateException.class);
    }

    @Test
    void warmParsedBlocksDoNotBypassExpandedVisitOrByteLimits() {
        Store store = new Store();
        String scalar = block(store, Map.of("kind", "value", "value", 0));
        String visitBomb = branches(store, scalar, 4);
        String text = block(store, Map.of("kind", "value", "value", "x".repeat(8192)));
        String byteBomb = branches(store, text, 3);
        EvidenceDocuments docs = new EvidenceDocuments(store, new ReadEvidenceCache());
        assertThat(docs.read(scalar, Integer.class)).isZero();
        assertThat(docs.read(text, String.class)).hasSize(8192);
        for (String root : List.of(visitBomb, byteBomb)) {
            assertThatThrownBy(() -> docs.read(root, List.class)).isInstanceOf(IllegalStateException.class)
                    .hasMessageContaining("budget");
            assertThatThrownBy(() -> docs.read(root, List.class)).isInstanceOf(IllegalStateException.class)
                    .hasMessageContaining("budget");
        }
    }

    @Test
    void warmBlocksPreserveReferenceDepthAndBlockSizeLimits() {
        Store store = new Store(); String root = block(store, Map.of("kind", "value", "value", 0));
        EvidenceDocuments docs = new EvidenceDocuments(store, new ReadEvidenceCache());
        docs.read(root, Integer.class);
        for (int i = 0; i < 129; i++) root = block(store, Map.of("kind", "object", "fields", Map.of("child", root)));
        String tooDeep = root;
        assertThatThrownBy(() -> docs.read(tooDeep, Map.class)).isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("nesting");
        String oversized = block(store, Map.of("kind", "value", "value", "x".repeat(256 * 1024)));
        assertThatThrownBy(() -> docs.read(oversized, String.class)).isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("block");
    }

    @Test
    void warmCachePreservesLegalInlineDepthBoundary() throws Exception {
        Store store = new Store(); Object value = 0;
        for (int i = 0; i < 128; i++) value = Map.of("child", value);
        String nested = block(store, Map.of("kind", "value", "value", value));
        ReadEvidenceCache shared = new ReadEvidenceCache();
        EvidenceDocuments docs = new EvidenceDocuments(store, shared);
        assertThat(docs.read(nested, Object.class)).isEqualTo(value);
        Object parsed = parsedBlock(shared, nested);
        assertThat(docs.read(nested, Object.class)).isEqualTo(value);
        assertThat(parsedBlock(shared, nested)).isSameAs(parsed);
        assertThat(store.fetches).containsExactly(nested, nested);
    }

    @Test
    void warmCacheCannotBypassInlineDepthLimit() throws Exception {
        Store store = new Store(); Object value = 0;
        for (int i = 0; i < 129; i++) value = Map.of("child", value);
        String nested = block(store, Map.of("kind", "value", "value", value));
        ReadEvidenceCache shared = new ReadEvidenceCache();
        EvidenceDocuments docs = new EvidenceDocuments(store, shared);
        assertThatThrownBy(() -> docs.read(nested, Object.class)).isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("nesting");
        Object parsed = parsedBlock(shared, nested);
        assertThat(parsed).isNotNull();
        assertThatThrownBy(() -> docs.read(nested, Object.class)).isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("nesting");
        assertThat(parsedBlock(shared, nested)).isSameAs(parsed);
        assertThat(store.fetches).containsExactly(nested, nested);
    }

    @Test
    void repeatedLogicalReadsStillReachTheSameSixtyFourMiBStoreLimit() {
        Store original = new Store(); String ref = block(original, Map.of("kind", "value", "value", "x".repeat(200_000)));
        Store plain = original.copy(), reused = original.copy(); plain.maxBytes = reused.maxBytes = 64L * 1024 * 1024;
        int maximumReads = Math.toIntExact(plain.maxBytes / original.content.get(ref).length + 1);
        int coldCount = untilBudget(new EvidenceDocuments(plain), ref, maximumReads);
        int warmCount = untilBudget(new EvidenceDocuments(reused, new ReadEvidenceCache()), ref, maximumReads);
        assertThat(warmCount).isEqualTo(coldCount);
        assertThat(reused.bytes).isEqualTo(plain.bytes).isGreaterThan(64L * 1024 * 1024);
        assertThat(reused.fetches.size()).isEqualTo(plain.fetches.size());
    }

    @Test
    void sharedCachePinsAndChurnStayWithinOneTotalBudgetAndOversizedValuesFallBack() {
        ReadEvidenceCache cache = new ReadEvidenceCache(); Object pinned = new Object();
        assertThat(cache.pin("publication", pinned, 1024)).isTrue();
        for (int i = 0; i < 5000; i++) {
            cache.remember("k" + i, new byte[4096], 4096);
            assertThat(cache.retainedEntries()).isLessThanOrEqualTo(4096);
            assertThat(cache.retainedWeight()).isLessThanOrEqualTo(8L * 1024 * 1024);
        }
        assertThat(cache.get("publication")).isSameAs(pinned);
        assertThat(cache.pin("too-big", new Object(), 8L * 1024 * 1024 + 1)).isFalse();
        assertThat(cache.get("too-big")).isNull();
        cache.remember("too-big", new Object(), 8L * 1024 * 1024 + 1);
        assertThat(cache.get("too-big")).isNull();
        // Tiny entries reach the count boundary before the independent byte-weight boundary.
        ReadEvidenceCache countBounded = new ReadEvidenceCache();
        for (int i = 0; i < 4097; i++) countBounded.remember("small" + i, i, 1);
        assertThat(countBounded.retainedWeight()).isEqualTo(4096);
        assertThat(countBounded.retainedEntries()).isEqualTo(4096);
        assertThat(countBounded.get("small0")).isNull();
        assertThat(countBounded.get("small4096")).isEqualTo(4096);
    }

    @Test
    void parsedCacheEvictionPreservesReadResults() {
        Store store = new Store(); String ref = block(store, Map.of("kind", "value", "value", Map.of("ok", "value")));
        ReadEvidenceCache shared = new ReadEvidenceCache(); EvidenceDocuments docs = new EvidenceDocuments(store, shared);
        assertThat(docs.read(ref, Map.class)).containsEntry("ok", "value");
        for (int i = 0; i < 5000; i++) shared.remember("churn" + i, i, 4096);
        assertThat(docs.read(ref, Map.class)).containsEntry("ok", "value");
        assertThat(shared.retainedWeight()).isLessThanOrEqualTo(8L * 1024 * 1024);
        assertThat(shared.retainedEntries()).isLessThanOrEqualTo(4096);
    }

    private static int untilBudget(EvidenceDocuments docs, String ref, int maximumReads) {
        for (int count = 0; count < maximumReads; count++) {
            try { docs.read(ref, String.class); }
            catch (IllegalStateException expected) {
                assertThat(expected.getMessage()).isEqualTo("store budget");
                return count;
            }
        }
        throw new AssertionError("Store budget was not rejected within " + maximumReads + " logical reads");
    }
    private static Object parsedBlock(ReadEvidenceCache cache, String digest) throws Exception {
        var key = Class.forName(EvidenceDocuments.class.getName() + "$ParsedBlockKey").getDeclaredConstructor(String.class);
        key.setAccessible(true); return cache.get(key.newInstance(digest));
    }
    private static String branches(Store store, String leaf, int levels) {
        for (int i = 0; i < levels; i++) leaf = block(store, Map.of("kind", "branch", "children", Collections.nCopies(32, leaf)));
        return leaf;
    }
    private static String block(Store store, Object value) {
        byte[] bytes = JSON.writeValueAsBytes(value); String ref = EvidenceDigests.sha256(bytes); store.put(ref, bytes); return ref;
    }
    private static final class Store implements DurableEvidenceStore {
        final Map<String, byte[]> content = new HashMap<>(); final List<String> fetches = new ArrayList<>();
        long bytes, maxBytes = Long.MAX_VALUE;
        public byte[] get(String digest) {
            fetches.add(digest); byte[] value = content.get(digest);
            if (value == null) throw new IllegalStateException("missing");
            bytes += value.length; if (bytes > maxBytes) throw new IllegalStateException("store budget");
            return value.clone();
        }
        public void put(String digest, byte[] bytes) { content.put(digest, bytes.clone()); }
        public Optional<String> receipt(String r, String e, String o, String d) { throw new AssertionError(); }
        public void confirm(String r, String e, String o, String q, String d) { throw new AssertionError(); }
        Store copy() { Store s = new Store(); content.forEach((k,v) -> s.content.put(k,v.clone())); return s; }
    }
}
