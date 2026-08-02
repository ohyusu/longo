package com.alibaba.compileflow.agent.example.quickstart;

import com.alibaba.compileflow.agent.api.Agent;
import com.alibaba.compileflow.agent.api.identity.MessageId;
import com.alibaba.compileflow.agent.api.identity.SessionId;
import com.alibaba.compileflow.agent.api.message.AgentMessage;
import com.alibaba.compileflow.agent.api.message.MessageRole;
import com.alibaba.compileflow.agent.api.model.AgentModel;
import com.alibaba.compileflow.agent.api.model.ModelCallContext;
import com.alibaba.compileflow.agent.api.model.ModelCapabilities;
import com.alibaba.compileflow.agent.api.model.ModelRequest;
import com.alibaba.compileflow.agent.api.model.ModelResponse;
import com.alibaba.compileflow.agent.api.model.ModelStreamEvent;
import com.alibaba.compileflow.agent.api.runtime.AgentRequest;
import com.alibaba.compileflow.agent.api.runtime.AgentResult;
import com.alibaba.compileflow.agent.core.AgentRunners;
import com.alibaba.compileflow.agent.core.LocalAgentRunnerOptions;
import com.alibaba.compileflow.agent.core.session.InMemorySessionStore;

import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionStage;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.Consumer;

/** Conversation state stays in an explicit SessionStore, never in the model. */
public final class StatefulAgent {

    private StatefulAgent() {
    }

    public static AgentResult run() {
        InMemorySessionStore sessions = new InMemorySessionStore();
        CountingModel model = new CountingModel();
        var agent = Agent.builder()
                .id("stateful")
                .instructions("Count user messages.")
                .model(model)
                .build();
        var options = LocalAgentRunnerOptions.builder()
                .sessionStore(sessions)
                .build();
        SessionId session = SessionId.of("example-session");
        try (var runner = AgentRunners.local(options)) {
            runner.run(
                    agent,
                    AgentRequest.text("first").inSession(session));
            return runner.run(
                    agent,
                    AgentRequest.text("second").inSession(session));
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
        public CompletionStage<ModelResponse> generate(
                ModelRequest request,
                ModelCallContext context,
                Consumer<ModelStreamEvent> eventSink) {
            long userMessages = request.messages().stream()
                    .filter(message -> message.role() == MessageRole.USER)
                    .count();
            return CompletableFuture.completedFuture(ModelResponse.completed(
                    AgentMessage.assistant(
                            MessageId.of("state_answer_"
                                    + messages.incrementAndGet()),
                            "user-messages=" + userMessages,
                            List.of())));
        }
    }
}
