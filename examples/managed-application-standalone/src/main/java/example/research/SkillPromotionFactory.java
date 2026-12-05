package example.research;

import java.io.IOException;
import io.github.ohyusu.longo.api.Agent;
import io.github.ohyusu.longo.api.Tool;
import io.github.ohyusu.longo.api.wire.InternalMaterialCodec;
import io.github.ohyusu.longo.service.application.ManagedApplicationFactory;
import java.nio.file.*;
import java.util.*;

/** Same Research behavior, with a Host-owned append-only count of actual READ handler entry. */
public final class SkillPromotionFactory implements ManagedApplicationFactory {
    private static final Object EVENTS_LOCK = new Object();
    private final ResearchManagedFactory original = new ResearchManagedFactory();
    @Override public String definitionSchema() { return original.definitionSchema(); }
    @Override public Description describe(byte[] originalDefinition) { return original.describe(originalDefinition); }
    @Override public Instance open(byte[] originalDefinition, Credentials credentials) {
        String log = System.getenv("LONGO_SKILL_TOOL_EVENTS");
        if (log == null) throw new IllegalStateException("Explicit owned tool event log is required");
        Path events = Path.of(log);
        if (!Files.isRegularFile(events, LinkOption.NOFOLLOW_LINKS)) throw new IllegalStateException("Original tool event log is required");
        Instance opened = original.open(originalDefinition, credentials);
        try {
            Agent actual = opened.agent(); var tools = new ArrayList<Tool>();
            for (Tool tool : actual.tools()) {
                if (tool.completesRun()) throw new IllegalStateException("This controlled fixture only counts ordinary READ tools");
                tools.add(new Tool(tool.spec(), tool.effectKind(), tool.timeout(), (invocation, context) -> {
                    byte[] fact = InternalMaterialCodec.encode(Map.of("event", "TOOL_ENTER", "runId", invocation.runId().value(),
                            "callId", invocation.callId().value(), "tool", invocation.toolName()), 4096).bytes();
                    synchronized (EVENTS_LOCK) {
                        try {
                            if (Files.size(events) > 262_144) throw new IllegalStateException("Tool event bound");
                            byte[] line = Arrays.copyOf(fact, fact.length + 1); line[fact.length] = '\n';
                            Files.write(events, line, StandardOpenOption.APPEND, LinkOption.NOFOLLOW_LINKS);
                        } catch (IOException failure) { throw new IllegalStateException("Actual tool entry could not be retained"); }
                    }
                    return tool.handler().execute(invocation, context);
                }));
            }
            var builder = Agent.builder().id(actual.id()).version(actual.version()).instructions(actual.instructions())
                    .model(actual.model()).modelOptions(actual.modelOptions()).metadata(actual.metadata()).tools(tools);
            actual.outputSchema().ifPresent(builder::outputSchema);
            return new Instance(builder.build(), opened);
        } catch (RuntimeException | Error failure) {
            try { opened.close(); } catch (Exception cleanup) { failure.addSuppressed(cleanup); }
            throw failure;
        }
    }
}
