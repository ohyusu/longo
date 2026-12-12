package io.github.ohyusu.longo.example.managed;

import io.github.ohyusu.longo.api.model.AgentModel;
import io.github.ohyusu.longo.api.wire.WireScalars;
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

    static ModelResources open(ManagedModelSpec spec, long responseWindowMillis, String releaseRef, String apiKey) {
        // The verified manifest binds the endpoint, account, tenant and logical credential.
        // Reopening that publication must reproduce the same Durable model identity.
        String route = "longo-managed-release-v1:" + WireScalars.digest(releaseRef, "releaseRef");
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
                        .continuationScope(route)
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
