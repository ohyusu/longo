package io.github.ohyusu.longo.durable.evidence;

import java.io.ByteArrayOutputStream;
import java.io.OutputStream;
import java.util.Arrays;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.ArrayList;
import java.util.Base64;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.MapperFeature;
import tools.jackson.databind.SerializationFeature;
import tools.jackson.databind.DeserializationFeature;
import tools.jackson.databind.cfg.JsonNodeFeature;
import tools.jackson.databind.json.JsonMapper;
import tools.jackson.databind.node.ArrayNode;
import tools.jackson.databind.node.ObjectNode;

/**
 * Immutable, content-addressed JSON documents. Large lists form a bounded tree so
 * appending transcript entries reuses persisted blocks. Encoding still traverses
 * the supplied document; storage deduplication does not bound that work to the append.
 * @hidden
 */
public final class EvidenceDocuments {
    private static final int INLINE_BYTES = 8 * 1024;
    private static final int BRANCH_SIZE = 32;
    private static final int MAX_DOCUMENT_BYTES = 128 * 1024 * 1024;
    private static final int MAX_BLOCK_BYTES = 256 * 1024;
    private static final int MAX_BLOCK_VISITS = 200_000;
    private static final int MAX_EXPANDED_NODES = 1_000_000;
    private static final int MAX_CACHE_BYTES = 8 * 1024 * 1024;
    private static final int MAX_CACHE_ENTRIES = 4096;
    private final DurableEvidenceStore store;
    private final ReadEvidenceCache readCache;
    private final Set<String> persisted = ConcurrentHashMap.newKeySet();
    private final JsonMapper mapper = JsonMapper
        .builder()
        .disable(JsonNodeFeature.STRIP_TRAILING_BIGDECIMAL_ZEROES)
        .enable(JsonNodeFeature.USE_BIG_DECIMAL_FOR_FLOATS)
        .enable(DeserializationFeature.USE_BIG_DECIMAL_FOR_FLOATS)
        .enable(MapperFeature.SORT_PROPERTIES_ALPHABETICALLY)
        .enable(SerializationFeature.ORDER_MAP_ENTRIES_BY_KEYS)
        .build();

    /**
     * Creates a document codec whose decoded read state is discarded after each logical read.
     *
     * @param store content-addressed block store used for persistence and verified reads
     */
    public EvidenceDocuments(DurableEvidenceStore store) {
        this(store, null);
    }

    /**
     * Internal read-owner seam; default reads never retain blocks across calls. @hidden
     *
     * @param store content-addressed block store; every logical load still reaches its accounting wrapper
     * @param readCache optional cache confined to one authorized read owner, or null for per-call reuse only
     */
    public EvidenceDocuments(DurableEvidenceStore store, ReadEvidenceCache readCache) {
        this.store = Objects.requireNonNull(store, "store");
        this.readCache = readCache;
    }

    public String save(Object value) {
        JsonNode tree = mapper.valueToTree(Objects.requireNonNull(value, "value"));
        requireDocumentBytes(tree);
        shape(tree, 0);
        return saveNode(tree, 0).digest();
    }

    public <T> T read(String digest, Class<T> type) {
        JsonNode tree;
        try {
            tree = readNode(digest, new ReadContext(), 0).value();
            shape(tree, 0);
            requireDocumentBytes(tree);
        } catch (IllegalArgumentException excessive) {
            throw new IllegalStateException(excessive.getMessage(), excessive);
        }
        return mapper.treeToValue(tree, type);
    }

