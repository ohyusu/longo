package io.github.ohyusu.longo.opentelemetry;

import io.github.ohyusu.longo.api.Agent;
import io.github.ohyusu.longo.api.identity.MessageId;
import io.github.ohyusu.longo.api.message.AgentMessage;
import io.github.ohyusu.longo.api.model.ModelResponse;
import io.github.ohyusu.longo.api.runtime.AgentRequest;
import io.github.ohyusu.longo.core.AgentRunners;
import io.github.ohyusu.longo.testkit.ScriptedModel;
import io.opentelemetry.exporter.otlp.http.metrics.OtlpHttpMetricExporter;
import io.opentelemetry.exporter.otlp.http.trace.OtlpHttpSpanExporter;
import io.opentelemetry.sdk.OpenTelemetrySdk;
import io.opentelemetry.sdk.metrics.SdkMeterProvider;
import io.opentelemetry.sdk.metrics.export.PeriodicMetricReader;
import io.opentelemetry.sdk.trace.SdkTracerProvider;
import io.opentelemetry.sdk.trace.export.SimpleSpanProcessor;
import org.junit.jupiter.api.Test;
import java.time.Duration;
import java.util.List;
import java.util.concurrent.TimeUnit;
import static org.assertj.core.api.Assertions.assertThat;

class OpenTelemetryCollectorIT {
    @Test
    void exportsRedactedTracesAndMetricsOverOtlpHttp() {
        String endpoint = requiredProperty("longo.otel.endpoint");
        OtlpHttpSpanExporter spanExporter = OtlpHttpSpanExporter
            .builder()
            .setEndpoint(endpoint + "/v1/traces")
            .setTimeout(Duration.ofSeconds(10))
            .build();
        OtlpHttpMetricExporter metricExporter = OtlpHttpMetricExporter
            .builder()
            .setEndpoint(endpoint + "/v1/metrics")
            .setTimeout(Duration.ofSeconds(10))
            .build();
        SdkTracerProvider tracerProvider =
                SdkTracerProvider.builder().addSpanProcessor(SimpleSpanProcessor.create(spanExporter)).build();
        SdkMeterProvider meterProvider = SdkMeterProvider
            .builder()
            .registerMetricReader(PeriodicMetricReader
                .builder(metricExporter)
                .setInterval(Duration.ofHours(1))
                .build())
            .build();
        OpenTelemetrySdk openTelemetry =
                OpenTelemetrySdk.builder().setTracerProvider(tracerProvider).setMeterProvider(meterProvider).build();

        try {
            ScriptedModel model = new ScriptedModel("collector:model")
                .enqueue(ModelResponse.completed(AgentMessage.assistant(MessageId.of("msg_collector_answer"),
                        "collector-output-secret-15f2", List.of())));
            Agent agent = Agent
                .builder()
                .id("collector-conformance-agent")
                .version("2026.08")
                .instructions("collector-instruction-secret-48ac")
                .model(model)
                .build();

            try (var runner = AgentRunners.create()) {
                var handle = runner.start(agent, AgentRequest.text("collector-prompt-secret-64bd"));
                var observed = new OpenTelemetryAgentObserver(openTelemetry).observe(handle);

                assertThat(handle.await().text()).isEqualTo("collector-output-secret-15f2");
                observed.toCompletableFuture().join();
            }

            var traceFlush = tracerProvider.forceFlush();
            traceFlush.join(10, TimeUnit.SECONDS);
            assertThat(traceFlush.isSuccess()).isTrue();
            var metricFlush = meterProvider.forceFlush();
            metricFlush.join(10, TimeUnit.SECONDS);
            assertThat(metricFlush.isSuccess()).isTrue();
        } finally {
            openTelemetry.close();
        }
    }

    private static String requiredProperty(String name) {
        String value = System.getProperty(name);
        if (value == null || value.isBlank()) {
            throw new IllegalStateException("Required system property is missing: " + name);
        }
        return value.endsWith("/") ? value.substring(0, value.length() - 1) : value;
    }
}
