package example.managedmemory;

import io.github.ohyusu.longo.api.Agent;
import io.github.ohyusu.longo.api.Tool;
import io.github.ohyusu.longo.api.tool.*;
import io.github.ohyusu.longo.api.model.*;
import io.github.ohyusu.longo.service.application.ManagedApplicationFactory;
import java.net.URI;
import java.nio.file.Path;
import java.time.Duration;
import java.util.*;
import java.util.concurrent.CompletableFuture;
import tools.jackson.databind.json.JsonMapper;

/** Ordinary application-owned provider; Memory adds no graph, tool, scheduler or provider adapter. */
public final class MemoryApplicationFactory implements ManagedApplicationFactory {
    private static final JsonMapper JSON = JsonMapper.builder().build();
    private static final Credential CREDENTIAL = new Credential("memory-peer", "model");
    private static final String INSTRUCTIONS = "Use only currently supplied evidence. Preserve independent user constraints.";
    private final Path evidence;
    public MemoryApplicationFactory(Path evidence) { this.evidence = Objects.requireNonNull(evidence); }
    @Override public String definitionSchema() { return "example.managed-memory-definition/1"; }
    @Override public Description describe(byte[] bytes) {
        return new Description("managed-memory-example", "1", INSTRUCTIONS,
                new Model("controlled-memory-http", "controlled-memory-http:1", "controlled-memory-model",
                        ControlledMemoryModel.class, endpoint(bytes), "owned-loopback-memory-peer", "integration-fixture",
                        CREDENTIAL, Duration.ofSeconds(45), ModelCapabilities.toolCallingModel()),
                List.of(new ReadTool(spec(), Duration.ofSeconds(5), "published-memory-fact")),
                List.of(new Resource("published-memory-fact", "Immutable fixture fact")), Map.of(), Map.of(), Optional.empty());
    }
    @Override public Instance open(byte[] bytes, Credentials credentials) {
        try {
            var model = new ControlledMemoryModel(endpoint(bytes), credentials.resolve(CREDENTIAL), evidence.resolve("provider-entries"));
            try {
                var tool = new Tool(spec(), EffectKind.READ_ONLY, Duration.ofSeconds(5), (input, context) ->
                        CompletableFuture.completedFuture(ToolResult.successStructured("FIXTURE_UNUSED", "\"FIXTURE_UNUSED\"")));
                return new Instance(Agent.builder().id("managed-memory-example").version("1").instructions(INSTRUCTIONS)
                        .model(model).tools(List.of(tool)).build(), model);
            } catch (RuntimeException failure) { model.close(); throw failure; }
        } catch (Exception failure) { throw new IllegalStateException("Memory application opening failed", failure); }
    }
    private static ToolSpec spec() {
        return ToolSpec.builder("read_memory_fact").description("Read immutable fixture fact")
                .inputSchema("{\"type\":\"object\",\"properties\":{},\"additionalProperties\":false}")
                .outputSchema("{\"type\":\"string\"}").build();
    }
    private static URI endpoint(byte[] bytes) {
        var value = JSON.readTree(bytes);
        if (!value.propertyNames().equals(Set.of("schema", "endpoint"))
                || !value.get("schema").stringValue().equals("example.managed-memory-definition/1"))
            throw new IllegalArgumentException("Definition mismatch");
        URI uri = URI.create(value.get("endpoint").stringValue());
        if (!"http".equals(uri.getScheme()) || !Set.of("127.0.0.1", "localhost").contains(uri.getHost())
                || uri.getRawUserInfo() != null || uri.getRawQuery() != null || uri.getRawFragment() != null)
            throw new IllegalArgumentException("Owned loopback peer required");
        return uri;
    }
}