    private Encoded saveNode(JsonNode node, int depth) {
        requireDepth(depth);
        byte[] bytes = mapper.writeValueAsBytes(node);
        // Flat metadata is already one bounded value. Splitting every scalar creates
        // hundreds of thousands of references in otherwise modest Agent requests.
        if (bytes.length <= INLINE_BYTES || isBoundedScalarObject(node, bytes.length)) {
            ObjectNode block = mapper.createObjectNode().put("kind", "value");
            block.set("value", node);
            Shape shape = shape(node, 0);
            return saveBlock(block, List.of(), shape.nodes(), 0);
        }
        if (node.isObject()) {
            if (node.size() > 1024) {
                throw new IllegalArgumentException("Evidence object has too many fields");
            }
            ObjectNode fields = mapper.createObjectNode();
            List<Cost> children = new ArrayList<>();
            node
                .properties()
                .stream()
                .sorted(Map.Entry.comparingByKey())
                .forEach(entry -> {
                    Encoded child = saveNode(entry.getValue(), depth + 1);
                    fields.put(entry.getKey(), child.digest());
                    children.add(child.cost());
                });
            ObjectNode block = mapper.createObjectNode().put("kind", "object");
            block.set("fields", fields);
            return saveBlock(block, children, 1, 0);
        }
        if (node.isArray()) {
            List<Encoded> leaves = new ArrayList<>();
            for (int start = 0; start < node.size(); start += BRANCH_SIZE) {
                ArrayNode chunk = mapper.createArrayNode();
                for (int index = start; index < Math.min(start + BRANCH_SIZE, node.size()); index++) {
                    chunk.add(node.get(index));
                }
                // A bounded inline array avoids a separate block for every scalar.
                if (mapper.writeValueAsBytes(chunk).length <= INLINE_BYTES) {
                    leaves.add(saveNode(chunk, depth));
                    continue;
                }
                ArrayNode items = mapper.createArrayNode();
                List<Cost> children = new ArrayList<>();
                for (JsonNode item : chunk) {
                    Encoded child = saveNode(item, depth + 1);
                    items.add(child.digest());
                    children.add(child.cost());
                }
                ObjectNode leaf = mapper.createObjectNode().put("kind", "array");
                leaf.set("items", items);
                leaves.add(saveBlock(leaf, children, 1, 0));
            }
            return saveBranches(leaves);
        }
        if (node.isString()) {
            List<Encoded> chunks = new ArrayList<>();
            // The existing JSON encoding preserves every exact UTF-16 code unit, including unpaired surrogates.
            for (int start = 0; start < bytes.length; start += INLINE_BYTES) {
                byte[] chunk = Arrays.copyOfRange(bytes, start, Math.min(bytes.length, start + INLINE_BYTES));
                chunks.add(
                        saveBlock(mapper
                                    .createObjectNode()
                                    .put("kind", "bytes")
                                    .put("value", Base64.getEncoder().encodeToString(chunk)), List.of(), 1, 0));
            }
            ObjectNode block = mapper.createObjectNode().put("kind", "json-string");
            Encoded children = saveBranches(chunks);
            block.put("chunks", children.digest());
            return saveBlock(block, List.of(children.cost()), 1, 0);
        }
        throw new IllegalArgumentException("Unsupported oversized evidence value");
    }

    private Encoded saveBranches(List<Encoded> leaves) {
        List<Encoded> level = leaves;
        while (level.size() > 1) {
            List<Encoded> next = new ArrayList<>();
            for (int start = 0; start < level.size(); start += BRANCH_SIZE) {
                ArrayNode children = mapper.createArrayNode();
                List<Cost> costs = new ArrayList<>();
                for (int index = start; index < Math.min(start + BRANCH_SIZE, level.size()); index++) {
                    children.add(level.get(index).digest());
                    costs.add(level.get(index).cost());
                }
                ObjectNode branch = mapper.createObjectNode().put("kind", "branch");
                branch.set("children", children);
                next.add(saveBlock(branch, costs, 1, 0));
            }
            level = next;
        }
        return level.get(0);
    }

    private Encoded saveBlock(JsonNode block, List<Cost> children, long nodes, int depth) {
        byte[] bytes = mapper.writeValueAsBytes(block);
        Cost cost = Cost.of(bytes.length, nodes, depth, children);
        // The same expanded encoded footprint is charged by read(), including
        // repeated digests and branch levels. Logical shape is checked separately.
        if (bytes.length > MAX_BLOCK_BYTES || !cost.withinBudget(0)) {
            throw new IllegalArgumentException("Evidence encoding exceeds its recovery budget");
        }
        String digest = EvidenceDigests.sha256(bytes);
        if (!persisted.contains(digest)) {
            store.put(digest, bytes);
            if (persisted.size() >= 8192) {
                persisted.clear();
            }
            persisted.add(digest);
        }
        return new Encoded(digest, cost);
    }

