package example.research;

import tools.jackson.core.JacksonException;
import io.github.ohyusu.longo.api.Agent;
import io.github.ohyusu.longo.api.Tool;
import io.github.ohyusu.longo.api.tool.EffectKind;
import io.github.ohyusu.longo.api.tool.ToolExecutionContext;
import io.github.ohyusu.longo.api.tool.ToolInvocation;
import io.github.ohyusu.longo.api.tool.ToolResult;
import io.github.ohyusu.longo.api.tool.ToolSpec;
import io.github.ohyusu.longo.deepseek.DeepSeekChatCompletionsModel;
import io.github.ohyusu.longo.deepseek.DeepSeekReasoningEffort;
import java.net.URI;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.atomic.AtomicBoolean;

/** Same application code for Local and Managed; no service, CF or database dependency. */
public final class ResearchAgent implements AutoCloseable {
    public static final String AGENT_ID = "research-sources";
    public static final String RESOURCE_ID = "published-sources";
    private final DeepSeekChatCompletionsModel model;
    private final Agent agent;
    private final AtomicBoolean closed = new AtomicBoolean();

    private ResearchAgent(ResearchSpec spec, String credential) {
        model = new DeepSeekChatCompletionsModel(URI.create(spec.model().endpointUri()), credential,
                spec.model().modelId(), 2048, DeepSeekReasoningEffort.OFF,
                Duration.ofMillis(spec.modelResponseWindowMillis()));
        try {
            Tool search = new Tool(searchSpec(), EffectKind.READ_ONLY, Duration.ofMillis(spec.toolTimeoutMillis()),
                    (call, context) -> CompletableFuture.completedFuture(execute(spec, call, context)));
            Tool read = new Tool(readSpec(), EffectKind.READ_ONLY, Duration.ofMillis(spec.toolTimeoutMillis()),
                    (call, context) -> CompletableFuture.completedFuture(execute(spec, call, context)));
            agent = Agent.builder().id(AGENT_ID).version(spec.definitionVersion()).instructions(spec.instructions())
                    .model(model).tools(List.of(search, read)).build();
        } catch (RuntimeException | Error failure) {
            try { model.close(); } catch (RuntimeException cleanup) { failure.addSuppressed(cleanup); }
            throw failure;
        }
    }

    public static ResearchAgent open(ResearchSpec spec, String credential) { return new ResearchAgent(spec, credential); }
    public static String modelRuntimeId(ResearchSpec spec) { return "deepseek:" + spec.model().modelId() + ":thinking-off"; }
    public Agent agent() { return agent; }

    public static ToolSpec searchSpec() {
        return ToolSpec.builder("search_sources")
                .description("Search the immutable published source catalog. Returns at most five matching source IDs and citations; never fetches a URL.")
                .inputSchema("{\"type\":\"object\",\"additionalProperties\":false,\"required\":[\"query\"],\"properties\":{\"query\":{\"type\":\"string\",\"minLength\":1,\"maxLength\":256}}}")
                .outputSchema("{\"type\":\"object\",\"additionalProperties\":false,\"required\":[\"sources\"],\"properties\":{\"sources\":{\"type\":\"array\",\"maxItems\":5,\"items\":" + sourceSchema(false) + "}}}")
                .build();
    }

    public static ToolSpec readSpec() {
        return ToolSpec.builder("read_source")
                .description("Read the exact published source identified by sourceId. Preserve its sourceId and URI when citing its contents.")
                .inputSchema("{\"type\":\"object\",\"additionalProperties\":false,\"required\":[\"sourceId\"],\"properties\":{\"sourceId\":{\"type\":\"string\",\"pattern\":\"^[A-Za-z0-9][A-Za-z0-9._~-]{0,127}$\"}}}")
                .outputSchema(sourceSchema(true)).build();
    }

    private static String sourceSchema(boolean text) {
        return "{\"type\":\"object\",\"additionalProperties\":false,\"required\":[\"sourceId\",\"title\",\"uri\""
                + (text ? ",\"text\"" : "") + "],\"properties\":{\"sourceId\":{\"type\":\"string\"},\"title\":{\"type\":\"string\"},\"uri\":{\"type\":\"string\"}"
                + (text ? ",\"text\":{\"type\":\"string\"}" : "") + "}}";
    }

    private static ToolResult execute(ResearchSpec spec, ToolInvocation call, ToolExecutionContext context) {
        context.cancellationToken().throwIfCancellationRequested();
        if (!Instant.now().isBefore(context.deadline())) return ToolResult.failure("research.deadline", "Read deadline elapsed");
        try {
            String raw = call.input().raw();
            if (raw.length() > 4096) throw ResearchSpec.invalid();
            var input = ResearchSpec.JSON.readTree(raw);
            Object result;
            if (call.toolName().equals("search_sources")) {
                ResearchSpec.fields(input, Set.of("query"));
                String query = ResearchSpec.text(input, "query", 256).toLowerCase(Locale.ROOT);
                List<Map<String, String>> found = new ArrayList<>();
                for (var entry : spec.sources().entrySet()) {
                    context.cancellationToken().throwIfCancellationRequested();
                    var source = entry.getValue();
                    if ((source.title() + "\n" + source.text()).toLowerCase(Locale.ROOT).contains(query)) {
                        found.add(Map.of("sourceId", entry.getKey(), "title", source.title(), "uri", source.uri()));
                        if (found.size() == 5) break;
                    }
                }
                result = Map.of("sources", found);
            } else if (call.toolName().equals("read_source")) {
                ResearchSpec.fields(input, Set.of("sourceId"));
                String id = ResearchSpec.text(input, "sourceId", 128);
                var source = spec.sources().get(id);
                if (source == null) return ToolResult.failure("research.source-not-found", "Source is not in this published catalog");
                result = Map.of("sourceId", id, "title", source.title(), "uri", source.uri(), "text", source.text());
            } else return ToolResult.failure("research.unknown-tool", "Unknown research tool");
            String encoded = ResearchSpec.JSON.writeValueAsString(result);
            return ToolResult.successStructured(encoded, encoded);
        } catch (IllegalArgumentException | JacksonException invalid) {
            return ToolResult.failure("research.invalid-input", "Invalid source query");
        }
    }

    @Override public void close() { if (closed.compareAndSet(false, true)) model.close(); }
}
