package io.github.ohyusu.longo.example.quickstart;

import io.github.ohyusu.longo.api.Agent;
import io.github.ohyusu.longo.api.identity.MessageId;
import io.github.ohyusu.longo.harness.session.SessionId;
import io.github.ohyusu.longo.api.message.AgentMessage;
import io.github.ohyusu.longo.api.message.MessageRole;
import io.github.ohyusu.longo.api.model.AgentModel;
import io.github.ohyusu.longo.api.model.ModelCallContext;
import io.github.ohyusu.longo.api.model.ModelCapabilities;
import io.github.ohyusu.longo.api.model.ModelRequest;
import io.github.ohyusu.longo.api.model.ModelResponse;
import io.github.ohyusu.longo.api.model.ModelStreamEvent;
import io.github.ohyusu.longo.api.runtime.AgentRequest;
import io.github.ohyusu.longo.api.runtime.AgentResult;
import io.github.ohyusu.longo.core.AgentRunners;
import io.github.ohyusu.longo.core.AgentRunnerOptions;
import io.github.ohyusu.longo.harness.session.InMemorySessionStore;
import io.github.ohyusu.longo.harness.session.SessionAgentRunner;
import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionStage;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.Consumer;

/**
 * Conversation state stays in an explicit SessionStore, never in the model.
 */
public final class StatefulAgent {
    private StatefulAgent() {
    }

    public static AgentResult run() {
        InMemorySessionStore sessions = new InMemorySessionStore();
        CountingModel model = new CountingModel();
        var agent = Agent.builder().id("stateful").instructions("Count user messages.").model(model).build();
        var options = AgentRunnerOptions.defaults();
        SessionId session = SessionId.of("example-session");
        try (var runner = new SessionAgentRunner(session, sessions, options)) {
            runner.run(agent, AgentRequest.text("first"));
            return runner.run(agent, AgentRequest.text("second"));
        }
    }

    public static void main(String[] args) {
        System.out.println(run().text());
    }

    private static final class CountingModel implements AgentModel {
        private final AtomicInteger messages = new AtomicInteger();

        @Override
        public String id() {
            return "example:stateful";
        }

        @Override
        public ModelCapabilities capabilities() {
            return ModelCapabilities.minimal();
        }

        @Override
        public CompletionStage<ModelResponse> generate(ModelRequest request, ModelCallContext context,
                Consumer<ModelStreamEvent> eventSink) {
            long userMessages =
                    request
                .messages()
                .stream()
                .filter(message -> message.role() == MessageRole.USER)
                .count();
            return CompletableFuture.completedFuture(ModelResponse.completed(AgentMessage.assistant(MessageId.of(
                            "state_answer_" + messages.incrementAndGet()), "user-messages=" + userMessages, List.of())));
        }
    }
}
