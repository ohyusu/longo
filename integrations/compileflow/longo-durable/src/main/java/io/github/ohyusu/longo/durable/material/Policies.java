package io.github.ohyusu.longo.durable.material;

import io.github.ohyusu.longo.api.session.*;
import io.github.ohyusu.longo.api.wire.CanonicalMaterial;
import io.github.ohyusu.longo.api.wire.WireScalars;
import io.github.ohyusu.longo.protocol.json.RawJsonValue;
import java.time.Instant;
import java.util.*;

/** @hidden */
public record Policies(PolicyBinding step, PolicyBinding context, PolicyBinding approval, PolicyBinding finalization,
        Optional<PolicyBinding> skills, Optional<PolicyBinding> memoryLoader, Optional<SkillMaterials> skillMaterials) {
    /** Policy bindings without reviewed-skill materials. */
    public Policies(PolicyBinding step, PolicyBinding context, PolicyBinding approval, PolicyBinding finalization,
            Optional<PolicyBinding> skills, Optional<PolicyBinding> memoryLoader) {
        this(step, context, approval, finalization, skills, memoryLoader, Optional.empty());
    }
    /**
     * Groups exact policy bindings used to reconstruct a Release's execution decisions.
     *
     * @param step binding for materializing a Step
     * @param context binding for selecting and projecting execution context
     * @param approval binding for approval decisions
     * @param finalization binding for final-result acceptance
     * @param skills optional Skill-loading policy binding
     * @param memoryLoader optional memory-loading policy binding
     */
    public Policies {
        step = Objects.requireNonNull(step, "step");
        context = Objects.requireNonNull(context, "context");
        approval = Objects.requireNonNull(approval, "approval");
        finalization = Objects.requireNonNull(finalization, "finalization");
        skills = Objects.requireNonNull(skills, "skills");
        memoryLoader = Objects.requireNonNull(memoryLoader, "memoryLoader");
        skillMaterials = Objects.requireNonNull(skillMaterials, "skillMaterials");
        if (skillMaterials.isPresent()) {
            SkillMaterials.metadata(skills.orElseThrow(() -> MaterialValues.invalid("Skill binding missing"))
                    .configuration(), SkillMaterials.SNAPSHOT_SCHEMA);
        }
    }

    /**
     * Reads canonical Release policy bindings bytes.
     * Referenced artifacts and current authority are not resolved by this structural read.
     *
     * @param bytes exact canonical JSON bytes for the Release policy bindings
     * @return the immutable Release policy bindings after structural and canonical-byte validation
     * @throws IllegalArgumentException if the material shape or canonical bytes are invalid
     */
    public static Policies read(byte[] bytes) {
        return MaterialValues.read(bytes, null, Policies::from);
    }

    /**
     * Reads and optionally checks the digest of canonical Release policy bindings bytes.
     * Referenced artifacts and current authority are not resolved by this structural read.
     *
     * @param bytes exact canonical JSON bytes for the Release policy bindings
     * @param expectedDigest optional digest of these canonical material bytes; null omits the digest check
     * @return the immutable Release policy bindings after structural and canonical-byte validation
     * @throws IllegalArgumentException if the material shape, canonical bytes or supplied digest are invalid
     */
    public static Policies read(byte[] bytes, String expectedDigest) {
        return MaterialValues.read(bytes, expectedDigest, Policies::from);
    }

    static Policies from(RawJsonValue input) {
        var f = MaterialValues.object(input,
                Set.of("step", "context", "approval", "finalization", "skills", "memoryLoader", "skillMaterials"),
                Set.of("step", "context", "approval", "finalization"));
        return new Policies(PolicyBinding.from(f.get("step")), PolicyBinding.from(f.get("context")),
                PolicyBinding.from(f.get("approval")), PolicyBinding.from(f.get("finalization")),
                f.has("skills") ? Optional.of(PolicyBinding.from(f.get("skills"))) : Optional.empty(),
                f.has("memoryLoader") ? Optional.of(PolicyBinding.from(f.get("memoryLoader"))) : Optional.empty(),
                f.has("skillMaterials") ? Optional.of(SkillMaterials.from(f.get("skillMaterials"))) : Optional.empty());
    }

    Map<String, Object> fields() {
        return MaterialValues.fields("step", step, "context", context, "approval", approval, "finalization",
                finalization, "skills", skills, "memoryLoader", memoryLoader, "skillMaterials", skillMaterials);
    }

    @Override
    public String toString() {
        return "Policies[redacted]";
    }
}
