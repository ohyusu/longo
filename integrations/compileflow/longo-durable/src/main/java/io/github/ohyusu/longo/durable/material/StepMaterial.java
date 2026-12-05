package io.github.ohyusu.longo.durable.material;

import io.github.ohyusu.longo.api.session.*;
import io.github.ohyusu.longo.api.wire.CanonicalMaterial;
import io.github.ohyusu.longo.api.wire.WireScalars;
import io.github.ohyusu.longo.protocol.json.RawJsonValue;
import java.time.Instant;
import java.util.*;

/** @hidden */
public record StepMaterial(StepRef stepRef, TurnRef turnRef, CommandRef submitCommandRef, String commandMaterialRef,
        String trustRef, String sessionBindingRef, String releaseRef, long committedHistoryHead,
        SchemaContent contextManifest, SchemaContent effectiveConversation, String selectedModelBinding,
        List<String> visibleToolBindingIds, SchemaContent providerOptions, String runtimeAttestationRef,
        long sourceVisibilityRevision) implements Material {
    public static final String SCHEMA = "compileflow-agent.step-material/v1";

    public String schema() {
        return SCHEMA;
    }

    /**
     * Retains the exact context and selections for one materialized Step.
     * The source command scope must match the owning Turn; current invocation authority remains separate.
     *
     * @param stepRef exact Run and Step identity for this materialization
     * @param turnRef Session Turn owning the Step
     * @param submitCommandRef original SUBMIT command in the same Session scope
     * @param commandMaterialRef digest of the retained original command material
     * @param trustRef digest of the original command-trust evidence
     * @param sessionBindingRef digest of the frozen Session binding used for materialization
     * @param releaseRef digest of the exact Release used for this Step
     * @param committedHistoryHead nonnegative committed history horizon selected for this Step
     * @param contextManifest schema and content reference for the selected context manifest
     * @param effectiveConversation schema and content reference for the exact provider-visible conversation
     * @param selectedModelBinding published model binding selected for this Step
     * @param visibleToolBindingIds zero through 16 unique visible Tool bindings, retained in canonical order
     * @param providerOptions schema and content reference for the exact provider options
     * @param runtimeAttestationRef digest of the observed runtime attestation for this materialization
     * @param sourceVisibilityRevision source visibility revision captured with the materialization
     */
    public StepMaterial {
        stepRef = Objects.requireNonNull(stepRef, "stepRef");
        turnRef = Objects.requireNonNull(turnRef, "turnRef");
        submitCommandRef = Objects.requireNonNull(submitCommandRef, "submitCommandRef");
        commandMaterialRef = WireScalars.digest(commandMaterialRef, "commandMaterialRef");
        trustRef = WireScalars.digest(trustRef, "trustRef");
        sessionBindingRef = WireScalars.digest(sessionBindingRef, "sessionBindingRef");
        releaseRef = WireScalars.digest(releaseRef, "releaseRef");
        committedHistoryHead = WireScalars.wideUInt(committedHistoryHead, "committedHistoryHead");
        contextManifest = Objects.requireNonNull(contextManifest, "contextManifest");
        effectiveConversation = Objects.requireNonNull(effectiveConversation, "effectiveConversation");
        selectedModelBinding = WireScalars.opaqueRef(selectedModelBinding, "selectedModelBinding");
        visibleToolBindingIds = MaterialValues.list(visibleToolBindingIds, 0, 16, true, item -> WireScalars.opaqueRef(item,
                "item"));
        providerOptions = Objects.requireNonNull(providerOptions, "providerOptions");
        runtimeAttestationRef = WireScalars.digest(runtimeAttestationRef, "runtimeAttestationRef");
        sourceVisibilityRevision = WireScalars.wideUInt(sourceVisibilityRevision, "sourceVisibilityRevision");
        MaterialValues.same(turnRef.sessionRef().scope(), submitCommandRef.scope(), "submit scope");
    }

    /**
     * Reads canonical exact Step materialization bytes.
     * Referenced artifacts and current authority are not resolved by this structural read.
     *
     * @param bytes exact canonical JSON bytes for the exact Step materialization
     * @return the immutable exact Step materialization after structural and canonical-byte validation
     * @throws IllegalArgumentException if the material shape or canonical bytes are invalid
     */
    public static StepMaterial read(byte[] bytes) {
        return MaterialValues.read(bytes, null, StepMaterial::from);
    }

    /**
     * Reads and optionally checks the digest of canonical exact Step materialization bytes.
     * Referenced artifacts and current authority are not resolved by this structural read.
     *
     * @param bytes exact canonical JSON bytes for the exact Step materialization
     * @param expectedDigest optional digest of these canonical material bytes; null omits the digest check
     * @return the immutable exact Step materialization after structural and canonical-byte validation
     * @throws IllegalArgumentException if the material shape, canonical bytes or supplied digest are invalid
     */
    public static StepMaterial read(byte[] bytes, String expectedDigest) {
        return MaterialValues.read(bytes, expectedDigest, StepMaterial::from);
    }

    @Override
    public CanonicalMaterial value() {
        return MaterialValues.encode(fields());
    }

    static StepMaterial from(RawJsonValue input) {
        var f = MaterialValues.object(input,
                Set.of("schema", "stepRef", "turnRef", "submitCommandRef", "commandMaterialRef", "trustRef",
                        "sessionBindingRef", "releaseRef", "committedHistoryHead", "contextManifest",
                        "effectiveConversation", "selectedModelBinding", "visibleToolBindingIds", "providerOptions",
                        "runtimeAttestationRef", "sourceVisibilityRevision"));
        MaterialValues.same(SCHEMA, MaterialValues.string(f.get("schema")), "schema");
        return new StepMaterial(StepRef.from(f.get("stepRef")), MaterialValues.turnRef(f.get("turnRef")),
                MaterialValues.commandRef(f.get("submitCommandRef")), MaterialValues.string(f.get("commandMaterialRef")),
                MaterialValues.string(f.get("trustRef")), MaterialValues.string(f.get("sessionBindingRef")),
                MaterialValues.string(f.get("releaseRef")),
                WireScalars.parseWideUInt(MaterialValues.string(f.get("committedHistoryHead")), "committedHistoryHead"),
                SchemaContent.from(f.get("contextManifest")), SchemaContent.from(f.get("effectiveConversation")),
                MaterialValues.string(f.get("selectedModelBinding")),
                MaterialValues.array(f.get("visibleToolBindingIds"), true, item -> MaterialValues.string(item)),
                SchemaContent.from(f.get("providerOptions")), MaterialValues.string(f.get("runtimeAttestationRef")),
                WireScalars.parseWideUInt(MaterialValues.string(f.get("sourceVisibilityRevision")),
                        "sourceVisibilityRevision"));
    }

    Map<String, Object> fields() {
        return MaterialValues.fields("schema", SCHEMA, "stepRef", stepRef, "turnRef",
                turnRef, "submitCommandRef", submitCommandRef, "commandMaterialRef", commandMaterialRef, "trustRef",
                trustRef, "sessionBindingRef", sessionBindingRef, "releaseRef", releaseRef, "committedHistoryHead",
                committedHistoryHead, "contextManifest", contextManifest, "effectiveConversation", effectiveConversation,
                "selectedModelBinding", selectedModelBinding, "visibleToolBindingIds", visibleToolBindingIds,
                "providerOptions", providerOptions, "runtimeAttestationRef", runtimeAttestationRef,
                "sourceVisibilityRevision", sourceVisibilityRevision);
    }

    @Override
    public String toString() {
        return "StepMaterial[redacted]";
    }
}
