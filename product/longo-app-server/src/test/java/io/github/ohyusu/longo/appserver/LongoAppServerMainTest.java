package io.github.ohyusu.longo.appserver;

import io.github.ohyusu.longo.appserver.protocol.AppProtocol;
import io.github.ohyusu.longo.appserver.task.CodeProductCapability;
import io.github.ohyusu.longo.appserver.task.CodeProductHost;
import io.github.ohyusu.longo.appserver.task.CodeTask;
import io.github.ohyusu.longo.appserver.task.CodeTaskRequest;
import org.junit.jupiter.api.Test;
import java.util.List;
import java.util.Set;
import java.util.concurrent.atomic.AtomicInteger;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class LongoAppServerMainTest {
    private static final AppProtocol.ProviderStatusResult STATUS = new AppProtocol.ProviderStatusResult("deepseek",
            "deepseek-v4-flash", AppProtocol.ProviderConnectionStatus.READY, "2026-08-26T04:05:06Z");

    @Test
    void validatesTheSoleProductHostProviderStatusBeforePublishingIt() {
        assertThat(LongoAppServerMain.validatedProviderStatus(host(true, STATUS))).isEqualTo(STATUS);

        assertThatThrownBy(() -> LongoAppServerMain.validatedProviderStatus(host(false, STATUS)))
            .hasMessageContaining("does not advertise Provider status");
        AppProtocol.ProviderStatusResult mismatched = new AppProtocol.ProviderStatusResult("deepseek", "deepseek-v4-pro",
                AppProtocol.ProviderConnectionStatus.READY, "2026-08-26T04:05:06Z");
        assertThatThrownBy(() -> LongoAppServerMain.validatedProviderStatus(host(true, mismatched)))
            .hasMessageContaining("mismatched Provider status");
    }

    @Test
    void diagnosticHostDoesNotConstructExecutionAuthorityAndIsClosed() {
        ExecutionHost.constructions.set(0);
        DiagnosticHost.closes.set(0);
        assertThat(LongoAppServerMain.configuredProviderStatus(ExecutionHost.class.getName(),
                DiagnosticHost.class.getName(), getClass().getClassLoader()))
            .isEqualTo(STATUS);
        assertThat(ExecutionHost.constructions).hasValue(0);
        assertThat(DiagnosticHost.closes).hasValue(1);
    }

    @Test
    void explicitExecutionAuthorityWithoutDiagnosticHostFailsBeforeConstruction() {
        ExecutionHost.constructions.set(0);
        for (String absent : new String[] {null, "", " "}) {
            assertThatThrownBy(() -> LongoAppServerMain.configuredProviderStatus(ExecutionHost.class
                        .getName(), absent, getClass().getClassLoader()))
                .hasMessageContaining(LongoAppServerMain.STATUS_HOST_PROPERTY);
        }
        assertThat(ExecutionHost.constructions).hasValue(0);
    }

    public static final class ExecutionHost implements CodeProductHost {
        static final AtomicInteger constructions = new AtomicInteger();

        public ExecutionHost() {
            constructions.incrementAndGet();
            throw new AssertionError("Provider diagnostics must not construct execution authority");
        }

        @Override
        public CodeTask open(CodeTaskRequest request) {
            throw new UnsupportedOperationException();
        }
    }

    public static final class DiagnosticHost implements CodeProductHost {
        static final AtomicInteger closes = new AtomicInteger();

        public DiagnosticHost() {
        }

        @Override
        public Set<CodeProductCapability> capabilities() {
            return Set.of(CodeProductCapability.PROVIDER_STATUS);
        }

        @Override
        public AppProtocol.ProductHostInfo productHostInfo() {
            return host(true, STATUS).productHostInfo();
        }

        @Override
        public AppProtocol.ProviderStatusResult providerStatus() {
            return STATUS;
        }

        @Override
        public CodeTask open(CodeTaskRequest request) {
            throw new UnsupportedOperationException();
        }

        @Override
        public void close() {
            closes.incrementAndGet();
        }
    }

    private static CodeProductHost host(boolean advertise, AppProtocol.ProviderStatusResult status) {
        return new CodeProductHost() {
            @Override
            public Set<CodeProductCapability> capabilities() {
                return advertise ? Set.of(CodeProductCapability.PROVIDER_STATUS) : Set.of();
            }

            @Override
            public AppProtocol.ProductHostInfo productHostInfo() {
                String profileId = "deepseek:deepseek-v4-flash:high";
                AppProtocol.ProductModelProfileOption profile = new AppProtocol.ProductModelProfileOption(profileId,
                        "deepseek", "deepseek-v4-flash", "high", 8_192,
                        new AppProtocol.ProductModelCapabilities(0, AppProtocol.ProductContextWindowMode.UNKNOWN,
                                AppProtocol.ProductPromptCacheMode.UNKNOWN),
                        AppProtocol.ProductModelPricing.unavailable());
                return new AppProtocol.ProductHostInfo(true, "workspace", "/workspace", false, "", "", false, false,
                        "deepseek", "deepseek-v4-flash", "high", profileId, List.of(profile));
            }

            @Override
            public AppProtocol.ProviderStatusResult providerStatus() {
                return status;
            }

            @Override
            public CodeTask open(CodeTaskRequest request) {
                throw new UnsupportedOperationException("Provider status does not open a task");
            }
        };
    }
}
