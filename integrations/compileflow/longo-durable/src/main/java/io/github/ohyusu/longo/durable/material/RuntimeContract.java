package io.github.ohyusu.longo.durable.material;

import io.github.ohyusu.longo.api.session.*;
import io.github.ohyusu.longo.api.wire.CanonicalMaterial;
import io.github.ohyusu.longo.api.wire.WireScalars;
import io.github.ohyusu.longo.protocol.json.RawJsonValue;
import java.time.Instant;
import java.util.*;

/** @hidden */
public record RuntimeContract(String cfaAbi, String cfAbi, SchemaContent processDefinition,
        List<String> requiredCodecIds, SchemaContent recoveryContract) {
    /**
     * Declares exact runtime interfaces, Process source and recovery requirements.
     *
     * @param cfaAbi required Longo adapter ABI identity
     * @param cfAbi required CompileFlow runtime ABI identity
     * @param processDefinition schema and content reference for the exact native Process definition
     * @param requiredCodecIds one through 256 unique required codec identities, retained in canonical order
     * @param recoveryContract schema and content reference for required recovery semantics
     */
    public RuntimeContract {
        cfaAbi = WireScalars.opaqueRef(cfaAbi, "cfaAbi");
        cfAbi = WireScalars.opaqueRef(cfAbi, "cfAbi");
        processDefinition = Objects.requireNonNull(processDefinition, "processDefinition");
        requiredCodecIds = MaterialValues.list(requiredCodecIds, 1, 256, true, item -> WireScalars.opaqueRef(item,
                "item"));
        recoveryContract = Objects.requireNonNull(recoveryContract, "recoveryContract");
    }

    /**
     * Reads canonical Release runtime requirements bytes.
     * Referenced artifacts and current authority are not resolved by this structural read.
     *
     * @param bytes exact canonical JSON bytes for the Release runtime requirements
     * @return the immutable Release runtime requirements after structural and canonical-byte validation
     * @throws IllegalArgumentException if the material shape or canonical bytes are invalid
     */
    public static RuntimeContract read(byte[] bytes) {
        return MaterialValues.read(bytes, null, RuntimeContract::from);
    }

    /**
     * Reads and optionally checks the digest of canonical Release runtime requirements bytes.
     * Referenced artifacts and current authority are not resolved by this structural read.
     *
     * @param bytes exact canonical JSON bytes for the Release runtime requirements
     * @param expectedDigest optional digest of these canonical material bytes; null omits the digest check
     * @return the immutable Release runtime requirements after structural and canonical-byte validation
     * @throws IllegalArgumentException if the material shape, canonical bytes or supplied digest are invalid
     */
    public static RuntimeContract read(byte[] bytes, String expectedDigest) {
        return MaterialValues.read(bytes, expectedDigest, RuntimeContract::from);
    }

    static RuntimeContract from(RawJsonValue input) {
        var f = MaterialValues.object(input,
                Set.of("cfaAbi", "cfAbi", "processDefinition", "requiredCodecIds", "recoveryContract"));
        return new RuntimeContract(MaterialValues.string(f.get("cfaAbi")), MaterialValues.string(f.get("cfAbi")),
                SchemaContent.from(f.get("processDefinition")),
                MaterialValues.array(f.get("requiredCodecIds"), true, item -> MaterialValues.string(item)),
                SchemaContent.from(f.get("recoveryContract")));
    }

    Map<String, Object> fields() {
        return MaterialValues.fields("cfaAbi", cfaAbi, "cfAbi", cfAbi, "processDefinition", processDefinition,
                "requiredCodecIds", requiredCodecIds, "recoveryContract", recoveryContract);
    }

    @Override
    public String toString() {
        return "RuntimeContract[redacted]";
    }
}