    private Decoded readNode(String digest, ReadContext context, int depth) {
        requireDepth(depth);
        EvidenceDigests.require(digest);
        Decoded cached = context.cache.get(digest);
        if (cached != null) {
            context.budget.consume(cached.cost(), depth);
            return cached;
        }
        byte[] bytes = store.get(digest);
        EvidenceDigests.verify(digest, bytes);
        if (bytes.length > MAX_BLOCK_BYTES) {
            throw new IllegalStateException("Evidence block exceeds its byte budget");
        }
        context.budget.consume(new Cost(bytes.length, 1, 0, 0), depth);
        JsonNode block = parsedBlock(digest, bytes);
        String kind = text(block, "kind");
        List<Cost> children = new ArrayList<>();
        // Inline logical depth and reference depth are independent limits:
        // branch levels add references without adding nesting to the document.
        long ownNodes = "value".equals(kind) ? shape(block.required("value"), 0).nodes() : 1;
        context.budget.consume(new Cost(0, 0, ownNodes, 0), depth);
        JsonNode value = switch (kind) {
            case "value" -> block.get("value");
            case "object" -> {
                ObjectNode result = mapper.createObjectNode();
                JsonNode fields = block.required("fields");
                if (!fields.isObject() || fields.size() > 1024) {
                    throw new IllegalStateException("Invalid evidence object");
                }
                fields.properties().forEach(entry -> {
                    Decoded child = readChild(reference(entry.getValue()), context, depth, children);
                    result.set(entry.getKey(), child.value());
                });
                yield result;
            }
            case "array" -> {
                ArrayNode result = mapper.createArrayNode();
                for (JsonNode item : references(block, "items")) {
                    result.add(readChild(reference(item), context, depth, children).value());
                }
                yield result;
            }
            case "branch" -> {
                ArrayNode result = mapper.createArrayNode();
                for (JsonNode child : references(block, "children")) {
                    JsonNode decoded = readChild(reference(child), context, depth, children).value();
                    if (decoded.isArray()) {
                        decoded.forEach(result::add);
                    } else {
                        result.add(decoded);
                    }
                }
                yield result;
            }
            case "bytes" -> mapper.getNodeFactory().stringNode(text(block, "value"));
            case "json-string" -> {
                JsonNode chunks = readChild(text(block, "chunks"), context, depth, children).value();
                ByteArrayOutputStream text = new ByteArrayOutputStream();
                if (!chunks.isArray()) {
                    text.writeBytes(Base64.getDecoder().decode(chunks.asString()));
                } else {
                    chunks.forEach(chunk -> text.writeBytes(Base64.getDecoder().decode(chunk.asString())));
                }
                JsonNode decoded = mapper.readerFor(JsonNode.class)
                        .with(DeserializationFeature.FAIL_ON_TRAILING_TOKENS).readValue(text.toByteArray());
                if (!decoded.isString()) {
                    throw new IllegalStateException("Evidence json-string payload must be a string");
                }
                yield decoded;
            }
            default -> throw new IllegalStateException("Unknown evidence block kind");
        };
        Decoded decoded = new Decoded(value, Cost.of(bytes.length, ownNodes, 0, children));
        context.remember(digest, decoded);
        return decoded;
    }

    private JsonNode parsedBlock(String digest, byte[] bytes) {
        if (readCache == null) return mapper.readTree(bytes);
        ParsedBlockKey key = new ParsedBlockKey(digest);
        JsonNode retained = (JsonNode) readCache.get(key);
        if (retained != null) return retained.deepCopy();
        JsonNode parsed = mapper.readTree(bytes);
        // Detached values prevent a returned JsonNode from mutating the next logical read.
        long weight = Math.addExact(bytes.length + 256L, Math.multiplyExact(logicalNodes(parsed), 32L));
        readCache.remember(key, parsed.deepCopy(), weight);
        return parsed;
    }

    private record ParsedBlockKey(String digest) {}

    private Decoded readChild(String digest, ReadContext context, int depth, List<Cost> children) {
        Decoded child = readNode(digest, context, depth + 1);
        children.add(child.cost());
        return child;
    }

    private static JsonNode references(JsonNode block, String field) {
        JsonNode references = block.required(field);
        if (!references.isArray() || references.size() > BRANCH_SIZE) {
            throw new IllegalStateException("Invalid evidence references");
        }
        return references;
    }

    private static String text(JsonNode node, String field) {
        return reference(node.required(field));
    }

    private static String reference(JsonNode node) {
        if (!node.isString()) {
            throw new IllegalStateException("Evidence reference must be a string");
        }
        return node.asString();
    }

