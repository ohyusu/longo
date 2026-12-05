package io.github.ohyusu.longo.durable.extension;

import io.github.ohyusu.longo.durable.DurableAgentPublication;
import io.github.ohyusu.longo.durable.evidence.DurableEvidenceStore;
import io.github.ohyusu.longo.durable.postgres.DurableAgentEmissionSource;
import com.alibaba.compileflow.common.extension.ExtensionRealization;
import com.alibaba.compileflow.common.extension.ExtensionResources;
import com.alibaba.compileflow.durable.api.run.ProcessRunId;
import com.alibaba.compileflow.durable.spi.emission.DurableTurnEmissionSource;
import com.alibaba.compileflow.durable.spi.store.DurableStore;
import java.util.List;
import java.util.Map;
import java.util.UUID;

/** Engine-owned SPI adapter for the Host's explicit fixed publication contract. @hidden */
@ExtensionRealization
public final class DurableAgentEmissionAdapter implements DurableTurnEmissionSource {
    private DurableAgentEmissionSource source;

    /** Creates an uninitialized adapter for the engine's extension manager. */
    public DurableAgentEmissionAdapter() {
    }

    @Override
    public void initialize(ExtensionResources resources) {
        DurableAgentPublication publication = resources.require(DurableAgentPublication.class);
        DurableEvidenceStore evidence = resources.require(DurableEvidenceStore.class);
        source = switch (publication) {
            case NONE -> null;
            case ACCEPTED_PREFIX -> new DurableAgentEmissionSource(evidence);
        };
    }

    @Override
    public List<DurableStore.Emission> deriveEmissions(ProcessRunId runId, UUID processId,
            List<Map<String, Object>> previousFrontiers, List<Map<String, Object>> nextFrontiers,
            Map<String, Object> terminalOutput) {
        return source == null ? List.of()
                : source.deriveEmissions(runId, processId, previousFrontiers, nextFrontiers, terminalOutput);
    }

    @Override
    public boolean shouldSealEmissions(ProcessRunId runId, UUID processId,
            List<Map<String, Object>> previousFrontiers, List<Map<String, Object>> nextFrontiers,
            Map<String, Object> terminalOutput) {
        return source != null
                && source.shouldSealEmissions(runId, processId, previousFrontiers, nextFrontiers, terminalOutput);
    }
}
