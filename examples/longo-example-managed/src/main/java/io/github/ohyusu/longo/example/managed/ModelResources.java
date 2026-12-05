package io.github.ohyusu.longo.example.managed;

import io.github.ohyusu.longo.api.model.AgentModel;
import io.github.ohyusu.longo.openai.OpenAiResponsesModel;
import com.openai.client.OpenAIClientAsync;
import com.openai.client.okhttp.OpenAIOkHttpClientAsync;
import java.time.Duration;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * Owns only the official transport client; CF retains every retry and execution decision.
 */
final class ModelResources implements AutoCloseable {
    private final OpenAIClientAsync client;
    final AgentModel model;
    private final AtomicBoolean closed = new AtomicBoolean();

    private ModelResources(OpenAIClientAsync client, AgentModel model) {
        this.client = client;
        this.model = model;
    }

    static ModelResources open(ManagedModelSpec spec, long responseWindowMillis, String apiKey) {
        if (apiKey == null || apiKey.isBlank()) {
            throw new IllegalArgumentException("Model credential is required");
        }
        OpenAIClientAsync client = OpenAIOkHttpClientAsync
            .builder()
            .baseUrl(spec.endpointUri())
            .apiKey(apiKey)
            .maxRetries(0)
            .timeout(Duration.ofMillis(responseWindowMillis))
            .responseValidation(true)
            .build();
        try {
            return new ModelResources(client,
                    OpenAiResponsesModel
                        .builder(client, spec.modelId())
                        .id(spec.modelId())
                        .streaming(false)
                        .promptCacheKeyEnabled(false)
                        .build());
        } catch (RuntimeException | Error failure) {
            try {
                client.close();
            } catch (RuntimeException cleanup) {
                failure.addSuppressed(cleanup);
            }
            throw failure;
        }
    }

    @Override
    public void close() {
        if (closed.compareAndSet(false, true)) {
            client.close();
        }
    }
}
