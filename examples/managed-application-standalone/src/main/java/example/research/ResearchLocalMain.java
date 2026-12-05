package example.research;

import io.github.ohyusu.longo.api.content.MessageContent;
import io.github.ohyusu.longo.api.session.*;
import io.github.ohyusu.longo.harness.AgentHarness;
import io.github.ohyusu.longo.harness.HarnessAgent;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.OptionalLong;
import java.util.concurrent.CompletionStage;
import java.util.concurrent.TimeUnit;

/** Independent public Session consumer. The provider credential is read only at runtime. */
public final class ResearchLocalMain {
    private ResearchLocalMain() { }
    public static void main(String[] args) throws Exception {
        if (args.length != 4) throw new IllegalArgumentException("Expected definition, credential, prompt and new result paths");
        for (String forbidden : List.of("io.github.ohyusu.longo.service.ManagedServiceMain",
                "com.alibaba.compileflow.engine.ProcessEngine", "org.postgresql.Driver")) {
            try { Class.forName(forbidden, false, ResearchLocalMain.class.getClassLoader());
                throw new IllegalStateException("Local classpath contains a Managed dependency"); }
            catch (ClassNotFoundException expected) { /* Local remains independent. */ }
        }
        ResearchSpec spec = ResearchSpec.read(read(Path.of(args[0]), ResearchSpec.MAX_BYTES));
        String key = new String(read(Path.of(args[1]), 16_384), StandardCharsets.UTF_8).strip();
        String prompt = new String(read(Path.of(args[2]), 65_536), StandardCharsets.UTF_8);
        try (ResearchAgent application = ResearchAgent.open(spec, key);
                HarnessAgent owner = HarnessAgent.of(application.agent(), AgentHarness.builder().build())) {
            SessionAccess access = owner.sessionAccess();
            ParentScopeRef parent = ParentScopeRef.of(await(access.creationScope()).scope());
            var created = accepted(await(access.createSession(parent, CreateSessionRequest.defaults(), CommandKey.of("research-create"))));
            try (SessionHandle session = access.session(created.result().sessionRef())) {
                var request = SubmitRequest.of(List.of(MessageContent.text(prompt)), Optional.empty(), Optional.empty(),
                        OptionalLong.empty(), Optional.of(Instant.now().plusSeconds(120).truncatedTo(ChronoUnit.MICROS)));
                var submitted = accepted(await(session.submit(request, CommandKey.of("research-submit"))));
                var duplicate = accepted(await(session.submit(request, CommandKey.of("research-submit"))));
                if (!submitted.result().turnRef().equals(duplicate.result().turnRef())) throw new IllegalStateException("Original Turn changed");
                TurnResponse terminal = terminal(session, submitted.result().turnRef());
                if (terminal.turn().progress().termination().orElseThrow().reason() != TurnView.Termination.Reason.COMPLETED) {
                    throw new IllegalStateException("Research Turn did not complete");
                }
                List<String> messages = new ArrayList<>();
                List<Object> tools = new ArrayList<>();
                Optional<OutputCursor> cursor = Optional.of(OutputCursor.first(terminal));
                int pages = 0;
                while (cursor.isPresent()) {
                    if (++pages > 16) throw new IllegalStateException("Output page bound");
                    var page = await(session.outputs(cursor.orElseThrow(), PageReadLimits.maximum()));
                    for (var output : page.items()) {
                        var content = await(session.content(PublicMaterialRef.from(output), ContentReadOptions.of(1_048_576)));
                        if (content instanceof PublicContent.Message message) {
                            for (var part : message.content()) {
                                if (!(part instanceof MessageContent.Text text)) throw new IllegalStateException("Unexpected non-text report");
                                messages.add(text.value());
                            }
                        } else if (content instanceof PublicContent.ToolResult tool) {
                            tools.add(ResearchSpec.JSON.readTree(tool.payload().structuredJson().orElseThrow()));
                        } else throw new IllegalStateException("Unexpected research output kind");
                    }
                    cursor = cursor.orElseThrow().next(page);
                }
                byte[] result = ResearchSpec.JSON.writeValueAsBytes(Map.of("driver", "LOCAL", "sessionId", session.ref().sessionId(),
                        "turnId", submitted.result().turnRef().turnId(), "messages", messages, "toolResults", tools,
                        "originalKeyPreserved", true, "realModelTaskQuality", "NOT_MEASURED_BY_THIS_CONSUMER"));
                Files.write(Path.of(args[3]), result, StandardOpenOption.CREATE_NEW);
                System.out.println("RESEARCH_LOCAL_COMPLETED");
            }
        }
    }

    private static byte[] read(Path path, int maximum) throws Exception {
        if (!Files.isRegularFile(path, LinkOption.NOFOLLOW_LINKS) || Files.isSymbolicLink(path)) throw new IllegalArgumentException("Expected regular input file");
        try (var input = Files.newInputStream(path, StandardOpenOption.READ, LinkOption.NOFOLLOW_LINKS)) {
            byte[] bytes = input.readNBytes(maximum + 1);
            if (bytes.length > maximum) throw new IllegalArgumentException("Input size bound");
            return bytes;
        }
    }
    private static TurnResponse terminal(SessionHandle session, TurnRef target) throws Exception {
        long end = System.nanoTime() + TimeUnit.SECONDS.toNanos(125);
        do {
            TurnResponse response = await(session.turn(target));
            if (response.turn().progress().state() == TurnView.Progress.State.TERMINAL) return response;
            Thread.sleep(100);
        } while (System.nanoTime() < end);
        throw new IllegalStateException("Research observation timed out; original Turn retained");
    }
    private static <T> T await(CompletionStage<T> stage) throws Exception { return stage.toCompletableFuture().get(20, TimeUnit.SECONDS); }
    private static <R extends CommandReceipt.Result> CommandReply.Accepted<R> accepted(CommandReply<R> reply) {
        if (reply instanceof CommandReply.Accepted<R> accepted) return accepted;
        throw new IllegalStateException("Command was not confirmed accepted; retain original key");
    }
}