    private static boolean isBoundedScalarObject(JsonNode node, int bytes) {
        return node.isObject() && node.size() <= 1024 && bytes <= MAX_BLOCK_BYTES - 64
                && node
                    .properties()
                    .stream()
                    .allMatch(entry -> !entry.getValue().isObject() && !entry.getValue().isArray()
                            && entry.getValue().asString().length() <= INLINE_BYTES / 4);
    }

    private static Shape shape(JsonNode node, int depth) {
        requireDepth(depth);
        long nodes = 1;
        int maximum = depth;
        if (node.isObject() || node.isArray()) {
            for (JsonNode child : node) {
                Shape nested = shape(child, depth + 1);
                nodes += nested.nodes();
                maximum = Math.max(maximum, nested.depth());
                if (nodes > MAX_EXPANDED_NODES) {
                    throw new IllegalArgumentException("Evidence expansion exceeds its node budget");
                }
            }
        }
        return new Shape(nodes, maximum);
    }

    private static long logicalNodes(JsonNode node) {
        long nodes = 1;
        if (node.isObject() || node.isArray()) {
            for (JsonNode child : node) {
                nodes += logicalNodes(child);
            }
        }
        return nodes;
    }

    private void requireDocumentBytes(JsonNode tree) {
        // Count without allocating another complete JSON copy, especially when
        // rejecting a small DAG whose logical expansion exceeds the document cap.
        var output = new OutputStream() {
            private long count;

            @Override
            public void write(int value) {
                add(1);
            }

            @Override
            public void write(byte[] bytes, int offset, int length) {
                add(length);
            }

            private void add(int length) {
                count += length;
                if (count > MAX_DOCUMENT_BYTES) {
                    throw new IllegalArgumentException("Evidence document exceeds its byte budget");
                }
            }
        };
        try {
            mapper.writeValue(output, tree);
        } catch (RuntimeException failure) {
            if (output.count > MAX_DOCUMENT_BYTES) {
                throw new IllegalArgumentException("Evidence document exceeds its byte budget", failure);
            }
            throw failure;
        }
    }

    private static void requireDepth(int depth) {
        if (depth > 128) {
            throw new IllegalArgumentException("Evidence nesting exceeds its budget");
        }
    }

    private static final class Budget {
        private long bytes;
        private long blocks;
        private long nodes;

        void consume(Cost cost, int depth) {
            bytes += cost.bytes();
            blocks += cost.blocks();
            nodes += cost.nodes();
            if (!new Cost(bytes, blocks, nodes, cost.depth()).withinBudget(depth)) {
                throw new IllegalStateException("Evidence read exceeds its budget");
            }
        }
    }

    private record Shape(long nodes, int depth) {}

    private record Encoded(String digest, Cost cost) {}

    private record Decoded(JsonNode value, Cost cost) {}

    private record Cost(long bytes, long blocks, long nodes, int depth) {
        static Cost of(int bytes, long nodes, int depth, List<Cost> children) {
            long expandedBytes = bytes;
            long blocks = 1;
            for (Cost child : children) {
                expandedBytes += child.bytes();
                blocks += child.blocks();
                nodes += child.nodes();
                depth = Math.max(depth, 1 + child.depth());
            }
            return new Cost(expandedBytes, blocks, nodes, depth);
        }

        boolean withinBudget(int parentDepth) {
            return bytes <= MAX_DOCUMENT_BYTES * 2L && blocks <= MAX_BLOCK_VISITS
                    && nodes <= MAX_EXPANDED_NODES && parentDepth + depth <= 128;
        }

        long cacheWeight() {
            return bytes + nodes * 32L;
        }
    }

    /**
     * Per-read caching preserves corruption checks on subsequent reads. Cache hits
     * still pay the complete expanded cost, so sharing cannot bypass any budget.
     */
    private static final class ReadContext {
        private final Budget budget = new Budget();
        private final LinkedHashMap<String, Decoded> cache = new LinkedHashMap<>(16, 0.75f, true);
        private long cacheBytes;

        void remember(String digest, Decoded value) {
            long weight = value.cost().cacheWeight();
            if (weight > MAX_CACHE_BYTES) {
                return;
            }
            while (cache.size() >= MAX_CACHE_ENTRIES || cacheBytes + weight > MAX_CACHE_BYTES) {
                Map.Entry<String, Decoded> oldest = cache.entrySet().iterator().next();
                cacheBytes -= oldest.getValue().cost().cacheWeight();
                cache.remove(oldest.getKey());
            }
            cache.put(digest, value);
            cacheBytes += weight;
        }
    }
}
