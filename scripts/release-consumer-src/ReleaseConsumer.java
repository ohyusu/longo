package org.example;

import io.github.ohyusu.longo.api.Agent;
import io.github.ohyusu.longo.cli.AgentApplication;
import io.github.ohyusu.longo.code.workspace.CodeWorkspace;
import io.github.ohyusu.longo.core.AgentRunners;
import io.github.ohyusu.longo.extension.HarnessExtensionAssembly;
import io.github.ohyusu.longo.governance.manifest.ApplicationManifest;
import io.github.ohyusu.longo.harness.AgentHarness;
import io.github.ohyusu.longo.opentelemetry.OpenTelemetryAgentObserver;
import io.github.ohyusu.longo.session.file.FileSessionStore;
import io.github.ohyusu.longo.session.postgres.PostgresSessionStore;
import io.github.ohyusu.longo.skill.AgentSkill;
import io.github.ohyusu.longo.springai.SpringAiModel;
import io.github.ohyusu.longo.testkit.ScriptedModel;

public final class ReleaseConsumer {

    private static final Class<?>[] PUBLIC_ENTRY_POINTS = {
            Agent.class,
            AgentRunners.class,
            AgentHarness.class,
            HarnessExtensionAssembly.class,
            CodeWorkspace.class,
            ApplicationManifest.class,
            AgentSkill.class,
            SpringAiModel.class,
            FileSessionStore.class,
            PostgresSessionStore.class,
            OpenTelemetryAgentObserver.class,
            AgentApplication.class,
            ScriptedModel.class
    };

    private ReleaseConsumer() {
    }

    static int publishedModuleCount() {
        return PUBLIC_ENTRY_POINTS.length;
    }
}
